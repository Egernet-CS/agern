package dk.egernet.factory

import dk.egernet.factory.agent.AgentManager
import dk.egernet.factory.agent.EventBus
import dk.egernet.factory.agent.FeedItem
import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.db.RunStore
import dk.egernet.factory.db.SessionRecord
import dk.egernet.factory.db.SessionStore
import dk.egernet.factory.db.SoftwareRequestStore
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.github.Access
import dk.egernet.factory.github.GhIssue
import dk.egernet.factory.github.GhRepo
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.github.OutsideText
import dk.egernet.factory.agent.REPO_NAME_RE
import io.ktor.http.HttpStatusCode
import dk.egernet.factory.pipeline.Orchestrator
import dk.egernet.factory.workspace.WorkspaceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Operations shared by the HTTP API, the MCP tools and `/factory` chat commands.
 * Every method acts as [UserRecord] `user`: GitHub calls use that user's token, and runs are owned by them.
 */
class FactoryService(
    private val cfg: Config,
    private val access: Access,
    private val runs: RunStore,
    private val orchestrator: Orchestrator,
    private val agents: AgentManager,
    private val softwareRequests: SoftwareRequestStore,
    private val sessions: SessionStore,
    private val bus: EventBus,
    private val releases: ReleaseService,
    private val images: dk.egernet.factory.db.ImageStore,
    private val icons: dk.egernet.factory.db.ProjectIconStore,
    private val workspaces: dk.egernet.factory.workspace.WorkspaceService,
    private val memberLabels: dk.egernet.factory.workspace.MemberLabels? = null,
    /** The projects' settings (docs/ARCHITECTURE.md §6 "Merge policy"); null = defaults for every project. */
    private val projectSettings: dk.egernet.factory.db.ProjectSettingsStore? = null,
) {
    private val org get() = cfg.githubOrg

    private suspend fun <T> gh(block: () -> T): T = githubCall {
        try {
            block()
        } catch (e: GitHubException) {
            when (e.status) {
                401 -> throw unprocessable("GitHub rejected your token", "github_token_invalid")
                403, 404 -> throw notFound(e.message ?: "Not found")
                422 -> throw unprocessable(e.message ?: "GitHub rejected the request")
                else -> throw ApiException(io.ktor.http.HttpStatusCode.BadGateway, "github_error", e.message ?: "GitHub error")
            }
        }
    }

    /**
     * Runs a blocking GitHub [block] on the IO dispatcher and maps a network error or timeout to 502
     * `github_unreachable`; a [GitHubException] passes through unchanged (callers map it).
     */
    private suspend fun <T> githubCall(block: () -> T): T = withContext(Dispatchers.IO) {
        try {
            block()
        } catch (e: java.nio.file.FileSystemException) {
            throw e
        } catch (e: java.io.FileNotFoundException) {
            throw e
        } catch (e: java.io.IOException) {
            throw githubUnreachable(e)
        } catch (e: java.nio.channels.UnresolvedAddressException) {
            throw githubUnreachable(e)
        }
    }

    /** A network error or timeout talking to GitHub: 502 `github_unreachable`, keeping [e] as the cause (still transient). */
    private fun githubUnreachable(e: Throwable) =
        ApiException(io.ktor.http.HttpStatusCode.BadGateway, "github_unreachable", dk.egernet.factory.github.GitHubFailure.unreachable(e, org))
            .apply { initCause(e) }

    /** [workspace]: the project's workspace definition, for [IssueDto.workspaceMembers]. */
    fun issueDto(
        repo: String, i: GhIssue, withBody: Boolean, activeRunId: UUID?, release: IssueReleaseDto? = null,
        workspace: WorkspaceState? = null, self: String? = null,
    ) = IssueDto(
        number = i.number, title = i.title, state = i.state, kind = issueKindFromLabels(i.labels.map { it.name }),
        labels = i.labels.map { LabelDto(it.name, it.color) }, author = i.user?.login ?: "", assignees = i.assignees.map { it.login },
        comments = i.comments, createdAt = i.createdAt, updatedAt = i.updatedAt, htmlUrl = i.htmlUrl,
        body = if (withBody) (i.body ?: "") else null, activeRunId = activeRunId?.toString(), release = release,
        workspaceMembers = workspace?.membersLabelled(i.labels.map { it.name }).orEmpty().map { IssueMemberDto(it.directory, it.repository) },
        outsideAuthor = !OutsideText.trusted(i.authorAssociation, i.user?.login, self),
    )

    /** Whether [repo] is a workspace project for [user] (who can see it). */
    suspend fun isWorkspace(user: UserRecord, repo: String): Boolean = workspaceOf(user, repo) != null

    /** Whether [repo] is a workspace whose members come from `.gitmodules` alone (unlabelled issues are its own runs). */
    suspend fun isSubmoduleWorkspace(user: UserRecord, repo: String): Boolean = workspaceOf(user, repo)?.fromSubmodules == true

    /** The workspace definition of [repo] as [user] sees it (null: not a workspace). Blocking-safe. */
    private suspend fun workspaceOf(user: UserRecord, repo: String): WorkspaceState? =
        withContext(Dispatchers.IO) { workspaces.lookup(user, repo) }

    /** [iconSha256]: the SHA-256 of the project's icon, or null without one; [settings]: its settings (defaults without a row). */
    fun projectDto(
        r: GhRepo, agentCounts: Map<String, Int>, runCounts: Map<String, Int>, iconSha256: String?,
        settings: ProjectSettingsDto = ProjectSettingsDto(),
    ) = ProjectDto(
        name = r.name, fullName = r.fullName, description = r.description, private = r.private, defaultBranch = r.defaultBranch,
        language = r.language, openIssues = r.openIssuesCount, pushedAt = r.pushedAt, htmlUrl = r.htmlUrl,
        activeAgents = agentCounts[r.name] ?: 0, activeRuns = runCounts[r.name] ?: 0,
        iconUrl = iconSha256?.let { ProjectIcons.url(r.name, it) }, settings = settings,
    )

    suspend fun listProjects(user: UserRecord): List<ProjectDto> {
        val client = access.client(user) ?: return emptyList()
        val repos = gh { client.listOrgRepos(org) }.filter { !it.archived }
        access.remember(user, repos)
        val agentsByRepo = agents.liveCountByRepo()
        val runsByRepo = runs.countActiveByRepo()
        val iconVersions = withContext(Dispatchers.IO) { icons.versions() }
        val settings = withContext(Dispatchers.IO) { projectSettings?.all().orEmpty() }
        return repos.sortedByDescending { it.pushedAt ?: "" }.map {
            projectDto(it, agentsByRepo, runsByRepo, iconVersions[it.name], settings[it.name.lowercase()] ?: ProjectSettingsDto())
        }
    }

    suspend fun getProject(user: UserRecord, repo: String): ProjectDto {
        val r = withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val ws = withContext(Dispatchers.IO) {
            workspaces.lookup(user, r.name)?.let { state ->
                WorkspaceDto(
                    state.path, state.valid, state.errors,
                    workspaces.resolve(user, state).map {
                        WorkspaceMemberDto(
                            it.directory, it.repository, if (it.accessible) it.baseBranch else it.member.branch, it.member.label,
                            it.accessible, it.member.submodule,
                        )
                    },
                    state.contextOnly.map { it.path },
                    // Created once when missing; what still is missing is shown with a button (never fails the page).
                    memberLabels?.missing(user, r.name, state).orEmpty(),
                )
            }
        }
        return projectWithIcon(r).copy(workspace = ws)
    }

    /** A list GitHub gives everyone alike (gitignore templates, licenses), and when it was read. */
    private class CachedList<T>(val value: List<T>, val fetchedAt: Long)
    @Volatile private var gitignoreCache: CachedList<String>? = null
    @Volatile private var licenseCache: CachedList<LicenseDto>? = null

    /**
     * [cached] when younger than 24 h, else [fetch]ed and kept; a failed fetch answers an empty list and is not kept,
     * so the options never fail because of these lists.
     */
    private fun <T> listCached(cached: CachedList<T>?, keep: (CachedList<T>) -> Unit, fetch: () -> List<T>): List<T> {
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.fetchedAt < OPTION_LISTS_TTL_MILLIS) return cached.value
        return try {
            fetch().also { keep(CachedList(it, now)) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * `GET /api/project-options` (docs/ARCHITECTURE.md §8 "New project"): what the "New project" dialog offers [user].
     * The organization's repositories are listed with [user]'s own token, so nothing they cannot see is revealed.
     */
    suspend fun newProjectOptions(user: UserRecord): NewProjectOptionsDto {
        val client = access.requireClient(user)
        val repos = gh { client.listOrgRepos(org) }
        val internal = repos.any { it.visibility == "internal" } ||
            withContext(Dispatchers.IO) { runCatching { client.orgAllowsInternal(org) }.getOrDefault(false) }
        val gitignore = withContext(Dispatchers.IO) { listCached(gitignoreCache, { gitignoreCache = it }) { client.gitignoreTemplates() } }
        val licenses = withContext(Dispatchers.IO) {
            listCached(licenseCache, { licenseCache = it }) { client.licenses().map { LicenseDto(it.key, it.name) } }
        }
        return NewProjectOptionsDto(
            org = org,
            visibilities = if (internal) listOf("private", "internal", "public") else listOf("private", "public"),
            gitignoreTemplates = gitignore,
            licenses = licenses,
            templates = repos.filter { it.isTemplate && !it.archived }.sortedBy { it.name.lowercase() }
                .map { ProjectTemplateDto(it.name, it.description, it.private) },
            existingNames = repos.map { it.name },
        )
    }

    /** A project created by [createProject], and the detail of its audit row. */
    class CreatedProject(val project: ProjectDto, val auditDetail: String)

    /**
     * `POST /api/projects` (docs/ARCHITECTURE.md §8 "New project"): creates a repository in the organization with
     * [user]'s own GitHub token, never another one; GitHub decides whether they may. Everything is validated before
     * any GitHub call; refusals are mapped by [repoCreateFailure]. On success the creator's visibility cache knows the
     * repository at once and a `project` feed frame announces it. Agern only creates repositories.
     */
    suspend fun createProject(user: UserRecord, req: CreateProjectReq): CreatedProject {
        val client = access.requireClient(user)
        val name = req.name
        if (!validNewRepoName(name)) throw unprocessable(INVALID_REPO_NAME, "invalid_repo_name")
        val description = req.description?.trim()?.takeIf { it.isNotEmpty() }
        if (description != null && (description.length > 350 || description.any { it.isISOControl() })) {
            throw badRequest("The description must be one line of at most 350 characters.")
        }
        val visibility = req.visibility
        if (visibility !in VISIBILITIES) throw badRequest("visibility must be private, internal or public")
        val gitignore = req.gitignore?.takeIf { it.isNotEmpty() }
        if (gitignore != null && !GITIGNORE_RE.matches(gitignore)) throw badRequest("Invalid .gitignore template")
        val license = req.license?.takeIf { it.isNotEmpty() }
        if (license != null && !LICENSE_RE.matches(license)) throw badRequest("Invalid license")
        val template = req.template?.takeIf { it.isNotEmpty() }
        if (template != null) {
            val notFound = unprocessable("'$template' is not a template repository you can read in $org.", "template_not_found")
            if (!REPO_NAME_RE.matches(template) || template == "." || template == "..") throw notFound
            if (visibility == "internal") {
                throw unprocessable("A repository created from a template can be private or public, not internal.", "visibility_not_allowed")
            }
            if (gitignore != null || license != null) {
                throw badRequest("A repository created from a template takes its files from the template: no .gitignore or license.")
            }
            val t = githubCall { access.visibleRepo(user, template) }
            if (t == null || !t.isTemplate) throw notFound
        }

        val created = try {
            githubCall {
                if (template != null) client.createRepoFromTemplate(org, template, name, description, visibility != "public")
                else client.createOrgRepo(org, name, description, visibility, req.readme, gitignore, license)
            }
        } catch (e: GitHubException) {
            val scopeMissing = (e.status == 403 || e.status == 404) && withContext(Dispatchers.IO) { scopeMissing(client, visibility) }
            throw repoCreateFailure(e, org, name, visibility, scopeMissing)
        }
        access.forgetRepo(created.name)
        access.remember(user, listOf(created))
        val dto = projectWithIcon(created).copy(workspace = null)
        bus.emitFeed(FeedItem.Project(dto))
        val shown = created.visibility ?: if (!created.private) "public" else if (visibility == "internal") "internal" else "private"
        return CreatedProject(dto, "$org/${created.name} ($shown${template?.let { ", from template $it" } ?: ""})")
    }

    /**
     * Whether [client]'s token is a classic token without the scope creating a [visibility] repository needs (`repo`,
     * or `public_repo` for a public one), read fresh. A failed read counts as "not missing".
     */
    private fun scopeMissing(client: dk.egernet.factory.github.GitHubClient, visibility: String): Boolean {
        val scopes = runCatching { client.currentUser().scopes }.getOrNull() ?: return false
        if ("repo" in scopes) return false
        return !(visibility == "public" && "public_repo" in scopes)
    }

    /**
     * `POST /api/projects/{repo}/workspace/labels`: creates the member labels missing in workspace [repo] with [user]'s
     * token (docs/ARCHITECTURE.md §5 "Member labels"). 409 `not_a_workspace` / `workspace_invalid`; 403
     * `labels_forbidden` when GitHub lets the token create none of them.
     */
    suspend fun createMemberLabels(user: UserRecord, repo: String): MemberLabelsDto {
        val r = withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val state = withContext(Dispatchers.IO) { workspaces.lookup(user, r.name, strict = true) }
            ?: throw dk.egernet.factory.conflict("$org/${r.name} is not a workspace project", "not_a_workspace")
        if (!state.valid) throw dk.egernet.factory.workspace.WorkspaceService.invalid(state, r.defaultBranch)
        val labels = memberLabels ?: throw dk.egernet.factory.conflict("Member labels are not available", "not_a_workspace")
        val outcome = gh { labels.ensure(user, r.name, state) }
        if (outcome.forbidden && outcome.created.isEmpty()) {
            throw ApiException(
                io.ktor.http.HttpStatusCode.Forbidden, "labels_forbidden",
                "Your GitHub token cannot create labels in $org/${r.name}: " + outcome.missing.joinToString(", ") + " are still missing.",
            )
        }
        return MemberLabelsDto(outcome.created, outcome.missing)
    }

    private suspend fun projectWithIcon(r: GhRepo): ProjectDto {
        val sha = withContext(Dispatchers.IO) { icons.meta(r.name)?.sha256 }
        val settings = withContext(Dispatchers.IO) { projectSettings?.get(r.name) } ?: ProjectSettingsDto()
        return projectDto(r, agents.liveCountByRepo(), runs.countActiveByRepo(), sha, settings)
    }

    /**
     * `PUT /api/projects/{repo}/settings` (docs/ARCHITECTURE.md §6 "Merge policy", "Base branch"), a full replacement.
     * The caller has checked that [user] is an admin; 404 when [repo] is not visible to them, 400 for an unknown policy,
     * a bad reviewer entry or an invalid branch name, 422 `base_branch_not_found` when the base branch does not exist on
     * GitHub (checked with [user]'s own token). The default branch's name is stored as null ("follow the default
     * branch"). Applies to runs started from now on; a run keeps the policy and base branch it started with.
     */
    suspend fun setProjectSettings(user: UserRecord, repo: String, req: ProjectSettingsReq): ProjectDto {
        val r = withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val store = projectSettings ?: throw dk.egernet.factory.conflict("Project settings are not available")
        val checked = validSettings(req)
        val base = checked.baseBranch?.takeIf { it != r.defaultBranch }
        if (base != null) {
            val client = access.requireClient(user)
            gh { client.branchSha(org, r.name, base) } ?: throw unprocessable(
                "Branch `$base` does not exist in $org/${r.name}.", "base_branch_not_found",
            )
        }
        val valid = checked.copy(baseBranch = base)
        withContext(Dispatchers.IO) { store.put(r.name, valid, user.id) }
        return projectWithIcon(r)
    }

    /**
     * Sets or replaces the icon of [repo] (docs/ARCHITECTURE.md §8 "Project icons"). The caller has checked that
     * [user] is an admin; keyed by the canonical repository name. [readBody] is only called once the repository is
     * known to be visible, so a refused request never reads the upload.
     */
    suspend fun setProjectIcon(user: UserRecord, repo: String, readBody: suspend () -> ByteArray): ProjectDto {
        val r = withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        return storeProjectIcon(user, r, ProjectIcons.validate(readBody()))
    }

    /**
     * Sets the icon of [repo] from the file at [rawPath] on its default branch, read once with [user]'s own token
     * (docs/ARCHITECTURE.md §8 "Project icons"). The caller has checked that [user] is an admin. The bytes go through
     * the same validation as an upload; the icon does not follow later changes of the file.
     */
    suspend fun setProjectIconFromRepository(user: UserRecord, repo: String, rawPath: String): ProjectDto {
        val r = withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val path = ProjectIcons.repositoryPath(rawPath)
        val client = access.requireClient(user)
        val bytes = gh { client.getFileBytes(org, r.name, path, r.defaultBranch, ProjectIcons.MAX_BYTES + 1) }
            ?: throw ApiException(io.ktor.http.HttpStatusCode.NotFound, "icon_file_not_found", "No file `$path` on the default branch")
        if (bytes.size > ProjectIcons.MAX_BYTES) throw ProjectIcons.tooLarge()
        return storeProjectIcon(user, r, ProjectIcons.validate(bytes))
    }

    private suspend fun storeProjectIcon(user: UserRecord, r: GhRepo, icon: ValidIcon): ProjectDto {
        withContext(Dispatchers.IO) { icons.put(r.name, icon.mediaType, icon.bytes, icon.sha256, icon.width, icon.height, user.id) }
        return projectWithIcon(r)
    }

    /** Removes the icon of [repo], if any. The caller has checked that [user] is an admin. */
    suspend fun deleteProjectIcon(user: UserRecord, repo: String): ProjectDto {
        val r = withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        withContext(Dispatchers.IO) { icons.delete(r.name) }
        return projectWithIcon(r)
    }

    /** The canonical repository name and its icon's metadata, for serving; 404 when not visible or without an icon. */
    suspend fun visibleProjectIcon(user: UserRecord, repo: String): dk.egernet.factory.db.ProjectIconMeta {
        val r = withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        return withContext(Dispatchers.IO) { icons.meta(r.name) } ?: throw notFound("Icon not found")
    }

    /** The bytes of an icon returned by [visibleProjectIcon]. */
    suspend fun projectIconData(repo: String): ByteArray? = withContext(Dispatchers.IO) { icons.data(repo) }

    suspend fun listIssues(user: UserRecord, repo: String, state: String): List<IssueDto> {
        if (state !in setOf("open", "closed", "all")) throw badRequest("state must be open, closed or all")
        withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val client = access.requireClient(user)
        // Runs whose pull request was merged or closed on GitHub end in the background; the answer does not wait.
        orchestrator.checkOutsideLater(repo)
        val active = runs.activeRunsByIssue(repo)
        val planned = withContext(Dispatchers.IO) { releases.releaseByIssue(repo) }
        val counts = withContext(Dispatchers.IO) { images.countsByIssue(repo) }
        val ws = workspaceOf(user, repo)
        return gh { client.listIssues(org, repo, state) }.map {
            issueDto(repo, it, false, active[it.number], planned[it.number], ws, user.githubLogin).copy(imageCount = counts[it.number] ?: 0)
        }
    }

    suspend fun getIssue(user: UserRecord, repo: String, number: Int): IssueDto {
        withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val client = access.requireClient(user)
        val i = gh { client.getIssue(org, repo, number) } ?: throw notFound("Issue #$number not found")
        val planned = withContext(Dispatchers.IO) { releases.releaseByIssue(repo) }
        val count = withContext(Dispatchers.IO) { images.countsByIssue(repo)[number] ?: 0 }
        return issueDto(repo, i, true, runs.activeRunFor(repo, number), planned[number], workspaceOf(user, repo), user.githubLogin).copy(imageCount = count)
    }

    /** The issues [numbers] of [repo] that exist, as GitHub has them now. */
    suspend fun issues(user: UserRecord, repo: String, numbers: List<Int>): List<dk.egernet.factory.github.GhIssue> {
        withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val client = access.requireClient(user)
        return numbers.distinct().take(200).mapNotNull { n -> gh { client.getIssue(org, repo, n) } }
    }

    /** Issue with its comments, as plain text for agents; text by outsiders is marked, their comments left out ([OutsideText]). */
    suspend fun issueForAgent(user: UserRecord, repo: String, number: Int): String {
        withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val client = access.requireClient(user)
        val i = gh { client.getIssue(org, repo, number) } ?: throw notFound("Issue #$number not found")
        val comments = gh { client.listComments(org, repo, number) }
        return buildString {
            append("#${i.number} ${i.title} [${i.state}] kind=${issueKindFromLabels(i.labels.map { it.name })}\n")
            append("Labels: ${i.labels.joinToString(", ") { it.name }.ifEmpty { "-" }} · Author: @${i.user?.login} · ${i.htmlUrl}\n\n")
            append(OutsideText.issue(i, user.githubLogin))
            val (shown, leftOut) = OutsideText.comments(comments, user.githubLogin)
            if (leftOut > 0) append("\n\n").append(OutsideText.leftOut(leftOut).trim())
            if (shown.isNotEmpty()) {
                append("\n\n--- Comments ---\n")
                shown.forEach { append("\n@${it.user?.login} (${it.createdAt}):\n${it.body?.trim()}\n") }
            }
            runs.activeRunFor(repo, number)?.let { append("\n\nActive run: $it") }
        }
    }

    suspend fun createIssue(user: UserRecord, repo: String, title: String, body: String, kind: String): IssueDto {
        if (title.isBlank()) throw badRequest("title is required")
        if (title.length > 256) throw badRequest("title is too long")
        val labels = when (kind) {
            "bug" -> listOf("bug"); "feature" -> listOf("enhancement"); "task" -> emptyList()
            else -> throw badRequest("kind must be feature, bug or task")
        }
        withContext(Dispatchers.IO) { access.requireVisible(user, repo) }
        val client = access.requireClient(user)
        val i = gh { client.createIssue(org, repo, title.trim(), body, labels) }
        val dto = issueDto(repo, i, true, null, workspace = workspaceOf(user, repo), self = user.githubLogin)
        // Fresh openIssues on the next project fetch, then announce it to everyone who can see the repo.
        access.forgetRepo(repo)
        bus.emitFeed(FeedItem.Issue(repo, dto.copy(body = null)))
        return dto
    }

    suspend fun startRun(user: UserRecord, repo: String, issueNumber: Int, startedBySession: UUID?): RunDto =
        runs.toDto(orchestrator.start(user, repo, issueNumber, startedBySession))

    /** Starts a review run of pull request [prNumber] as [user] (docs/ARCHITECTURE.md §6 "Review runs"). */
    suspend fun startReviewRun(user: UserRecord, repo: String, prNumber: Int, startedBySession: UUID?): RunDto =
        runs.toDto(orchestrator.startReview(user, repo, prNumber, startedBySession))

    /** Visibility-checked run lookup. */
    suspend fun visibleRun(user: UserRecord, runId: UUID): RunRecord {
        val r = runs.get(runId) ?: throw notFound("Run not found")
        if (!withContext(Dispatchers.IO) { access.canSee(user, r.repo, r.contextRepos) }) throw notFound("Run not found")
        return r
    }

    /**
     * A visible run as `GET /api/runs/{id}` answers it: its pull request is checked first (throttled), so a run whose pull
     * request was merged or closed on GitHub already shows as ended (docs/ARCHITECTURE.md §6 "Pull requests merged or
     * closed on GitHub").
     */
    suspend fun getRun(user: UserRecord, runId: UUID): RunDto {
        val r = visibleRun(user, runId)
        if (orchestrator.outsideEligible(r)) orchestrator.checkOutside(runId)
        // Failed checks at the merge: the page shows the checks of the pull request's current head, never stale ones.
        runs.get(runId)?.let { if (orchestrator.checksRefreshEligible(it)) orchestrator.refreshChecks(runId) }
        return runs.toDto(runs.get(runId) ?: r)
    }

    suspend fun listRuns(user: UserRecord, repo: String?, activeOnly: Boolean, statuses: Set<String>? = null): List<RunDto> {
        if (repo != null) orchestrator.checkOutsideLater(repo)
        val list = runs.list(repo, activeOnly, statuses = statuses)
        val visible = withContext(Dispatchers.IO) { list.filter { access.canSee(user, it.repo, it.contextRepos) } }
        return visible.map { runs.toDto(it) }
    }

    /**
     * [closeIssue]: false keeps the issue open (partial delivery), true closes it, null merges as the run is marked. Without a
     * [fresh] second factor (docs/ARCHITECTURE.md §4 "Step-up") a commit that changes protected files is refused; what was
     * looked at for that is then exactly what is approved.
     */
    suspend fun approveRun(
        user: UserRecord, runId: UUID, closeIssue: Boolean? = null, headSha: String? = null, base: String? = null, fresh: Boolean = true,
    ): RunDto {
        visibleRun(user, runId)
        if (!fresh) {
            val t = orchestrator.approvalPreview(user, runId, closeIssue, headSha, base).target
            if (!t.filesKnown || t.needsPerson) throw stepUpRequired()
            return runs.toDto(orchestrator.approve(user, runId, closeIssue, t.headSha, t.base))
        }
        return runs.toDto(orchestrator.approve(user, runId, closeIssue, headSha, base))
    }

    /** Whether "Update and merge" of [run] would merge protected files, or it is not known that it would not. */
    private fun touchesProtected(run: dk.egernet.factory.db.RunRecord): Boolean =
        run.status == RunStatus.NEEDS_HUMAN && run.mergeTarget.let { it == null || !it.filesKnown || it.needsPerson }

    /** The owner marks a `needs_human` run as a partial delivery or a complete one (docs/ARCHITECTURE.md §6 "Partial delivery"). */
    suspend fun setRunPartial(user: UserRecord, runId: UUID, partial: Boolean): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.setPartial(user, runId, partial))
    }

    /** The owner resolves, confirms or reopens blocker [n] of a run's escalation (docs/ARCHITECTURE.md §6 "Escalation blockers"). */
    suspend fun setRunBlocker(user: UserRecord, runId: UUID, n: Int, state: String, note: String?): RunDto {
        visibleRun(user, runId)
        return runs.toDto(withContext(Dispatchers.IO) { orchestrator.setBlocker(user, runId, n, state, note) })
    }

    /** "Run in sandbox" for blocker [n]: owner only; the run with the check `running`. */
    suspend fun startRunBlockerCheck(user: UserRecord, runId: UUID, n: Int): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.startBlockerCheck(user, runId, n))
    }

    /** Stops the running check of blocker [n]: owner only. */
    suspend fun stopRunBlockerCheck(user: UserRecord, runId: UUID, n: Int): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.stopBlockerCheck(user, runId, n))
    }

    /** "Update from base branch" (docs/ARCHITECTURE.md §6 "Retrying a run"): owner only; the run, now `building`. */
    suspend fun updateRun(user: UserRecord, runId: UUID): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.updateFromBase(user, runId))
    }

    /**
     * "Merge anyway" (docs/ARCHITECTURE.md §6 "Checks before a merge"): the owner merges although the checks on
     * [headSha] have not passed. Web only: there is deliberately no MCP tool, MCP argument or chat command for it.
     */
    suspend fun mergeAnywayRun(user: UserRecord, runId: UUID, headSha: String): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.mergeAnyway(user, runId, headSha))
    }

    /** The workflow files a run's push waits for (docs/ARCHITECTURE.md §6 "Workflow files"), for everybody who sees the run. */
    suspend fun workflowReview(user: UserRecord, runId: UUID): dk.egernet.factory.RunWorkflowDiffDto {
        visibleRun(user, runId)
        val w = withContext(Dispatchers.IO) { runs.workflowReviews.get(runId) } ?: throw notFound("No workflow files wait on this run")
        return dk.egernet.factory.RunWorkflowDiffDto(w.key, w.diff)
    }

    /** The owner allows or rejects them. Web only, like [mergeAnywayRun]. */
    suspend fun decideWorkflows(user: UserRecord, runId: UUID, key: String, allow: Boolean): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.decideWorkflows(user, runId, key, allow))
    }

    /** The owner's message for the agent of a run that needs a human (docs/ARCHITECTURE.md §6 "Conversation at needs human"). */
    suspend fun talkToRun(user: UserRecord, runId: UUID, text: String): TalkAcceptedDto {
        visibleRun(user, runId)
        return TalkAcceptedDto(sessionId = orchestrator.talk(user, runId, text).toString())
    }

    /** "Review again": a follow-up review of changes made in the conversation. */
    suspend fun reviewRun(user: UserRecord, runId: UUID): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.review(user, runId))
    }

    suspend fun cancelRun(user: UserRecord, runId: UUID): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.cancel(user, runId))
    }

    /** "Retry now" for a run waiting for the network (docs/ARCHITECTURE.md §6 "Transient failures"); owner or admin. */
    suspend fun retryRunNow(user: UserRecord, runId: UUID): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.retryNow(user, runId))
    }

    /** "Give up" for a run waiting for the network: it fails now; owner or admin. Returns it once it has failed. */
    suspend fun giveUpRun(user: UserRecord, runId: UUID): RunDto {
        visibleRun(user, runId)
        return runs.toDto(orchestrator.giveUp(user, runId))
    }

    /** How a run can be retried (docs/ARCHITECTURE.md §6 "Retrying a run"); anyone who can see it may ask. */
    suspend fun retryOptions(user: UserRecord, runId: UUID): RetryOptionsDto {
        val run = visibleRun(user, runId)
        return withContext(Dispatchers.IO) { orchestrator.retryOptions(run) }
    }

    /** Retries a failed or cancelled single run as its owner; [mode] null = `start_over`. Returns the run now at work. */
    suspend fun retryRun(user: UserRecord, runId: UUID, mode: String?, fresh: Boolean = true): RunDto {
        val run = visibleRun(user, runId)
        if (!fresh && mayMerge(mode) && touchesProtected(run)) throw stepUpRequired()
        return runs.toDto(orchestrator.retry(user, runId, mode))
    }

    /**
     * A message for a running pipeline agent, addressed by run + role (role omitted: the run's running spec-writer or
     * builder) or by its session id. Visibility (404), then ownership (403, admins included), then role and liveness (409)
     * are checked; [repo] (an MCP grant's repository) restricts the target to that project. [viaChatSession] is the
     * forwarding chat session, if any.
     */
    suspend fun sendToAgent(
        user: UserRecord, runId: UUID?, role: String?, sessionId: UUID?, text: String, viaChatSession: UUID?, repo: String? = null,
    ): AgentMessageDto {
        val target: SessionRecord = when {
            sessionId != null -> {
                val rec = sessions.get(sessionId)?.takeIf { it.repo == (repo ?: it.repo) && it.kind != "chat" }
                    ?: throw notFound("Agent session not found")
                if (!withContext(Dispatchers.IO) { access.canSee(user, rec.repo, rec.contextRepos) }) throw notFound("Agent session not found")
                rec
            }
            runId != null -> {
                val run = visibleRun(user, runId)
                if (repo != null && run.repo != repo) throw notFound("Run not found in this project")
                if (run.ownerId != user.id) throw forbidden("Only the owner of this run can send messages to its agents")
                if (role != null && role !in PIPELINE_ROLES) throw badRequest("Unknown role '$role'")
                val stages = runs.stages(run.id)
                val stage = if (role != null) {
                    stages.filter { it.role == role }.maxByOrNull { it.round }
                } else {
                    stages.lastOrNull { it.status == "running" && it.role in STEERABLE_ROLES }
                }
                if (role != null && role !in STEERABLE_ROLES) {
                    throw conflict(
                        "The $role agent does not accept messages: reviewers and the approver answer in a fixed verdict format. " +
                            "Only a running spec-writer or builder can be messaged.",
                        "agent_does_not_accept_messages",
                    )
                }
                val sid = stage?.sessionId ?: throw conflict(
                    "No ${role ?: "spec-writer or builder"} agent is running in run ${run.id} (run status ${run.status}). " +
                        "Messages can only be delivered to a running agent; to change finished work, start a new run.",
                    "agent_not_running",
                )
                sessions.get(sid) ?: throw notFound("Agent session not found")
            }
            else -> throw badRequest("Give runId (and optionally role) or sessionId")
        }
        return agents.sendToStageAgent(user, target, text, viaChatSession)
    }

    fun requestSoftware(user: UserRecord, repo: String, sessionId: UUID?, name: String, reason: String): SoftwareRequestDto {
        if (name.isBlank() || name.length > 200) throw badRequest("name is required (max 200 chars)")
        return softwareRequests.create(name.trim(), reason.take(4000), repo, user.username, sessionId)
    }

    // ------------------------------------------------------------ /factory chat commands

    suspend fun handleCommand(session: SessionRecord, owner: UserRecord, text: String): String {
        val parts = text.trim().split(Regex("\\s+")).drop(1)
        val cmd = parts.firstOrNull()?.lowercase() ?: "help"
        val repo = session.repo
        return when (cmd) {
            "help" -> HELP
            "run" -> {
                val n = parts.getOrNull(1)?.removePrefix("#")?.toIntOrNull() ?: return "Usage: /factory run <issue number>"
                val run = startRun(owner, repo, n, session.id)
                "Started run ${run.id} for #$n \"${run.issueTitle}\" (status ${run.status})." + overlapSentence(run)
            }
            "review" -> {
                val n = parts.getOrNull(1)?.removePrefix("#")?.toIntOrNull() ?: return "Usage: /factory review <pull request number>"
                reviewStartedReply(startReviewRun(owner, repo, n, session.id))
            }
            "status" -> {
                val list = runs.list(repo, activeOnly = false, limit = 10)
                if (list.isEmpty()) "No runs in $repo yet." else list.joinToString("\n", "Runs in $repo (newest first):\n") {
                    "• ${it.id}  ${runRef(it)} ${it.issueTitle} — ${it.status}" +
                        (if (it.round > 0) " (fix round ${it.round}/${it.maxRounds})" else "") +
                        (it.prUrl?.let { u -> " $u" } ?: "") + (it.error?.let { e -> "\n    $e" } ?: "")
                }
            }
            "approve" -> {
                val usage = "Usage: /factory approve [runId] [update] [keep-open|close]"
                val args = parts.drop(1)
                val words = setOf("update", "keep-open", "close")
                fun has(w: String) = args.any { it.equals(w, ignoreCase = true) }
                val update = has("update")
                if (has("keep-open") && has("close")) return usage
                val closeIssue = when {
                    has("keep-open") -> false
                    has("close") -> true
                    else -> null
                }
                val rest = args.filterNot { it.lowercase() in words }
                if (rest.size > 1) return usage
                val id = rest.firstOrNull()?.let { parseUuid(it) } ?: run {
                    val candidates = runs.list(repo, activeOnly = true).filter { it.status == RunStatus.NEEDS_HUMAN && it.ownerId == owner.id }
                    when (candidates.size) {
                        0 -> return "None of your runs in $repo is waiting for approval."
                        1 -> candidates.first().id
                        else -> return "Several runs wait for approval; give the run id:\n" +
                            candidates.joinToString("\n") { "• ${it.id}  ${runRef(it)} ${it.issueTitle}" }
                    }
                }
                if (update) return retryCommand(owner, repo, listOf(id.toString(), "update"))
                val r = approveRun(owner, id, closeIssue)
                approvedRunReply(r) + updateHint(r)
            }
            "cancel" -> {
                val id = parts.getOrNull(1)?.let { parseUuid(it) } ?: return "Usage: /factory cancel <runId>"
                val r = cancelRun(owner, id)
                "Run ${r.id}: ${r.status}"
            }
            "retry" -> retryCommand(owner, repo, parts.drop(1))
            "releases" -> releases.describe(owner, repo, withIds = false)
            "release" -> releaseCommand(owner, repo, parts.drop(1))
            else -> "Unknown command '$cmd'.\n$HELP"
        }
    }

    /** `/factory release create|add|remove …` (docs/ARCHITECTURE.md §7). */
    private suspend fun releaseCommand(owner: UserRecord, repo: String, args: List<String>): String {
        val usage = "Usage: /factory release create <name> [description] | add <name> <issue|pr#n>… | remove <issue|pr#n>… | " +
            "approve <name> | sync <name> | mode <name> manual|automatic"
        return when (args.firstOrNull()?.lowercase()) {
            "mode" -> {
                val modeUsage = "Usage: /factory release mode <name> manual|automatic"
                val name = args.getOrNull(1) ?: return modeUsage
                val mode = args.getOrNull(2)?.lowercase()?.takeIf { it in ReleaseMode.ALL && args.size == 3 } ?: return modeUsage
                modeReply(releases.setMode(owner, releases.find(owner, repo, name).id, mode))
            }
            "approve" -> {
                val name = args.getOrNull(1) ?: return "Usage: /factory release approve <name>"
                approvedReply(releases.approve(owner, releases.find(owner, repo, name).id))
            }
            "sync" -> {
                val name = args.getOrNull(1)?.takeIf { args.size == 2 } ?: return "Usage: /factory release sync <name>"
                syncReply(releases.sync(owner, releases.find(owner, repo, name).id))
            }
            "create" -> {
                val name = args.getOrNull(1) ?: return "Usage: /factory release create <name> [description]"
                val r = releases.create(owner, repo, name, args.drop(2).joinToString(" "))
                "Created release \"${r.name}\"."
            }
            "add" -> {
                val addUsage = "Usage: /factory release add <name> <issue|pr#n> [<issue|pr#n>…]"
                val name = args.getOrNull(1) ?: return addUsage
                val (issues, pulls) = parseItemTokens(args.drop(2)) ?: return addUsage
                val target = releases.find(owner, repo, name)
                val out = releases.assign(owner, repo, issues, target.id, pulls)
                assignReply(target.name, out)
            }
            "remove" -> {
                val (issues, pulls) = parseItemTokens(args.drop(1)) ?: return "Usage: /factory release remove <issue|pr#n> [<issue|pr#n>…]"
                val out = releases.assign(owner, repo, issues, null, pulls)
                fun ref(n: Int) = if (n in out.pulls || (n in pulls && n !in out.removed)) "PR #$n" else "#$n"
                if (out.removed.isEmpty()) "None of ${(issues + pulls).joinToString(", ") { ref(it) }} is in a release."
                else "Removed ${out.removed.joinToString(", ") { ref(it) }} from ${if (out.removed.size == 1) "its release" else "their releases"}."
            }
            else -> usage
        }
    }

    /**
     * `/factory retry <runId> [step|continue|over]`: without a mode it lists the options and the recommendation; a release
     * run is retried through its release (its issue must be held or skipped).
     */
    private suspend fun retryCommand(owner: UserRecord, repo: String, args: List<String>): String {
        val usage = "Usage: /factory retry <runId> [update|step|continue|over|recommended]"
        val id = args.firstOrNull()?.let { parseUuid(it) } ?: return usage
        val run = visibleRun(owner, id)
        if (run.repo != repo) throw notFound("Run not found in this project")
        if (run.isSync) throw dk.egernet.factory.pipeline.Orchestrator.syncNotRetried()
        if (run.isReview) return dk.egernet.factory.pipeline.Orchestrator.reviewRunText(run, "retrying")
        val mode = when (args.getOrNull(1)?.lowercase()) {
            null -> null
            "update" -> RetryMode.UPDATE
            "step" -> RetryMode.STEP
            "continue" -> RetryMode.CONTINUE
            "over", "start-over", "start_over" -> RetryMode.START_OVER
            "recommended" -> RetryMode.RECOMMENDED
            else -> return usage
        }
        if (mode == null) {
            val o = retryOptions(owner, id)
            return buildString {
                append("Run ${run.id} (#${run.issueNumber} ${run.issueTitle}) is ${run.status}.\n")
                append("Recommended: ${modeWord(o.recommended)} — ${o.reason}\n")
                o.options.forEach { append("  ${if (it.available) "•" else "×"} ${modeWord(it.mode)}: ${it.detail}\n") }
                append("Retry with /factory retry ${run.id} ${modeWord(o.recommended)}")
            }
        }
        if (run.releaseId != null) {
            val r = releases.retry(owner, run.releaseId, run.issueNumber, mode)
            val waiting = r.issues.firstOrNull { it.number == run.issueNumber }
            if (waiting?.retryMode == RetryMode.UPDATE) return "Release \"${r.name}\": #${run.issueNumber} is waiting to be updated and merged."
            return "Release \"${r.name}\": #${run.issueNumber} is waiting to be built again (${modeWord(mode)})."
        }
        val r = retryRun(owner, id, mode)
        val u = r.updates.lastOrNull()
        if (r.id == run.id.toString() && run.status == RunStatus.NEEDS_HUMAN && u != null) {
            return "Run ${r.id}: updating with ${u.target} and merging (update round ${u.number} of ${u.maxRounds})."
        }
        return if (r.id == run.id.toString()) "Run ${r.id}: retrying the failed step (status ${r.status})."
        else "Started run ${r.id} for #${r.issueNumber}" + (if (r.continuesRunId != null) ", continuing from run ${r.continuesRunId}" else ", from scratch") +
            " (status ${r.status})."
    }

    private fun modeWord(mode: String) = if (mode == RetryMode.START_OVER) "over" else mode

    /** After a plain approval: the line that offers "Update and merge" when the run can be updated now. */
    private fun updateHint(r: RunDto): String =
        if (r.updateAvailable) "\nUpdate and merge is available: /factory approve ${r.id} update" else ""

    /**
     * `factory_approve_run`: a plain approval (merge as it is, with the hint when an update is possible), or with [update]
     * "Update and merge" exactly as `/factory approve <runId> update`. [closeIssue] as for [approveRun]; ignored with [update].
     */
    suspend fun approveRunTool(owner: UserRecord, repo: String, runId: UUID, update: Boolean, closeIssue: Boolean? = null): String {
        if (update) return retryCommand(owner, repo, listOf(runId.toString(), "update"))
        val r = approveRun(owner, runId, closeIssue)
        return approvedRunReply(r) + updateHint(r)
    }

    private fun parseUuid(s: String): UUID = try {
        UUID.fromString(s)
    } catch (e: IllegalArgumentException) {
        throw badRequest("'$s' is not a run id")
    }

    companion object {
        /** Retry modes that may end in a merge without another approval. */
        fun mayMerge(mode: String?) = mode == RetryMode.UPDATE || mode == RetryMode.RECOMMENDED

        /** Whether chat input [text] is a `/factory` command that merges, or may. */
        fun commandMayMerge(text: String): Boolean {
            val parts = text.trim().lowercase().split(Regex("\\s+"))
            if (parts.first() != "/factory") return false
            return when (parts.getOrNull(1)) {
                "approve" -> true
                "release" -> parts.getOrNull(2) == "approve"
                "retry" -> parts.drop(2).any { it == "update" || it == "recommended" }
                else -> false
            }
        }

        /** `5`, `#5` and `#5,`; null when there is none or one is not an issue number. */
        fun parseIssueTokens(tokens: List<String>): List<Int>? {
            val nums = tokens.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
                .map { t -> t.removePrefix("#").toIntOrNull()?.takeIf { it > 0 } ?: return null }
            return nums.ifEmpty { null }
        }

        private val PR_TOKEN = Regex("(?i)^pr#(\\d+)$")

        /**
         * Issues and pull requests (docs/ARCHITECTURE.md §6 "External pull requests"): `pr#12` (any case) is a pull
         * request, `5`, `#5` and `#5,` are issues; null when there is none or one is neither.
         */
        fun parseItemTokens(tokens: List<String>): Pair<List<Int>, List<Int>>? {
            val items = tokens.flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            if (items.isEmpty()) return null
            val issues = mutableListOf<Int>()
            val pulls = mutableListOf<Int>()
            for (t in items) {
                val pr = PR_TOKEN.matchEntire(t)
                if (pr != null) pulls += pr.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
                else issues += t.removePrefix("#").toIntOrNull()?.takeIf { it > 0 } ?: return null
            }
            return issues to pulls
        }

        /**
         * Appended to the answer of `factory_start_run` and `/factory run` when other runs were active in the project
         * (docs/ARCHITECTURE.md §6 "Other active runs"); empty otherwise.
         */
        fun overlapSentence(r: RunDto): String {
            if (r.overlaps.isEmpty()) return ""
            return " Other active runs in this project: " + r.overlaps.joinToString("; ") { o ->
                "#${o.issueNumber} ${o.issueTitle.take(120)} (run ${o.runId}, ${o.status}, @${o.owner})" +
                    (if (o.references) " — referenced by this issue" else "")
            } + ". Their changes may conflict with this one; Agern brings the branch up to date before merging."
        }

        /** The reply to a run's approval (`/factory approve`, `factory_approve_run`). */
        /** How chat replies name a run: `#<issue>`, `PR #<n>` for a review run, `sync` for a sync run. */
        fun runRef(r: RunRecord): String = when {
            r.isSync -> "sync"
            r.isReview -> "PR #${r.prNumber}"
            else -> "#${r.issueNumber}"
        }

        /** The reply of `/factory review` and `factory_start_review_run`. */
        fun reviewStartedReply(r: RunDto): String =
            "Started review run ${r.id} for pull request #${r.prNumber} \"${r.issueTitle}\" by @${r.review?.author ?: "unknown"} " +
                "(${r.status}). Follow it with factory_get_run."

        fun approvedRunReply(r: RunDto): String {
            val u = r.updates.lastOrNull()
            if (r.status == RunStatus.BUILDING && u != null && u.status == dk.egernet.factory.db.UpdateStatus.RUNNING) {
                val policy = when (r.mergePolicy) {
                    MergePolicy.OWNER_APPROVES -> "It will wait for your approval again when the update is reviewed."
                    else -> "It merges by itself when the reviewers and the approver pass it."
                }
                return "Run ${r.id}: `${u.target}` moved on, so Agern is updating the branch first (update round ${u.number} of ${u.maxRounds}). $policy"
            }
            val c = r.checks
            if (r.status == RunStatus.WAITING_FOR_CHECKS && c != null) {
                return "Run ${r.id} is waiting for checks on `${c.sha.take(7)}` (${c.detail}); it merges by itself when they pass."
            }
            if (r.status == RunStatus.MERGED && r.partial && r.releaseId == null) {
                return "Run ${r.id}: merged — issue #${r.issueNumber} stays open (partial delivery)"
            }
            return "Run ${r.id}: ${r.status}" + (r.error?.let { " — $it" } ?: "")
        }

        /** The reply to an approval (`/factory release approve`, `factory_approve_release`). */
        fun approvedReply(r: dk.egernet.factory.db.ReleaseRecord): String {
            if (r.approvalPending) {
                // Approved, waiting for checks (docs/ARCHITECTURE.md §6): the pull request whose checks it waits for.
                val slots = r.gateSlots.orEmpty()
                val s = slots.firstOrNull { it.state !in ReleaseChecksState.GREEN } ?: slots.firstOrNull()
                val ref = s?.let { if (it.member) "${it.repo}#${it.prNumber}" else "#${it.prNumber}" } ?: "#${r.prNumber}"
                return "Release \"${r.name}\" is approved and waits for checks on pull request $ref (${s?.detail ?: "checks pending"}); " +
                    "Agern merges it when they pass."
            }
            val closed = r.merged.size
            val target = r.targetBranch ?: "the default branch"
            val issues = "$closed issue${if (closed == 1) "" else "s"} closed."
            if (r.multiRepo) {
                // Every merged release pull request, and where each submodule pointer now points.
                val pulls = r.toDto().repositories.filter { it.state == "merged" }.joinToString(", ") { p ->
                    (p.prUrl ?: "${p.repo}#${p.prNumber}") + " into ${p.baseBranch ?: "the default branch"}"
                }
                val pointers = r.touchedRepos.filter { it.submodule && it.mergeSha != null }
                    .joinToString(", ") { "`${it.directory}` → `${it.mergeSha!!.take(12)}`" }
                return "Release \"${r.name}\" is released: merged $pulls" +
                    (if (pointers.isNotEmpty()) "; submodule pointers $pointers" else "") + ". $issues" + (r.notice?.let { " $it" } ?: "")
            }
            return "Release \"${r.name}\" is released: pull request ${r.prUrl ?: "#${r.prNumber}"} merged into $target, " +
                issues + (r.notice?.let { " $it" } ?: "")
        }

        /** The reply to `/factory release sync`. */
        fun syncReply(s: ReleaseService.SyncStarted): String {
            val branch = s.release.branch ?: "release/${s.release.name}"
            return "Bringing release \"${s.release.name}\" up to date with ${s.target}: run ${s.run.id} merges ${s.target} into $branch, " +
                "resolves conflicts and renumbers migrations. Nothing is merged into ${s.target}."
        }

        /** The reply to `/factory release mode`. */
        fun modeReply(r: dk.egernet.factory.db.ReleaseRecord): String =
            if (r.automatic) "Release \"${r.name}\" is released automatically: once it is ready, complete and merges cleanly, and all " +
                "checks on its pull request have passed, Agern merges it with the owner's GitHub token."
            else "Release \"${r.name}\" waits for its owner's approval once it is ready (manual)."

        /**
         * E.g. `Release "1.4": added #5, #6 (now 4 issues).` plus moves from other releases; pull requests are named
         * `PR #n`, and the count is of items when the release contains a pull request.
         */
        fun assignReply(name: String, out: ReleaseService.AssignOutcome): String {
            val items = out.release?.issues.orEmpty()
            val total = items.size
            val word = if (items.any { it.pull }) "item" else "issue"
            val now = "now $total $word${if (total == 1) "" else "s"}"
            fun ref(n: Int) = if (n in out.pulls) "PR #$n" else "#$n"
            if (out.added.isEmpty()) return "Release \"$name\": nothing changed, the ${word}s are already in it ($now)."
            return buildString {
                append("Release \"$name\": added ${out.added.joinToString(", ") { ref(it) }} ($now).")
                out.movedFrom.forEach { (from, nums) -> append(" Moved ${nums.joinToString(", ") { "#$it" }} from release \"$from\".") }
            }
        }

        private val LOGIN_RE = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$")
        private val TEAM_RE = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$")
        const val MAX_REVIEWERS = 15

        /**
         * The settings of a `PUT /api/projects/{repo}/settings` request, validated and normalised: entries trimmed, one
         * leading `@` stripped, empty ones dropped, duplicates removed case-insensitively; at most [MAX_REVIEWERS] per
         * list. They go into GitHub request bodies and Markdown comments, so only the characters GitHub allows pass.
         */
        fun validSettings(req: ProjectSettingsReq): ProjectSettingsDto {
            val policy = req.mergePolicy?.trim()
            if (policy !in MergePolicy.ALL) throw badRequest("mergePolicy must be one of ${MergePolicy.ALL.joinToString(", ")}")
            fun list(raw: List<String>?, re: Regex, what: String, field: String): List<String> {
                val out = mutableListOf<String>()
                for (entry in raw.orEmpty()) {
                    val e = entry.trim().removePrefix("@").trim()
                    if (e.isEmpty()) continue
                    if (!re.matches(e)) throw badRequest("$field: '${e.take(100)}' is not a valid $what")
                    if (out.none { it.equals(e, ignoreCase = true) }) out += e
                }
                if (out.size > MAX_REVIEWERS) throw badRequest("$field: at most $MAX_REVIEWERS entries")
                return out
            }
            val tag = req.releaseTag ?: true
            val mode = req.githubRelease?.trim() ?: GitHubReleaseMode.OFF
            if (mode !in GitHubReleaseMode.ALL) throw badRequest("githubRelease must be one of ${GitHubReleaseMode.ALL.joinToString(", ")}")
            if (mode != GitHubReleaseMode.OFF && !tag) throw badRequest("githubRelease needs releaseTag")
            val maxBuilding = req.maxBuildingReleases ?: ProjectSettingsDto.DEFAULT_BUILDING_RELEASES
            if (maxBuilding !in ProjectSettingsDto.MIN_BUILDING_RELEASES..ProjectSettingsDto.MAX_BUILDING_RELEASES) {
                throw badRequest(
                    "maxBuildingReleases must be between ${ProjectSettingsDto.MIN_BUILDING_RELEASES} and ${ProjectSettingsDto.MAX_BUILDING_RELEASES}",
                )
            }
            return ProjectSettingsDto(
                policy!!, list(req.reviewers, LOGIN_RE, "GitHub login", "reviewers"), list(req.teamReviewers, TEAM_RE, "team slug", "teamReviewers"),
                validBaseBranch(req.baseBranch), tag, validTagPattern(req.releaseTagPattern), mode, req.rerunChecks ?: true,
                maxBuilding,
            )
        }

        private val TAG_PATTERN_RE = Regex("^[A-Za-z0-9._/-]*$")
        const val MAX_TAG_PATTERN = 100

        /**
         * The release tag pattern of a settings request (docs/ARCHITECTURE.md §6 "Tag and GitHub release"), trimmed; blank
         * or omitted is `v{name}`. At most [MAX_TAG_PATTERN] characters, `{name}` exactly once and otherwise only letters,
         * digits, `.`, `_`, `-` and `/`; with `{name}` replaced by a release name it must be a valid git ref name. Release
         * names are validated the same way (ReleaseService.validName), so every tag built from it is one too.
         */
        fun validTagPattern(raw: String?): String {
            val p = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return ProjectSettingsDto.DEFAULT_TAG_PATTERN
            fun bad(why: String): Nothing = throw badRequest("releaseTagPattern: '${p.take(100)}' $why")
            if (p.length > MAX_TAG_PATTERN) bad("is longer than $MAX_TAG_PATTERN characters")
            if (p.split("{name}").size != 2) bad("must contain `{name}` exactly once")
            if (!TAG_PATTERN_RE.matches(p.replace("{name}", ""))) bad("may only contain letters, digits, `.`, `_`, `-` and `/` besides `{name}`")
            val t = tagName(p, "1.0")
            if (t.startsWith("-") || t.startsWith("/") || t.startsWith(".")) bad("must not start with `-`, `/` or `.`")
            if (t.endsWith("/") || t.endsWith(".") || t.endsWith(".lock")) bad("must not end in `/`, `.` or `.lock`")
            if (".." in t || "//" in t) bad("must not contain `..` or `//`")
            if (t.split('/').any { it.startsWith(".") || it.endsWith(".lock") }) bad("must not have a path component starting with `.` or ending in `.lock`")
            return p
        }

        /** The tag for release [releaseName] from a validated [pattern]: `{name}` replaced by the name. */
        fun tagName(pattern: String, releaseName: String): String = pattern.replace("{name}", releaseName)

        /** The tag a release named [releaseName] gets under [settings]; null when tagging is off. */
        fun plannedTag(settings: ProjectSettingsDto, releaseName: String): String? =
            if (settings.releaseTag) tagName(settings.releaseTagPattern, releaseName) else null

        private val BRANCH_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._/-]{0,199}$")

        /**
         * The base branch of a settings request, trimmed; null when omitted or blank (docs/ARCHITECTURE.md §6 "Base
         * branch"). The name goes into git argv, GitHub API paths, Markdown comments and agent prompts, so only a safe
         * subset of git's branch names passes: no whitespace, backticks, leading `-`, control or shell characters, no
         * `..`, `//`, trailing `/`, `.` or `.lock`, no path component starting with `.`, and none of Agern's own
         * `factory/` run branches.
         */
        fun validBaseBranch(raw: String?): String? {
            val b = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            fun bad(why: String): Nothing = throw badRequest("baseBranch: '${b.take(100)}' $why")
            if (!BRANCH_RE.matches(b)) bad("is not a valid branch name (letters, digits, `.`, `_`, `-` and `/`, at most 200)")
            if (".." in b || "//" in b) bad("must not contain `..` or `//`")
            if (b.endsWith("/") || b.endsWith(".") || b.endsWith(".lock")) bad("must not end in `/`, `.` or `.lock`")
            if (b.split('/').any { it.startsWith(".") }) bad("must not have a path component starting with `.`")
            if (b.startsWith("factory/")) bad("must not be one of Agern's own `factory/` branches")
            return b
        }

        val HELP = """
            |Factory commands (handled by Agern, not sent to Claude):
            |  /factory run <issue>       start a pipeline run for an issue in this project
            |  /factory review <pr>      review and merge a pull request a person opened on GitHub
            |  /factory status            list recent runs in this project
            |  /factory approve [runId] [update] [keep-open|close]   merge a run that waits for a human (owner only; not when
            |                             the project merges on GitHub); keep-open: merge and keep the issue open (partial
            |                             delivery), close: merge and close it (default: as the run is marked); with update:
            |                             merge the target into its branch, let the builder resolve the conflict, review and merge
            |  /factory cancel <runId>    cancel a run (owner or admin)
            |  /factory retry <runId> [update|step|continue|over]   retry a failed run, or update and merge one (owner only);
            |                             without a mode: the options
            |  /factory releases          list the releases planned in this project
            |  /factory release create <name> [description]   plan a new release
            |  /factory release add <name> <issue|pr#n>…       put issues into a release (moves them from another), or
            |                                                  open pull requests against a started release's branch
            |  /factory release remove <issue|pr#n>…           take issues or pull requests out of their release
            |  /factory release approve <name>                 merge a release that is ready to release (owner only)
            |  /factory release sync <name>                    bring a ready release up to date with the default branch (owner or admin)
            |  /factory release mode <name> manual|automatic   release it on approval (default) or automatically when green
            |  /factory help              this help
            |To steer a running spec-writer or builder, select it on the run page and type below its transcript,
            |or ask the chat agent to pass a message on (it uses the factory_send_to_agent tool).
        """.trimMargin()
    }
}

/** How long the gitignore template and license lists of `GET /api/project-options` are kept. */
private const val OPTION_LISTS_TTL_MILLIS = 24 * 60 * 60 * 1000L
private val VISIBILITIES = setOf("private", "internal", "public")
private val GITIGNORE_RE = Regex("^[A-Za-z0-9+#._ -]{1,100}$")
private val LICENSE_RE = Regex("^[A-Za-z0-9.+-]{1,50}$")

/** The message of 422 `invalid_repo_name`. */
internal const val INVALID_REPO_NAME =
    "A repository name may contain letters, digits, '-', '_' and '.', be at most 100 characters, and not be '.', '..' or end in '.git'."

/** Whether [name] is a valid name for a new repository: [REPO_NAME_RE], not `.`/`..`, not ending in `.git`. */
internal fun validNewRepoName(name: String): Boolean =
    REPO_NAME_RE.matches(name) && name != "." && name != ".." && !name.endsWith(".git", ignoreCase = true)

private val GITHUB_FAILED_PREFIX = Regex("^GitHub .{1,80}? failed: \\d{3}\\s*")
private val VISIBILITY_WORDS = listOf("visibility", "internal repositor", "public repositor", "private repositor")

/**
 * GitHub's text of a refusal for the user: the top-level message (without the client's `GitHub <what> failed: <status>`
 * prefix) and the `errors[]` texts, scrubbed and at most 300 characters; null when there is none.
 */
internal fun githubText(e: GitHubException, org: String): String? {
    val message = e.message?.replace(GITHUB_FAILED_PREFIX, "")?.trim()?.takeIf { it.isNotEmpty() }
    val all = (listOfNotNull(message) + e.details).distinct().joinToString("; ")
    if (all.isBlank()) return null
    return dk.egernet.factory.github.GitHubHealth.scrub(all, org).take(300).takeIf { it.isNotBlank() }
}

/**
 * Maps GitHub's refusal to create repository [name] with [visibility] in [org] to the API error the user sees
 * (docs/ARCHITECTURE.md §8 "New project"). [scopeMissing]: the token is classic and lacks the scope this needs.
 */
internal fun repoCreateFailure(e: GitHubException, org: String, name: String, visibility: String, scopeMissing: Boolean): ApiException {
    val text = githubText(e, org)
    val haystack = ((e.message ?: "") + " " + e.details.joinToString(" ")).lowercase()
    val status = e.status
    fun withText(msg: String) = if (text != null) "$msg (GitHub: $text)" else msg
    return when {
        status >= 500 -> ApiException(HttpStatusCode.BadGateway, "github_error", e.message ?: "GitHub failed")
        (status == 403 || status == 429) && "rate limit" in haystack ->
            ApiException(HttpStatusCode.BadGateway, "github_error", e.message ?: "GitHub's rate limit was reached")
        status == 401 -> unprocessable("GitHub rejected your token", "github_token_invalid")
        status == 422 && "already exists" in haystack ->
            conflict("A repository called '$name' already exists in $org. Choose another name.", "repo_name_taken")
        status == 422 && e.details.any { it.startsWith("name:", ignoreCase = true) } ->
            unprocessable(withText(INVALID_REPO_NAME), "invalid_repo_name")
        (status == 422 || status == 403) && VISIBILITY_WORDS.any { it in haystack } -> ApiException(
            HttpStatusCode.Forbidden, "visibility_not_allowed",
            withText("$org does not allow you to create $visibility repositories. Choose another visibility or ask an organization owner."),
        )
        (status == 403 || status == 404) && scopeMissing -> ApiException(
            HttpStatusCode.Forbidden, "github_scope_missing",
            "Your GitHub token lacks the `repo` scope, which creating a repository needs. Replace it in Settings with a classic token that has `repo`.",
        )
        status == 403 || status == 404 -> ApiException(
            HttpStatusCode.Forbidden, "repo_create_forbidden",
            withText(
                "GitHub did not let you create a repository in $org. Ask an organization owner to allow members to create " +
                    "repositories (Organization settings › Member privileges › Repository creation) or to create it for you. " +
                    "A fine-grained token needs the organization as resource owner, access to all repositories and the " +
                    "Administration permission (read and write).",
            ),
        )
        status == 422 -> unprocessable("GitHub rejected the repository: ${text ?: "no reason given"}", "repo_create_rejected")
        else -> ApiException(HttpStatusCode.BadGateway, "github_error", e.message ?: "GitHub error")
    }
}
