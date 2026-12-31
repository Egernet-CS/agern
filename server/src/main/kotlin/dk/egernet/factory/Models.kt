package dk.egernet.factory

import dk.egernet.factory.db.iso
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

@OptIn(ExperimentalSerializationApi::class)
val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

/** Thrown anywhere in request handling; rendered as `{ error: { code, message } }`. */
class ApiException(
    val status: HttpStatusCode, val code: String, override val message: String,
    /** Only for `locked` / `too_many_attempts`: when the lock ends (ISO-8601). */
    val lockedUntil: String? = null,
) : RuntimeException(message)

fun badRequest(msg: String) = ApiException(HttpStatusCode.BadRequest, "bad_request", msg)
fun unauthorized(msg: String = "Not logged in") = ApiException(HttpStatusCode.Unauthorized, "unauthorized", msg)
fun forbidden(msg: String) = ApiException(HttpStatusCode.Forbidden, "forbidden", msg)
/** The caller must prove the second factor again (`POST /api/auth/step-up`), then may repeat the request. */
fun stepUpRequired() = ApiException(HttpStatusCode.Forbidden, "step_up_required", "Confirm with your second factor first")
/** The request carries no valid proof of a known computer (docs/ARCHITECTURE.md §4 "Known computers"). */
fun unknownDevice() = ApiException(HttpStatusCode.Forbidden, "unknown_device", "Agern does not know this computer. Type the 6-digit code from your authenticator app.")
fun notFound(msg: String) = ApiException(HttpStatusCode.NotFound, "not_found", msg)
fun conflict(msg: String, code: String = "conflict") = ApiException(HttpStatusCode.Conflict, code, msg)
fun locked(msg: String, until: java.time.Instant? = null) =
    ApiException(HttpStatusCode.Locked, "locked", msg, until?.iso())
fun tooManyAttempts(msg: String, until: java.time.Instant) =
    ApiException(HttpStatusCode.TooManyRequests, "too_many_attempts", msg, until.iso())
fun unprocessable(msg: String, code: String = "unprocessable") = ApiException(HttpStatusCode.UnprocessableEntity, code, msg)

@Serializable data class ErrorBody(val error: ErrorDetail)
@Serializable
data class ErrorDetail(
    val code: String, val message: String,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER) val lockedUntil: String? = null,
)

@Serializable
data class UserDto(
    val id: String, val username: String, val displayName: String, val isAdmin: Boolean,
    val githubLogin: String?, val hasGithubToken: Boolean,
    val hasClaudeCredential: Boolean, val claudeCredentialKind: String?,
    val twoFactorEnabled: Boolean,
    /** Set while the second factor is locked after too many wrong codes. */
    val twoFactorLockedUntil: String?,
    /** `classic` (ghp_…) or `fine_grained` (github_pat_…); null without a token or when unknown. */
    val githubTokenKind: String?,
    /** Classic tokens: granted OAuth scopes, e.g. `["read:org","repo"]`; null without a token or for fine-grained tokens. */
    val githubTokenScopes: List<String>?,
    /** The image provider id and model (docs/ARCHITECTURE.md §6 "Generated images"); null without a stored key. Never the key. */
    val imageProvider: String? = null,
    val imageModel: String? = null,
    /** An admin closed the account. */
    val disabled: Boolean = false,
    /** The login provider says the account does not exist any more. */
    val missing: Boolean = false,
)

/** One of the caller's web sessions (docs/ARCHITECTURE.md §4 "Sessions"); [current]: the one that asks. */
@Serializable
data class BlockedDataDto(
    val runs: Int, val releases: Int, val files: Int, val tokens: Int, val deployKey: Boolean, val deployApproval: Boolean, val settings: Boolean,
)

/** A name that now belongs to another repository (docs/ARCHITECTURE.md §4 "Repository identity"), for the Admin page. */
@Serializable
data class BlockedRepositoryDto(val name: String, val knownId: Long?, val newId: Long, val since: String, val data: BlockedDataDto)

/** `POST /api/admin/repositories/{name}`; [decision]: `same` or `different`. */
@Serializable
data class RepositoryDecisionRequest(val githubId: Long, val decision: String)

@Serializable
data class WebSessionDto(
    val id: String, val createdAt: String, val lastUsedAt: String, val expiresAt: String,
    val remote: String?, val userAgent: String?, val current: Boolean,
)

/** One of the caller's known computers (docs/ARCHITECTURE.md §4 "Known computers"). */
@Serializable
data class KnownDeviceDto(
    val id: String, val createdAt: String, val lastUsedAt: String, val expiresAt: String,
    val remote: String?, val userAgent: String?, val current: Boolean,
)

/** What a browser needs to sign its requests: its [session], the server's [time] (ms) and whether its key is [known]. */
@Serializable
data class DeviceStateDto(val session: String, val time: Long, val known: Boolean)

/** One row of the audit log (docs/ARCHITECTURE.md §4 "Audit log"). [detail] may hold text from outside: show it as plain text. */
@Serializable
data class AuditEntryDto(
    val id: Long, val at: String, val event: String, val username: String?, val detail: String?, val remote: String?, val sessionId: String?,
)

@Serializable
data class LoginStepDto(
    val next: String,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER) val secret: String? = null,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER) val otpauthUri: String? = null,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER) val user: UserDto? = null,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER) val recoveryCodes: List<String>? = null,
)

@Serializable
data class ProjectDto(
    val name: String, val fullName: String, val description: String?, val private: Boolean,
    val defaultBranch: String, val language: String?, val openIssues: Int, val pushedAt: String?,
    val htmlUrl: String, val activeAgents: Int, val activeRuns: Int,
    /** `/api/projects/<repo>/icon?v=<version>`, or null without an icon (docs/ARCHITECTURE.md §8 "Project icons"). */
    val iconUrl: String? = null,
    /** The workspace definition (docs/ARCHITECTURE.md §5 "Workspace projects"); filled by `GET /api/projects/{repo}` only. */
    val workspace: WorkspaceDto? = null,
    /** The project's settings (docs/ARCHITECTURE.md §6 "Merge policy"); defaults without a stored row. */
    val settings: ProjectSettingsDto = ProjectSettingsDto(),
)

/**
 * `POST /api/projects` (docs/ARCHITECTURE.md §8 "New project"): creates a repository in the organization with the
 * caller's own GitHub token. [visibility] is `private` (default), `internal` or `public`; [readme], [gitignore] and
 * [license] apply without a [template] only.
 */
@Serializable
data class CreateProjectReq(
    val name: String,
    val description: String? = null,
    val visibility: String = "private",
    val readme: Boolean = true,
    val gitignore: String? = null,
    val license: String? = null,
    val template: String? = null,
)

/** A template repository of the organization the caller can read. */
@Serializable data class ProjectTemplateDto(val name: String, val description: String?, val private: Boolean)

/** One license of GitHub's list: [key] goes into [CreateProjectReq.license]. */
@Serializable data class LicenseDto(val key: String, val name: String)

/**
 * `GET /api/project-options`: what the "New project" dialog offers. [existingNames]: every repository of the organization
 * the caller's token lists (archived included), to refuse a taken name before submitting.
 */
@Serializable
data class NewProjectOptionsDto(
    val org: String,
    val visibilities: List<String>,
    val gitignoreTemplates: List<String>,
    val licenses: List<LicenseDto>,
    val templates: List<ProjectTemplateDto>,
    val existingNames: List<String>,
)

/**
 * Per-project settings set by an admin (docs/ARCHITECTURE.md §6 "Merge policy", "Base branch"): the [MergePolicy] and,
 * used only with [MergePolicy.GITHUB], the GitHub logins and team slugs requested as reviewers on a run's pull request;
 * and the [baseBranch] new single runs start from and merge into.
 */
@Serializable
data class ProjectSettingsDto(
    val mergePolicy: String = MergePolicy.AUTOMATIC,
    val reviewers: List<String> = emptyList(),
    val teamReviewers: List<String> = emptyList(),
    /** The base branch of new single runs; null = the repository's default branch. */
    val baseBranch: String? = null,
    /** Tag the merge commit when a release is released (docs/ARCHITECTURE.md §6 "Tag and GitHub release"). */
    val releaseTag: Boolean = true,
    /** The tag's name; `{name}` is replaced by the release's name. */
    val releaseTagPattern: String = DEFAULT_TAG_PATTERN,
    /** [GitHubReleaseMode]: who creates the GitHub release for the tag. */
    val githubRelease: String = GitHubReleaseMode.OFF,
    /**
     * Failed checks that look like cancellations, timeouts or infrastructure trouble are re-run once per head commit before
     * the run needs a human (docs/ARCHITECTURE.md §6 "Checks before a merge", "Automatic re-run").
     */
    val rerunChecks: Boolean = true,
    /**
     * How many releases of the project may occupy a building slot at once (docs/ARCHITECTURE.md §6 "Building slots"),
     * [MIN_BUILDING_RELEASES] to [MAX_BUILDING_RELEASES].
     */
    val maxBuildingReleases: Int = DEFAULT_BUILDING_RELEASES,
) {
    companion object {
        const val DEFAULT_TAG_PATTERN = "v{name}"
        const val DEFAULT_BUILDING_RELEASES = 1
        const val MIN_BUILDING_RELEASES = 1
        const val MAX_BUILDING_RELEASES = 10
    }
}

/**
 * `PUT /api/projects/{repo}/settings`, a full replacement. Omitted lists are empty lists; an omitted [baseBranch] clears it;
 * omitted release tag fields get their defaults (tagging on, `v{name}`, no GitHub release); an omitted [rerunChecks] is on;
 * an omitted [maxBuildingReleases] is 1.
 */
@Serializable
data class ProjectSettingsReq(
    val mergePolicy: String? = null, val reviewers: List<String>? = null, val teamReviewers: List<String>? = null,
    val baseBranch: String? = null,
    val releaseTag: Boolean? = null, val releaseTagPattern: String? = null, val githubRelease: String? = null,
    val rerunChecks: Boolean? = null,
    val maxBuildingReleases: Int? = null,
)

/** [ProjectSettingsDto.githubRelease] (docs/ARCHITECTURE.md §6 "Tag and GitHub release"). */
object GitHubReleaseMode {
    /** No GitHub release. */
    const val OFF = "off"
    /** Agern creates it, with notes listing the release's issues. */
    const val AGERN = "agern"
    /** Left to the repository's own workflow that runs on the tag. */
    const val WORKFLOW = "workflow"
    val ALL = setOf(OFF, AGERN, WORKFLOW)
}

/** [ReleaseTagDto.state] and [ReleaseGitHubReleaseDto.state]. */
object ReleaseTagState {
    /** Decided, not done yet (or waiting for the tag). */
    const val PENDING = "pending"
    const val CREATED = "created"
    /** Already there: the tag at the merge commit, or a GitHub release for the tag. */
    const val EXISTED = "existed"
    /** The tag exists at another commit; Agern did not move it (tags only). */
    const val CONFLICT = "conflict"
    const val FAILED = "failed"
}

/**
 * The tag of a released release (docs/ARCHITECTURE.md §6 "Tag and GitHub release"): [state] [ReleaseTagState]; [sha] the
 * commit the tag is at (the merge commit for `created` / `existed`, the other commit for `conflict`); [url] its page on
 * GitHub; [detail] why it failed (GitHub's text, untrusted).
 */
@Serializable data class ReleaseTagDto(val name: String, val state: String, val sha: String? = null, val url: String? = null, val detail: String? = null)

/**
 * The GitHub release of a released release's tag: [mode] `agern` or `workflow`; [state] [ReleaseTagState] (`pending`,
 * `created`, `existed` or `failed`), null for `workflow`; [url] the release's page (only `https://`); [detail] why it failed.
 */
@Serializable data class ReleaseGitHubReleaseDto(val mode: String, val state: String? = null, val url: String? = null, val detail: String? = null)

/** How a project's runs reach the default branch (docs/ARCHITECTURE.md §6 "Merge policy"). */
object MergePolicy {
    /** The approver agent may merge (the default). */
    const val AUTOMATIC = "automatic"
    /** The approver only recommends; every merge waits in `needs_human` for the run owner's approval. */
    const val OWNER_APPROVES = "owner_approves"
    /** Agern never merges: a passing run ends `ready` and the team merges the pull request on GitHub. */
    const val GITHUB = "github"
    val ALL = setOf(AUTOMATIC, OWNER_APPROVES, GITHUB)
}

/**
 * [path]: where the definition comes from, `.agern/workspace.yml` or `.gitmodules` (members derived from the
 * submodules). [contextOnly]: the paths of submodules that are not members (fetched, never a run's target).
 */
@Serializable
data class WorkspaceDto(
    val path: String, val valid: Boolean, val errors: List<String>, val members: List<WorkspaceMemberDto>,
    val contextOnly: List<String> = emptyList(),
    /** Member labels that do not exist in the workspace repository (creating them failed); empty when all exist. */
    val missingLabels: List<String> = emptyList(),
)

/** `POST /api/projects/{repo}/workspace/labels`: the labels created now, and those still missing. */
@Serializable
data class MemberLabelsDto(val created: List<String>, val missing: List<String>)

/**
 * [branch]: the effective base branch, or the declared one (possibly null) for a member the caller cannot read.
 * [submodule]: the member is a git submodule of the workspace repository (Agern bumps its pointer after a merge).
 */
@Serializable
data class WorkspaceMemberDto(
    val directory: String, val repository: String, val branch: String?, val label: String, val accessible: Boolean,
    val submodule: Boolean = false,
)

/** A member whose label an issue carries. */
@Serializable
data class IssueMemberDto(val directory: String, val repository: String)

@Serializable data class LabelDto(val name: String, val color: String)

@Serializable
data class IssueDto(
    val number: Int, val title: String, val state: String, val kind: String,
    val labels: List<LabelDto>, val author: String, val assignees: List<String>, val comments: Int,
    val createdAt: String, val updatedAt: String, val htmlUrl: String,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER) val body: String? = null,
    val activeRunId: String?,
    /** The release the issue is planned in, or null (docs/ARCHITECTURE.md §6 "Releases"). */
    val release: IssueReleaseDto? = null,
    /** Images selected for this issue in a chat (docs/ARCHITECTURE.md §6 "Generated images"). */
    val imageCount: Int = 0,
    /** Workspace projects: the members whose label the issue carries; empty otherwise. */
    val workspaceMembers: List<IssueMemberDto> = emptyList(),
    /** Written by someone who is not a member of the project (docs/ARCHITECTURE.md §6 "Text from outsiders"). */
    val outsideAuthor: Boolean = false,
)

@Serializable data class IssueReleaseDto(val id: String, val name: String)

/**
 * An issue as planned in a release: title and kind as they were when it was assigned, and its build state
 * ([ReleaseIssueState]) with the issue's latest release run and why it is held or skipped.
 */
@Serializable
data class ReleaseIssueDto(
    val number: Int, val title: String, val kind: String,
    val state: String = ReleaseIssueState.WAITING, val runId: String? = null, val note: String? = null,
    /** The pull request of [runId] (into the release branch), if it has one. */
    val prNumber: Int? = null, val prUrl: String? = null,
    /** A waiting issue that was retried with `continue` or `step` from [runId]; null = built from scratch. */
    val retryMode: String? = null,
    /** The member repository and directory its linked run targets; null without a run or for the project repository. */
    val targetRepo: String? = null, val targetDir: String? = null,
    /** The linked run's network wait while the issue is `running` and its run waits for the network. */
    val waiting: RunWaitDto? = null,
    /** From the linked run: whether "Update and merge" can start now, its update rounds and limit, the latest update's summary. */
    val updateAvailable: Boolean = false,
    val updateRounds: Int = 0,
    val maxUpdateRounds: Int = 0,
    val updateSummary: String? = null,
    /** Open blockers of the linked run's structured escalation while it needs a human; null otherwise or without blockers. */
    val openBlockers: Int? = null,
    /** How many screenshots the linked run's reviewers attached; the release page links to them (docs/ARCHITECTURE.md §10). */
    val screenshots: Int = 0,
    /**
     * An external pull request in the order (docs/ARCHITECTURE.md §6 "External pull requests"): [number] and [title] are
     * the pull request's, and [runId] is its latest review run of the release.
     */
    val pull: Boolean = false,
)

/** The checks of an external pull request's head commit: [state] `passed`, `failed`, `pending`, `none` or `unknown`. */
@Serializable data class ReleasePullChecksDto(val state: String, val detail: String? = null)

/** The newest review run of an external pull request (release-linked or not), with its run status. */
@Serializable data class ReleasePullReviewDto(val runId: String, val status: String)

/**
 * A pull request against a release's branch that Agern did not open (docs/ARCHITECTURE.md §6 "External pull requests").
 * Title, author, head ref and check detail are untrusted text from GitHub. [url] is null unless `https://`. [headRepo]:
 * the fork's `owner/name`, null for the same repository or a deleted fork. [state]: `open`, `merged` or `closed`.
 * [ordered]: an item of this release's order. [reviewBlocked]: why "Review" cannot start a review run now (null when it
 * can, or the pull request is not open).
 */
@Serializable
data class ReleasePullDto(
    val repo: String, val number: Int, val title: String, val url: String?, val author: String, val headRef: String,
    val fork: Boolean, val headRepo: String?, val draft: Boolean, val state: String,
    val checks: ReleasePullChecksDto? = null, val review: ReleasePullReviewDto? = null,
    val ordered: Boolean = false, val reviewBlocked: String? = null,
)

/**
 * The latest run that brings a release up to date (docs/ARCHITECTURE.md §6 "Bringing a release up to date").
 * [state]: [ReleaseSyncState]. [pushedSha]: the merge it pushed to `release/<name>` (last push), if any. [error]: why it
 * failed or was cancelled.
 */
@Serializable data class ReleaseSyncDto(
    val runId: String, val state: String, val by: OwnerDto, val startedAt: String, val endedAt: String? = null,
    val pushedSha: String? = null, val error: String? = null,
)

/** [ReleaseSyncDto.state]. */
object ReleaseSyncState {
    /** The sync run is queued, building or reviewing. */
    const val RUNNING = "running"
    /** It ended `merged` (pushed and reviewed, or already up to date). */
    const val DONE = "done"
    /** It failed or was cancelled before anything was pushed. */
    const val FAILED = "failed"
    /** It failed or was cancelled after it pushed: the merge is on the release branch but its review did not pass. */
    const val UNREVIEWED = "unreviewed"
}

/**
 * Why a release is paused; [resumeAt] is set for an automatic resume (after a usage limit, or the next try for reason
 * `network`). [since] and [attempt]: the start of the current network streak and its failed starts (reason `network`).
 */
/**
 * `POST /api/internal/upgrade`: what the upgrade service reports (docs/ARCHITECTURE.md §9 "Automatic upgrades"). [event]:
 * `available`, `none`, `installing` or `failed`; [version] required but for `none`; [message] only for `failed`.
 */
@Serializable data class UpgradeReportReq(
    val event: String? = null, val version: String? = null, val channel: String? = null, val message: String? = null,
)

/** A release paused for an upgrade. */
@Serializable data class UpgradeReleaseRefDto(val id: String, val repo: String, val name: String)

/** The last failed upgrade; [at] ISO. */
@Serializable data class UpgradeFailureDto(val version: String, val message: String, val at: String)

/**
 * `GET /api/internal/upgrade` and `GET /api/admin/upgrade`. [state]: `installing`, `available`, `none` or `unknown`;
 * [waitingFor] only in `available`. Instants ISO.
 */
@Serializable data class UpgradeStatusDto(
    val runningVersion: String,
    val state: String,
    val availableVersion: String? = null,
    val channel: String? = null,
    val checkedAt: String? = null,
    val waitingFor: String? = null,
    val activeRuns: Int,
    val busyAgents: Int,
    val pausedReleases: List<UpgradeReleaseRefDto> = emptyList(),
    val installingVersion: String? = null,
    val installingSince: String? = null,
    val failure: UpgradeFailureDto? = null,
)

@Serializable data class ReleasePauseDto(
    val reason: String, val note: String?, val resumeAt: String?, val since: String? = null, val attempt: Int? = null,
)

/**
 * A run that lost the network and waits before trying again (docs/ARCHITECTURE.md §6 "Transient failures"); ISO instants.
 * [attempt]: failed attempts of the current streak so far (≥ 1); [detail]: what failed.
 */
@Serializable
data class RunWaitDto(val reason: String, val since: String, val nextAttemptAt: String, val attempt: Int, val detail: String)

@Serializable
data class ReleaseDto(
    val id: String, val repo: String, val name: String, val description: String, val status: String,
    val createdBy: OwnerDto, val createdAt: String, val updatedAt: String,
    /** In build order. */
    val issues: List<ReleaseIssueDto>,
    /** Who scheduled or started the release (its runs use this user's credentials); null while it is planned. */
    val owner: OwnerDto? = null,
    /** `release/<name>` once started. */
    val branch: String? = null,
    val startedAt: String? = null,
    val endedAt: String? = null,
    /** Set while the release is `paused`. */
    val pause: ReleasePauseDto? = null,
    /** ISO instant of the scheduled start; non-null exactly while `scheduled`. */
    val scheduledAt: String? = null,
    /** The release this one waits behind (only while `scheduled` and due). */
    val waitingFor: IssueReleaseDto? = null,
    /** The last scheduled start that did not happen; kept until the release is scheduled again. */
    val startFailure: ReleaseStartFailureDto? = null,
    /** The release pull request (`release/<name>` → [targetBranch]); opened when the release is ready and complete. */
    val prNumber: Int? = null,
    val prUrl: String? = null,
    /** The default branch the release pull request merges into; null until it is known. */
    val targetBranch: String? = null,
    /** `unknown`, `clean` or `conflict`: whether the release pull request merges cleanly, as last checked. */
    val mergeState: String = ReleaseMergeState.UNKNOWN,
    /** `rebase`, `merge` or `unavailable` (only squash merges allowed): how approval will merge, or how it merged. */
    val mergeMethod: String? = null,
    /** The last problem to show on the release page (opening or merging the pull request, closing issues). */
    val notice: String? = null,
    val readyAt: String? = null,
    val releasedAt: String? = null,
    /** Who approved the release (for an automatic release: its owner); null when merged on GitHub outside Agern. */
    val releasedBy: OwnerDto? = null,
    /** The default branch's commit after the release merge. */
    val mergeCommit: String? = null,
    /** [ReleaseMode]: `manual` (waits for the owner's approval) or `automatic` (Agern merges it once it is green). */
    val mode: String = ReleaseMode.MANUAL,
    /** True when Agern merged it by itself (automatic mode); [releasedBy] is then the owner. */
    val releasedAutomatically: Boolean = false,
    /** The checks on the release pull request's head commit, as last read; null until a pull request exists. */
    val checks: ReleaseChecksDto? = null,
    /**
     * Every repository of a release that spans several (docs/ARCHITECTURE.md §6 "Several repositories"): the member
     * repositories in merge order (untouched ones last), then the project repository. Empty for every other release.
     */
    val repositories: List<ReleaseRepoDto> = emptyList(),
    /** Commits on [targetBranch] that are not on `release/<name>`, as last compared; null = not known. */
    val behindBy: Int? = null,
    /** The last evaluation found database migrations of `release/<name>` that collide with [targetBranch]'s. */
    val migrationConflict: Boolean = false,
    /**
     * Whether "Bring up to date" is offered: `ready`, a single repository, a branch, and a conflict, a branch behind its
     * target or a migration conflict (docs/ARCHITECTURE.md §6 "Bringing a release up to date").
     */
    val syncNeeded: Boolean = false,
    /** The release's latest run that brought it up to date (kind `sync`), or null. */
    val sync: ReleaseSyncDto? = null,
    /** The project's current [MergePolicy], so the release page can explain why it cannot be approved or automatic. */
    val mergePolicy: String = MergePolicy.AUTOMATIC,
    /**
     * What the checks and GitHub's rules let a merge do now (docs/ARCHITECTURE.md §6 "Releasing"); null unless the
     * release is `ready`, complete and every unmerged release pull request is open.
     */
    val gate: ReleaseGateDto? = null,
    /** The owner's approval that waits for the checks ("Approved, waiting for checks"); null when there is none. */
    val approval: ReleaseApprovalDto? = null,
    /** The approval history, newest first (at most [ReleaseEventDto.MAX]); empty in lists. */
    val history: List<ReleaseEventDto> = emptyList(),
    /** The tag of the merge commit (docs/ARCHITECTURE.md §6 "Tag and GitHub release"); null when none was decided. */
    val tag: ReleaseTagDto? = null,
    /** The GitHub release for [tag]; null when the mode is `off` or no tag was decided. */
    val githubRelease: ReleaseGitHubReleaseDto? = null,
    /** Neither released nor cancelled: the tag the project's current settings would create; null when tagging is off. */
    val plannedTag: String? = null,
    /**
     * The pull requests against [branch] that Agern did not open, in every repository of the release (docs/ARCHITECTURE.md
     * §6 "External pull requests"): open ones by ascending number, then at most 50 merged and closed ones, newest first.
     */
    val pulls: List<ReleasePullDto> = emptyList(),
    /**
     * What an approval given now covers (docs/ARCHITECTURE.md §6 "What an approval covers"): the head commits and target
     * branches of the open release pull requests, as one opaque value the approval sends back; null when not known.
     */
    val approvalKey: String? = null,
    /** What the current head commits contain that a person must look at; null until they were looked at. */
    val headReview: ReleaseHeadReviewDto? = null,
) {
    /**
     * This release as [canSee] lets a viewer see it: a member repository the viewer cannot read keeps its name and
     * directory, but loses its pull request link, checks and merge commit, and so do the issues built in it.
     */
    fun forViewer(canSee: (String) -> Boolean): ReleaseDto {
        if (repositories.isEmpty()) return this
        val hidden = repositories.filter { it.directory != null && !canSee(it.repo) }.map { it.repo }.toSet()
        if (hidden.isEmpty()) return this
        // A sentence that names a repository the viewer cannot read does not reach them.
        fun names(text: String?) = text != null && hidden.any { text.contains("/$it#") || text.contains("$it#") }
        return copy(
            repositories = repositories.map {
                if (it.repo !in hidden) it else it.copy(accessible = false, prNumber = null, prUrl = null, checks = null, mergeCommit = null)
            },
            issues = issues.map { if (it.targetRepo in hidden) it.copy(prNumber = null, prUrl = null) else it },
            pulls = pulls.filter { it.repo !in hidden },
            headReview = headReview?.let { h ->
                h.copy(
                    protectedPaths = h.protectedPaths.filter { p -> hidden.none { p.startsWith("$it/") } },
                    error = if (names(h.error)) "Something in a repository you cannot read could not be checked." else h.error,
                )
            },
            notice = if (names(notice) || notice != null && hidden.any { notice.contains("`$it/") }) "(about a repository you cannot read)" else notice,
            gate = gate?.let { g -> if (names(g.reason)) g.copy(reason = "Checks have not passed in a repository you cannot read.") else g },
            history = history.map { if (names(it.text)) it.copy(text = "(about a repository you cannot read)") else it },
        )
    }
}

/**
 * One repository of a release that spans several: its `release/<name>` [branch] → [baseBranch], and its release pull
 * request. [directory] is null for the project repository. [state]: `none` (not opened yet), `open` or `merged`.
 * [issues]: the merged issues built in it. [accessible] is false (and the pull request's details null) for a viewer
 * who cannot read the repository.
 */
@Serializable
data class ReleaseRepoDto(
    val repo: String, val directory: String?, val submodule: Boolean, val baseBranch: String?, val branch: String,
    val state: String, val prNumber: Int? = null, val prUrl: String? = null,
    val mergeState: String = ReleaseMergeState.UNKNOWN, val mergeMethod: String? = null, val checks: ReleaseChecksDto? = null,
    val mergedAt: String? = null, val mergeCommit: String? = null,
    val issues: List<Int> = emptyList(), val accessible: Boolean = true,
)

/**
 * [state]: [ReleaseChecksState]; [detail] e.g. "Failed: build, lint"; [sha] the head commit they were read for. [passed]
 * and [total] count the checks (required checks that have not reported included); [items] are the checks that have not
 * passed (at most [RunChecksDto.MAX_ITEMS]); [ruleBlockers] other rules of the target branch the merge would violate.
 * Names, details and URLs come from GitHub and are untrusted; item URLs are only ever `https://`.
 */
@Serializable data class ReleaseChecksDto(
    val state: String, val detail: String?, val sha: String?,
    val passed: Int = 0, val total: Int = 0, val items: List<RunCheckItemDto> = emptyList(), val ruleBlockers: List<String> = emptyList(),
)

/**
 * What one release pull request's checks add up to beyond their state, as stored with them (`checks_info`): the counts,
 * the checks that have not passed and the rule blockers ([ReleaseChecksDto]).
 */
@Serializable data class ReleaseChecksInfo(
    val passed: Int = 0, val total: Int = 0, val items: List<RunCheckItemDto> = emptyList(), val ruleBlockers: List<String> = emptyList(),
)

/**
 * The gate of a ready release (docs/ARCHITECTURE.md §6 "Releasing"): [state] `clear` (nothing would block a merge),
 * `waiting` (checks pending) or `blocked` (failed or unreadable checks, or a rule blocker, in [reason]). [byRules]: GitHub's
 * rules on the target enforce it, so no approval can override it. [passed] / [total] summed over the open pull requests.
 */
@Serializable data class ReleaseGateDto(val state: String, val byRules: Boolean, val passed: Int, val total: Int, val reason: String?)

/** [ReleaseGateDto.state]. */
object ReleaseGateState {
    const val CLEAR = "clear"; const val WAITING = "waiting"; const val BLOCKED = "blocked"
}

/** An approval that waits for the checks: who approved and when (ISO). */
@Serializable data class ReleaseApprovalDto(val by: OwnerDto, val at: String)

/**
 * One entry of a release's approval history: [kind] one of [ReleaseEventKind]; [actor] the username of who did it
 * (null: Agern); [text] what happened (GitHub's messages in it are untrusted text).
 */
@Serializable data class ReleaseEventDto(val at: String, val kind: String, val actor: String?, val text: String) {
    companion object {
        const val MAX = 50
    }
}

object ReleaseEventKind {
    const val APPROVED = "approved"; const val APPROVAL_WITHDRAWN = "approval_withdrawn"; const val CHECKS_FAILED = "checks_failed"
    const val MERGE_REFUSED = "merge_refused"; const val RELEASED = "released"
    const val TAGGED = "tagged"; const val TAG_PROBLEM = "tag_problem"; const val GITHUB_RELEASE = "github_release"
}

@Serializable data class ReleaseStartFailureDto(val at: String, val owner: OwnerDto, val reason: String)

@Serializable data class OwnerDto(val username: String, val displayName: String)

/** A personal MCP token (docs/ARCHITECTURE.md §7 "Personal tokens"); never carries the token or its hash. */
@Serializable
data class McpTokenDto(
    val id: String, val name: String, val repo: String, val owner: OwnerDto, val createdAt: String,
    val lastUsedAt: String?, val expiresAt: String, val expired: Boolean, val mayStartWork: Boolean,
)

/** `expiresInDays`: 1…366, required; nullable only so a missing one gets a clear answer. */
@Serializable data class CreateMcpTokenReq(val name: String, val repo: String, val expiresInDays: Int? = null, val mayStartWork: Boolean = false)

/** The answer to creating a token: the only place [secret] ever appears. */
@Serializable data class CreatedMcpTokenDto(val token: McpTokenDto, val secret: String, val mcpUrl: String, val serverName: String)

@Serializable
data class AgentSessionDto(
    val id: String, val repo: String, val kind: String, val model: String, val status: String,
    val owner: OwnerDto, val title: String?, val runId: String?, val parentSessionId: String?,
    val issueNumber: Int?, val createdAt: String, val updatedAt: String, val endedAt: String?,
    val costUsd: Double?, val numTurns: Int?, val lastActivity: String?,
    /** True while an agent process exists for the session (a chat can be `idle` with or without one). */
    val live: Boolean,
)

/**
 * A reviewer's finding (docs/ARCHITECTURE.md §6 "Verdicts"). [detail] is always set: the free text of the old format,
 * or composed from the structured parts ([problem], [impact], [reproduce], [fix]). [previous]: the 1-based number of
 * the same finding in the role's previous verdict, as the reviewer reported it. [diffAnchor]: `diff-<sha256(file)>`,
 * set by the server for a finding with a [file].
 */
@Serializable
data class FindingDto(
    val severity: String, val file: String?, val detail: String,
    val line: Int? = null, val endLine: Int? = null,
    val problem: String? = null, val impact: String? = null, val reproduce: List<String> = emptyList(), val fix: String? = null,
    val previous: Int? = null, val diffAnchor: String? = null,
)

/** What a structured verdict says besides its summary and findings: stored in `stages.details`. */
@Serializable
data class StageDetailsDto(
    val headline: String? = null, val checked: List<String> = emptyList(),
    val blockers: List<EscalationBlockerDto> = emptyList(), val evidence: List<String> = emptyList(), val notes: List<String> = emptyList(),
)

/** A blocker as the approver wrote it (docs/ARCHITECTURE.md §6 "Escalation blockers"). */
@Serializable
data class EscalationBlockerDto(
    val title: String, val why: String? = null, val resolve: String? = null, val commands: List<String> = emptyList(),
    val decision: Boolean = false,
)

/** [RunBlockerDto.state]. */
object BlockerState {
    const val OPEN = "open"
    const val RESOLVED = "resolved"
    const val CONFIRMED = "confirmed"
}

/** [BlockerCheckDto.state]. */
object BlockerCheckState {
    const val RUNNING = "running"
    const val PASSED = "passed"
    const val FAILED = "failed"
    const val ERROR = "error"
    const val STOPPED = "stopped"
}

/** One command of a blocker check; [output] is the last 4000 characters of the tail the sandbox returned. */
@Serializable
data class BlockerCheckResultDto(
    val command: String, val exitCode: Int? = null, val timedOut: Boolean = false, val durationMs: Long = 0,
    val output: String = "", val truncated: Boolean = false,
)

/** The latest "Run in sandbox" of a blocker. [message]: why it could not run, or was stopped. */
@Serializable
data class BlockerCheckDto(
    val state: String, val by: String, val startedAt: String, val endedAt: String? = null, val message: String? = null,
    val results: List<BlockerCheckResultDto> = emptyList(),
)

/** A blocker of a run's escalation with the owner's progress on it. [note]: the owner's note, or the decision text. */
@Serializable
data class RunBlockerDto(
    val title: String, val why: String? = null, val resolve: String? = null, val commands: List<String> = emptyList(),
    val decision: Boolean = false,
    val state: String = BlockerState.OPEN, val note: String? = null, val by: String? = null, val at: String? = null,
    val check: BlockerCheckDto? = null,
)

/** A structured escalation of the approver (docs/ARCHITECTURE.md §6 "Escalation blockers"), kept after the run ends. */
@Serializable
data class RunEscalationDto(
    val headline: String, val evidence: List<String> = emptyList(), val notes: List<String> = emptyList(),
    val blockers: List<RunBlockerDto> = emptyList(),
) {
    /** The number of blockers still open. */
    val openCount: Int get() = blockers.count { it.state == BlockerState.OPEN }
}

/** `PUT /api/runs/{id}/blockers/{n}`: `resolved` (with an optional note, or the decision text) or `open`. */
@Serializable
data class BlockerReq(val state: String, val note: String? = null)

@Serializable
data class StageDto(
    val id: String, val role: String, val round: Int, val model: String, val status: String, val verdict: String?,
    val summary: String?, val findings: List<FindingDto>, val sessionId: String?,
    val startedAt: String?, val endedAt: String?,
    /** Screenshots the stage's reviewer attached (only `ux` and `ui-design`), in attach order. Never the bytes. */
    val screenshots: List<ScreenshotDto> = emptyList(),
    /** Images the stage's agent generated, oldest first. Never the bytes. */
    val images: List<GeneratedImageDto> = emptyList(),
    /** A warning the server recorded on the stage, e.g. "UI change reviewed without screenshots: …"; null: none. */
    val warning: String? = null,
    /** A structured verdict's one-sentence headline; null for the old format. */
    val headline: String? = null,
    /** Reviewers: what was verified and found fine. */
    val checked: List<String> = emptyList(),
    /** The approver: what was run or checked, and non-blocking remarks. */
    val evidence: List<String> = emptyList(),
    val notes: List<String> = emptyList(),
)

/** A warning on a run: the stage warnings of one [round], by the [roles] that carry it (docs/ARCHITECTURE.md §6 "Screenshots"). */
@Serializable
data class RunWarningDto(val round: Int, val roles: List<String>, val text: String)

/** A screenshot attached to a stage; the image is served by `GET /api/runs/{id}/screenshots/{sid}`. */
@Serializable
data class ScreenshotDto(
    val id: String, val caption: String, val mediaType: String, val size: Long, val width: Int, val height: Int,
    val createdAt: String,
    /** One side of a before/after pair (docs/ARCHITECTURE.md §6 "Screenshots"): the pair id (scoped to run and role) and `before` or `after`. */
    val pair: String? = null, val side: String? = null,
    /** Where a paired screenshot was taken, decided by the server: the full commit sha and the ref name (target branch or run branch). */
    val commit: String? = null, val ref: String? = null,
)

@Serializable
data class RunDto(
    val id: String, val repo: String, val issueNumber: Int, val issueTitle: String, val issueKind: String,
    val status: String, val round: Int, val maxRounds: Int, val branch: String?, val prNumber: Int?,
    val prUrl: String?, val owner: OwnerDto, val startedBySessionId: String?, val error: String?,
    val createdAt: String, val updatedAt: String, val endedAt: String?, val stages: List<StageDto>,
    /** What the run decided about its sandbox when it started; null before that (and for runs from before sandboxes). */
    val sandbox: RunSandboxDto? = null,
    /** What the run decided about its sandbox VM, and its preview (docs/SANDBOX-VMS.md); null for runs without a decision. */
    val sandboxVm: RunSandboxVmDto? = null,
    /** The release this run builds an issue for; null for a single run (or when the release was deleted). */
    val releaseId: String? = null,
    /**
     * The branch the run starts from and merges into: the project's base branch (docs/ARCHITECTURE.md §6 "Base branch"),
     * a release branch or a member's base. Non-null for runs started since base branches exist; null on an older single
     * run means the repository's default branch.
     */
    val baseBranch: String? = null,
    /** The conversation with the run's advisor while it needs a human (docs/ARCHITECTURE.md §6 "Conversation at needs human"). */
    val conversation: RunConversationDto = RunConversationDto(),
    /** The failed run this one continues from its commits (docs/ARCHITECTURE.md §6 "Retrying a run"). */
    val continuesRunId: String? = null,
    /** The newest run that continues this one, if any. */
    val continuedByRunId: String? = null,
    /** Why a failed run stopped ([FailureKind]); null when it did not fail (or failed before this was recorded). */
    val failureKind: String? = null,
    /** The mechanical step after the builder that failed ([FailedStep]): `push`, `pull_request` or `merge`. */
    val failedStep: String? = null,
    /** Warnings that never fail the run, per round, oldest round first (from the stages' [StageDto.warning]). */
    val warnings: List<RunWarningDto> = emptyList(),
    /** A workspace run: the member repository and directory it changes; null otherwise. */
    val targetRepo: String? = null,
    val targetDirectory: String? = null,
    /** The project's [MergePolicy] when the run started; never changes afterwards. */
    val mergePolicy: String = MergePolicy.AUTOMATIC,
    /** True when the run's pull request was merged on GitHub, outside Agern (followed for `github` runs). */
    val mergedOnGitHub: Boolean = false,
    /** The GitHub login that merged the pull request on GitHub; null when unknown or merged by Agern. */
    val mergedBy: String? = null,
    /** The checks on the pull request's head commit as last evaluated before a merge; null until the first evaluation. */
    val checks: RunChecksDto? = null,
    /** Set while the run sleeps before retrying an operation that failed for lack of network; null otherwise. */
    val waiting: RunWaitDto? = null,
    /**
     * [RunKind]: `issue`, `sync` for a run that brings a release up to date, or `review` for a review run of a pull request
     * a person opened (both have no issue: [issueNumber] is 0).
     */
    val kind: String = RunKind.ISSUE,
    /** A sync run: the commit it last pushed to its release branch; null before (and for every other run). */
    val syncPushedSha: String? = null,
    /** Update rounds started on the run, and its limit (docs/ARCHITECTURE.md §6 "Retrying a run", "Update and merge"). */
    val updateRounds: Int = 0,
    val maxUpdateRounds: Int = 0,
    /** True when the owner can start an update round now ("Update and merge"). */
    val updateAvailable: Boolean = false,
    /** The run's update rounds, oldest first. */
    val updates: List<RunUpdateDto> = emptyList(),
    /** True when the owner can bring the branch up to date with its target now ("Update from base branch"). */
    val updateOnDemand: Boolean = false,
    /** Other active runs of the project when this run started (a warning, docs/ARCHITECTURE.md §6 "Other active runs"). */
    val overlaps: List<RunOverlapDto> = emptyList(),
    /** A partial delivery (docs/ARCHITECTURE.md §6 "Partial delivery"): merging it leaves the issue open. */
    val partial: Boolean = false,
    /** Who marked the run partial or complete on the run page; null when the spec decided. */
    val partialSetBy: String? = null,
    /** The spec's Delivery plan; null when the spec has none. Untrusted text from the agent: render as plain text. */
    val delivery: RunDeliveryDto? = null,
    /** The approver's structured escalation with the owner's progress on its blockers; null without one. */
    val escalation: RunEscalationDto? = null,
    /** The project files the run had (docs/ARCHITECTURE.md §5 "Project files"); null for runs from before project files. */
    val projectFiles: RunProjectFilesDto? = null,
    /** The failed checks Agern re-ran before the merge, oldest first (docs/ARCHITECTURE.md §6 "Automatic re-run"). */
    val checkReruns: List<RunCheckRerunDto> = emptyList(),
    /** A review run: the pull request it reviews (docs/ARCHITECTURE.md §6 "Review runs"); null for every other kind. */
    val review: RunReviewDto? = null,
    /** The commit and base branch an approval of this run covers (docs/ARCHITECTURE.md §6 "What an approval covers"); null without a pull request. */
    val mergeTarget: RunMergeTargetDto? = null,
    /** The workflow files the owner must allow before the branch is pushed (docs/ARCHITECTURE.md §6 "Workflow files"); null when none wait. */
    val workflowReview: RunWorkflowReviewDto? = null,
)

/**
 * Workflow files that wait for the run's owner, compared with [base]; [key] names exactly this set and is sent with the
 * decision. [showable]: the difference (`GET /api/runs/{id}/workflow-review`) is small enough to be read, else it cannot be allowed.
 */
@Serializable
data class RunWorkflowReviewDto(val key: String, val base: String, val headSha: String, val files: List<RunWorkflowFileDto>, val showable: Boolean)

/** [change]: `changed`, `deleted` or `outdated`. The path is untrusted text. */
@Serializable
data class RunWorkflowFileDto(val path: String, val change: String)

/** Answer of `GET /api/runs/{id}/workflow-review`; [diff] is untrusted text. */
@Serializable
data class RunWorkflowDiffDto(val key: String, val diff: String?)

/** Body of `POST /api/runs/{id}/workflow-review/approve` and `/reject`. */
@Serializable
data class RunWorkflowReviewReq(val key: String)

/**
 * What an approval of a run covers (docs/ARCHITECTURE.md §6 "What an approval covers"): head commit [headSha] of its pull
 * request into [base]. [reviewed]: Agern's reviewers looked at exactly this commit. [lapsed]: why an earlier approval no
 * longer holds.
 */
@Serializable
data class RunMergeTargetDto(
    val headSha: String, val base: String, val reviewed: Boolean, val lapsed: String? = null,
    /**
     * The protected files the commit changes (docs/ARCHITECTURE.md §6 "Protected files"), at most 50 of [protectedCount];
     * null while they were not looked at. A person must confirm a commit with any. Untrusted text.
     */
    val protectedPaths: List<String>? = null,
    val protectedCount: Int = 0,
    /** Why the changed files could not be read completely; a person must confirm the commit then too. */
    val protectedError: String? = null,
) {
    /** The changed files were looked at, or it is known that they could not be. */
    val filesKnown: Boolean get() = protectedPaths != null || protectedError != null
    val needsPerson: Boolean get() = protectedCount > 0 || protectedError != null
}

/**
 * One automatic re-run of failed checks on head commit [sha] at [at] (docs/ARCHITECTURE.md §6 "Automatic re-run"): the
 * workflow runs re-run, each with why. Names come from GitHub (untrusted, plain text).
 */
@Serializable
data class RunCheckRerunDto(val sha: String, val at: String, val items: List<RunCheckRerunItemDto>)

/**
 * A re-run workflow run: its [name], [reason] (`cancelled`, `timed_out`, `startup_failure` or `infrastructure`) and, for
 * `infrastructure`, the fixed label of the log marker that matched ([dk.egernet.factory.pipeline.ChecksRerun.MARKERS]);
 * never text from the log.
 */
@Serializable
data class RunCheckRerunItemDto(val name: String, val reason: String, val marker: String? = null)

/** A spec's Delivery plan (docs/ARCHITECTURE.md §6 "Partial delivery"): what this run delivers and the steps that remain. */
@Serializable
data class RunDeliveryDto(val delivers: String, val remaining: List<String>)

/** Body of `PUT /api/runs/{id}/partial`. */
@Serializable
data class PartialReq(val partial: Boolean)

/** Body of `POST /api/runs/{id}/approve`; [closeIssue] null = as the run is marked (a run not marked partial closes it). */
@Serializable
data class ApproveReq(
    val closeIssue: Boolean? = null,
    /** The commit and base branch the owner saw ([RunMergeTargetDto]); null = the target Agern's reviewers looked at. */
    val headSha: String? = null, val base: String? = null,
)

/**
 * Another run that was active in the same project when a run started. [references]: the new issue names that run's issue,
 * or that run's spec names the new issue; [files]: paths both specs name (filled in after the new run's spec). Issue
 * titles and paths are untrusted text.
 */
@Serializable
data class RunOverlapDto(
    val runId: String, val issueNumber: Int, val issueTitle: String, val owner: String, val status: String,
    val references: Boolean = false, val files: List<String> = emptyList(),
)

/** A pull request merged into the target that came in with an update round; [url] only when GitHub gave one. Untrusted text. */
@Serializable
data class RunUpdatePullDto(val number: Int, val title: String, val url: String? = null)

/**
 * One update round of a run ("Update and merge"): Agern merged [target] into the run's branch, the builder resolved what
 * conflicted, and the reviewers and the approver ran again. Texts from the repository ([incoming], [conflicts],
 * [migrations], [commits]) are untrusted data.
 */
@Serializable
data class RunUpdateDto(
    val number: Int, val round: Int, val maxRounds: Int,
    /** `owner`, `release` (automatic, in a building release) or `base_moved` (automatic, the target moved). */
    val trigger: String,
    val target: String,
    /** The merge refusal that caused the update. */
    val reason: String? = null,
    /** `running`, `resolved` (pushed; review and merge follow), `failed` or `cancelled`. */
    val status: String,
    /** `up_to_date`, `merged` or `conflict`; null before the merge. */
    val mergeStatus: String? = null,
    val targetSha: String? = null,
    val incomingCount: Int = 0,
    /** Subjects of the commits that came in (first parent, at most 50). */
    val incoming: List<String> = emptyList(),
    val conflicts: List<String> = emptyList(),
    val migrations: List<String> = emptyList(),
    /** The builder's commits, `<short sha> <subject>`, oldest first. */
    val commits: List<String> = emptyList(),
    val error: String? = null,
    val startedAt: String,
    val endedAt: String? = null,
    /** One line for people, composed by the server. */
    val summary: String,
    /** The pull requests that came in with the merge (from the incoming commit subjects, at most 10). */
    val pulls: List<RunUpdatePullDto> = emptyList(),
)

/** What a run works on (docs/ARCHITECTURE.md §6 "Bringing a release up to date"). */
object RunKind {
    /** Builds an issue (every run before sync runs existed). */
    const val ISSUE = "issue"
    /** Merges the default branch into a release branch; belongs to no issue. */
    const val SYNC = "sync"
    /**
     * Reviews and merges a pull request a person opened on GitHub (docs/ARCHITECTURE.md §6 "Review runs"); belongs to no
     * issue (its issue number is 0) and never changes the pull request.
     */
    const val REVIEW = "review"
}

/**
 * What a review run reviews (docs/ARCHITECTURE.md §6 "Review runs"). All of it comes from GitHub (untrusted, plain text):
 * the pull request's [author], its head branch [headRef] at the reviewed commit [headSha], its base [baseRef] and the
 * issue its description links ([linkedIssue], e.g. `Fixes #12`).
 */
@Serializable
data class RunReviewDto(
    val author: String, val headRef: String, val headSha: String, val baseRef: String, val linkedIssue: Int? = null,
)

/** [RunReviewDto] as stored on the run: also the commit authors kept as `Co-authored-by` lines in the squash commit. */
@Serializable
data class RunReviewInfo(
    val author: String, val headRef: String, val headSha: String, val baseRef: String, val linkedIssue: Int? = null,
    val coAuthors: List<String> = emptyList(),
) {
    fun toDto() = RunReviewDto(author, headRef, headSha, baseRef, linkedIssue)
}

/**
 * The checks a run's merge was decided on (docs/ARCHITECTURE.md §6 "Checks before a merge"). [state] is a
 * [ReleaseChecksState]; [items] are the checks that have not passed (at most [MAX_ITEMS]); [waitingSince] and [deadline]
 * are set only while the run is `waiting_for_checks`; [overriddenBy] / [overriddenAt] when the owner merged anyway.
 * Names, details and URLs come from GitHub and are untrusted; [RunCheckItemDto.url] is only ever an `https://` URL.
 */
@Serializable
data class RunChecksDto(
    val state: String, val sha: String, val detail: String, val items: List<RunCheckItemDto> = emptyList(),
    val waitingSince: String? = null, val deadline: String? = null,
    val overriddenBy: String? = null, val overriddenAt: String? = null,
    /** GitHub's rules on [base] require checks that have not passed (or forbid the merge): "Merge anyway" is not offered. */
    val byRules: Boolean = false,
    /** The pull request's base branch the rules were read for; null when not known. */
    val base: String? = null,
    /**
     * While Agern watches [sha] after the run needed a human for failed checks: until when (docs/ARCHITECTURE.md §6
     * "Watching after a failure"); null otherwise. Never stored with the checks.
     */
    val watchUntil: String? = null,
) {
    companion object {
        const val MAX_ITEMS = 50
    }
}

/**
 * One check that has not passed: [state] `failed` (with its [conclusion]) or `pending`. [required]: the target branch's
 * rules require it; [expected]: required, but it has not reported on the commit at all ("not reported yet").
 */
@Serializable data class RunCheckItemDto(
    val name: String, val state: String, val conclusion: String? = null, val url: String? = null,
    val required: Boolean = false, val expected: Boolean = false,
)

/**
 * What the head commits [key] of a release contain that a person must look at, so that an automatic release waits for one
 * (docs/ARCHITECTURE.md §6 "What an approval covers"): [foreignCommits] that no run of Agern put there, or protected files. [error]: why it
 * could not be determined (counts as something to look at).
 */
@Serializable
data class ReleaseHeadReviewDto(
    val key: String, val foreignCommits: Int = 0, val error: String? = null,
    /** The protected files the release changes (docs/ARCHITECTURE.md §6 "Protected files"), at most 50 of [protectedCount]. */
    val protectedPaths: List<String> = emptyList(), val protectedCount: Int = 0,
) {
    val clean: Boolean get() = foreignCommits == 0 && error == null && protectedCount == 0
}

/** Ways to retry a failed run (docs/ARCHITECTURE.md §6 "Retrying a run"). */
object RetryMode {
    /** Retry only the failed step (push, pull request, merge) on the same run and go on from there. */
    const val STEP = "step"
    /** A new run whose worktree starts from the failed run's branch, reusing its spec. */
    const val CONTINUE = "continue"
    /** A new run from scratch (the behaviour before retry modes existed; the default when a client sends none). */
    const val START_OVER = "start_over"
    /**
     * "Update and merge": a finished run whose merge was refused because its target moved gets an update round on the
     * same run (merge the target in, the builder resolves it, review, approve, merge).
     */
    const val UPDATE = "update"
    /** Whatever the server recommends for the run. Only accepted in requests. */
    const val RECOMMENDED = "recommended"
    val ALL = listOf(UPDATE, STEP, CONTINUE, START_OVER)
}

/** Why a run failed, recorded when it fails. */
object FailureKind {
    const val TIME_LIMIT = "time_limit"; const val USAGE_LIMIT = "usage_limit"; const val RESTART = "restart"
    const val API_UNREACHABLE = "api_unreachable"; const val CREDENTIALS = "credentials"
    /** The builder made no commits and left nothing uncommitted (it usually says why: blocked on something). */
    const val BLOCKED = "blocked"
    /** A mechanical step after the builder failed (see [FailedStep]). */
    const val STEP = "step"
    /** The merge was refused: a submodule pointer names a commit its remote does not have (the run needs a human). */
    const val SUBMODULE_COMMIT_MISSING = "submodule_commit_missing"
    /** The merge was refused: the run's migrations collide with its target's (the run needs a human; "Update and merge"). */
    const val MIGRATION_CONFLICT = "migration_conflict"
    /** The merge was refused: the pull request conflicts with its target or is behind it ("Update and merge"). */
    const val MERGE_CONFLICT = "merge_conflict"
    /**
     * The merge was not made because the checks on the pull request's head commit failed, did not finish within the
     * time limit or could not be read (docs/ARCHITECTURE.md §6 "Checks before a merge").
     */
    const val CHECKS = "checks"
    /** Not pushed: the branch contains a project file (docs/ARCHITECTURE.md §6 "Project file guard"); the run needs a human. */
    const val PROJECT_FILE_COMMITTED = "project_file_committed"
    /** Not pushed: the owner must allow the branch's workflow files first (docs/ARCHITECTURE.md §6 "Workflow files"); the run needs a human. */
    const val WORKFLOWS_UNAPPROVED = "workflows_unapproved"
    const val OTHER = "other"

    /**
     * Failures that come from the environment rather than the work. Continuing is recommended for them when the branch
     * has commits. A run only fails with [API_UNREACHABLE] after it waited for the network and gave up (or waiting is
     * off); see [dk.egernet.factory.pipeline.Transient] and docs/ARCHITECTURE.md §6 "Transient failures".
     */
    val INTERRUPTED = setOf(TIME_LIMIT, USAGE_LIMIT, RESTART, API_UNREACHABLE)

    /** Refusals of the merge that an update round can resolve. */
    val UPDATABLE = setOf(MIGRATION_CONFLICT, MERGE_CONFLICT)

    private val API_UNREACHABLE_RE = Regex(
        "(?i)can'?t reach the api|unable to connect to (the )?api|api error: (connection|network)|connection error|" +
            "network error|fetch failed|ECONNREFUSED|ENOTFOUND|ETIMEDOUT|EAI_AGAIN|ECONNRESET|ConnectException|UnknownHostException",
    )

    /** True when [error] (a stage agent's error) says the Claude API or the network could not be reached. */
    fun looksUnreachable(error: String?): Boolean = error != null && API_UNREACHABLE_RE.containsMatchIn(error)
}

/** The mechanical steps after the builder that a step retry can repeat. */
object FailedStep {
    const val PUSH = "push"; const val PULL_REQUEST = "pull_request"; const val MERGE = "merge"
}

/** One way to retry a run, and whether it is possible now. */
@Serializable
data class RetryOptionDto(val mode: String, val available: Boolean, val detail: String)

/** `GET /api/runs/{id}/retry`: how the run can be retried, and what is recommended (with a one-line reason). */
@Serializable
data class RetryOptionsDto(
    val runId: String,
    val recommended: String,
    val reason: String,
    val options: List<RetryOptionDto>,
    /** The step a step retry repeats, when one is possible. */
    val step: String? = null,
    /** Commits of the run's branch that are not on its base branch; null when the branch was not found. */
    val commits: Int? = null,
    /** For a release run: the release and its issue number (retry through the release). */
    val releaseId: String? = null,
)

/** Body of the retry endpoints; [mode] omitted = `start_over` (as before retry modes existed). */
@Serializable
data class RetryReq(val mode: String? = null)

/**
 * [sessionId]: the advisor session, once the owner has sent a message. [review]: `none`, `required` (changes made in
 * the conversation are not reviewed yet) or `running` (a follow-up review is in progress). [followUpFrom]: the first
 * follow-up round; stages of rounds >= it are follow-up rounds.
 */
@Serializable
data class RunConversationDto(val sessionId: String? = null, val review: String = ReviewState.NONE, val followUpFrom: Int? = null)

/** `POST /api/runs/{id}/conversation`: the message was accepted for the run's advisor session [sessionId]. */
@Serializable data class TalkAcceptedDto(val status: String = "accepted", val sessionId: String)

/** The follow-up review state of a `needs_human` run's conversation. */
object ReviewState {
    const val NONE = "none"; const val REQUIRED = "required"; const val RUNNING = "running"
}

/**
 * A run's sandbox decision (docs/ARCHITECTURE.md §5 "Sandboxes"), fixed when the run starts.
 * `state`: `disabled` (FACTORY_SANDBOX=off), `none` (no definition file), `invalid`, `unapproved`, `approved`.
 * Only `approved` gives the builder a sandbox; [reason] says why (not) in words.
 */
@Serializable
data class RunSandboxDto(
    val state: String, val reason: String, val sha256: String?, val image: String?,
    /** The definition's platforms besides the default image (`approved` only; empty for older runs). */
    val platforms: List<String> = emptyList(),
    /** Where the builder ran commands: `default` and platform names, in first-use order (only when there are platforms). */
    val platformsUsed: List<String> = emptyList(),
    /** A review sandbox of the run was created at least once (the ux and ui-design reviewers ran the app in it). */
    val reviewUsed: Boolean = false,
    /**
     * Startup of the build sandbox, recorded at its first command (null for older runs and before): milliseconds from the
     * first builder stage's start to that command (null when the start is unknown).
     */
    val firstCommandMs: Long? = null,
    /** How long creating the container that first command ran in took, in milliseconds. */
    val createMs: Long? = null,
    /**
     * How that container was made: `reused` (from a prepared image), `prepared` (setup ran and the image was stored),
     * `setup` (setup ran, nothing stored) or `plain` (no setup script).
     */
    val startedFrom: String? = null,
    /** The prepared image's key (with `reused` and `prepared`), else null. */
    val preparedKey: String? = null,
    /** The project files the definition names under `files:` (`approved` only; empty for older runs). */
    val files: List<String> = emptyList(),
    /** The definition's `build:` mode, `sandbox` (default, also older runs) or `host` (`approved` only). */
    val build: String = "sandbox",
    /** The first [dk.egernet.factory.sandbox.SandboxManager.MAX_RECORDED_COMMANDS] commands the builder started in the build sandbox. */
    val commands: List<RunSandboxCommandDto> = emptyList(),
    /** How many commands the builder started in the build sandbox (all of them, also those not in [commands]). */
    val commandCount: Int = 0,
    /**
     * The commit the definition was read from: the definition ref resolved in the owner's clone when this decision was
     * made, and what a prepared image's tree is exported from (docs/ARCHITECTURE.md §5). Null for `disabled`, when the
     * ref could not be resolved, and for older runs.
     */
    val definitionCommit: String? = null,
)

/**
 * A command the builder started in the build sandbox: its first line, at most 200 characters. [platform] is the
 * container (`default` or a platform name) when the definition has platforms, else null.
 */
@Serializable data class RunSandboxCommandDto(val command: String, val platform: String? = null)

/** A sidecar's readiness check (`ready:`). */
@Serializable data class SandboxReadyDto(val command: String, val timeoutSeconds: Int)

@Serializable data class SandboxServiceDto(val name: String, val image: String, val env: Map<String, String>, val ready: SandboxReadyDto? = null)

/** A platform: another image the builder can run commands in. [setupInherited]: it uses the top-level `setup`. */
@Serializable data class SandboxPlatformDto(val name: String, val image: String, val setup: String?, val setupInherited: Boolean)

/** `user:` as written ([name] or [uid]) and the uid commands run as inside the container. */
@Serializable data class SandboxUserDto(val name: String?, val uid: Int)

@Serializable
data class SandboxLimitsDto(
    /** Effective per-container limits: what the file asks for, capped by the server's limits. */
    val cpus: Double, val memory: String,
    val requestedCpus: Double?, val requestedMemory: String?,
    /** The file asked for more than the server allows. */
    val capped: Boolean,
)

@Serializable
data class SandboxDefinitionDto(
    val image: String, val setup: String?, val env: Map<String, String>, val services: List<SandboxServiceDto>,
    val caches: List<String>, val limits: SandboxLimitsDto,
    val platforms: List<SandboxPlatformDto> = emptyList(),
    /** Null: commands run as root inside the container. */
    val user: SandboxUserDto? = null,
    /** Project files the definition needs (`files:`), by name. */
    val files: List<String> = emptyList(),
    /** `build:`: `sandbox` (default) or `host`. */
    val build: String = "sandbox",
)

@Serializable data class SandboxApprovalDto(val sha256: String, val content: String, val approvedBy: OwnerDto, val approvedAt: String)

/** `GET /api/projects/{repo}/sandbox`: the definition on the default branch and its approval. */
@Serializable
data class SandboxStatusDto(
    val repo: String,
    /** FACTORY_SANDBOX is not `off`. Definitions can be approved either way. */
    val enabled: Boolean,
    val path: String,
    /** The branch the definition is read from (the default branch, which runs start from). */
    val branch: String,
    /** `none` (no file), `invalid`, `pending` (valid, this content not approved) or `approved`. */
    val state: String,
    val sha256: String?,
    val content: String?,
    val errors: List<String>,
    val definition: SandboxDefinitionDto?,
    /** The repository's approval, possibly of other content (compare [sha256]); null when none. */
    val approval: SandboxApprovalDto?,
    /** Who can approve: the admins (so a non-admin knows whom to ask). */
    val approvers: List<OwnerDto> = emptyList(),
    /** Names under the definition's `files:` that are not uploaded to the project now. */
    val missingFiles: List<String> = emptyList(),
)

/** A target of a valid `.agern/deploy.yml` (docs/DEPLOY.md). */
@Serializable
data class DeployTargetDto(
    val name: String, val host: String, val port: Int, val user: String,
    val hostKeyType: String, val hostKeyFingerprint: String, val description: String?,
)

/** A project's deploy key: only the public half, never the private key. */
@Serializable data class DeployKeyDto(val publicKey: String, val fingerprint: String, val createdBy: OwnerDto, val createdAt: String)

/** `GET /api/projects/{repo}/deploy`: the definition on the default branch, its approval and the project's key. */
@Serializable
data class DeployStatusDto(
    val repo: String,
    /** FACTORY_DEPLOY is not `off`. Definitions can be approved and keys generated either way. */
    val enabled: Boolean,
    /** `ssh`, `fake` or `off`. */
    val mode: String,
    val path: String,
    val branch: String,
    /** `none` (no file), `invalid`, `pending` (valid, this content not approved) or `approved`. */
    val state: String,
    val sha256: String?,
    val content: String?,
    val errors: List<String>,
    /** The targets of a valid file, in file order (empty otherwise). */
    val targets: List<DeployTargetDto>,
    /** The repository's approval, possibly of other content (compare [sha256]); null when none. */
    val approval: SandboxApprovalDto?,
    val approvers: List<OwnerDto> = emptyList(),
    val key: DeployKeyDto?,
)

/** `POST /api/projects/{repo}/deploy/targets/{name}/check`: how far a connection got. */
@Serializable
data class DeployCheckDto(
    val target: String, val ok: Boolean,
    /** `connect`, `host_key`, `auth` (the step that failed) or `ok`. */
    val stage: String,
    val message: String, val durationMs: Long,
)

/**
 * A run's sandbox VM decision (docs/SANDBOX-VMS.md), fixed when the run starts, plus what happened with the VM since.
 * `state`: `disabled` (FACTORY_SANDBOX_VM=off), `none` (no `.agern/sandbox-vm.yml`), `invalid`, `unapproved`, `approved`.
 */
@Serializable
data class RunSandboxVmDto(
    val state: String,
    val reason: String,
    val sha256: String? = null,
    /** The VM's label, host, SSH user and URL (`approved` only). */
    val name: String? = null,
    val host: String? = null,
    val user: String? = null,
    val url: String? = null,
    /** The builder deployed to the VM at least once. */
    val used: Boolean = false,
    /** How long a human preview holds the VM (FACTORY_SANDBOX_VM_PREVIEW_MINUTES). */
    val previewMinutes: Int = 120,
    /** The latest human preview of the run; null when nobody started one. */
    val preview: SandboxVmPreviewDto? = null,
)

/** A human preview of a run on its sandbox VM (`POST /api/runs/{id}/sandbox-vm/preview`). */
@Serializable
data class SandboxVmPreviewDto(
    /** `deploying`, `ready`, `failed` or `released`. */
    val state: String,
    /** The commit deployed (or being deployed). */
    val sha: String? = null,
    val url: String? = null,
    val startedBy: OwnerDto? = null,
    val startedAt: String? = null,
    /** `ready`: until when the preview holds the VM. */
    val expiresAt: String? = null,
    /** `released` / `failed`: when the preview ended. */
    val endedAt: String? = null,
    /** `released` because the preview time ran out. */
    val expired: Boolean = false,
    /** `failed`: `upload`, `checkout`, `setup`, `ready` or `connect`. */
    val failedStep: String? = null,
    val error: String? = null,
    /** `failed`: the tail of the failed step's output (at most 20,000 characters). */
    val output: String? = null,
)

/** The VM of a valid `.agern/sandbox-vm.yml`. */
@Serializable
data class SandboxVmDto(
    val name: String, val host: String, val port: Int, val user: String,
    val hostKeyType: String, val hostKeyFingerprint: String, val description: String?, val url: String?,
    val checkout: String, val setup: String?, val ready: SandboxReadyDto?, val reset: String?,
)

/** Who holds a sandbox VM now. [runId], [repo] and [issueNumber] are withheld ([visible] false) from viewers who cannot see the holder's project. */
@Serializable
data class SandboxVmLeaseDto(
    /** `build` (a run's builder) or `preview` (a human). */
    val kind: String,
    /** `held` or `resetting`. */
    val state: String,
    val since: String,
    val expiresAt: String?,
    val visible: Boolean,
    val runId: String?,
    val repo: String?,
    val issueNumber: Int?,
)

/** `GET /api/projects/{repo}/sandbox-vm`: the definition on the default branch, its approval, the key and the lease. */
@Serializable
data class SandboxVmStatusDto(
    val repo: String,
    /** FACTORY_SANDBOX_VM is not `off`. Definitions can be approved either way. */
    val enabled: Boolean,
    /** `ssh`, `fake` or `off`. */
    val mode: String,
    val path: String,
    val branch: String,
    /** `none` (no file), `invalid`, `pending` (valid, this content not approved) or `approved`. */
    val state: String,
    val sha256: String?,
    val content: String?,
    val errors: List<String>,
    val vm: SandboxVmDto?,
    val approval: SandboxApprovalDto?,
    val approvers: List<OwnerDto> = emptyList(),
    /** The project's deploy key (shared with deploy targets); null when it has none. */
    val key: DeployKeyDto?,
    /** The VM's lease (keyed by host and port, so possibly held by another project's run); null when free. */
    val lease: SandboxVmLeaseDto?,
    val previewMinutes: Int = 120,
)

/** `POST /api/projects/{repo}/sandbox-vm/check`: how far a connection got, and the readiness check. */
@Serializable
data class SandboxVmCheckDto(
    val ok: Boolean,
    /** `connect`, `host_key`, `auth`, `ready` (the step that failed) or `ok`. */
    val stage: String,
    val message: String,
    val durationMs: Long,
    /** Stage `ready`: the readiness command's exit code and output tail. */
    val exitCode: Int? = null,
    val output: String? = null,
)

/** A sandbox that exists right now (`GET /api/admin/sandboxes`). */
@Serializable
data class RunningSandboxDto(
    val runId: String, val repo: String,
    /** False when the admin cannot see the repository on GitHub: then [issueTitle] is withheld and the UI does not link. */
    val visible: Boolean,
    val issueNumber: Int, val issueTitle: String?, val runStatus: String, val owner: OwnerDto,
    val image: String, val services: List<String>,
    /** The approved definition's hash. */
    val sha256: String,
    val createdAt: String,
    /** Per-container limits it runs with. */
    val cpus: Double, val memory: String,
    /** The containers that run commands right now (the default image, platforms, the review sandbox), each taking one slot. */
    val containers: List<SandboxContainerDto> = emptyList(),
    /** The definition's platforms (whether or not they exist right now). */
    val platforms: List<String> = emptyList(),
    /** Slots of FACTORY_SANDBOX_MAX_CONCURRENT this run holds: one per entry of [containers]. */
    val slots: Int = 0,
    /** The memory all of the run's containers may use together: [memory] × (command containers + services, of both sandboxes). */
    val memoryTotal: String = memory,
    /** The run's [RunKind] and pull request, so a review run is named by its pull request (it has no issue). */
    val kind: String = RunKind.ISSUE,
    val prNumber: Int? = null,
)

/**
 * One container of a run that runs commands: `default` (the top-level image) or a platform of the build sandbox ([kind]
 * `build`), or the review sandbox's container ([kind] `review`, [platform] `default`).
 */
@Serializable data class SandboxContainerDto(val platform: String, val image: String, val createdAt: String, val kind: String = "build")

@Serializable
data class SandboxServerLimitsDto(
    val maxCpus: Double, val maxMemory: String, val maxConcurrent: Int, val execTimeoutMinutes: Long, val registries: List<String>,
    val maxPlatforms: Int = 4,
    /** FACTORY_SANDBOX_PREPARED_MAX_AGE_DAYS: days a prepared image is reused (0: prepared images off). */
    val preparedMaxAgeDays: Int = 7,
)

/**
 * A prepared image in the runtime's store (docs/ARCHITECTURE.md §5 "Prepared images"): a sandbox container committed
 * after its setup script ran. [sizeBytes] as the runtime reports it, including layers shared with the base image;
 * [expired]: older than the max age, so it is never started again (prepared anew; removed by the prune timer).
 */
@Serializable
data class PreparedImageDto(
    val repo: String, val platform: String, val key: String, val definition: String, val baseImage: String,
    val createdAt: String, val sizeBytes: Long, val expired: Boolean,
)

/** `GET /api/admin/sandboxes`: the runtime, its limits and the sandboxes that exist. */
@Serializable
data class SandboxOverviewDto(
    val enabled: Boolean,
    /** `off`, `podman` or `fake` (development). */
    val runtime: String,
    val inUse: Int,
    val limits: SandboxServerLimitsDto,
    /** Oldest first. */
    val sandboxes: List<RunningSandboxDto>,
    /** Prepared images, newest first. */
    val prepared: List<PreparedImageDto> = emptyList(),
    /** The sum of their [PreparedImageDto.sizeBytes]. */
    val preparedBytes: Long = 0,
)

/** `GET /api/admin/sandboxes/pending`: a project whose valid `.agern/sandbox.yml` is not approved in this exact version. */
@Serializable
data class PendingSandboxDto(
    val repo: String, val sha256: String, val image: String,
    /** The hash of the version that is approved (the file changed since), or null when none ever was. */
    val approvedSha256: String?,
)

@Serializable
data class EventDto(val seq: Long, val sessionId: String, val ts: String, val type: String, val payload: JsonElement)

@Serializable
data class SettingsDto(
    val agentsMayInstallSoftware: Boolean = false,
    val chatModel: String = "opus",
    val pipelineModels: Map<String, String> = DEFAULT_PIPELINE_MODELS,
    val maxFixRounds: Int = 2,
)

val PIPELINE_ROLES = listOf("spec-writer", "builder", "security", "ux", "ui-design", "code", "approver")
val REVIEWER_ROLES = listOf("security", "ux", "ui-design", "code")
/** Reviewer roles that may attach screenshots to their stage (docs/ARCHITECTURE.md §6 "Screenshots"). */
val SCREENSHOT_ROLES = setOf("ux", "ui-design")
/** Pipeline roles whose running agent accepts messages from the run's owner (docs/ARCHITECTURE.md §6 "Messages"). */
val STEERABLE_ROLES = setOf("spec-writer", "builder")
/** Roles that judge a run and change nothing in it: each works in a copy of its own (docs/ARCHITECTURE.md §9 "Isolation"). */
val REVIEW_ROLES = setOf("code", "security", "ux", "ui-design", "approver")
/** The session kind of the agent a run's owner talks to while the run needs a human (not a pipeline role). */
const val ADVISOR_KIND = "advisor"
/** Interactive session kinds: kept alive between turns, resumed with `--resume`, stopped by the idle reaper. */
val INTERACTIVE_KINDS = setOf("chat", ADVISOR_KIND)
val DEFAULT_PIPELINE_MODELS = mapOf(
    "spec-writer" to "opus", "builder" to "opus", "security" to "opus",
    "ux" to "sonnet", "ui-design" to "sonnet", "code" to "sonnet", "approver" to "opus",
)

@Serializable
data class SoftwareRequestDto(
    val id: String, val name: String, val reason: String, val repo: String, val requestedBy: String,
    val sessionId: String?, val status: String, val note: String?, val createdAt: String, val resolvedAt: String?,
)

/** What a user chose for themselves; null / missing = use the admin default. */
@Serializable
data class PreferenceOverridesDto(
    val chatModel: String? = null,
    val pipelineModels: Map<String, String> = emptyMap(),
    val maxFixRounds: Int? = null,
)

/** One effective value and where it comes from. */
@Serializable data class EffectiveModelDto(val value: String, val source: String)

@Serializable
data class EffectiveRoundsDto(
    val value: Int, val source: String,
    /** The admin's default, which is also the largest value a user may choose. */
    val max: Int,
    /** The user's choice was above the current maximum and is capped to it. */
    val clamped: Boolean,
)

@Serializable data class EffectivePreferencesDto(val chatModel: EffectiveModelDto, val pipelineModels: Map<String, EffectiveModelDto>, val maxFixRounds: EffectiveRoundsDto)

@Serializable
data class PreferencesDto(val overrides: PreferenceOverridesDto, val effective: EffectivePreferencesDto, val suggestions: List<String>)

/** One Claude limit window of the caller (`GET /api/me/usage`); [utilization] is a fraction, may exceed 1. */
@Serializable
data class UsageWindowDto(val type: String, val utilization: Double?, val status: String?, val resetsAt: String?, val observedAt: String)

/** What the caller's agents cost through Agern: today and this calendar month, UTC ([day] `YYYY-MM-DD`, [month] `YYYY-MM`). */
@Serializable
data class UsageSpendDto(val todayUsd: Double, val monthUsd: Double, val day: String, val month: String)

/** The caller's own Claude usage; [windows] is empty unless [credentialKind] is `oauth_token`. */
@Serializable
data class ClaudeUsageDto(val credentialKind: String?, val windows: List<UsageWindowDto>, val spend: UsageSpendDto)

/** A file or image attached to a chat message (also the upload response). */
@Serializable
data class AttachmentDto(
    val id: String, val name: String, val mediaType: String, val size: Long,
    /** `image` = png/jpeg/gif/webp (shown inline); `file` = anything else (download only). */
    val kind: String,
    val width: Int?, val height: Int?,
    /** How the model sees an image: `original`, `downscaled` copy, or `none` (only as a file). Always `none` for files. */
    val inline: String,
    /** Why an image was downscaled or is not shown to the model inline; null otherwise. */
    val note: String?,
)

@Serializable data class AttachmentLimitsDto(val maxFileBytes: Long, val maxMessageBytes: Long, val maxCount: Int, val imageTypes: List<String>)
/** Answer to a message for a running pipeline agent (`POST /api/sessions/{id}/input`, `factory_send_to_agent`). */
@Serializable data class AgentMessageDto(
    /** Always `queued`: the CLI picks it up at the agent's next step; a `system` event with this id confirms delivery. */
    val status: String,
    val messageId: String,
    val sessionId: String,
    val runId: String?,
    val role: String,
    val note: String,
)

@Serializable data class ClientConfigDto(val attachments: AttachmentLimitsDto, val images: ImageConfigDto)

/** `GET /api/github/status` (docs/ARCHITECTURE.md §6 "GitHub status", §8). */
@Serializable
data class GitHubStatusDto(
    val verdict: GitHubVerdictDto,
    val generatedAt: String,
    val official: GitHubOfficialDto,
    val kinds: List<GitHubKindDto>,
    /** null with `brief=1`. */
    val rateLimits: GitHubRateLimitsDto?,
)

/** [state]: `working`, `degraded` or `down`. */
@Serializable data class GitHubVerdictDto(val state: String, val reason: String)

/** GitHub's own status page. [state]: `ok`, `unreachable` or `disabled`; [indicator] only with `ok`. */
@Serializable
data class GitHubOfficialDto(
    val state: String,
    val indicator: String?,
    val description: String?,
    val components: List<GitHubComponentDto>,
    val incidents: List<GitHubIncidentDto>,
    val fetchedAt: String?,
    val error: String?,
)

/** A component that is not `operational`; [relevant]: one Agern depends on. */
@Serializable data class GitHubComponentDto(val name: String, val status: String, val relevant: Boolean)

/** An open incident; [url] only when it is an `https://` link. */
@Serializable data class GitHubIncidentDto(val title: String, val status: String, val impact: String?, val updatedAt: String?, val url: String?)

/** One kind of call as Agern sees it. */
@Serializable
data class GitHubKindDto(
    val kind: String,
    val label: String,
    val last15m: GitHubCallCountsDto,
    val last24h: GitHubCallCountsDto,
    val lastError: GitHubLastErrorDto?,
)

/** [calls] counts every outcome, successes included. */
@Serializable data class GitHubCallCountsDto(val calls: Int, val serverErrors: Int, val network: Int, val rateLimited: Int, val auth: Int)

/** [errorClass]: `server_error`, `network`, `rate_limited` or `auth`; [message] is scrubbed. */
@Serializable
data class GitHubLastErrorDto(
    val at: String,
    @kotlinx.serialization.SerialName("class") val errorClass: String,
    val status: Int?,
    val requestId: String?,
    val message: String,
)

/** [own]: null when the caller has no GitHub token. Other tokens appear only as a count and one anonymous minimum. */
@Serializable data class GitHubRateLimitsDto(val own: GitHubOwnRateLimitsDto?, val otherTokens: Int, val lowestOther: GitHubRateLimitDto?)

@Serializable data class GitHubOwnRateLimitsDto(val rest: GitHubRateLimitDto?, val graphql: GitHubRateLimitDto?)

@Serializable data class GitHubRateLimitDto(val limit: Int, val remaining: Int, val resetAt: String, val observedAt: String)

/** An image provider of the catalogue (`GET /api/config`); the web renders whatever is listed. */
@Serializable data class ImageProviderInfoDto(
    val id: String, val label: String, val models: List<String>, val defaultModel: String, val supportsTransparency: Boolean,
    val keyPlaceholder: String,
    /** `api_key` or `device_login` (connected through the `/me/image-provider/codex/login` flow). */
    val auth: String = "api_key",
    val available: Boolean = true,
    val unavailableReason: String? = null,
)

/** A Codex device login of the caller (`/api/me/image-provider/codex/login`); URL and code only while `pending`. */
@Serializable data class CodexLoginDto(
    val status: String,
    val verificationUrl: String? = null,
    val userCode: String? = null,
    val expiresAt: String? = null,
    val error: String? = null,
)
@Serializable data class ImageLimitsDto(val maxPerRequest: Int, val maxPerTurn: Int, val maxPerStage: Int, val maxEdge: Int)
@Serializable data class ImageConfigDto(val providers: List<ImageProviderInfoDto>, val limits: ImageLimitsDto)

/** Where an image is selected for use; [locked] while a run that took it is not failed or cancelled. */
@Serializable data class ImageSelectionDto(val issueNumber: Int, val name: String, val usedByRunId: String?, val locked: Boolean)

/** A generated image (docs/ARCHITECTURE.md §6 "Generated images"); bytes at `GET /api/images/{id}`. */
@Serializable data class GeneratedImageDto(
    val id: String, val repo: String, val origin: String, val sessionId: String, val owner: OwnerDto,
    val provider: String, val model: String, val prompt: String, val purpose: String,
    val mediaType: String, val size: Long, val width: Int, val height: Int, val transparent: Boolean, val createdAt: String,
    val selection: ImageSelectionDto?,
)

@Serializable data class FeedFrame(
    val type: String,
    val session: AgentSessionDto? = null,
    val run: RunDto? = null,
    val repo: String? = null,
    val issue: IssueDto? = null,
    /** `session_closed`: the id of the chat session that was closed. */
    val sessionId: String? = null,
    /** `release`: the release after the change. */
    val release: ReleaseDto? = null,
    /** `release_deleted`: the id of the deleted release. */
    val releaseId: String? = null,
    /** `sandbox_approval`: the project's approval after the change; null when it was revoked. */
    val approval: SandboxApprovalDto? = null,
    /** `sandboxes` (admins only): the run whose sandbox changed. */
    val runId: String? = null,
    /** `sandboxes`: `created`, `removed` or `stopped`. */
    val change: String? = null,
    /** `project`: a project (repository) created through Agern, in list shape. */
    val project: ProjectDto? = null,
)

object RunStatus {
    const val QUEUED = "queued"; const val SPEC = "spec"; const val BUILDING = "building"
    const val REVIEWING = "reviewing"; const val APPROVING = "approving"; const val MERGED = "merged"
    const val NEEDS_HUMAN = "needs_human"; const val FAILED = "failed"; const val CANCELLED = "cancelled"
    /** Passed every reviewer under [MergePolicy.GITHUB]: the pull request waits on GitHub; Agern follows it. */
    const val READY = "ready"
    /**
     * Approved, but the checks on the pull request's head commit have not passed yet: merges by itself when they do
     * (docs/ARCHITECTURE.md §6 "Checks before a merge"). Survives a restart, like [NEEDS_HUMAN].
     */
    const val WAITING_FOR_CHECKS = "waiting_for_checks"
    /**
     * A review run whose reviewers asked for changes, or whose pull request must be updated before it can be merged: the
     * review was posted on the pull request (docs/ARCHITECTURE.md §6 "Review runs"). Terminal.
     */
    const val CHANGES_REQUESTED = "changes_requested"
    val ACTIVE = setOf(QUEUED, SPEC, BUILDING, REVIEWING, APPROVING, WAITING_FOR_CHECKS, NEEDS_HUMAN)
    val TERMINAL = setOf(MERGED, FAILED, CANCELLED, READY, CHANGES_REQUESTED)
    val ALL = ACTIVE + TERMINAL
}

/** Release states (docs/ARCHITECTURE.md §6 "Releases"). */
object ReleaseStatus {
    const val PLANNING = "planning"; const val SCHEDULED = "scheduled"
    const val BUILDING = "building"; const val PAUSED = "paused"; const val CANCELLED = "cancelled"
    /** Nothing is left to build (every issue merged, held or skipped); waits for its owner's approval. */
    const val READY = "ready"
    /** Merged into the default branch; final and read-only (history). */
    const val RELEASED = "released"
    /** Not started yet: planning rules apply (a scheduled release is still a plan with a start time). */
    val PLANNED = setOf(PLANNING, SCHEDULED)
    /** Started: has an owner and a branch. */
    val STARTED = setOf(BUILDING, PAUSED, READY, RELEASED, CANCELLED)
    /**
     * Building or paused: started and not yet ready. Not every one occupies a building slot: a release paused for
     * [PauseReason.HELD] does not (docs/ARCHITECTURE.md §6 "Building slots").
     */
    val ACTIVE = setOf(BUILDING, PAUSED)
    /** Final: kept as history. */
    val FINISHED = setOf(RELEASED, CANCELLED)
}

/** How a `ready` release reaches the default branch (docs/ARCHITECTURE.md §6 "Releasing", "Release mode"). */
object ReleaseMode {
    /** Waits in `ready` for its owner's approval (the default). */
    const val MANUAL = "manual"
    /** Merged by Agern with the owner's token once it is complete, conflict-free and its checks are green. */
    const val AUTOMATIC = "automatic"
    val ALL = setOf(MANUAL, AUTOMATIC)
}

/** The checks (commit statuses and check runs) on the release pull request's head commit. */
object ReleaseChecksState {
    /** Not read yet, or could not be read. */
    const val UNKNOWN = "unknown"
    /**
     * The head commit has no checks yet, but was first seen less than the settle period ago: CI may not have registered
     * its checks yet. Not green.
     */
    const val AWAITING = "awaiting"
    /** The head commit has had no checks at all for the whole settle period: counts as green. */
    const val NONE = "none"
    const val PENDING = "pending"; const val PASSED = "passed"; const val FAILED = "failed"
    val GREEN = setOf(NONE, PASSED)
}

/** Whether the release pull request merges cleanly into the default branch, as last checked. */
object ReleaseMergeState {
    const val UNKNOWN = "unknown"; const val CLEAN = "clean"; const val CONFLICT = "conflict"
}

/** How a release is merged into the default branch: never squashed, so each issue stays one commit. */
object ReleaseMergeMethod {
    const val REBASE = "rebase"; const val MERGE = "merge"; const val UNAVAILABLE = "unavailable"
}

/** The state of an issue within a release. */
object ReleaseIssueState {
    const val WAITING = "waiting"; const val RUNNING = "running"; const val MERGED = "merged"
    const val HELD = "held"; const val SKIPPED = "skipped"
}

/** Why a release is paused. */
object PauseReason {
    const val MANUAL = "manual"; const val USAGE_LIMIT = "usage_limit"; const val CREDENTIALS = "credentials"
    /** The next issue could not start because GitHub or the Claude API could not be reached; it resumes by itself. */
    const val NETWORK = "network"
    /**
     * Between two issues, while Agern upgrades itself (docs/ARCHITECTURE.md §9 "Automatic upgrades"): it resumes by
     * itself after the restart, or at its `resume_at` when the upgrade has not started; a failed upgrade leaves it paused.
     */
    const val UPGRADE = "upgrade"
    /**
     * Pauses that wait for a person: such a release is *held* and occupies no building slot of its project
     * (docs/ARCHITECTURE.md §6 "Building slots"); its resume needs a free one. The others keep their slot.
     */
    val HELD = setOf(MANUAL, CREDENTIALS)
}

object SessionStatus {
    const val STARTING = "starting"; const val RUNNING = "running"; const val IDLE = "idle"
    const val DONE = "done"; const val FAILED = "failed"; const val STOPPED = "stopped"
}

fun issueKindFromLabels(labels: List<String>): String {
    val l = labels.map { it.lowercase() }
    return when {
        "bug" in l -> "bug"
        "enhancement" in l || "feature" in l -> "feature"
        else -> "task"
    }
}

// ------------------------------------------------------------------ project files (docs/ARCHITECTURE.md §5 "Project files")

/** One file of a project's file store: metadata only, never content. */
@Serializable
data class ProjectFileDto(
    /** Stable across replacements. */
    val id: String,
    val name: String,
    val size: Long,
    /** Lower-case hex of the current version's SHA-256, computed by the server. */
    val sha256: String,
    /** 1, plus one per replacement. */
    val version: Int,
    val note: String?,
    /** Whether the bytes may be downloaded through the browser (default false). */
    val downloadable: Boolean,
    /** Who uploaded the current version and when; null when that user no longer exists. */
    val uploadedBy: OwnerDto?,
    val uploadedAt: String,
)

/** An upload in flight (resumable): [received] of [size] bytes are on the server. */
@Serializable
data class ProjectFileUploadDto(
    val id: String,
    val name: String,
    val size: Long,
    val received: Long,
    /** The SHA-256 the uploader declared (checked at completion); null when none was given. */
    val sha256: String?,
    val note: String?,
    val createdBy: OwnerDto?,
    val createdAt: String,
    val touchedAt: String,
    /** When the upload is discarded unless more bytes arrive (24 hours after the last write). */
    val expiresAt: String,
    /** The id of the file this upload replaces when completed; null for a new name. */
    val replaces: String? = null,
)

/** Bytes used, counted from the current versions' sizes. */
@Serializable data class ProjectFilesUsageDto(val files: Int, val projectBytes: Long, val totalBytes: Long)

/** The server's limits (FACTORY_PROJECT_FILES_MAX_*_MB, and the fixed file count). */
@Serializable data class ProjectFilesLimitsDto(val maxFileBytes: Long, val maxProjectBytes: Long, val maxTotalBytes: Long, val maxFiles: Int)

/** `GET /api/projects/{repo}/files`. */
@Serializable
data class ProjectFilesDto(
    val repo: String,
    /** The caller may upload, replace, delete and change files (an admin, or on [managers]). */
    val canManage: Boolean,
    val files: List<ProjectFileDto>,
    /** The users on the repository's file managers list (admins manage without being listed). */
    val managers: List<OwnerDto>,
    val usage: ProjectFilesUsageDto,
    val limits: ProjectFilesLimitsDto,
    /** Uploads in flight; only for callers who can manage files (empty otherwise). */
    val uploads: List<ProjectFileUploadDto> = emptyList(),
)

/** A project file a run had (its snapshot): no content, no paths on the host. */
@Serializable
data class RunProjectFileDto(
    val name: String, val size: Long, val sha256: String, val version: Int,
    /** The run's approved sandbox definition names the file under `files:`. */
    val required: Boolean = false,
    /** The hash the previous run of the same repository recorded for this name, only when it differs. */
    val previousSha256: String? = null,
)

/** `RunDto.projectFiles`: the files of [repo] (the repository the run changes) the run got. */
@Serializable data class RunProjectFilesDto(val repo: String, val files: List<RunProjectFileDto>)

/** One repository in the admin overview: counts only, never file names. */
@Serializable data class AdminProjectFilesRepoDto(val repo: String, val files: Int, val bytes: Long)

/** `GET /api/admin/project-files`. */
@Serializable
data class AdminProjectFilesDto(
    val totalBytes: Long,
    val limits: ProjectFilesLimitsDto,
    val repos: List<AdminProjectFilesRepoDto>,
)

@Serializable data class CreateProjectFileUploadReq(val name: String, val size: Long, val sha256: String? = null, val note: String? = null)
@Serializable data class UpdateProjectFileReq(val note: String? = null, val downloadable: Boolean? = null)
@Serializable data class ProjectFileManagersReq(val usernames: List<String> = emptyList())

// ---------------------------------------------------------------- time and cost (docs/ARCHITECTURE.md §6 "Time and cost")

/**
 * The cost of a set of agent sessions. [usd] is the sum of each session's final `costUsd` (the session's total, so each
 * session counts once); [apiKeyUsd] is the part launched on an API key, [subscriptionUsd] the rest (OAuth token or no
 * recorded kind: an API-equivalent amount, not what was billed). [runningSessions] have no cost yet because they are still
 * running; [unknownSessions] ended without reporting one, so [usd] is a lower bound when it is > 0.
 */
@Serializable
data class CostDto(
    val usd: Double, val apiKeyUsd: Double, val subscriptionUsd: Double,
    val sessions: Int, val turns: Int, val runningSessions: Int, val unknownSessions: Int,
)

/**
 * The time of a run, an issue or a release: [elapsedMs] is its window, [workingMs] the part in which at least one stage
 * agent ran (parallel agents count once), [waitingMs] the rest. [running]: the window ends now (it grows); [working]: a
 * stage agent of the scope is starting or running.
 */
@Serializable
data class TotalsTimeDto(val elapsedMs: Long, val workingMs: Long, val waitingMs: Long, val running: Boolean, val working: Boolean)

/** One row of a breakdown by role or kind of work; [agentMs] adds up each stage agent's own time (not a union). */
@Serializable data class TotalsRowDto(val key: String, val cost: CostDto, val agentMs: Long)

/** `GET /api/runs/{id}/totals`. */
@Serializable
data class RunTotalsDto(
    val runId: String, val time: TotalsTimeDto, val cost: CostDto,
    val byRole: List<TotalsRowDto>, val byWork: List<TotalsRowDto>,
)

/** One issue of a release, over every run of the issue in the release. */
@Serializable data class IssueTotalsDto(val number: Int, val runs: Int, val time: TotalsTimeDto, val cost: CostDto)

/** The runs of a release that belong to no issue in its list (sync runs, runs of issues taken out). */
@Serializable data class OtherTotalsDto(val runs: Int, val cost: CostDto)

/**
 * Another `building` or `paused` release of the same project, for `GET /api/releases/{id}/building`. [held]: paused for
 * [PauseReason.HELD], so it occupies no building slot. [files]: the paths both releases' linked runs' specs name
 * (docs/ARCHITECTURE.md §6 "Building slots"), sorted, at most [dk.egernet.factory.pipeline.Overlaps.MAX_FILES].
 */
@Serializable
data class ReleaseBuildingOtherDto(
    val id: String, val name: String, val status: String, val pauseReason: String?, val held: Boolean, val owner: String?,
    val files: List<String>,
)

/**
 * `GET /api/releases/{id}/building`: the project's [limit] of releases building at once, how many occupy a slot now
 * ([inProgress], this release included when it does) and the [others] that are building or paused, oldest started first.
 */
@Serializable
data class ReleaseBuildingDto(val limit: Int, val inProgress: Int, val others: List<ReleaseBuildingOtherDto>)

/** `GET /api/releases/{id}/totals`: [issues] in build order; the other fields cover every run of the release. */
@Serializable
data class ReleaseTotalsDto(
    val releaseId: String, val time: TotalsTimeDto, val cost: CostDto, val runs: Int, val runIds: List<String>,
    val issues: List<IssueTotalsDto>, val other: OtherTotalsDto?,
    val byRole: List<TotalsRowDto>, val byWork: List<TotalsRowDto>,
)

// ------------------------------------------------------------------ confirmations (docs/ARCHITECTURE.md §7 "Confirmations")

object ConfirmationKind {
    const val APPROVE_RUN = "approve_run"
    const val UPDATE_RUN = "update_run"
    const val APPROVE_RELEASE = "approve_release"
    const val DEPLOY_EXEC = "deploy_exec"
    const val DEPLOY_COPY = "deploy_copy"
    /** Only for issues written by someone outside the project (docs/ARCHITECTURE.md §6 "Text from outsiders"). */
    const val START_RUN = "start_run"
    const val ASSIGN_ISSUES = "assign_issues"
    /** A chat's own branch, when it changes protected files (docs/ARCHITECTURE.md §7 "Branches of a chat"). */
    const val PUSH_BRANCH = "push_branch"
}

object ConfirmationStatus {
    const val PENDING = "pending"
    const val RUNNING = "running"
    const val DONE = "done"
    const val FAILED = "failed"
    const val DECLINED = "declined"
    const val EXPIRED = "expired"
    /** What it was asked for changed before it was confirmed. */
    const val LAPSED = "lapsed"
}

/** One line of what a confirmation covers; [code]: shown verbatim in full (e.g. a command). Untrusted text. [url]: a page on GitHub about it. */
@Serializable data class ConfirmationDetailDto(val label: String, val value: String, val code: Boolean = false, val url: String? = null)

/**
 * Something a chat agent or a personal MCP token asked for that its owner confirms or declines in the web UI. [details] is
 * the exact target; [warnings] what the person should notice first. [source] `chat` ([sessionId]) or `token` ([tokenName]).
 */
@Serializable
data class ConfirmationDto(
    val id: String, val kind: String, val repo: String, val title: String,
    val details: List<ConfirmationDetailDto>, val warnings: List<String> = emptyList(),
    val source: String, val sessionId: String? = null, val tokenName: String? = null,
    val status: String, val result: String? = null, val createdAt: String, val expiresAt: String, val decidedAt: String? = null,
    /** The page about it in the web UI (a path), when there is one. */
    val link: String? = null,
    /** Names the difference to read before confirming (`GET /api/confirmations/{id}/diff`); null when there is none. */
    val diffKey: String? = null,
    /** False when a part of that difference cannot be shown; it cannot be confirmed then. */
    val showable: Boolean = true,
)

/**
 * A protected file of a chat's push. [change]: as [RunWorkflowFileDto.change], or [SAME] when the branch changed it to what the
 * base branch has now. [diff] from the base branch's version now to the commit's; null when same, or [notShown] says why.
 * [path] and [diff] are untrusted text.
 */
@Serializable
data class ConfirmationFileDto(val path: String, val change: String, val notes: List<String> = emptyList(), val diff: String? = null, val notShown: String? = null) {
    companion object { const val SAME = "same" }
}

@Serializable data class ConfirmationDiffDto(val key: String, val base: String, val files: List<ConfirmationFileDto>)
