package dk.egernet.factory.db

import dk.egernet.factory.IssueReleaseDto
import dk.egernet.factory.OwnerDto
import dk.egernet.factory.ReleaseDto
import dk.egernet.factory.ReleaseIssueDto
import dk.egernet.factory.ReleaseIssueState
import dk.egernet.factory.ReleaseRepoDto
import dk.egernet.factory.ReleaseApprovalDto
import dk.egernet.factory.ReleaseChecksDto
import dk.egernet.factory.ReleaseChecksInfo
import dk.egernet.factory.ReleaseEventDto
import dk.egernet.factory.ReleaseGateDto
import dk.egernet.factory.ReleaseGateState
import dk.egernet.factory.ReleaseGitHubReleaseDto
import dk.egernet.factory.ReleaseTagDto
import dk.egernet.factory.AppJson
import dk.egernet.factory.GitHubReleaseMode
import dk.egernet.factory.ReleaseChecksState
import dk.egernet.factory.ReleaseMergeState
import dk.egernet.factory.ReleaseMode
import dk.egernet.factory.ReleasePauseDto
import dk.egernet.factory.ReleaseStartFailureDto
import dk.egernet.factory.ReleaseStatus
import dk.egernet.factory.ReleaseSyncDto
import dk.egernet.factory.ReleaseSyncState
import dk.egernet.factory.RunStatus
import dk.egernet.factory.conflict
import dk.egernet.factory.forbidden
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

data class ReleaseIssueRecord(
    val number: Int, val title: String, val kind: String,
    val state: String = ReleaseIssueState.WAITING, val runId: UUID? = null, val note: String? = null,
    /** The pull request of [runId] into the release branch. */
    val prNumber: Int? = null, val prUrl: String? = null,
    /** `continue` or `step`: a waiting issue retried from [runId] (docs/ARCHITECTURE.md §6 "Retrying a run"). */
    val retryMode: String? = null,
    /** The member repository and directory [runId] targets; null without a run or for the project repository. */
    val targetRepo: String? = null, val targetDir: String? = null,
    /** The network wait of [runId] (with the run's status), if it has one. */
    val runWait: RunWait? = null, val runStatus: String? = null,
    /** From [runId]: whether "Update and merge" can start now, its update rounds and limit, the latest update's summary. */
    val updateAvailable: Boolean = false, val updateRounds: Int = 0, val maxUpdateRounds: Int = 0, val updateSummary: String? = null,
    /** Open blockers of [runId]'s structured escalation while it needs a human; null otherwise or without blockers. */
    val openBlockers: Int? = null,
    /** How many screenshots [runId]'s reviewers attached (docs/ARCHITECTURE.md §6 "Screenshots"). */
    val screenshots: Int = 0,
    /**
     * A pull request someone opened on GitHub against the release branch, ordered like an issue (docs/ARCHITECTURE.md §6
     * "External pull requests"): [number] is the pull request's, [title] its title, and its run is a review run.
     */
    val pull: Boolean = false,
)

/**
 * An external pull request against a release's branch as Agern last saw it (`release_pulls`, docs/ARCHITECTURE.md §6
 * "External pull requests"). Title, author, head ref and check detail are untrusted text from GitHub. [reviewRunId] and
 * [reviewStatus]: the newest review run of the pull request (release-linked or not), read live; null for none.
 */
data class ReleasePullRecord(
    val repo: String, val number: Int, val title: String, val url: String, val author: String, val headRef: String,
    val headSha: String?, val headRepo: String?, val fork: Boolean, val draft: Boolean, val state: String,
    val checksState: String? = null, val checksDetail: String? = null, val checksSha: String? = null, val checksAt: Instant? = null,
    val firstSeenAt: Instant? = null, val reviewRunId: UUID? = null, val reviewStatus: String? = null,
) {
    val open: Boolean get() = state == ReleasePullState.OPEN
}

/** [ReleasePullRecord.state]. */
object ReleasePullState {
    const val OPEN = "open"; const val MERGED = "merged"; const val CLOSED = "closed"
}

/** What one listing (or read) of an external pull request says, to be stored with [ReleaseStore.upsertPull]. */
data class PullSeen(
    val repo: String, val number: Int, val title: String, val url: String, val author: String, val headRef: String,
    val headSha: String?, val headRepo: String?, val fork: Boolean, val draft: Boolean, val state: String,
)

/**
 * A member repository in which Agern created `release/<name>` for a release (docs/ARCHITECTURE.md §6 "Several
 * repositories"), with that repository's release pull request: the same columns as the project repository's on
 * `releases`. [baseBranch]: the member's base branch, where its release pull request merges.
 */
data class ReleaseRepoRecord(
    val repo: String, val directory: String, val submodule: Boolean, val baseBranch: String,
    val branchCreated: Boolean = true, val branchDeleted: Boolean = false,
    val prNumber: Int? = null, val prUrl: String? = null, val prBodySha: String? = null,
    val mergeState: String = ReleaseMergeState.UNKNOWN, val mergeMethod: String? = null,
    val checksState: String = ReleaseChecksState.UNKNOWN, val checksSha: String? = null, val checksDetail: String? = null,
    val checksFailureSha: String? = null, val mergedAt: Instant? = null, val mergeSha: String? = null,
    val checksInfo: ReleaseChecksInfo? = null,
) {
    val merged: Boolean get() = mergedAt != null
}

/** One entry of a release's approval history ([ReleaseEventDto]). */
data class ReleaseEventRecord(val at: Instant, val kind: String, val actor: String?, val text: String)

/** The stored checks of one unmerged, open release pull request, as [ReleaseRecord.gate] judges them. */
data class GateSlot(
    val repo: String, val member: Boolean, val prNumber: Int, val target: String?, val state: String, val detail: String?,
    val sha: String?, val info: ReleaseChecksInfo?,
) {
    /** "#n", or "repo#n" for a member repository. */
    val ref: String get() = if (member) "$repo#$prNumber" else "#$prNumber"
}

private fun ReleaseChecksInfo?.encode(): JsonbParam? =
    this?.let { JsonbParam(AppJson.encodeToString(ReleaseChecksInfo.serializer(), it)) }

private fun decodeInfo(json: String?): ReleaseChecksInfo? =
    json?.let { runCatching { AppJson.decodeFromString(ReleaseChecksInfo.serializer(), it) }.getOrNull() }

private fun checksDto(state: String, detail: String?, sha: String?, info: ReleaseChecksInfo?) = ReleaseChecksDto(
    state, detail, sha, passed = info?.passed ?: 0, total = info?.total ?: 0, items = info?.items.orEmpty(), ruleBlockers = info?.ruleBlockers.orEmpty(),
)

/** How many merged and closed external pull requests a release shows at most. */
private const val MAX_DONE_PULLS = 50

data class ReleaseRecord(
    val id: UUID, val repo: String, val name: String, val description: String, val status: String,
    val createdBy: UUID, val createdByUsername: String, val createdByDisplayName: String,
    val createdAt: Instant, val updatedAt: Instant, val issues: List<ReleaseIssueRecord>,
    /** Who scheduled or started the release; its runs use this user's credentials. */
    val ownerId: UUID? = null, val ownerUsername: String? = null, val ownerDisplayName: String? = null,
    val branch: String? = null, val startedAt: Instant? = null, val endedAt: Instant? = null,
    val pauseReason: String? = null, val pauseNote: String? = null, val resumeAt: Instant? = null,
    val scheduledAt: Instant? = null,
    val waitingForId: UUID? = null, val waitingForName: String? = null,
    val startFailedAt: Instant? = null, val startFailedOwnerId: UUID? = null,
    val startFailedOwnerUsername: String? = null, val startFailedOwnerDisplayName: String? = null,
    val startFailedReason: String? = null,
    val prNumber: Int? = null, val prUrl: String? = null, val prBodySha: String? = null, val targetBranch: String? = null,
    val mergeState: String = ReleaseMergeState.UNKNOWN, val mergeMethod: String? = null, val notice: String? = null,
    val readyAt: Instant? = null, val readyAnnounced: Boolean = false,
    val releasedAt: Instant? = null, val releasedById: UUID? = null, val releasedByUsername: String? = null,
    val releasedByDisplayName: String? = null, val mergeSha: String? = null, val cleanupPending: Boolean = false,
    val mode: String = ReleaseMode.MANUAL, val releasedAutomatically: Boolean = false,
    val checksState: String = ReleaseChecksState.UNKNOWN, val checksSha: String? = null, val checksDetail: String? = null,
    val checksFailureSha: String? = null, val autoMergeFailedSha: String? = null,
    /** The member repositories of the release ([ReleaseRepoRecord]), in the order their branches were created. */
    val repos: List<ReleaseRepoRecord> = emptyList(),
    /** The project repository's pull request was merged on GitHub while member pull requests remained. */
    val prMergedAt: Instant? = null,
    /** The project repository's `release/<name>` was deleted by a cancel or delete. */
    val branchDeleted: Boolean = false,
    /** The first failed start of the current network streak (docs/ARCHITECTURE.md §6 "Transient failures"), and how many. */
    val networkSince: Instant? = null, val networkAttempts: Int = 0,
    /** Commits on the target branch that are not on the release branch, as last compared; null: not known. */
    val behindBy: Int? = null,
    /** The last evaluation found database migrations of the release branch that collide with the target's. */
    val migrationConflict: Boolean = false,
    /** The latest run that brought the release up to date (docs/ARCHITECTURE.md §6 "Bringing a release up to date"). */
    val sync: RunRecord? = null,
    /** What the project repository's checks add up to besides their state. */
    val checksInfo: ReleaseChecksInfo? = null,
    /** The owner's approval that waits for the checks (docs/ARCHITECTURE.md §6 "Releasing"): who, when, for which head. */
    val approvedById: UUID? = null, val approvedByUsername: String? = null, val approvedByDisplayName: String? = null,
    val approvedAt: Instant? = null, val approvedKey: String? = null,
    /** The target branches the approval was given for ([targetKey]). */
    val approvedBase: String? = null,
    /** What the last looked at head commits contain that a person must look at. */
    val headReview: dk.egernet.factory.ReleaseHeadReviewDto? = null,
    /** The head key GitHub last refused to merge because of its required checks, and when (§6 "GitHub refuses the merge"). */
    val mergeBlockedKey: String? = null, val mergeBlockedAt: Instant? = null,
    /** The approval history, newest first (only [ReleaseStore.get] loads it). */
    val events: List<ReleaseEventRecord> = emptyList(),
    /**
     * The tag of the merge commit (docs/ARCHITECTURE.md §6 "Tag and GitHub release"), decided when the release became
     * `released`: its name, [dk.egernet.factory.ReleaseTagState], the commit it is at and why it failed.
     */
    val tagName: String? = null, val tagState: String? = null, val tagSha: String? = null, val tagDetail: String? = null,
    /** The GitHub release for the tag: mode `agern` or `workflow`; state, page and failure for `agern`. */
    val githubReleaseMode: String? = null, val githubReleaseState: String? = null,
    val githubReleaseUrl: String? = null, val githubReleaseDetail: String? = null,
    /**
     * The external pull requests against the release branch (docs/ARCHITECTURE.md §6 "External pull requests"), as
     * stored; in no particular order ([toDto] sorts them).
     */
    val pulls: List<ReleasePullRecord> = emptyList(),
) {
    val automatic: Boolean get() = mode == ReleaseMode.AUTOMATIC

    /** A release with at least one member repository (docs/ARCHITECTURE.md §6 "Several repositories"). */
    val multiRepo: Boolean get() = repos.isNotEmpty()

    /**
     * The member repositories at least one merged issue was built in, in merge order: the build-order position of
     * each one's first merged issue.
     */
    val touchedRepos: List<ReleaseRepoRecord>
        get() {
            val order = merged.mapNotNull { it.targetRepo }.distinct()
            return order.mapNotNull { t -> repos.firstOrNull { it.repo == t } }
        }

    /**
     * Whether the project repository gets a release pull request: a merged issue was built in it (a merged pull item
     * counts as the project repository's), or a touched member is a submodule (its pointer must move). Always true for a
     * release that is not multi-repository.
     */
    val projectTouched: Boolean
        get() = !multiRepo || merged.any { it.targetRepo == null } || touchedRepos.any { it.submodule }

    /** `ready` and at least one of its release pull requests is merged (docs/ARCHITECTURE.md §6 "Several repositories"). */
    val partlyReleased: Boolean
        get() = status == ReleaseStatus.READY && multiRepo && (repos.any { it.merged } || prMergedAt != null)

    val started: Boolean get() = status in ReleaseStatus.STARTED

    val merged: List<ReleaseIssueRecord> get() = issues.filter { it.state == ReleaseIssueState.MERGED }
    val held: List<ReleaseIssueRecord> get() = issues.filter { it.state == ReleaseIssueState.HELD }
    val skipped: List<ReleaseIssueRecord> get() = issues.filter { it.state == ReleaseIssueState.SKIPPED }
    /** Ready and approvable: something was merged and nothing is held. */
    val complete: Boolean get() = merged.isNotEmpty() && held.isEmpty()

    /**
     * Whether "Bring up to date" is offered (docs/ARCHITECTURE.md §6 "Bringing a release up to date"): `ready`, a single
     * repository with a branch, and a conflict, a branch behind its target or a migration conflict.
     */
    val syncNeeded: Boolean
        get() = status == ReleaseStatus.READY && !multiRepo && branch != null &&
            (mergeState == ReleaseMergeState.CONFLICT || (behindBy ?: 0) > 0 || migrationConflict)

    /**
     * The release pull requests that are not merged yet, each with its stored checks; null when one of them is not open
     * (no pull request), or there is none.
     */
    val gateSlots: List<GateSlot>?
        get() {
            val members = touchedRepos.filter { !it.merged }.map {
                GateSlot(it.repo, true, it.prNumber ?: return null, it.baseBranch, it.checksState, it.checksDetail, it.checksSha, it.checksInfo)
            }
            val project = if (projectTouched && prMergedAt == null) {
                listOf(GateSlot(repo, false, prNumber ?: return null, targetBranch, checksState, checksDetail, checksSha, checksInfo))
            } else emptyList()
            return (members + project).takeIf { it.isNotEmpty() }
        }

    /**
     * The head key an approval holds for: the head commit of the release pull request, or for a release of several
     * repositories the SHA-256 over the sorted `<repo>:<head>` of its unmerged pull requests. Null when not known.
     */
    val headKey: String?
        get() {
            val slots = gateSlots ?: return null
            if (slots.any { it.sha == null }) return null
            if (!multiRepo) return slots.single().sha
            val text = slots.map { "${it.repo}:${it.sha}" }.sorted().joinToString("\n")
            return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        }

    /** The target branches of the unmerged release pull requests, `<repo>:<branch>` sorted; null when one is not known. */
    val targetKey: String?
        get() {
            val slots = gateSlots ?: return null
            return slots.map { "${it.repo}:${it.target ?: return null}" }.sorted().joinToString("\n")
        }

    /** [headKey] and [targetKey] as one value: what an approval given now covers. */
    val approvalKey: String?
        get() {
            val text = "${headKey ?: return null}\n${targetKey ?: return null}"
            return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        }

    /** The approval waits for checks and holds (a pending approval). */
    val approvalPending: Boolean get() = approvedAt != null && status == ReleaseStatus.READY

    /**
     * The gate of a `ready`, complete release (docs/ARCHITECTURE.md §6 "Releasing"), from the stored checks of every
     * unmerged release pull request: `blocked` by a rule blocker or failed or unreadable checks, else `waiting` for
     * pending checks (or a head GitHub refused for its required checks, unless [ignoreMergeBlock]), else `clear`. Null
     * unless ready, complete and every unmerged release pull request is open.
     */
    fun gate(ignoreMergeBlock: Boolean = false): ReleaseGateDto? {
        if (status != ReleaseStatus.READY || !complete) return null
        val slots = gateSlots ?: return null
        val passed = slots.sumOf { it.info?.passed ?: 0 }
        val total = slots.sumOf { it.info?.total ?: 0 }
        var reason: String? = null
        var blocked = false
        var blockedByRules = false
        var waiting = false
        var waitingByRules = false
        for (s in slots) {
            val target = s.target ?: "the default branch"
            val items = s.info?.items.orEmpty()
            val ruleBlocker = s.info?.ruleBlockers.orEmpty().firstOrNull()
            when {
                ruleBlocker != null -> {
                    blocked = true
                    blockedByRules = true
                    if (reason == null) reason = ruleBlocker
                }
                s.state == ReleaseChecksState.FAILED -> {
                    blocked = true
                    val failed = items.filter { it.state == "failed" }
                    val required = failed.any { it.required }
                    if (required) blockedByRules = true
                    if (reason == null) {
                        val names = failed.joinToString(", ") { it.name + (it.conclusion?.let { c -> " ($c)" } ?: "") }
                            .ifEmpty { s.detail?.removePrefix("Failed: ") ?: "unknown" }
                        reason = if (required) {
                            "Required checks failed on pull request ${s.ref}: $names. (required by the repository's rules on `$target`)"
                        } else "Checks failed on pull request ${s.ref}: $names."
                    }
                }
                s.state == ReleaseChecksState.UNKNOWN && s.detail != null -> {
                    blocked = true
                    if (reason == null) reason = "${s.detail.trimEnd('.')} (pull request ${s.ref})."
                }
                s.state == ReleaseChecksState.PENDING || s.state == ReleaseChecksState.AWAITING || s.state == ReleaseChecksState.UNKNOWN -> {
                    waiting = true
                    if (items.any { it.state == "pending" && (it.required || it.expected) }) waitingByRules = true
                }
            }
        }
        if (!ignoreMergeBlock && mergeBlockedKey != null && mergeBlockedKey == headKey) {
            waiting = true
            waitingByRules = true
        }
        return when {
            blocked -> ReleaseGateDto(ReleaseGateState.BLOCKED, blockedByRules, passed, total, reason)
            waiting -> ReleaseGateDto(ReleaseGateState.WAITING, waitingByRules, passed, total, null)
            else -> ReleaseGateDto(ReleaseGateState.CLEAR, false, passed, total, null)
        }
    }

    /** [dk.egernet.factory.ReleaseSyncState] of the latest sync run, or null when there is none. */
    val syncState: String?
        get() = sync?.let { s ->
            when (s.status) {
                RunStatus.MERGED -> ReleaseSyncState.DONE
                RunStatus.FAILED, RunStatus.CANCELLED -> if (s.syncPushedSha != null) ReleaseSyncState.UNREVIEWED else ReleaseSyncState.FAILED
                else -> ReleaseSyncState.RUNNING
            }
        }

    fun toDto() = ReleaseDto(
        id.toString(), repo, name, description, status, OwnerDto(createdByUsername, createdByDisplayName),
        createdAt.iso(), updatedAt.iso(),
        issues.map {
            ReleaseIssueDto(
                it.number, it.title, it.kind, it.state, it.runId?.toString(), it.note, it.prNumber, it.prUrl, it.retryMode, it.targetRepo, it.targetDir,
                waiting = it.runWait?.takeIf { _ -> it.state == ReleaseIssueState.RUNNING && it.runStatus in WAITABLE_STATUSES }?.toDto(),
                updateAvailable = it.updateAvailable, updateRounds = it.updateRounds, maxUpdateRounds = it.maxUpdateRounds,
                updateSummary = it.updateSummary, openBlockers = it.openBlockers, screenshots = it.screenshots, pull = it.pull,
            )
        },
        owner = if (ownerId != null && ownerUsername != null) OwnerDto(ownerUsername, ownerDisplayName ?: ownerUsername) else null,
        branch = branch, startedAt = startedAt?.iso(), endedAt = endedAt?.iso(),
        pause = if (status == ReleaseStatus.PAUSED && pauseReason != null) {
            val network = pauseReason == dk.egernet.factory.PauseReason.NETWORK
            ReleasePauseDto(
                pauseReason, pauseNote, resumeAt?.iso(),
                since = networkSince?.takeIf { network }?.iso(), attempt = networkAttempts.takeIf { network && it > 0 },
            )
        } else null,
        scheduledAt = scheduledAt?.iso(),
        waitingFor = if (waitingForId != null && waitingForName != null) IssueReleaseDto(waitingForId.toString(), waitingForName) else null,
        startFailure = if (startFailedAt != null && startFailedReason != null) {
            ReleaseStartFailureDto(
                startFailedAt.iso(),
                OwnerDto(startFailedOwnerUsername ?: "unknown", startFailedOwnerDisplayName ?: startFailedOwnerUsername ?: "unknown"),
                startFailedReason,
            )
        } else null,
        prNumber = prNumber, prUrl = prUrl, targetBranch = targetBranch, mergeState = mergeState, mergeMethod = mergeMethod,
        notice = notice, readyAt = readyAt?.iso(), releasedAt = releasedAt?.iso(),
        releasedBy = if (releasedById != null && releasedByUsername != null) OwnerDto(releasedByUsername, releasedByDisplayName ?: releasedByUsername) else null,
        mergeCommit = mergeSha,
        mode = mode, releasedAutomatically = releasedAutomatically,
        checks = if (prNumber != null || checksSha != null) checksDto(checksState, checksDetail, checksSha, checksInfo) else null,
        repositories = repositoriesDto(),
        behindBy = behindBy, migrationConflict = migrationConflict, syncNeeded = syncNeeded,
        sync = sync?.let { s ->
            ReleaseSyncDto(
                s.id.toString(), syncState!!, OwnerDto(s.ownerUsername, s.ownerDisplayName), s.createdAt.iso(), s.endedAt?.iso(),
                s.syncPushedSha, s.error,
            )
        },
        gate = gate(),
        approval = if (approvalPending && approvedByUsername != null) {
            ReleaseApprovalDto(OwnerDto(approvedByUsername, approvedByDisplayName ?: approvedByUsername), approvedAt!!.iso())
        } else null,
        history = events.take(ReleaseEventDto.MAX).map { ReleaseEventDto(it.at.iso(), it.kind, it.actor, it.text) },
        tag = tagDto(),
        githubRelease = if (tagName != null && tagState != null && githubReleaseMode != null) {
            ReleaseGitHubReleaseDto(githubReleaseMode, githubReleaseState, githubReleaseUrl, githubReleaseDetail)
        } else null,
        pulls = pullsDto(),
        approvalKey = if (status == ReleaseStatus.READY) approvalKey else null,
        headReview = headReview?.takeIf { it.key == headKey && status == ReleaseStatus.READY },
    )

    /** The open external pull requests that are not items of the order (a warning when the release is ready). */
    val unorderedOpenPulls: List<ReleasePullRecord>
        get() = pulls.filter { p -> p.open && !ordered(p) }.sortedBy { it.number }

    /** Whether [p] is an item of this release's order (only pull requests of the project repository can be). */
    fun ordered(p: ReleasePullRecord): Boolean = p.repo == repo && issues.any { it.pull && it.number == p.number }

    /** [ReleaseDto.pulls]: open ones by ascending number, then at most 50 merged and closed ones by descending number. */
    private fun pullsDto(): List<dk.egernet.factory.ReleasePullDto> {
        val open = pulls.filter { it.open }.sortedWith(compareBy({ it.number }, { it.repo }))
        val done = pulls.filter { !it.open }.sortedWith(compareByDescending<ReleasePullRecord> { it.number }.thenBy { it.repo }).take(MAX_DONE_PULLS)
        return (open + done).map { p ->
            val member = p.repo != repo
            val review = if (member || p.reviewRunId == null || p.reviewStatus == null) null
                else dk.egernet.factory.ReleasePullReviewDto(p.reviewRunId.toString(), p.reviewStatus)
            dk.egernet.factory.ReleasePullDto(
                repo = p.repo, number = p.number, title = p.title, url = p.url.takeIf { it.startsWith("https://") }, author = p.author,
                headRef = p.headRef, fork = p.fork, headRepo = p.headRepo.takeIf { p.fork }, draft = p.draft, state = p.state,
                checks = p.checksState?.let { dk.egernet.factory.ReleasePullChecksDto(it, p.checksDetail) },
                review = review, ordered = ordered(p), reviewBlocked = reviewBlocked(p, member),
            )
        }
    }

    /** Why "Review" cannot start a review run of open pull request [p] now; null when it can, or when it is not open. */
    private fun reviewBlocked(p: ReleasePullRecord, member: Boolean): String? = when {
        !p.open -> null
        member -> "Review runs for pull requests of member repositories are not supported yet."
        p.fork -> "Review runs for pull requests from forks are not supported yet."
        p.draft -> "This pull request is a draft. Mark it ready for review on GitHub first."
        p.reviewStatus in RunStatus.ACTIVE -> "A review run of this pull request is active."
        else -> null
    }

    /** [ReleaseDto.tag]; its URL needs the organization and GitHub's address, which the API adds (`Api.kt` `withPolicy`). */
    private fun tagDto(): ReleaseTagDto? {
        val name = tagName ?: return null
        val state = tagState ?: return null
        return ReleaseTagDto(name, state, tagSha, null, tagDetail)
    }

    /** [dk.egernet.factory.ReleaseDto.repositories]: empty unless multi-repository. */
    private fun repositoriesDto(): List<ReleaseRepoDto> {
        if (!multiRepo) return emptyList()
        val touched = touchedRepos
        val members = touched + repos.filter { r -> touched.none { it.repo == r.repo } }
        val branchName = branch ?: "release/$name"
        val out = members.map { m ->
            ReleaseRepoDto(
                m.repo, m.directory, m.submodule, m.baseBranch, branchName,
                state = when {
                    m.merged -> "merged"
                    m.prNumber != null -> "open"
                    else -> "none"
                },
                prNumber = m.prNumber, prUrl = m.prUrl, mergeState = m.mergeState, mergeMethod = m.mergeMethod,
                checks = if (m.prNumber != null || m.checksSha != null) checksDto(m.checksState, m.checksDetail, m.checksSha, m.checksInfo) else null,
                mergedAt = m.mergedAt?.iso(), mergeCommit = m.mergeSha,
                issues = merged.filter { it.targetRepo == m.repo }.map { it.number },
            )
        }
        val projectMerged = prMergedAt != null || (status == ReleaseStatus.RELEASED && prNumber != null)
        val project = ReleaseRepoDto(
            repo, null, false, targetBranch, branchName,
            state = when {
                projectMerged -> "merged"
                prNumber != null -> "open"
                else -> "none"
            },
            prNumber = prNumber, prUrl = prUrl, mergeState = mergeState, mergeMethod = mergeMethod,
            checks = if (prNumber != null || checksSha != null) checksDto(checksState, checksDetail, checksSha, checksInfo) else null,
            mergedAt = (prMergedAt ?: releasedAt?.takeIf { projectMerged })?.iso(), mergeCommit = mergeSha,
            issues = merged.filter { it.targetRepo == null }.map { it.number },
        )
        return out + project
    }
}

/** Who acts on a release, for the rules of started releases (docs/ARCHITECTURE.md §6 "Releases", access table). */
data class ReleaseActor(val id: UUID, val isAdmin: Boolean)

/** 403 for an action on a started release that only its owner (and, when [adminAllowed], an admin) may take. */
fun releaseForbidden(ownerUsername: String?, adminAllowed: Boolean) = forbidden(
    "Only ${ownerUsername ?: "the owner"}, who started this release, ${if (adminAllowed) "or an admin " else ""}can do this",
)

/**
 * A release that occupies one of its project's building slots (docs/ARCHITECTURE.md §6 "Building slots"): `building`,
 * or `paused` for a reason that resumes by itself. [heldIssues]: its issues in state `held`.
 */
data class SlotHolder(val id: UUID, val name: String, val status: String, val pauseReason: String?, val heldIssues: Int)

/**
 * 409 `release_already_building`: no building slot is free in a project that builds at most [limit] releases at once;
 * [holders] occupy the slots, oldest started first.
 */
fun noBuildingSlot(limit: Int, holders: List<SlotHolder>): dk.egernet.factory.ApiException {
    val list = holders.joinToString(", ") { h ->
        val why = when {
            h.status == ReleaseStatus.PAUSED -> "paused: ${pauseReasonText(h.pauseReason)}, resumes by itself"
            h.heldIssues > 0 -> "building; ${h.heldIssues} held"
            else -> "building"
        }
        "\"${h.name}\" ($why)"
    }
    val m = holders.size
    return conflict(
        "This project builds at most $limit ${if (limit == 1) "release" else "releases"} at once, and $m ${if (m == 1) "is" else "are"} " +
            "in progress: $list. Wait for one to finish, pause one, or have an admin raise \"Releases building at once\" in the " +
            "project settings (⚙ on the project page).",
        "release_already_building",
    )
}

/** The words for a pause reason that resumes by itself, in [noBuildingSlot]. */
private fun pauseReasonText(reason: String?): String = when (reason) {
    dk.egernet.factory.PauseReason.USAGE_LIMIT -> "usage limit"
    dk.egernet.factory.PauseReason.NETWORK -> "network"
    dk.egernet.factory.PauseReason.UPGRADE -> "Agern upgrade"
    else -> reason ?: "no reason"
}

/** 409 `release_not_editable` for any change to a released release. */
fun releasedNotEditable(name: String) = conflict("Release \"$name\" is released and kept as history.", "release_not_editable")

/** The issue of a release that a run builds; [pull]: a pull item, built by a review run. */
data class ReleaseIssueRef(val releaseId: UUID, val number: Int, val state: String, val runId: UUID?, val pull: Boolean = false)

/**
 * An issue to put into a release, with the title and kind it has at that moment; [pull]: an external pull request
 * (docs/ARCHITECTURE.md §6 "External pull requests"), kind `task`.
 */
data class IssueToAssign(val number: Int, val title: String, val kind: String, val pull: Boolean = false)

/**
 * Releases and their planned issues (docs/ARCHITECTURE.md §6 "Releases"). An issue is in at most one release per repo
 * (primary key of `release_issues`); changes to assignments and order are serialised per repo by an advisory lock.
 */
class ReleaseStore(private val db: Db) {
    private val select = """SELECT r.*, u.username AS created_by_username, u.display_name AS created_by_display_name,
          o.username AS owner_username, o.display_name AS owner_display_name,
          fo.username AS start_failed_owner_username, fo.display_name AS start_failed_owner_display_name,
          w.name AS waiting_for_name, rb.username AS released_by_username, rb.display_name AS released_by_display_name,
          ap.username AS approved_by_username, ap.display_name AS approved_by_display_name
        FROM releases r JOIN users u ON u.id = r.created_by
        LEFT JOIN users ap ON ap.id = r.approved_by
        LEFT JOIN users o ON o.id = r.owner_id
        LEFT JOIN users rb ON rb.id = r.released_by
        LEFT JOIN users fo ON fo.id = r.start_failed_owner
        LEFT JOIN releases w ON w.id = r.waiting_for"""

    private fun mapRow(rs: ResultSet) = ReleaseRecord(
        rs.uuid("id"), rs.getString("repo"), rs.getString("name"), rs.getString("description"), rs.getString("status"),
        rs.uuid("created_by"), rs.getString("created_by_username"), rs.getString("created_by_display_name"),
        rs.instant("created_at"), rs.instant("updated_at"), emptyList(),
        ownerId = rs.uuidOrNull("owner_id"), ownerUsername = rs.getString("owner_username"),
        ownerDisplayName = rs.getString("owner_display_name"),
        branch = rs.getString("branch"), startedAt = rs.instantOrNull("started_at"), endedAt = rs.instantOrNull("ended_at"),
        pauseReason = rs.getString("pause_reason"), pauseNote = rs.getString("pause_note"), resumeAt = rs.instantOrNull("resume_at"),
        scheduledAt = rs.instantOrNull("scheduled_at"),
        waitingForId = rs.uuidOrNull("waiting_for"), waitingForName = rs.getString("waiting_for_name"),
        startFailedAt = rs.instantOrNull("start_failed_at"), startFailedOwnerId = rs.uuidOrNull("start_failed_owner"),
        startFailedOwnerUsername = rs.getString("start_failed_owner_username"),
        startFailedOwnerDisplayName = rs.getString("start_failed_owner_display_name"),
        startFailedReason = rs.getString("start_failed_reason"),
        prNumber = rs.intOrNull("pr_number"), prUrl = rs.getString("pr_url"), prBodySha = rs.getString("pr_body_sha"),
        targetBranch = rs.getString("target_branch"), mergeState = rs.getString("merge_state"),
        mergeMethod = rs.getString("merge_method"), notice = rs.getString("notice"),
        readyAt = rs.instantOrNull("ready_at"), readyAnnounced = rs.getBoolean("ready_announced"),
        releasedAt = rs.instantOrNull("released_at"), releasedById = rs.uuidOrNull("released_by"),
        releasedByUsername = rs.getString("released_by_username"), releasedByDisplayName = rs.getString("released_by_display_name"),
        mergeSha = rs.getString("merge_sha"), cleanupPending = rs.getBoolean("cleanup_pending"),
        mode = rs.getString("release_mode"), releasedAutomatically = rs.getBoolean("released_automatically"),
        checksState = rs.getString("checks_state"), checksSha = rs.getString("checks_sha"), checksDetail = rs.getString("checks_detail"),
        checksFailureSha = rs.getString("checks_failure_sha"), autoMergeFailedSha = rs.getString("auto_merge_failed_sha"),
        prMergedAt = rs.instantOrNull("pr_merged_at"), branchDeleted = rs.getBoolean("branch_deleted"),
        networkSince = rs.instantOrNull("network_since"), networkAttempts = rs.getInt("network_attempts"),
        behindBy = rs.intOrNull("behind_by"), migrationConflict = rs.getBoolean("migration_conflict"),
        checksInfo = decodeInfo(rs.getString("checks_info")),
        approvedById = rs.uuidOrNull("approved_by"), approvedByUsername = rs.getString("approved_by_username"),
        approvedByDisplayName = rs.getString("approved_by_display_name"), approvedAt = rs.instantOrNull("approved_at"),
        approvedKey = rs.getString("approved_key"), approvedBase = rs.getString("approved_base"),
        headReview = rs.getString("head_review")?.let {
            runCatching { AppJson.decodeFromString(dk.egernet.factory.ReleaseHeadReviewDto.serializer(), it) }.getOrNull()
        }, mergeBlockedKey = rs.getString("merge_blocked_key"),
        mergeBlockedAt = rs.instantOrNull("merge_blocked_at"),
        tagName = rs.getString("tag_name"), tagState = rs.getString("tag_state"), tagSha = rs.getString("tag_sha"),
        tagDetail = rs.getString("tag_detail"), githubReleaseMode = rs.getString("github_release_mode"),
        githubReleaseState = rs.getString("github_release_state"), githubReleaseUrl = rs.getString("github_release_url"),
        githubReleaseDetail = rs.getString("github_release_detail"),
    )

    private fun mapRepo(rs: ResultSet) = ReleaseRepoRecord(
        rs.getString("repo"), rs.getString("directory"), rs.getBoolean("submodule"), rs.getString("base_branch"),
        branchCreated = rs.getBoolean("branch_created"), branchDeleted = rs.getBoolean("branch_deleted"),
        prNumber = rs.intOrNull("pr_number"), prUrl = rs.getString("pr_url"), prBodySha = rs.getString("pr_body_sha"),
        mergeState = rs.getString("merge_state"), mergeMethod = rs.getString("merge_method"),
        checksState = rs.getString("checks_state"), checksSha = rs.getString("checks_sha"), checksDetail = rs.getString("checks_detail"),
        checksFailureSha = rs.getString("checks_failure_sha"), mergedAt = rs.instantOrNull("merged_at"), mergeSha = rs.getString("merge_sha"),
        checksInfo = decodeInfo(rs.getString("checks_info")),
    )

    private fun reposOf(ids: List<UUID>): Map<UUID, List<ReleaseRepoRecord>> {
        if (ids.isEmpty()) return emptyMap()
        return db.query(
            "SELECT * FROM release_repos WHERE release_id IN (" + ids.joinToString(",") { "?" } + ") ORDER BY created_at, repo",
            *ids.toTypedArray(),
        ) { it.uuid("release_id") to mapRepo(it) }
            .groupBy({ it.first }, { it.second })
    }

    private fun mapIssue(rs: ResultSet) = ReleaseIssueRecord(
        rs.getInt("issue_number"), rs.getString("issue_title"), rs.getString("issue_kind"),
        rs.getString("state"), rs.uuidOrNull("run_id"), rs.getString("note"),
        rs.intOrNull("pr_number"), rs.getString("pr_url"), rs.getString("retry_mode"),
        rs.getString("target_repo"), rs.getString("target_dir"),
        rs.runWait(), rs.getString("run_status"),
        updateAvailable = updatable(
            rs.getString("run_status"), rs.getString("run_failure_kind"), rs.getString("run_branch"), rs.intOrNull("pr_number"),
            rs.getInt("run_update_rounds"), rs.getInt("run_max_update_rounds"),
        ),
        updateRounds = rs.getInt("run_update_rounds"), maxUpdateRounds = rs.getInt("run_max_update_rounds"),
        openBlockers = rs.getString("run_escalation")?.takeIf { rs.getString("run_status") == RunStatus.NEEDS_HUMAN }
            ?.let { decodeEscalation(it) }?.takeIf { it.blockers.isNotEmpty() }?.openCount,
        screenshots = rs.getInt("run_screenshots"),
        pull = rs.getBoolean("pull"),
    )

    private fun issuesOf(ids: List<UUID>): Map<UUID, List<ReleaseIssueRecord>> {
        if (ids.isEmpty()) return emptyMap()
        val rows = db.query(
            "SELECT ri.release_id, ri.issue_number, ri.issue_title, ri.issue_kind, ri.state, ri.run_id, ri.note, ri.retry_mode, ri.pull, ru.pr_number, ru.pr_url, " +
                "ru.target_repo, ru.target_dir, ru.status AS run_status, ru.wait_reason, ru.wait_since, ru.wait_next_at, ru.wait_attempts, ru.wait_detail, " +
                "ru.failure_kind AS run_failure_kind, ru.branch AS run_branch, COALESCE(ru.update_rounds, 0) AS run_update_rounds, " +
                "COALESCE(ru.max_update_rounds, 0) AS run_max_update_rounds, ru.escalation::text AS run_escalation, " +
                "(SELECT count(*) FROM stage_screenshots ss WHERE ss.run_id = ri.run_id) AS run_screenshots " +
                "FROM release_issues ri LEFT JOIN runs ru ON ru.id = ri.run_id WHERE ri.release_id IN (" +
                ids.joinToString(",") { "?" } + ") ORDER BY ri.position, ri.added_at",
            *ids.toTypedArray(),
        ) { it.uuid("release_id") to mapIssue(it) }
        // The summary of each linked run's latest update round (one query for all of them).
        val runIds = rows.mapNotNull { it.second.runId }.distinct()
        val latest = if (runIds.isEmpty()) emptyMap() else db.query(
            "SELECT DISTINCT ON (u.run_id) $RUN_UPDATE_COLUMNS FROM run_updates u WHERE u.run_id IN (" +
                runIds.joinToString(",") { "?" } + ") ORDER BY u.run_id, u.number DESC",
            *runIds.toTypedArray(), map = ::mapRunUpdate,
        ).associate { it.runId to it.summary }
        return rows.map { (rid, issue) -> rid to (issue.runId?.let { latest[it] }?.let { issue.copy(updateSummary = it) } ?: issue) }
            .groupBy({ it.first }, { it.second })
    }

    private val runs = RunStore(db)

    private fun withIssues(list: List<ReleaseRecord>): List<ReleaseRecord> {
        val issues = issuesOf(list.map { it.id })
        val repos = reposOf(list.map { it.id })
        val syncs = runs.latestSyncs(list.map { it.id })
        val pulls = pullsOf(list.map { it.id })
        return list.map {
            it.copy(issues = issues[it.id] ?: emptyList(), repos = repos[it.id] ?: emptyList(), sync = syncs[it.id], pulls = pulls[it.id] ?: emptyList())
        }
    }

    private fun mapPull(rs: ResultSet) = ReleasePullRecord(
        rs.getString("repo"), rs.getInt("pr_number"), rs.getString("title"), rs.getString("url"), rs.getString("author"),
        rs.getString("head_ref"), rs.getString("head_sha"), rs.getString("head_repo"), rs.getBoolean("fork"), rs.getBoolean("draft"),
        rs.getString("state"), rs.getString("checks_state"), rs.getString("checks_detail"), rs.getString("checks_sha"),
        rs.instantOrNull("checks_at"), rs.instantOrNull("first_seen_at"),
    )

    /**
     * The stored external pull requests of [ids], each with the newest review run of that pull request (one query for the
     * rows, one for the runs; review runs exist only for pull requests of a project repository).
     */
    private fun pullsOf(ids: List<UUID>): Map<UUID, List<ReleasePullRecord>> {
        if (ids.isEmpty()) return emptyMap()
        val rows = db.query(
            "SELECT * FROM release_pulls WHERE release_id IN (" + ids.joinToString(",") { "?" } + ")", *ids.toTypedArray(),
        ) { it.uuid("release_id") to mapPull(it) }
        if (rows.isEmpty()) return emptyMap()
        val keys = rows.map { it.second.repo to it.second.number }.distinct()
        val latest = db.query(
            "SELECT DISTINCT ON (repo, pr_number) id, repo, pr_number, status FROM runs WHERE kind = 'review' AND target_repo IS NULL " +
                "AND (repo, pr_number) IN (" + keys.joinToString(",") { "(?, ?)" } + ") ORDER BY repo, pr_number, created_at DESC",
            *keys.flatMap { listOf(it.first, it.second) }.toTypedArray(),
        ) { (it.getString("repo") to it.getInt("pr_number")) to (it.uuid("id") to it.getString("status")) }.toMap()
        return rows.map { (rid, p) ->
            rid to (latest[p.repo to p.number]?.let { (id, st) -> p.copy(reviewRunId = id, reviewStatus = st) } ?: p)
        }.groupBy({ it.first }, { it.second })
    }

    // ------------------------------------------------------------ external pull requests (§6 "External pull requests")

    /**
     * Stores what Agern saw of an external pull request of release [releaseId]; true when the row is new or anything of
     * it changed (title, URL, author, head, fork, draft or state).
     */
    fun upsertPull(releaseId: UUID, p: PullSeen): Boolean = db.update(
        """INSERT INTO release_pulls(release_id, repo, pr_number, title, url, author, head_ref, head_sha, head_repo, fork, draft, state)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT (release_id, repo, pr_number) DO UPDATE SET title = EXCLUDED.title, url = EXCLUDED.url,
             author = EXCLUDED.author, head_ref = EXCLUDED.head_ref, head_sha = EXCLUDED.head_sha, head_repo = EXCLUDED.head_repo,
             fork = EXCLUDED.fork, draft = EXCLUDED.draft, state = EXCLUDED.state
           WHERE (release_pulls.title, release_pulls.url, release_pulls.author, release_pulls.head_ref, release_pulls.head_sha,
                  release_pulls.head_repo, release_pulls.fork, release_pulls.draft, release_pulls.state)
             IS DISTINCT FROM (EXCLUDED.title, EXCLUDED.url, EXCLUDED.author, EXCLUDED.head_ref, EXCLUDED.head_sha,
                  EXCLUDED.head_repo, EXCLUDED.fork, EXCLUDED.draft, EXCLUDED.state)""",
        releaseId, p.repo, p.number, p.title.take(500), p.url, p.author.take(100), p.headRef.take(300), p.headSha, p.headRepo?.take(200),
        p.fork, p.draft, p.state,
    ) == 1

    /** Only the state of a stored pull request ([ReleasePullState]); true when it changed. */
    fun setPullState(releaseId: UUID, repo: String, number: Int, state: String): Boolean = db.update(
        "UPDATE release_pulls SET state = ? WHERE release_id = ? AND repo = ? AND pr_number = ? AND state <> ?",
        state, releaseId, repo, number, state,
    ) == 1

    /**
     * The checks of an open external pull request on head commit [sha], read at [at]; true when the state, detail or commit
     * changed ([at] is recorded either way). [detail] is capped at 500 characters.
     */
    fun setPullChecks(releaseId: UUID, repo: String, number: Int, state: String, detail: String?, sha: String?, at: Instant): Boolean {
        val d = detail?.take(500)
        val changed = db.update(
            """UPDATE release_pulls SET checks_state = ?, checks_detail = ?, checks_sha = ?, checks_at = ?
               WHERE release_id = ? AND repo = ? AND pr_number = ?
                 AND (checks_state IS DISTINCT FROM ? OR checks_detail IS DISTINCT FROM ? OR checks_sha IS DISTINCT FROM ?)""",
            state, d, sha, at, releaseId, repo, number, state, d, sha,
        ) == 1
        if (!changed) {
            db.update("UPDATE release_pulls SET checks_at = ? WHERE release_id = ? AND repo = ? AND pr_number = ?", at, releaseId, repo, number)
        }
        return changed
    }

    /** The stored external pull requests of release [releaseId] that are `open`. */
    fun openPulls(releaseId: UUID): List<ReleasePullRecord> =
        db.query("SELECT * FROM release_pulls WHERE release_id = ? AND state = 'open' ORDER BY repo, pr_number", releaseId, map = ::mapPull)

    /** Ids of the releases whose external pull requests are refreshed: `building`, `paused` or `ready`, with a branch. */
    fun refreshable(): List<UUID> = db.query(
        "SELECT id FROM releases WHERE status IN ('building', 'paused', 'ready') AND branch IS NOT NULL ORDER BY started_at, id",
    ) { it.uuid("id") }

    /** The release of [repo] whose branch is [branch] (names are unique per project, so at most one), or null. */
    fun byBranch(repo: String, branch: String): UUID? = db.queryOne(
        "SELECT id FROM releases WHERE repo = ? AND branch = ? ORDER BY started_at DESC NULLS LAST LIMIT 1", repo, branch,
    ) { it.uuid("id") }

    /** Pull request numbers some release recorded as its own release pull request in [repo] (Agern opened them). */
    fun ownPullNumbers(repo: String): Set<Int> = db.query(
        "SELECT pr_number FROM releases WHERE repo = ? AND pr_number IS NOT NULL UNION SELECT pr_number FROM release_repos WHERE repo = ? AND pr_number IS NOT NULL",
        repo, repo,
    ) { it.getInt("pr_number") }.toSet()

    /** Every item number of [repo] in some release, with whether it is a pull item (for naming what was taken out). */
    fun itemKinds(repo: String): Map<Int, Boolean> =
        db.query("SELECT issue_number, pull FROM release_issues WHERE repo = ?", repo) { it.getInt("issue_number") to it.getBoolean("pull") }.toMap()

    /** Runs [block], turning a violation of the unique name index into 409 `release_name_taken`. */
    private fun <T> uniqueName(name: String, block: () -> T): T = try {
        block()
    } catch (e: SQLException) {
        if (e.sqlState == "23505") throw conflict("A release named \"$name\" already exists in this project", "release_name_taken")
        throw e
    }

    fun create(repo: String, name: String, description: String, createdBy: UUID, mode: String = ReleaseMode.MANUAL): ReleaseRecord {
        val id = UUID.randomUUID()
        uniqueName(name) {
            db.update(
                "INSERT INTO releases(id, repo, name, description, status, created_by, release_mode) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, repo, name, description, ReleaseStatus.PLANNING, createdBy, mode,
            )
        }
        return get(id)!!
    }

    fun get(id: UUID): ReleaseRecord? = db.queryOne("$select WHERE r.id = ?", id, map = ::mapRow)?.let { withIssues(listOf(it)).first() }
        ?.let { it.copy(events = events(id)) }

    /** The approval history of release [id], newest first (at most [ReleaseEventDto.MAX]). */
    fun events(id: UUID): List<ReleaseEventRecord> = db.query(
        "SELECT at, kind, actor, text FROM release_events WHERE release_id = ? ORDER BY id DESC LIMIT ${ReleaseEventDto.MAX}", id,
    ) { ReleaseEventRecord(it.instant("at"), it.getString("kind"), it.getString("actor"), it.getString("text")) }

    /** Adds an entry to the approval history of release [id] ([at] null: now). [text] is capped at 2000 characters. */
    fun addEvent(id: UUID, kind: String, actor: String?, text: String, at: Instant? = null) = db.update(
        "INSERT INTO release_events(release_id, at, kind, actor, text) VALUES (?, COALESCE(CAST(? AS timestamptz), now()), ?, ?, ?)",
        id, at, kind, actor, text.take(2000),
    )

    /** Records the approval of a `ready` release by [by] for head key [key] into [targets]; false when it is not ready. */
    fun setApproval(id: UUID, by: UUID, at: Instant, key: String, targets: String?): Boolean = db.update(
        "UPDATE releases SET approved_by = ?, approved_at = ?, approved_key = ?, approved_base = ? WHERE id = ? AND status = 'ready'", by, at, key, targets, id,
    ) == 1

    /** Remembers that Agern put [shas] on release [id]'s branch in [repo] (docs/ARCHITECTURE.md §6 "What an approval covers"). */
    fun addCommits(id: UUID, repo: String, shas: Collection<String>) {
        for (sha in shas) db.update("INSERT INTO release_commits(release_id, repo, sha) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", id, repo, sha)
    }

    /** The commits Agern put on release [id]'s branch in [repo]. */
    fun commits(id: UUID, repo: String): Set<String> =
        db.query("SELECT sha FROM release_commits WHERE release_id = ? AND repo = ?", id, repo) { it.getString("sha") }.toSet()

    fun setHeadReview(id: UUID, review: dk.egernet.factory.ReleaseHeadReviewDto) = db.update(
        "UPDATE releases SET head_review = ? WHERE id = ?",
        JsonbParam(AppJson.encodeToString(dk.egernet.factory.ReleaseHeadReviewDto.serializer(), review)), id,
    )

    /** Clears a pending approval; true when there was one. */
    fun clearApproval(id: UUID): Boolean = db.update(
        "UPDATE releases SET approved_by = NULL, approved_at = NULL, approved_key = NULL, approved_base = NULL WHERE id = ? AND approved_at IS NOT NULL", id,
    ) == 1

    /** GitHub refused to merge head key [key] because of its required checks, at [at]; null clears it. */
    fun setMergeBlocked(id: UUID, key: String?, at: Instant?) =
        db.update("UPDATE releases SET merge_blocked_key = ?, merge_blocked_at = ? WHERE id = ?", key, at, id)

    /** Runs [change]; when it changed the release and an approval was pending, the history records that it ended ([text]). */
    private fun endingApproval(id: UUID, text: String, change: () -> Boolean): Boolean {
        val had = db.queryOne("SELECT approved_at FROM releases WHERE id = ?", id) { it.instantOrNull("approved_at") } != null
        val changed = change()
        if (changed && had) addEvent(id, dk.egernet.factory.ReleaseEventKind.APPROVAL_WITHDRAWN, null, text)
        return changed
    }

    /** Newest first. */
    fun list(repo: String): List<ReleaseRecord> =
        withIssues(db.query("$select WHERE r.repo = ? ORDER BY r.created_at DESC, r.id", repo, map = ::mapRow))

    fun byName(repo: String, name: String): ReleaseRecord? =
        db.queryOne("$select WHERE r.repo = ? AND lower(r.name) = lower(?)", repo, name, map = ::mapRow)?.let { withIssues(listOf(it)).first() }

    /** Renames only while planned (`planning` or `scheduled`): a started release keeps its name (its branch is named after it). */
    fun update(id: UUID, name: String, description: String) {
        val n = uniqueName(name) {
            db.update(
                """UPDATE releases SET name = CASE WHEN status IN ('planning', 'scheduled') THEN ? ELSE name END, description = ?,
                   updated_at = GREATEST(now(), date_trunc('milliseconds', updated_at) + interval '1 millisecond')
                   WHERE id = ? AND (status IN ('planning', 'scheduled') OR name = ?)""",
                name, description, id, name,
            )
        }
        if (n == 0 && get(id) != null) throw conflict("The name is fixed once the release is started", "release_name_locked")
    }

    /** Deletes a release in preparation or cancelled; never one that is scheduled (cancel the schedule first), building or paused. */
    fun delete(id: UUID): Boolean = db.update("DELETE FROM releases WHERE id = ? AND status IN ('planning', 'cancelled')", id) > 0

    // ------------------------------------------------------------ building (docs/ARCHITECTURE.md §6 "Releases")

    /**
     * Claims a planned release for building: [ownerId] becomes its owner. [from] is `planning` (start now) or
     * `scheduled` (the scheduler; the owner stays the one who scheduled it). False when it is no longer in [from];
     * 409 `release_already_building` when no building slot of the project is free ([noBuildingSlot]).
     */
    fun claim(id: UUID, ownerId: UUID, branch: String, from: String = ReleaseStatus.PLANNING): Boolean = db.tx { c ->
        val l = lockedState(c, id) ?: return@tx false
        if (l.status != from) return@tx false
        requireSlot(c, l.repo, id)
        c.prepare(
            """UPDATE releases SET status = 'building', owner_id = ?, branch = ?, started_at = now(), ended_at = NULL,
               pause_reason = NULL, pause_note = NULL, resume_at = NULL, scheduled_at = NULL, waiting_for = NULL
               WHERE id = ? AND status = ?""",
            arrayOf<Any?>(ownerId, branch, id, from),
        ).use { it.executeUpdate() } == 1
    }

    /**
     * Undoes [claim] after the branch could not be created: back to [before]'s status, owner and scheduled time
     * (`planning` with no owner, or still `scheduled`, so the scheduler records the failed start).
     */
    fun unclaim(id: UUID, before: ReleaseRecord) = db.update(
        """UPDATE releases SET status = ?, owner_id = ?, scheduled_at = ?, branch = NULL, started_at = NULL
           WHERE id = ? AND status = 'building'""",
        before.status, if (before.status == ReleaseStatus.SCHEDULED) before.ownerId else null,
        if (before.status == ReleaseStatus.SCHEDULED) before.scheduledAt else null, id,
    )

    /**
     * The releases of [repo] other than [id] that occupy a building slot, oldest started first, when none is free for
     * [id]; empty when one is (docs/ARCHITECTURE.md §6 "Building slots"). A check before the work of a start; the
     * transitions themselves check again under the repository's lock.
     */
    fun slotHoldersWhenFull(repo: String, id: UUID): List<SlotHolder> = db.tx { c ->
        val holders = slotHolders(c, repo, id)
        if (holders.size >= buildingLimit(c, repo)) holders else emptyList()
    }

    /** The releases of [repo] that are `building` or `paused` (held or not), oldest started first; without their issues. */
    fun buildingOrPaused(repo: String): List<ReleaseRecord> = db.query(
        "$select WHERE r.repo = ? AND r.status IN ('building', 'paused') ORDER BY r.started_at NULLS LAST, r.id", repo, map = ::mapRow,
    )

    /**
     * The specs of the runs currently linked to the issues of releases [ids], each with the run's member repository
     * (`target_repo`; null: the project repository). Runs without a spec are left out.
     */
    fun linkedSpecs(ids: Collection<UUID>): Map<UUID, List<Pair<String?, String>>> {
        if (ids.isEmpty()) return emptyMap()
        return db.query(
            """SELECT ri.release_id, ru.target_repo, ru.spec FROM release_issues ri JOIN runs ru ON ru.id = ri.run_id
               WHERE ri.release_id IN (${ids.joinToString(",") { "?" }}) AND ru.spec IS NOT NULL""",
            *ids.toTypedArray(),
        ) { it.uuid("release_id") to (it.getString("target_repo") to it.getString("spec")) }
            .groupBy({ it.first }, { it.second })
    }

    /** The project's [ProjectSettingsDto.maxBuildingReleases]: its settings row, or the default. */
    fun buildingLimit(repo: String): Int = db.conn { c -> buildingLimit(c, repo) }

    private fun buildingLimit(c: Connection, repo: String): Int =
        c.prepare("SELECT max_building_releases FROM project_settings WHERE lower(repo) = lower(?)", arrayOf<Any?>(repo)).use { ps ->
            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else dk.egernet.factory.ProjectSettingsDto.DEFAULT_BUILDING_RELEASES }
        }

    /** The releases of [repo] (other than [except], when given) that occupy a building slot, oldest started first. */
    private fun slotHolders(c: Connection, repo: String, except: UUID?): List<SlotHolder> = c.prepare(
        """SELECT r.id, r.name, r.status, r.pause_reason,
             (SELECT count(*) FROM release_issues i WHERE i.release_id = r.id AND i.state = 'held') AS held
           FROM releases r
           WHERE r.repo = ? AND ($OCCUPYING_SQL) AND (CAST(? AS uuid) IS NULL OR r.id <> CAST(? AS uuid))
           ORDER BY r.started_at NULLS LAST, r.id""",
        arrayOf<Any?>(repo, except, except),
    ).use { ps ->
        ps.executeQuery().use { rs ->
            buildList {
                while (rs.next()) add(SlotHolder(rs.uuid("id"), rs.getString("name"), rs.getString("status"), rs.getString("pause_reason"), rs.getInt("held")))
            }
        }
    }

    /**
     * Within a transaction that holds the repository's lock: 409 `release_already_building` unless fewer than the
     * project's limit of releases other than [id] occupy a building slot.
     */
    private fun requireSlot(c: Connection, repo: String, id: UUID) {
        val holders = slotHolders(c, repo, id)
        val limit = buildingLimit(c, repo)
        if (holders.size >= limit) throw noBuildingSlot(limit, holders)
    }

    private data class Locked(val repo: String, val status: String, val pauseReason: String?)

    /** Takes the repository's lock for release [id] and reads its status afresh under it; null when it does not exist. */
    private fun lockedState(c: Connection, id: UUID): Locked? {
        val repo = c.prepare("SELECT repo FROM releases WHERE id = ?", arrayOf<Any?>(id))
            .use { ps -> ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } } ?: return null
        lock(c, repo)
        return c.prepare("SELECT status, pause_reason FROM releases WHERE id = ?", arrayOf<Any?>(id)).use { ps ->
            ps.executeQuery().use { rs -> if (rs.next()) Locked(repo, rs.getString(1), rs.getString(2)) else null }
        }
    }

    /** `building` → `paused`. False when the release is not building. */
    fun pause(id: UUID, reason: String, note: String?, resumeAt: Instant?): Boolean = db.update(
        "UPDATE releases SET status = 'paused', pause_reason = ?, pause_note = ?, resume_at = ? WHERE id = ? AND status = 'building'",
        reason, note, resumeAt, id,
    ) == 1

    /**
     * `paused` → `building`, clearing the pause. False when the release is not paused. A held release (paused for
     * [PauseReason.HELD]) occupies no building slot and needs a free one: 409 `release_already_building` otherwise, and it
     * stays paused. Any other pause kept its slot and always resumes.
     */
    fun resume(id: UUID): Boolean = db.tx { c ->
        val l = lockedState(c, id) ?: return@tx false
        if (l.status != ReleaseStatus.PAUSED) return@tx false
        if (l.pauseReason in dk.egernet.factory.PauseReason.HELD) requireSlot(c, l.repo, id)
        c.prepare(
            "UPDATE releases SET status = 'building', pause_reason = NULL, pause_note = NULL, resume_at = NULL WHERE id = ? AND status = 'paused'",
            arrayOf<Any?>(id),
        ).use { it.executeUpdate() } == 1
    }

    /** Releases paused with reason `upgrade` (docs/ARCHITECTURE.md §9 "Automatic upgrades"), oldest first. */
    fun pausedForUpgrade(): List<ReleaseRecord> = withIssues(
        db.query("$select WHERE r.status = 'paused' AND r.pause_reason = 'upgrade' ORDER BY r.created_at", map = ::mapRow),
    )

    /**
     * Every release paused with reason `upgrade` gets [note] and no automatic resume (an install is under way, or it
     * failed); returns their ids.
     */
    fun setUpgradePause(note: String): List<UUID> = db.query(
        "UPDATE releases SET pause_note = ?, resume_at = NULL WHERE status = 'paused' AND pause_reason = 'upgrade' RETURNING id", note,
    ) { it.uuid("id") }

    /** `building`, `paused` or `ready` → `cancelled`. False otherwise. */
    fun cancel(id: UUID): Boolean = endingApproval(id, "The approval ended: the release was cancelled.") {
        db.update(
            """UPDATE releases SET status = 'cancelled', ended_at = now(), pause_reason = NULL, pause_note = NULL, resume_at = NULL,
                 network_since = NULL, network_attempts = 0, behind_by = NULL, migration_conflict = false,
                 approved_by = NULL, approved_at = NULL, approved_key = NULL
               WHERE id = ? AND status IN ('building', 'paused', 'ready')""", id,
        ) == 1
    }

    /** A start failed transiently: the network streak began at [since] and has [attempts] failed starts. */
    fun noteNetworkFailure(id: UUID, since: Instant, attempts: Int) = db.update(
        "UPDATE releases SET network_since = ?, network_attempts = ? WHERE id = ?", since, attempts, id,
    )

    /** The network streak ends (a run started, an issue was skipped or held). */
    fun clearNetwork(id: UUID) = db.update(
        "UPDATE releases SET network_since = NULL, network_attempts = 0 WHERE id = ? AND (network_since IS NOT NULL OR network_attempts <> 0)", id,
    )

    // ------------------------------------------------------------ releasing (docs/ARCHITECTURE.md §6 "Releasing")

    /**
     * `building` → `ready` (nothing left to build). The "ready" comment is due again and mergeability unknown. False when
     * the release is not building or has an issue `waiting` or `running`. Serialised with [assign] and [unassign] by the
     * repository's lock, so an issue added at this moment either keeps the release building or reopens it afterwards.
     */
    fun markReady(id: UUID): Boolean = db.tx { c ->
        val repo = c.prepare("SELECT repo FROM releases WHERE id = ?", arrayOf<Any?>(id))
            .use { ps -> ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null } } ?: return@tx false
        lock(c, repo)
        c.prepare(
            """UPDATE releases SET status = 'ready', ready_at = now(), ready_announced = false, merge_state = 'unknown',
                 behind_by = NULL, migration_conflict = false
               WHERE id = ? AND status = 'building'
                 AND NOT EXISTS (SELECT 1 FROM release_issues WHERE release_id = ? AND state IN ('waiting', 'running'))""",
            arrayOf<Any?>(id, id),
        ).use { it.executeUpdate() } == 1
    }

    /**
     * `ready` → `building` again (an issue was added or retried). Needs a free building slot of the project: 409
     * `release_already_building` otherwise ([noBuildingSlot]). False when the release is not ready.
     */
    fun reopen(id: UUID): Boolean = endingApproval(id, "The approval ended: the release is building again.") {
        db.tx { c ->
            val l = lockedState(c, id) ?: return@tx false
            if (l.status != ReleaseStatus.READY) return@tx false
            requireSlot(c, l.repo, id)
            c.prepare(
                """UPDATE releases SET status = 'building', ready_at = NULL, behind_by = NULL, migration_conflict = false,
                   approved_by = NULL, approved_at = NULL, approved_key = NULL WHERE id = ? AND status = 'ready'""",
                arrayOf<Any?>(id),
            ).use { it.executeUpdate() } == 1
        }
    }

    // A release pull request lives on `releases` (the project repository's) or on a `release_repos` row (a member's):
    // the setters below take [memberRepo] (null: the project repository) and change exactly the same columns.

    fun setPull(id: UUID, number: Int, url: String, bodySha: String, targetBranch: String, memberRepo: String? = null) =
        if (memberRepo == null) db.update(
            """UPDATE releases SET pr_number = ?, pr_url = ?, pr_body_sha = ?, target_branch = ?, merge_state = 'unknown',
               checks_state = 'unknown', checks_sha = NULL, checks_detail = NULL, checks_head_seen_at = NULL, checks_info = NULL,
               merge_blocked_key = NULL, merge_blocked_at = NULL WHERE id = ?""",
            number, url, bodySha, targetBranch, id,
        ) else db.update(
            """UPDATE release_repos SET pr_number = ?, pr_url = ?, pr_body_sha = ?, merge_state = 'unknown',
               checks_state = 'unknown', checks_sha = NULL, checks_detail = NULL, checks_head_seen_at = NULL, checks_info = NULL
               WHERE release_id = ? AND repo = ?""",
            number, url, bodySha, id, memberRepo,
        )

    /** Forgets a release pull request that was closed on GitHub without being merged (the announcement is due again). */
    fun clearPull(id: UUID, memberRepo: String? = null) = if (memberRepo == null) db.update(
        """UPDATE releases SET pr_number = NULL, pr_url = NULL, pr_body_sha = NULL, merge_state = 'unknown', ready_announced = false,
           checks_state = 'unknown', checks_sha = NULL, checks_detail = NULL, checks_head_seen_at = NULL, checks_info = NULL,
               merge_blocked_key = NULL, merge_blocked_at = NULL WHERE id = ?""", id,
    ) else db.tx { c ->
        c.prepare(
            """UPDATE release_repos SET pr_number = NULL, pr_url = NULL, pr_body_sha = NULL, merge_state = 'unknown',
               checks_state = 'unknown', checks_sha = NULL, checks_detail = NULL, checks_head_seen_at = NULL, checks_info = NULL
               WHERE release_id = ? AND repo = ?""", arrayOf<Any?>(id, memberRepo),
        ).use { it.executeUpdate() }
        c.prepare("UPDATE releases SET ready_announced = false WHERE id = ?", arrayOf<Any?>(id)).use { it.executeUpdate() }
    }

    /**
     * Sets the release mode while the release is not finished; false when it is `released` or `cancelled` (or gone).
     * Callers hold the release's mutex, so an automatic merge never starts after a switch to manual has returned.
     */
    fun setMode(id: UUID, mode: String): Boolean = db.update(
        "UPDATE releases SET release_mode = ? WHERE id = ? AND status NOT IN ('released', 'cancelled')", mode, id,
    ) == 1

    /** `WHERE` of one pull request's row: the release's, or a member repository's. */
    private fun slot(memberRepo: String?) =
        if (memberRepo == null) "releases" to "id = ?" else "release_repos" to "release_id = ? AND repo = ?"

    private fun slotArgs(id: UUID, memberRepo: String?): Array<Any?> = if (memberRepo == null) arrayOf(id) else arrayOf(id, memberRepo)

    /**
     * The checks on the pull request's head commit [sha] as last read, with what they add up to ([info]); true when the
     * state, detail or info changed.
     */
    fun setChecks(id: UUID, state: String, sha: String?, detail: String?, memberRepo: String? = null, info: ReleaseChecksInfo? = null): Boolean {
        val (table, where) = slot(memberRepo)
        val json = info.encode()
        return db.update(
            """UPDATE $table SET checks_state = ?, checks_sha = ?, checks_detail = ?, checks_info = CAST(? AS jsonb) WHERE $where
               AND (checks_state <> ? OR checks_sha IS DISTINCT FROM ? OR checks_detail IS DISTINCT FROM ?
                    OR checks_info IS DISTINCT FROM CAST(? AS jsonb))""",
            state, sha, detail, json, *slotArgs(id, memberRepo), state, sha, detail, json,
        ) == 1
    }

    /**
     * When Agern first saw [sha] as the release pull request's head: recorded as [now] the first time (a new head, or a
     * new pull request, starts again), so the settle period survives restarts.
     */
    fun headSeenAt(id: UUID, sha: String, now: Instant, memberRepo: String? = null): Instant {
        val (table, where) = slot(memberRepo)
        db.update(
            """UPDATE $table SET checks_sha = ?, checks_head_seen_at = ? WHERE $where
               AND (checks_sha IS DISTINCT FROM ? OR checks_head_seen_at IS NULL)""",
            sha, now, *slotArgs(id, memberRepo), sha,
        )
        return db.queryOne("SELECT checks_head_seen_at FROM $table WHERE $where", *slotArgs(id, memberRepo)) {
            it.instantOrNull("checks_head_seen_at")
        } ?: now
    }

    /** Claims the one "checks failed" comment for head commit [sha]; true for exactly one caller per commit. */
    fun claimChecksFailure(id: UUID, sha: String, memberRepo: String? = null): Boolean {
        val (table, where) = slot(memberRepo)
        return db.update(
            "UPDATE $table SET checks_failure_sha = ? WHERE $where AND checks_failure_sha IS DISTINCT FROM ?",
            sha, *slotArgs(id, memberRepo), sha,
        ) == 1
    }

    /** Records that an automatic merge of head commit [sha] was refused (it is not tried again for that commit). */
    fun setAutoMergeFailed(id: UUID, sha: String?) = db.update("UPDATE releases SET auto_merge_failed_sha = ? WHERE id = ?", sha, id)

    fun setPullBody(id: UUID, bodySha: String, memberRepo: String? = null): Int {
        val (table, where) = slot(memberRepo)
        return db.update("UPDATE $table SET pr_body_sha = ? WHERE $where", bodySha, *slotArgs(id, memberRepo))
    }

    fun setTarget(id: UUID, targetBranch: String) = db.update("UPDATE releases SET target_branch = ? WHERE id = ?", targetBranch, id)

    /** Sets the merge state; true only when it changed (so a transition is acted on once). */
    fun setMergeState(id: UUID, state: String, memberRepo: String? = null): Boolean {
        val (table, where) = slot(memberRepo)
        return db.update("UPDATE $table SET merge_state = ? WHERE $where AND merge_state <> ?", state, *slotArgs(id, memberRepo), state) == 1
    }

    fun setMergeMethod(id: UUID, method: String?, memberRepo: String? = null): Int {
        val (table, where) = slot(memberRepo)
        return db.update("UPDATE $table SET merge_method = ? WHERE $where", method, *slotArgs(id, memberRepo))
    }

    // ------------------------------------------------------------ member repositories (§6 "Several repositories")

    /**
     * Records that Agern created `release/<name>` in member repository [repo] from [baseBranch]; false when a row for it
     * exists already.
     */
    fun insertRepo(id: UUID, repo: String, directory: String, submodule: Boolean, baseBranch: String): Boolean = db.update(
        """INSERT INTO release_repos(release_id, repo, directory, submodule, base_branch, branch_created) VALUES (?, ?, ?, ?, ?, true)
           ON CONFLICT (release_id, repo) DO NOTHING""",
        id, repo, directory, submodule, baseBranch,
    ) == 1

    /** The base branch recorded for member repository [repo] of release [id], or null. */
    /**
     * Whether a release recorded pull request [prNumber] of [repo] as its own (the release pull request of the project
     * repository, or of a member repository): Agern opened it (docs/ARCHITECTURE.md §6 "Review runs").
     */
    fun ownsPull(repo: String, prNumber: Int): Boolean = (db.queryOne(
        """SELECT (SELECT count(*) FROM releases WHERE repo = ? AND pr_number = ?) +
                  (SELECT count(*) FROM release_repos WHERE repo = ? AND pr_number = ?) AS n""",
        repo, prNumber, repo, prNumber,
    ) { it.getInt("n") } ?: 0) > 0

    fun repoBase(id: UUID, repo: String): String? =
        db.queryOne("SELECT base_branch FROM release_repos WHERE release_id = ? AND repo = ?", id, repo) { it.getString("base_branch") }

    /** Member repository [repo]'s release pull request was merged: [sha] is its base branch's commit after the merge. Once. */
    fun setRepoMerged(id: UUID, repo: String, sha: String?): Boolean = db.update(
        """UPDATE release_repos SET merged_at = now(), merge_sha = ?, merge_state = 'clean' WHERE release_id = ? AND repo = ?
           AND merged_at IS NULL""",
        sha, id, repo,
    ) == 1

    /** `release/<name>` was deleted (or found missing) in member repository [repo], or with null in the project repository. */
    fun setBranchDeleted(id: UUID, memberRepo: String? = null) = if (memberRepo == null) {
        db.update("UPDATE releases SET branch_deleted = true WHERE id = ?", id)
    } else {
        db.update("UPDATE release_repos SET branch_deleted = true WHERE release_id = ? AND repo = ?", id, memberRepo)
    }

    /** The project repository's pull request was merged on GitHub while member pull requests remain (once). */
    fun setProjectMergedEarly(id: UUID, sha: String?): Boolean = db.update(
        "UPDATE releases SET pr_merged_at = now(), merge_sha = ? WHERE id = ? AND pr_merged_at IS NULL", sha, id,
    ) == 1

    /**
     * How `release/<name>` compares with its target, as last compared: [behindBy] commits behind, [migrationConflict]
     * whether its migrations collide. Only while `ready`; true when a value changed.
     */
    fun setComparison(id: UUID, behindBy: Int?, migrationConflict: Boolean): Boolean = db.update(
        "UPDATE releases SET behind_by = CAST(? AS int), migration_conflict = ? WHERE id = ? AND status = 'ready' " +
            "AND (behind_by IS DISTINCT FROM CAST(? AS int) OR migration_conflict <> ?)",
        behindBy, migrationConflict, id, behindBy, migrationConflict,
    ) == 1

    fun setNotice(id: UUID, notice: String?) = db.update("UPDATE releases SET notice = ? WHERE id = ?", notice, id)

    /** Claims the "ready to release" announcement of the current ready period; true for exactly one caller. */
    fun claimReadyAnnouncement(id: UUID): Boolean =
        db.update("UPDATE releases SET ready_announced = true WHERE id = ? AND status = 'ready' AND NOT ready_announced", id) == 1

    /**
     * `ready` → `released` after the merge: true for exactly one caller, who then tags the merge commit and closes the
     * issues and deletes the branch ([cleanupPending] until [finishCleanup]). [by] is null when the pull request was
     * merged on GitHub. [tagName]: the tag to create (state `pending`), null for none; [githubReleaseMode]: `agern`
     * (state `pending`) or `workflow`, null or `off` for none (docs/ARCHITECTURE.md §6 "Tag and GitHub release").
     */
    fun markReleased(
        id: UUID, method: String?, sha: String?, by: UUID?, automatic: Boolean = false,
        tagName: String? = null, githubReleaseMode: String? = null,
    ): Boolean {
        val mode = githubReleaseMode?.takeIf { tagName != null && it in setOf(GitHubReleaseMode.AGERN, GitHubReleaseMode.WORKFLOW) }
        return db.update(
            """UPDATE releases SET status = 'released', released_at = now(), ended_at = now(), released_by = CAST(? AS uuid),
               released_automatically = ?,
               merge_method = COALESCE(CAST(? AS text), merge_method), merge_sha = ?, merge_state = 'clean', notice = NULL, cleanup_pending = true,
               behind_by = NULL, migration_conflict = false, approved_by = NULL, approved_at = NULL, approved_key = NULL,
               tag_name = ?, tag_state = CASE WHEN CAST(? AS text) IS NULL THEN NULL ELSE 'pending' END, tag_sha = NULL, tag_detail = NULL,
               github_release_mode = ?, github_release_state = CASE WHEN CAST(? AS text) = 'agern' THEN 'pending' END,
               github_release_url = NULL, github_release_detail = NULL
               WHERE id = ? AND status = 'ready'""",
            by, automatic, method, sha, tagName, tagName, mode, mode, id,
        ) == 1
    }

    /** The merge commit read afterwards from GitHub, when the merge did not report it. */
    fun setMergeShaIfMissing(id: UUID, sha: String) = db.update("UPDATE releases SET merge_sha = ? WHERE id = ? AND merge_sha IS NULL", sha, id)

    /** Records the tag's [state] (docs/ARCHITECTURE.md §6 "Tag and GitHub release"); [detail] is capped at 500 characters. */
    fun setTag(id: UUID, state: String, sha: String?, detail: String?) = db.update(
        "UPDATE releases SET tag_state = ?, tag_sha = ?, tag_detail = ? WHERE id = ? AND tag_name IS NOT NULL",
        state, sha, detail?.take(500), id,
    )

    /** Records the GitHub release's [state] and page ([url], only `https://`); [detail] is capped at 500 characters. */
    fun setGitHubRelease(id: UUID, state: String, url: String?, detail: String?) = db.update(
        "UPDATE releases SET github_release_state = ?, github_release_url = ?, github_release_detail = ? WHERE id = ? AND github_release_mode = 'agern'",
        state, url?.takeIf { it.startsWith("https://") }, detail?.take(500), id,
    )

    /** Ids of released releases whose tag or GitHub release is still `pending` (a restart in between). */
    fun tagPending(): List<UUID> = db.query(
        "SELECT id FROM releases WHERE status = 'released' AND (tag_state = 'pending' OR github_release_state = 'pending')",
    ) { it.uuid("id") }

    fun finishCleanup(id: UUID, notice: String?) =
        db.update("UPDATE releases SET cleanup_pending = false, notice = ? WHERE id = ?", notice, id)

    /** Ids of `ready` releases (re-checked after a restart). */
    fun readyIds(): List<UUID> = db.query("SELECT id FROM releases WHERE status = 'ready'") { it.uuid("id") }

    /**
     * Ids of the `ready` releases the periodic re-evaluation looks at: every automatic one (it may become green), manual
     * ones whose checks are pending (so the release page shows when they finish), and every other one with a pull
     * request (reconciled only: it may have been merged or closed on GitHub). For a release of several repositories,
     * the checks and pull requests of its member repositories count too.
     */
    fun periodicIds(): List<UUID> = db.query(
        "SELECT id FROM releases r WHERE status = 'ready' AND (release_mode = 'automatic' OR approved_at IS NOT NULL " +
            "OR checks_state IN ('pending', 'awaiting') " +
            "OR pr_number IS NOT NULL OR EXISTS (SELECT 1 FROM release_repos rr WHERE rr.release_id = r.id AND rr.merged_at IS NULL " +
            "AND (rr.pr_number IS NOT NULL OR rr.checks_state IN ('pending', 'awaiting')))) ORDER BY ready_at, id",
    ) { it.uuid("id") }

    /** Ids of released releases whose clean-up did not finish (a restart in between). */
    fun cleanupPending(): List<UUID> =
        db.query("SELECT id FROM releases WHERE status = 'released' AND cleanup_pending") { it.uuid("id") }

    /**
     * Sets the state, note, run link and retry mode of one issue of a release. [retryMode] (`continue` or `step`, for a
     * `waiting` issue retried from [runId]) is cleared by every other change.
     */
    fun setIssue(releaseId: UUID, number: Int, state: String, note: String?, runId: UUID?, retryMode: String? = null) = db.update(
        "UPDATE release_issues SET state = ?, note = ?, run_id = ?, retry_mode = ? WHERE release_id = ? AND issue_number = ?",
        state, note, runId, retryMode, releaseId, number,
    )

    /** Sets state and note of the issues of [releaseId] that are in [from]; returns how many changed. */
    fun setIssuesInState(releaseId: UUID, from: String, state: String, note: String?) = db.update(
        "UPDATE release_issues SET state = ?, note = ?, retry_mode = NULL WHERE release_id = ? AND state = ?", state, note, releaseId, from,
    )

    /** The release issue linked to [runId] (its latest release run), if any. */
    fun issueByRun(runId: UUID): ReleaseIssueRef? = db.queryOne(
        "SELECT release_id, issue_number, state, run_id, pull FROM release_issues WHERE run_id = ?", runId,
    ) { ReleaseIssueRef(it.uuid("release_id"), it.getInt("issue_number"), it.getString("state"), it.uuidOrNull("run_id"), it.getBoolean("pull")) }

    /** Every release issue that is `running` (for recovery after a restart). */
    fun runningIssues(): List<ReleaseIssueRef> = db.query(
        "SELECT release_id, issue_number, state, run_id, pull FROM release_issues WHERE state = 'running'",
    ) { ReleaseIssueRef(it.uuid("release_id"), it.getInt("issue_number"), it.getString("state"), it.uuidOrNull("run_id"), it.getBoolean("pull")) }

    /** Ids of all `building` releases. */
    fun building(): List<UUID> = db.query("SELECT id FROM releases WHERE status = 'building'") { it.uuid("id") }

    /** Ids of paused releases whose automatic resume is due at [now]. */
    fun dueForResume(now: Instant): List<UUID> =
        db.query("SELECT id FROM releases WHERE status = 'paused' AND resume_at IS NOT NULL AND resume_at <= ?", now) { it.uuid("id") }

    // ---------------------------------------------------------------- scheduled start (§6 "Scheduled start")
    // Every state change is conditional on the expected status and reports whether it applied.

    private val bump = "updated_at = GREATEST(now(), date_trunc('milliseconds', updated_at) + interval '1 millisecond')"

    /** `planning` → `scheduled` with [ownerId] as owner; clears an earlier start failure. */
    fun schedule(id: UUID, ownerId: UUID, at: Instant): Boolean = db.update(
        """UPDATE releases SET status = ?, owner_id = ?, scheduled_at = ?, waiting_for = NULL,
           start_failed_at = NULL, start_failed_owner = NULL, start_failed_reason = NULL, $bump
           WHERE id = ? AND status = ?""",
        ReleaseStatus.SCHEDULED, ownerId, at, id, ReleaseStatus.PLANNING,
    ) > 0

    /** A new time for a `scheduled` release; the owner stays. */
    fun reschedule(id: UUID, at: Instant): Boolean = db.update(
        "UPDATE releases SET scheduled_at = ?, waiting_for = NULL, $bump WHERE id = ? AND status = ?",
        at, id, ReleaseStatus.SCHEDULED,
    ) > 0

    /** `scheduled` → `planning`; the owner, time and waiting are cleared, an earlier start failure is kept. */
    fun unschedule(id: UUID): Boolean = db.update(
        "UPDATE releases SET status = ?, owner_id = NULL, scheduled_at = NULL, waiting_for = NULL, $bump WHERE id = ? AND status = ?",
        ReleaseStatus.PLANNING, id, ReleaseStatus.SCHEDULED,
    ) > 0

    /** Scheduled releases whose time has come, oldest first. */
    fun due(now: Instant): List<ReleaseRecord> = withIssues(
        db.query(
            "$select WHERE r.status = ? AND r.scheduled_at <= ? ORDER BY r.scheduled_at, r.created_at, r.id",
            ReleaseStatus.SCHEDULED, now, map = ::mapRow,
        ),
    )

    /** Sets or clears what a `scheduled` release waits behind; true only if the value changed. */
    fun setWaitingFor(id: UUID, otherId: UUID?): Boolean = db.update(
        "UPDATE releases SET waiting_for = CAST(? AS uuid) WHERE id = ? AND status = ? AND waiting_for IS DISTINCT FROM CAST(? AS uuid)",
        otherId, id, ReleaseStatus.SCHEDULED, otherId,
    ) > 0

    /** `scheduled` → `planning`, recording why the scheduled start did not happen. */
    fun failStart(id: UUID, at: Instant, ownerId: UUID?, reason: String): Boolean = db.update(
        """UPDATE releases SET status = ?, owner_id = NULL, scheduled_at = NULL, waiting_for = NULL,
           start_failed_at = ?, start_failed_owner = ?, start_failed_reason = ?, $bump
           WHERE id = ? AND status = ?""",
        ReleaseStatus.PLANNING, at, ownerId, reason, id, ReleaseStatus.SCHEDULED,
    ) > 0

    /** `scheduled` → `building`, keeping the owner. For [dk.egernet.factory.ReleaseStarter]s and tests. */
    fun markBuilding(id: UUID): Boolean = db.update(
        "UPDATE releases SET status = ?, scheduled_at = NULL, waiting_for = NULL, $bump WHERE id = ? AND status = ?",
        ReleaseStatus.BUILDING, id, ReleaseStatus.SCHEDULED,
    ) > 0

    /** Release id and name per assigned issue number of [repo]. */
    fun releaseByIssue(repo: String): Map<Int, Pair<UUID, String>> = db.query(
        "SELECT ri.issue_number, r.id, r.name FROM release_issues ri JOIN releases r ON r.id = ri.release_id WHERE ri.repo = ? AND NOT ri.pull", repo,
    ) { it.getInt("issue_number") to (it.uuid("id") to it.getString("name")) }.toMap()

    /**
     * Marks the release as changed; `updated_at` strictly increases at millisecond resolution (as `RunStore.touch`),
     * so clients can order the versions they receive.
     */
    fun touch(id: UUID) = db.update(
        "UPDATE releases SET updated_at = GREATEST(now(), date_trunc('milliseconds', updated_at) + interval '1 millisecond') WHERE id = ?", id,
    )

    private fun lock(c: Connection, repo: String) {
        c.prepare("SELECT pg_advisory_xact_lock(hashtext(?))", arrayOf<Any?>("releases:$repo")).use { it.executeQuery().close() }
    }

    private data class Meta(val status: String, val ownerId: UUID?, val ownerUsername: String?, val name: String)

    private fun meta(c: Connection, id: UUID): Meta? = c.prepare(
        "SELECT r.status, r.owner_id, o.username, r.name FROM releases r LEFT JOIN users o ON o.id = r.owner_id WHERE r.id = ?", arrayOf<Any?>(id),
    ).use { ps -> ps.executeQuery().use { rs -> if (rs.next()) Meta(rs.getString(1), rs.uuidOrNull("owner_id"), rs.getString(3), rs.getString(4)) else null } }

    private data class Current(val releaseId: UUID, val state: String, val runId: UUID?)

    private fun currentRelease(c: Connection, repo: String, number: Int): Current? =
        c.prepare("SELECT release_id, state, run_id FROM release_issues WHERE repo = ? AND issue_number = ?", arrayOf<Any?>(repo, number)).use { ps ->
            ps.executeQuery().use { rs -> if (rs.next()) Current(rs.uuid("release_id"), rs.getString("state"), rs.uuidOrNull("run_id")) else null }
        }

    /** Checks that [actor] may take issue #[number] (in [state]) out of a release described by [m]. */
    private fun checkLeave(m: Meta, actor: ReleaseActor, number: Int, state: String) {
        if (m.status in ReleaseStatus.PLANNED) return
        if (m.status == ReleaseStatus.RELEASED) throw releasedNotEditable(m.name)
        if (m.ownerId != actor.id && !actor.isAdmin) throw releaseForbidden(m.ownerUsername, adminAllowed = true)
        if (m.status != ReleaseStatus.CANCELLED && state !in LEAVABLE) {
            throw conflict("Issue #$number is $state in a started release and cannot be taken out", "release_issue_started")
        }
    }

    /**
     * Puts [issues] into [releaseId], appended in the given order; issues in another release are moved, issues already
     * in this one keep their position. Returns the ids of all releases that changed, with the issues that left each
     * (`moved[from]`), so callers can describe the move. The rules of started releases are checked for the target and
     * every source in the same transaction: all or nothing.
     */
    fun assign(repo: String, releaseId: UUID, issues: List<IssueToAssign>, actor: ReleaseActor): AssignResult = db.tx { c ->
        lock(c, repo)
        val target = meta(c, releaseId) ?: throw dk.egernet.factory.notFound("Release not found")
        when (target.status) {
            ReleaseStatus.CANCELLED -> throw conflict("The release is cancelled; no issues can be added", "release_closed")
            ReleaseStatus.RELEASED -> throw releasedNotEditable(target.name)
            in ReleaseStatus.ACTIVE, ReleaseStatus.READY ->
                if (target.ownerId != actor.id) throw releaseForbidden(target.ownerUsername, adminAllowed = false)
        }
        val changed = linkedSetOf<UUID>()
        val movedFrom = linkedMapOf<UUID, MutableList<Int>>()
        val added = mutableListOf<Int>()
        val leftRuns = mutableListOf<UUID>()
        var next = c.prepare("SELECT COALESCE(max(position) + 1, 0) FROM release_issues WHERE release_id = ?", arrayOf<Any?>(releaseId))
            .use { ps -> ps.executeQuery().use { rs -> rs.next(); rs.getInt(1) } }
        for (i in issues) {
            val current = currentRelease(c, repo, i.number)
            if (current?.releaseId == releaseId) continue
            if (current != null) {
                checkLeave(meta(c, current.releaseId)!!, actor, i.number, current.state)
                c.prepare("DELETE FROM release_issues WHERE repo = ? AND issue_number = ?", arrayOf<Any?>(repo, i.number)).use { it.executeUpdate() }
                changed += current.releaseId
                movedFrom.getOrPut(current.releaseId) { mutableListOf() } += i.number
                current.runId?.let { leftRuns += it }
            }
            c.prepare(
                """INSERT INTO release_issues(release_id, repo, issue_number, position, issue_title, issue_kind, added_by, pull)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                arrayOf<Any?>(releaseId, repo, i.number, next++, i.title.take(500), i.kind, actor.id, i.pull),
            ).use { it.executeUpdate() }
            added += i.number
        }
        if (added.isNotEmpty()) changed += releaseId
        // A ready release builds again for its new issues (needs the project's building slot; all or nothing).
        if (added.isNotEmpty() && target.status == ReleaseStatus.READY) {
            requireSlot(c, repo, releaseId)
            c.prepare(
                "UPDATE releases SET status = 'building', ready_at = NULL, behind_by = NULL, migration_conflict = false WHERE id = ? AND status = 'ready'",
                arrayOf<Any?>(releaseId),
            ).use { it.executeUpdate() }
        }
        AssignResult(changed.toList(), added, movedFrom, leftRuns)
    }

    /** [leftRuns]: the release runs linked to issues that left a release (callers cancel those still active). */
    data class AssignResult(val changed: List<UUID>, val added: List<Int>, val movedFrom: Map<UUID, List<Int>>, val leftRuns: List<UUID> = emptyList())

    /** What [unassign] did: the releases that changed and the release runs of the issues taken out. */
    data class UnassignResult(val changed: List<UUID>, val leftRuns: List<UUID>)

    /** Takes [numbers] out of whatever release they are in (all or nothing, checking the rules of started releases). */
    fun unassign(repo: String, numbers: List<Int>, actor: ReleaseActor): UnassignResult = db.tx { c ->
        lock(c, repo)
        val changed = linkedSetOf<UUID>()
        val leftRuns = mutableListOf<UUID>()
        for (n in numbers) {
            val current = currentRelease(c, repo, n) ?: continue
            checkLeave(meta(c, current.releaseId)!!, actor, n, current.state)
            c.prepare("DELETE FROM release_issues WHERE repo = ? AND issue_number = ?", arrayOf<Any?>(repo, n)).use { it.executeUpdate() }
            changed += current.releaseId
            current.runId?.let { leftRuns += it }
        }
        UnassignResult(changed.toList(), leftRuns)
    }

    /**
     * Sets the complete order of the release's issues. [numbers] must be exactly its current issues, each once;
     * otherwise nothing changes and 409 `release_issues_changed` is thrown. In a building or paused release only its
     * owner may reorder, and only among waiting issues: every other issue keeps its index (409 `release_issue_started`).
     */
    fun reorder(repo: String, releaseId: UUID, numbers: List<Int>, actor: ReleaseActor) = db.tx { c ->
        lock(c, repo)
        val m = meta(c, releaseId) ?: throw dk.egernet.factory.notFound("Release not found")
        if (m.status == ReleaseStatus.CANCELLED) throw conflict("The release is cancelled", "release_closed")
        if (m.status == ReleaseStatus.RELEASED) throw releasedNotEditable(m.name)
        val started = m.status in ReleaseStatus.ACTIVE || m.status == ReleaseStatus.READY
        if (started && m.ownerId != actor.id) throw releaseForbidden(m.ownerUsername, adminAllowed = false)
        val current = c.prepare(
            "SELECT issue_number, state FROM release_issues WHERE release_id = ? ORDER BY position, added_at", arrayOf<Any?>(releaseId),
        ).use { ps ->
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getInt(1) to rs.getString(2)) } }
        }
        val currentNumbers = current.map { it.first }
        if (numbers.size != current.size || numbers.toSet() != currentNumbers.toSet() || numbers.toSet().size != numbers.size) {
            throw conflict("The release's issues changed in the meantime; reload and try again.", "release_issues_changed")
        }
        if (started) {
            current.forEachIndexed { i, (n, state) ->
                if (state != ReleaseIssueState.WAITING && numbers[i] != n) {
                    throw conflict("Issue #$n is $state; only waiting issues can be reordered", "release_issue_started")
                }
            }
        }
        numbers.forEachIndexed { pos, n ->
            c.prepare("UPDATE release_issues SET position = ? WHERE release_id = ? AND issue_number = ?", arrayOf<Any?>(pos, releaseId, n))
                .use { it.executeUpdate() }
        }
    }

    private companion object {
        /** Issue states that may leave a building or paused release. */
        val LEAVABLE = setOf(ReleaseIssueState.WAITING, ReleaseIssueState.HELD, ReleaseIssueState.SKIPPED)

        /** SQL: release `r` occupies a building slot (docs/ARCHITECTURE.md §6 "Building slots"); see [PauseReason.HELD]. */
        val OCCUPYING_SQL = "r.status = 'building' OR (r.status = 'paused' AND COALESCE(r.pause_reason, '') NOT IN ('manual', 'credentials'))"
    }
}
