package dk.egernet.factory

import dk.egernet.factory.agent.Attachments
import dk.egernet.factory.db.ConfirmationRecord
import dk.egernet.factory.db.ConfirmationStore
import dk.egernet.factory.db.ConfirmationTarget
import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.db.UserStore
import dk.egernet.factory.db.iso
import dk.egernet.factory.deploy.DeployManager
import dk.egernet.factory.github.GhIssue
import dk.egernet.factory.github.OutsideText
import dk.egernet.factory.mcp.McpGrant
import dk.egernet.factory.pipeline.Orchestrator
import dk.egernet.factory.pipeline.ProtectedDiff
import dk.egernet.factory.pipeline.ProtectedPaths
import dk.egernet.factory.sandbox.SandboxAnswer
import dk.egernet.factory.security.HiddenText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Actions with lasting effects that an MCP credential can only ask for (docs/ARCHITECTURE.md §7 "Confirmations"): merging a
 * run or a release, deploying, and building what an outsider wrote. A request (such as [requestRun]) is checked and stored
 * with exactly what it covers; the owner confirms or declines it over the web API, which only accepts a web session. A
 * confirmation is used once, expires, and does nothing when what it covers has changed: the action itself compares again.
 */
class Confirmations(
    private val store: ConfirmationStore,
    private val users: UserStore,
    private val factory: FactoryService,
    private val releases: ReleaseService,
    private val orchestrator: Orchestrator,
    private val deploys: DeployManager,
    private val scope: CoroutineScope,
    publicUrl: String,
    private val clock: Clock = Clock.systemUTC(),
    private val redact: (String) -> String = { it },
    private val agentGit: dk.egernet.factory.agent.AgentGit? = null,
) {
    private val log = LoggerFactory.getLogger(Confirmations::class.java)
    private val pageUrl = publicUrl.trimEnd('/') + "/confirmations"

    // ------------------------------------------------------------------ asking (MCP tools)

    /** `factory_approve_run`: a merge of the run's pull request, or with [update] "Update and merge". */
    suspend fun requestRun(grant: McpGrant, owner: UserRecord, runId: UUID, update: Boolean, closeIssue: Boolean?): String {
        val p = orchestrator.approvalPreview(owner, runId, if (update) null else closeIssue)
        if (update) {
            val o = factory.retryOptions(owner, runId).options.firstOrNull { it.mode == RetryMode.UPDATE }
            if (o?.available != true) throw conflict("Run $runId cannot be updated and merged: ${o?.detail ?: "not possible"}", "retry_not_available")
        }
        val run = p.run
        val ref = FactoryService.runRef(run)
        val issue = when {
            update || run.isReview || run.isSync || run.releaseId != null -> null
            closeIssue ?: !run.partial -> "Close #${run.issueNumber} after the merge"
            else -> "Keep #${run.issueNumber} open (partial delivery)"
        }
        return ask(
            grant, owner, if (update) ConfirmationKind.UPDATE_RUN else ConfirmationKind.APPROVE_RUN, run.repo,
            ConfirmationTarget(
                title = (if (update) "Update and merge" else "Merge") + " run of $ref: ${HiddenText.cut(run.issueTitle, 200)}",
                details = listOfNotNull(
                    ConfirmationDetailDto("Pull request", run.prUrl ?: "#${run.prNumber}"),
                    ConfirmationDetailDto("Commit", p.target.headSha, code = true),
                    ConfirmationDetailDto("Into", p.target.base, code = true),
                    issue?.let { ConfirmationDetailDto("Issue", it) },
                    protectedDetail(p.target.protectedPaths, p.target.protectedCount),
                    if (p.target.protectedCount == 0 && p.target.protectedError == null) null else compareDetail(run.prUrl, p.target.base, p.target.headSha),
                    run.error?.let { ConfirmationDetailDto("Why it waits", HiddenText.cut(it, 2000), code = true) },
                ),
                warnings = listOfNotNull(
                    if (p.target.reviewed) null else "Agern's reviewers have not looked at this commit.",
                    if (p.target.protectedCount == 0) null else
                        "It changes ${p.target.protectedCount} protected file${if (p.target.protectedCount == 1) "" else "s"}: they decide what runs automatically or what agents are told.",
                    p.target.protectedError?.let { "$it It may change protected files." },
                    hiddenPaths(p.target.protectedPaths),
                ),
                link = "/p/${run.repo}/runs/${run.id}", runId = run.id.toString(),
                headSha = p.target.headSha, base = p.target.base, closeIssue = closeIssue.takeIf { !update },
            ),
        )
    }

    /** One path per line. A path may itself contain a newline, so hidden characters are written out here already. */
    private fun protectedDetail(paths: List<String>?, count: Int, label: String = "Protected files"): ConfirmationDetailDto? = paths?.takeIf { it.isNotEmpty() }?.let {
        ConfirmationDetailDto(
            label, (it.map(HiddenText::escape) + listOfNotNull((count - it.size).takeIf { n -> n > 0 }?.let { n -> "… and $n more, not listed" })).joinToString("\n"),
            code = true,
        )
    }

    /** Where to read what [sha] changes, on GitHub: the comparison the protected files were listed from. Null without a pull request's address. */
    private fun compareDetail(prUrl: String?, base: String, sha: String): ConfirmationDetailDto? {
        val repo = Orchestrator.safeUrl(prUrl)?.substringBefore("/pull/", "")?.ifEmpty { null } ?: return null
        val branch = base.split('/').joinToString("/") { java.net.URLEncoder.encode(it, Charsets.UTF_8).replace("+", "%20") }
        return ConfirmationDetailDto("Read the changes", "${HiddenText.escape(base)}...${sha.take(12)} on GitHub", url = "$repo/compare/$branch...$sha")
    }

    private fun hiddenPaths(paths: List<String>?): String? =
        if (paths.orEmpty().any { HiddenText.find(it) != null }) "The names of protected files contain characters that are normally invisible; they are written out as ⟨U+…⟩." else null

    /** `factory_approve_release`: the release's merge into its target branches. */
    suspend fun requestRelease(grant: McpGrant, owner: UserRecord, releaseId: UUID): String {
        val r = releases.approvalPreview(owner, releaseId)
        val dto = r.toDto()
        return ask(
            grant, owner, ConfirmationKind.APPROVE_RELEASE, r.repo,
            ConfirmationTarget(
                title = "Release \"${r.name}\" (${r.merged.size} issue${if (r.merged.size == 1) "" else "s"})",
                details = r.gateSlots.orEmpty().flatMap { s ->
                    listOf(
                        ConfirmationDetailDto("Pull request", s.ref),
                        ConfirmationDetailDto("Commit", s.sha.orEmpty(), code = true),
                        ConfirmationDetailDto("Into", s.target.orEmpty(), code = true),
                    )
                } + listOfNotNull(
                    dto.headReview?.let { protectedDetail(it.protectedPaths, it.protectedCount) },
                ) + if (dto.headReview?.let { it.protectedCount > 0 || it.error != null } != true) emptyList() else r.gateSlots.orEmpty().mapNotNull { s ->
                    compareDetail(if (s.member) r.repos.firstOrNull { it.repo == s.repo }?.prUrl else r.prUrl, s.target.orEmpty(), s.sha.orEmpty())
                },
                warnings = listOfNotNull(
                    dto.headReview?.error,
                    dto.headReview?.foreignCommits?.takeIf { it > 0 }?.let { "$it commit${if (it == 1) "" else "s"} on the release branch did not come from Agern's runs." },
                    dto.headReview?.protectedCount?.takeIf { it > 0 }?.let { "It changes $it protected file${if (it == 1) "" else "s"}." },
                    hiddenPaths(dto.headReview?.protectedPaths),
                ),
                link = "/p/${r.repo}/releases/${r.id}", releaseId = r.id.toString(), approvalKey = r.approvalKey,
            ),
        )
    }

    /**
     * `factory_start_run` for an issue an outsider wrote (docs/ARCHITECTURE.md §6 "Text from outsiders"): a person must
     * have looked at it. Null for any other issue, which the tool starts itself.
     */
    suspend fun requestStart(grant: McpGrant, owner: UserRecord, number: Int): String? {
        val i = outsideIssues(owner, grant.repo, listOf(number)).singleOrNull() ?: return null
        return ask(
            grant, owner, ConfirmationKind.START_RUN, grant.repo,
            ConfirmationTarget(
                title = "Start a run of #$number: ${HiddenText.cut(i.title, 200)}",
                details = outsideDetails(i), warnings = listOf(OUTSIDE_WARNING), link = "/p/${grant.repo}",
                issueNumbers = listOf(number), contentSha = contentSha(listOf(i)),
            ),
        )
    }

    /**
     * `factory_assign_issues` when outsiders' issues go into a release that builds them without another start by a person
     * (every status but planning). Null when the tool may assign them itself.
     */
    suspend fun requestAssign(grant: McpGrant, owner: UserRecord, release: ReleaseRecord, issues: List<Int>, pulls: List<Int>): String? {
        if (release.status == ReleaseStatus.PLANNING) return null
        val outside = outsideIssues(owner, grant.repo, issues).ifEmpty { return null }
        return ask(
            grant, owner, ConfirmationKind.ASSIGN_ISSUES, grant.repo,
            ConfirmationTarget(
                title = "Put ${(issues.map { "#$it" } + pulls.map { "PR #$it" }).joinToString(", ").let { HiddenText.cut(it, 200) }} into release \"${release.name}\"",
                details = outside.flatMap { outsideDetails(it) }, warnings = listOf(OUTSIDE_WARNING), link = "/p/${grant.repo}/releases/${release.id}",
                releaseId = release.id.toString(), issueNumbers = issues, pullNumbers = pulls, contentSha = contentSha(outside),
            ),
        )
    }

    /** Those of [numbers] whose author is not part of the project; an issue that does not exist is left to the action itself. */
    private suspend fun outsideIssues(owner: UserRecord, repo: String, numbers: List<Int>): List<GhIssue> =
        factory.issues(owner, repo, numbers).filterNot { OutsideText.trusted(it.authorAssociation, it.user?.login, owner.githubLogin) }

    private fun outsideDetails(i: GhIssue) = listOf(
        ConfirmationDetailDto("Issue", "#${i.number} ${i.title}"),
        ConfirmationDetailDto("Author", "@${i.user?.login ?: "unknown"} (${i.authorAssociation.ifEmpty { "unknown" }})"),
        ConfirmationDetailDto("Text", i.body?.trim().orEmpty().ifEmpty { "(no description)" }, code = true),
    )

    private fun contentSha(issues: List<GhIssue>): String =
        dk.egernet.factory.security.Tokens.sha256Hex(issues.sortedBy { it.number }.joinToString("\u0000") { "${it.number}\u0000${it.title}\u0000${it.body.orEmpty()}" })

    /** 409 `issue_changed` unless the outsiders' issues still read as the person saw them. */
    private suspend fun requireSameText(user: UserRecord, c: ConfirmationRecord) {
        if (contentSha(outsideIssues(user, c.repo, c.target.issueNumbers.orEmpty())) != c.target.contentSha) {
            throw conflict("The issue's text changed since this was asked for; nothing was done.", "issue_changed")
        }
    }

    /** `factory_deploy_exec`: one command on one target. */
    suspend fun requestExec(grant: McpGrant, owner: UserRecord, name: String, command: String, timeoutSeconds: Long?): SandboxAnswer {
        val p = deploys.previewExec(owner, grant.repo, name, command, timeoutSeconds)
        if (p is DeployManager.Preview.Refused) return SandboxAnswer(true, p.reason)
        p as DeployManager.Preview.Ok
        return SandboxAnswer(false, ask(
            grant, owner, ConfirmationKind.DEPLOY_EXEC, grant.repo,
            ConfirmationTarget(
                title = "Run a command on ${p.target.name}",
                details = listOf(
                    ConfirmationDetailDto("Target", "${p.target.name} (${p.address})"),
                    ConfirmationDetailDto("Command", command, code = true),
                    ConfirmationDetailDto("Time limit", "${p.timeoutMs / 1000} s"),
                    ConfirmationDetailDto("Definition", p.definitionSha.take(12), code = true),
                ),
                link = "/p/${grant.repo}/deploy", deployTarget = p.target.name, definitionSha = p.definitionSha, command = command, timeoutSeconds = timeoutSeconds,
            ),
        ))
    }

    /** `factory_deploy_copy`: one file, as it is now, to one target. */
    suspend fun requestCopy(grant: McpGrant, owner: UserRecord, name: String, path: String, dest: String): SandboxAnswer {
        val p = deploys.previewCopy(owner, grant.repo, name, path, dest)
        if (p is DeployManager.Preview.Refused) return SandboxAnswer(true, p.reason)
        p as DeployManager.Preview.Ok
        return SandboxAnswer(false, ask(
            grant, owner, ConfirmationKind.DEPLOY_COPY, grant.repo,
            ConfirmationTarget(
                title = "Copy a file to ${p.target.name}",
                details = listOf(
                    ConfirmationDetailDto("Target", "${p.target.name} (${p.address})"),
                    ConfirmationDetailDto("File", "${p.file} (${Attachments.humanSize(p.size)})", code = true),
                    ConfirmationDetailDto("SHA-256", p.fileSha!!, code = true),
                    ConfirmationDetailDto("To", dest, code = true),
                    ConfirmationDetailDto("Definition", p.definitionSha.take(12), code = true),
                ),
                link = "/p/${grant.repo}/deploy", deployTarget = p.target.name, definitionSha = p.definitionSha, path = p.file, fileSha = p.fileSha, dest = dest,
            ),
        ))
    }

    /** `factory_push_branch`: pushes the chat's branch; when that changes protected files or brings outdated workflows, a person confirms the commit first. */
    suspend fun requestPush(grant: McpGrant, owner: UserRecord, directory: String?): String {
        val git = agentGit ?: throw conflict("Pushing is not available")
        val p = git.preview(grant, owner, directory)
        if (p.protectedPaths.isEmpty()) return git.push(grant, owner, directory, p)
        val changed = p.protectedPaths.size - p.outdated.size
        val showable = p.files.none { it.notShown != null }
        return ask(
            grant, owner, ConfirmationKind.PUSH_BRANCH, grant.repo,
            ConfirmationTarget(
                title = "Push branch ${HiddenText.escape(p.branch)} of ${p.repo}",
                details = listOfNotNull(
                    ConfirmationDetailDto("Repository", p.repo, code = true),
                    ConfirmationDetailDto("Branch", HiddenText.escape(p.branch), code = true),
                    ConfirmationDetailDto("Commit", p.sha, code = true),
                    ConfirmationDetailDto("Compared with", p.base, code = true),
                    protectedDetail((p.protectedPaths - p.outdated.toSet()).take(ProtectedPaths.MAX_LISTED), changed),
                    protectedDetail(p.outdated.take(ProtectedPaths.MAX_LISTED), p.outdated.size, "Not changed here, but different from ${p.base} now"),
                ),
                warnings = listOfNotNull(
                    if (changed == 0) null else "It changes $changed protected file${if (changed == 1) "" else "s"}: they decide what runs automatically " +
                        "or what agents are told. A changed workflow can run on GitHub as soon as it is pushed.",
                    if (p.outdated.isEmpty()) null else "The branch is not up to date with ${p.base}: ${p.outdated.size} workflow or action file${if (p.outdated.size == 1) "" else "s"} " +
                        "it did not change differ${if (p.outdated.size == 1) "s" else ""} from the current version there. GitHub can run the branch's version as soon as it is pushed; merging ${p.base} into the branch first avoids that.",
                    hiddenPaths(p.protectedPaths),
                ),
                link = "/p/${grant.repo}", headSha = p.sha, base = p.base, branch = p.branch, directory = directory, protectedPaths = p.protectedPaths,
                diffKey = ProtectedDiff.key(p.files), showable = showable,
            ),
            p.files,
        ) + if (showable) "" else " It cannot be confirmed as it is, because Agern cannot show the person the change of " +
            "${ProtectedPaths.listed(p.files.filter { it.notShown != null }.map { it.path })}: leave that out or make it smaller, and ask again."
    }

    /** Stores the request, or finds the same one still waiting, and answers the agent. */
    private suspend fun ask(grant: McpGrant, owner: UserRecord, kind: String, repo: String, target: ConfirmationTarget, files: List<ConfirmationFileDto>? = null): String {
        val now = clock.instant()
        val c = withContext(Dispatchers.IO) {
            val waiting = store.pending(owner.id, now)
            waiting.firstOrNull { it.kind == kind && it.repo == repo && it.sessionId == grant.sessionId && it.target == target } ?: run {
                if (waiting.size >= MAX_PENDING) {
                    throw conflict("${waiting.size} requests already wait for @${owner.username} on $pageUrl; ask them to decide those first.", "too_many_confirmations")
                }
                store.create(kind, repo, owner.id, grant.sessionId, grant.personal?.name, target, now, now.plus(TTL), files)
            }
        }
        log.info("Confirmation {} ({}) of {} asked for by {} for {}", c.id, kind, repo, grant.personal?.let { "token ${it.id}" } ?: "session ${grant.sessionId}", owner.username)
        return "Not done yet: \"${target.title}\" waits for @${owner.username} to confirm it in Agern, on $pageUrl, before " +
            "${c.expiresAt.iso()}. Confirmation id: ${c.id}. Tell the person so and stop here; you cannot confirm it yourself. " +
            "factory_confirmation_status tells you what became of it."
    }

    /** `factory_confirmation_status`: only requests of the same chat, or of a personal token of the same owner and project. */
    suspend fun describe(grant: McpGrant, id: UUID): String {
        val c = withContext(Dispatchers.IO) { store.expire(clock.instant()); store.get(id) }
            ?.takeIf { it.ownerId == grant.ownerId && it.sessionId == grant.sessionId && (grant.personal == null) == (it.tokenName == null) && it.repo == grant.repo }
            ?: throw notFound("Confirmation not found")
        return "\"${c.target.title}\": ${c.status}" + (c.result?.let { "\n$it" } ?: "")
    }

    // ------------------------------------------------------------------ deciding (web session only)

    /** What waits for [user], oldest first, then their latest decided ones. Marks what cannot be confirmed any more. */
    suspend fun list(user: UserRecord): List<ConfirmationDto> = withContext(Dispatchers.IO) {
        val now = clock.instant()
        store.expire(now)
        store.pending(user.id, now).forEach { c -> staleReason(c)?.let { lapse(c, it) } }
        val all = store.list(user.id, 100)
        val (pending, rest) = all.partition { it.status == ConfirmationStatus.PENDING }
        (pending.reversed() + rest.take(20)).map { it.toDto() }
    }

    /** Why [c] cannot be confirmed any more, as far as Agern already knows without asking GitHub. Blocking. */
    private fun staleReason(c: ConfirmationRecord): String? {
        val t = c.target
        orchestrator.takeIf { t.runId != null }?.let { o ->
            val m = o.runTarget(UUID.fromString(t.runId!!)) ?: return "The run no longer waits for an approval."
            if (m.headSha != t.headSha || m.base != t.base) return "The run's pull request changed: it is now commit `${m.headSha.take(7)}` into `${m.base}`."
        }
        if (c.kind == ConfirmationKind.APPROVE_RELEASE && releases.approvalKey(UUID.fromString(t.releaseId!!)) != t.approvalKey) {
            return "The release no longer waits for an approval, or its commits or target changed."
        }
        return null
    }

    /** The difference [id] asks [user] to read, as the server's own repository had it for exactly that commit. */
    suspend fun diff(user: UserRecord, id: UUID): ConfirmationDiffDto = withContext(Dispatchers.IO) {
        val t = own(user, id).target
        val files = store.diff(id) ?: throw notFound("There is no difference to read")
        ConfirmationDiffDto(t.diffKey.orEmpty(), t.base.orEmpty(), files)
    }

    private fun lapse(c: ConfirmationRecord, why: String) {
        if (store.take(c.id, c.ownerId, ConfirmationStatus.RUNNING, clock.instant())) store.finish(c.id, ConfirmationStatus.LAPSED, "$why Nothing was done; it must be asked for again.")
    }

    suspend fun decline(user: UserRecord, id: UUID): ConfirmationDto = withContext(Dispatchers.IO) {
        own(user, id)
        if (!store.take(id, user.id, ConfirmationStatus.DECLINED, clock.instant())) throw decided(id)
        log.info("Confirmation {} declined by {}", id, user.username)
        store.get(id)!!.toDto()
    }

    /**
     * Does what [id] asked for, once. Merges answer with their outcome; a deploy goes on after the answer (`running`) and
     * is recorded in the chat and on the confirmation. What changed since the request makes it `lapsed`.
     */
    suspend fun confirm(user: UserRecord, id: UUID): ConfirmationDto {
        val c = withContext(Dispatchers.IO) {
            own(user, id).also {
                if (!it.target.showable && it.status == ConfirmationStatus.PENDING) throw conflict("A part of what this changes cannot be shown, so it cannot be confirmed.", "confirmation_not_shown")
                if (!store.take(id, user.id, ConfirmationStatus.RUNNING, clock.instant())) throw decided(id)
            }
        }
        log.info("Confirmation {} ({} in {}) confirmed by {}", id, c.kind, c.repo, user.username)
        // On the server's scope: a dropped request neither aborts it nor leaves it without an outcome.
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            val (status, text) = try {
                perform(users.byId(user.id) ?: throw notFound("User not found"), c)
            } catch (e: ApiException) {
                (if (e.code in CHANGED) ConfirmationStatus.LAPSED else ConfirmationStatus.FAILED) to e.message
            } catch (e: Exception) {
                log.warn("Confirmation {} failed", id, e)
                ConfirmationStatus.FAILED to "Internal error; see the server log."
            }
            store.finish(id, status, redact(text).take(MAX_RESULT_CHARS))
        }
        if (c.kind != ConfirmationKind.DEPLOY_EXEC && c.kind != ConfirmationKind.DEPLOY_COPY) job.join()
        return withContext(Dispatchers.IO) { store.get(id)!!.toDto() }
    }

    private suspend fun perform(user: UserRecord, c: ConfirmationRecord): Pair<String, String> {
        val t = c.target
        fun runId() = UUID.fromString(t.runId!!)
        return when (c.kind) {
            ConfirmationKind.APPROVE_RUN ->
                ConfirmationStatus.DONE to FactoryService.approvedRunReply(factory.approveRun(user, runId(), t.closeIssue, t.headSha, t.base))
            ConfirmationKind.UPDATE_RUN -> {
                orchestrator.approvalPreview(user, runId(), null, t.headSha, t.base)
                ConfirmationStatus.DONE to factory.approveRunTool(user, c.repo, runId(), update = true)
            }
            ConfirmationKind.APPROVE_RELEASE ->
                ConfirmationStatus.DONE to FactoryService.approvedReply(releases.approve(user, UUID.fromString(t.releaseId!!), approvalKey = t.approvalKey))
            ConfirmationKind.START_RUN -> {
                requireSameText(user, c)
                val r = factory.startRun(user, c.repo, t.issueNumbers!!.single(), c.sessionId)
                ConfirmationStatus.DONE to "Started run ${r.id} for #${r.issueNumber} (${r.status})."
            }
            ConfirmationKind.ASSIGN_ISSUES -> {
                requireSameText(user, c)
                val release = releases.find(user, c.repo, t.releaseId!!)
                ConfirmationStatus.DONE to
                    FactoryService.assignReply(release.name, releases.assign(user, c.repo, t.issueNumbers.orEmpty(), release.id, t.pullNumbers.orEmpty()))
            }
            ConfirmationKind.DEPLOY_EXEC, ConfirmationKind.DEPLOY_COPY -> {
                val session = c.sessionId ?: throw conflict("The chat that asked for it is gone; nothing was done.", "deploy_target_changed")
                val a = if (c.kind == ConfirmationKind.DEPLOY_EXEC) {
                    deploys.exec(user, c.repo, session, t.deployTarget!!, t.command!!, t.timeoutSeconds, t.definitionSha!!)
                } else deploys.copy(user, c.repo, session, t.deployTarget!!, t.path!!, t.dest!!, t.definitionSha!!, t.fileSha!!)
                (if (a.isError) ConfirmationStatus.FAILED else ConfirmationStatus.DONE) to a.text
            }
            ConfirmationKind.PUSH_BRANCH -> {
                val git = agentGit ?: throw conflict("Pushing is not available")
                val session = c.sessionId ?: throw conflict("The chat that asked for it is gone; nothing was done.", "approval_target_changed")
                val grant = McpGrant(session, user.id, c.repo, null, emptySet())
                val p = git.preview(grant, user, t.directory)
                if (p.sha != t.headSha || p.branch != t.branch || p.base != t.base || !t.protectedPaths.orEmpty().containsAll(p.protectedPaths) || ProtectedDiff.key(p.files) != t.diffKey) {
                    throw conflict("The branch, or its difference from the base branch, changed since this was asked for; nothing was pushed.", "approval_target_changed")
                }
                ConfirmationStatus.DONE to git.push(grant, user, t.directory, p)
            }
            else -> throw conflict("Unknown kind of confirmation", "conflict")
        }
    }

    private fun own(user: UserRecord, id: UUID): ConfirmationRecord =
        store.get(id)?.takeIf { it.ownerId == user.id } ?: throw notFound("Confirmation not found")

    private fun decided(id: UUID): ApiException {
        store.expire(clock.instant())
        val status = store.get(id)?.status
        return if (status == ConfirmationStatus.EXPIRED) conflict("This request has expired; nothing was done. It must be asked for again.", "confirmation_expired")
        else conflict("This request was already decided ($status).", "confirmation_decided")
    }

    fun recoverAfterRestart() = store.recoverAfterRestart(clock.instant().minus(Duration.ofDays(30)))

    companion object {
        /** How long a request waits for a person. */
        val TTL: Duration = Duration.ofHours(1)
        const val MAX_PENDING = 20
        const val MAX_RESULT_CHARS = 200_000
        private const val OUTSIDE_WARNING =
            "Someone who is not a member of this project wrote this. Agents will read it and act on it; look for anything it should not ask for."
        /** Refusals that mean "not what was confirmed any more". */
        private val CHANGED = setOf(
            "approval_target_changed", "approval_target_unknown", "approval_target_unreviewed", "pull_request_wrong_base", "pull_request_merged",
            "pull_request_closed", "release_head_changed", "release_target_changed", "release_not_ready", "deploy_target_changed", "issue_changed",
        )
    }
}
