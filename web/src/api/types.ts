// Types mirror docs/ARCHITECTURE.md §8 exactly. Change the contract first, then this file.

export type CredentialKind = 'oauth_token' | 'api_key';

export type User = {
  id: string;
  username: string;
  displayName: string;
  isAdmin: boolean;
  githubLogin: string | null;
  hasGithubToken: boolean;
  hasClaudeCredential: boolean;
  claudeCredentialKind: CredentialKind | null;
  twoFactorEnabled: boolean;
  /** ISO timestamp while the second factor is locked after too many wrong codes, else null. */
  twoFactorLockedUntil: string | null;
  /** `classic` (ghp_…) or `fine_grained` (github_pat_…); null without a token or when unknown. */
  githubTokenKind: 'classic' | 'fine_grained' | null;
  /** Classic tokens: the OAuth scopes GitHub reports for it; null without a token or for fine-grained tokens. */
  githubTokenScopes: string[] | null;
  /** The image provider id (from `ClientConfig.images.providers`) and model; null without a stored key. Never the key. */
  imageProvider: string | null;
  imageModel: string | null;
  /** An admin closed the account. */
  disabled: boolean;
  /** The login provider says the account does not exist any more. */
  missing: boolean;
};

/** One of the caller's web sessions (docs/ARCHITECTURE.md §4 "Sessions"). `userAgent` is what the browser said: plain text. */
export type WebSession = {
  id: string;
  createdAt: string;
  lastUsedAt: string;
  expiresAt: string;
  remote: string | null;
  userAgent: string | null;
  current: boolean;
};

/** A computer that may change things in the caller's name (docs/ARCHITECTURE.md §4 "Known computers"); `current`: this browser. */
export type KnownDevice = {
  id: string;
  createdAt: string;
  lastUsedAt: string;
  expiresAt: string;
  remote: string | null;
  userAgent: string | null;
  current: boolean;
};

/** One row of the audit log (docs/ARCHITECTURE.md §4 "Audit log"), newest first. `detail` and `username` are untrusted text. */
export type AuditEntry = {
  id: number;
  at: string;
  event: string;
  username: string | null;
  detail: string | null;
  remote: string | null;
  sessionId: string | null;
};

/**
 * A name on GitHub that now belongs to another repository than the one Agern has data for (docs/ARCHITECTURE.md §4
 * "Repository identity"). Nobody can use it before an admin decides.
 */
export type BlockedRepository = {
  name: string;
  /** null: Agern's data is from before it recorded ids, and older than the repository. */
  knownId: number | null;
  newId: number;
  since: string;
  data: { runs: number; releases: number; files: number; tokens: number; deployKey: boolean; deployApproval: boolean; settings: boolean };
};

/** Login is multi-step: password → (totp | enroll) → done. See §4 "Two-factor authentication". */
export type LoginStep =
  | { next: 'totp' }
  | { next: 'enroll'; secret: string; otpauthUri: string }
  | { next: 'done'; user: User; recoveryCodes?: string[] };

export type Project = {
  name: string;
  fullName: string;
  description: string | null;
  private: boolean;
  defaultBranch: string;
  language: string | null;
  openIssues: number;
  pushedAt: string | null;
  htmlUrl: string;
  activeAgents: number;
  activeRuns: number;
  /** `/api/projects/<repo>/icon?v=<version>`, or null without an icon (ARCHITECTURE §8 "Project icons"). */
  iconUrl: string | null;
  /**
   * The workspace definition (ARCHITECTURE §5 "Workspace projects"); null for a project that is one repository.
   * Filled by `GET /api/projects/{repo}` only (always null in the project list).
   */
  workspace?: Workspace | null;
  /** Settings an admin sets (ARCHITECTURE §6 "Merge policy"); the defaults without a stored row. */
  settings: ProjectSettings;
};

/**
 * How a project's runs reach the default branch (ARCHITECTURE §6 "Merge policy"): `automatic` = the approver agent may
 * merge; `owner_approves` = every merge waits for the run owner; `github` = Agern never merges, the team merges on GitHub.
 */
export type MergePolicy = 'automatic' | 'owner_approves' | 'github';
export const MERGE_POLICIES: MergePolicy[] = ['automatic', 'owner_approves', 'github'];

export type ProjectSettings = {
  mergePolicy: MergePolicy;
  /** GitHub logins requested as reviewers (policy `github` only). */
  reviewers: string[];
  /** Team slugs of the organisation requested as reviewers (policy `github` only). */
  teamReviewers: string[];
  /**
   * The branch new runs start from, open their pull request against and merge into (ARCHITECTURE §6 "Base branch");
   * null = the repository's default branch.
   */
  baseBranch: string | null;
  /** Tag the merge commit when a release is released (ARCHITECTURE §6 "Tag and GitHub release"). */
  releaseTag: boolean;
  /** The tag's name; `{name}` is replaced by the release's name (default `v{name}`). */
  releaseTagPattern: string;
  /** Who creates the GitHub release for the tag: nobody, Agern, or the repository's own workflow. */
  githubRelease: GitHubReleaseMode;
  /**
   * Re-run failed GitHub Actions jobs once per head commit when a required check was cancelled, timed out, did not start or
   * failed on infrastructure (ARCHITECTURE §6 "Checks before a merge"). Default true.
   */
  rerunChecks: boolean;
  /**
   * How many releases of the project may occupy a building slot at once, 1 to 10 (ARCHITECTURE §6 "Building slots").
   * A release paused by a person or for a missing credential occupies none. Default 1.
   */
  maxBuildingReleases: number;
};

/** The bounds of [ProjectSettings.maxBuildingReleases]. */
export const MIN_BUILDING_RELEASES = 1;
export const MAX_BUILDING_RELEASES = 10;

export type GitHubReleaseMode = 'off' | 'agern' | 'workflow';

/** `existed`: already there; `conflict`: the tag is at another commit, Agern did not move it (tags only). */
export type ReleaseTagState = 'pending' | 'created' | 'existed' | 'conflict' | 'failed';

/**
 * The tag of a released release's merge commit. `sha`: the commit the tag is at (the other one for `conflict`);
 * `detail`: why it failed (GitHub's text, untrusted).
 */
export type ReleaseTag = { name: string; state: ReleaseTagState; sha?: string | null; url?: string | null; detail?: string | null };

/** The GitHub release of the tag; `state` is null for mode `workflow` (left to the repository's workflow). */
export type ReleaseGitHubRelease = {
  mode: 'agern' | 'workflow';
  state?: Exclude<ReleaseTagState, 'conflict'> | null;
  url?: string | null;
  detail?: string | null;
};

/** A member repository of a workspace, as the caller sees it. */
export type WorkspaceMember = {
  directory: string;
  repository: string;
  /** The effective base branch; for an inaccessible member the declared one (possibly null). */
  branch: string | null;
  label: string;
  /** Whether the caller's own GitHub token can read the repository. */
  accessible: boolean;
  /** The member is a git submodule of the workspace repository; Agern bumps its pointer after a run merges. */
  submodule: boolean;
};

export type Workspace = {
  /** Where the definition comes from: the workspace file, or the submodules (`.gitmodules`) when there is none. */
  path: '.agern/workspace.yml' | '.gitmodules';
  valid: boolean;
  errors: string[];
  /** Empty when the definition is invalid. */
  members: WorkspaceMember[];
  /** Paths of submodules that are not members (another organization): fetched as context, never a run's target. */
  contextOnly: string[];
  /** Member labels that do not exist in the workspace repository (Agern could not create them); [] when all exist. */
  missingLabels: string[];
};

/** `POST /api/projects/{repo}/workspace/labels`: the member labels created now, and those still missing. */
export type MemberLabelsResult = { created: string[]; missing: string[] };

/** Largest project icon the server accepts (1 MiB); used for the client pre-check and by the mock. */
export const PROJECT_ICON_MAX_BYTES = 1_048_576;

/** The types a project icon may be (four raster types and SVG); the server decides by the bytes, this only filters the file picker. */
export const PROJECT_ICON_TYPES = ['image/png', 'image/jpeg', 'image/webp', 'image/gif', 'image/svg+xml'];

export type IssueKind = 'feature' | 'bug' | 'task';

/** Workflow files of a run's branch that wait for its owner (docs/ARCHITECTURE.md §6 "Workflow files"). */
export type RunWorkflowReview = {
  /** Names exactly this set of files and contents; sent with the decision. */
  key: string;
  base: string;
  headSha: string;
  /** Untrusted paths. `outdated`: the branch did not change it, but the base branch has another version now. */
  files: { path: string; change: 'changed' | 'deleted' | 'outdated' }[];
  /** False when the difference is too large to be shown; it cannot be allowed then. */
  showable: boolean;
};

/** A pull request's commit and base branch as an approval covers them (docs/ARCHITECTURE.md §6 "What an approval covers"). */
export type RunMergeTarget = {
  headSha: string;
  base: string;
  /** Agern's reviewers looked at exactly this commit into this base. */
  reviewed: boolean;
  /** Why the last approval ended without a merge. */
  lapsed?: string | null;
  /** The protected files the commit changes, at most 50 of `protectedCount`; null while not looked at. */
  protectedPaths?: string[] | null;
  protectedCount?: number;
  /** Why the changed files could not all be read; a person must confirm the commit then too. */
  protectedError?: string | null;
};

/** What a release's current commits contain that a person must look at (docs/ARCHITECTURE.md §6 "What an approval covers"). */
export type ReleaseHeadReview = {
  key: string;
  foreignCommits?: number;
  error?: string | null;
  protectedPaths?: string[];
  protectedCount?: number;
};

export type ConfirmationStatus = 'pending' | 'running' | 'done' | 'failed' | 'declined' | 'expired' | 'lapsed';

/** Something an agent or a personal MCP token asked for, which its owner decides (docs/ARCHITECTURE.md §7 "Confirmations"). */
export type Confirmation = {
  id: string;
  kind: string;
  repo: string;
  title: string;
  /** Exactly what is confirmed. Untrusted text; `code`: shown verbatim; `url`: a page on GitHub about it. */
  details: { label: string; value: string; code?: boolean; url?: string | null }[];
  warnings?: string[];
  source: 'chat' | 'token';
  sessionId?: string | null;
  tokenName?: string | null;
  status: ConfirmationStatus;
  result?: string | null;
  createdAt: string;
  expiresAt: string;
  decidedAt?: string | null;
  link?: string | null;
  /** Names the difference to read before confirming (`confirmationDiff`); null when there is none. */
  diffKey?: string | null;
  /** False when a part of that difference cannot be shown; it cannot be confirmed then. */
  showable?: boolean;
};

/** A protected file of a chat's push, from the base branch's version now to the commit's. */
export type ConfirmationFile = {
  /** Untrusted. */
  path: string;
  /** As for a run's workflow files; `same`: changed by the branch, but to what the base branch has now. */
  change: RunWorkflowReview['files'][number]['change'] | 'same';
  /** What the difference alone does not say, e.g. that it is a symbolic link. */
  notes?: string[];
  /** Untrusted text. Null when `same`, or when `notShown` says why. */
  diff?: string | null;
  notShown?: string | null;
};

export type ConfirmationDiff = { key: string; base: string; files: ConfirmationFile[] };

export type Issue = {
  /** Written by someone who is not a member of the project: read it before starting a run. */
  outsideAuthor?: boolean;
  number: number;
  title: string;
  state: 'open' | 'closed';
  kind: IssueKind;
  labels: { name: string; color: string }[];
  author: string;
  assignees: string[];
  comments: number;
  createdAt: string;
  updatedAt: string;
  htmlUrl: string;
  body?: string;
  activeRunId: string | null;
  /** The release the issue is planned in; null when it is in none. */
  release: { id: string; name: string } | null;
  /** Images selected for this issue in a chat. */
  imageCount: number;
  /** Workspace projects: the members whose label the issue carries; empty otherwise. */
  workspaceMembers?: { directory: string; repository: string }[];
};

/**
 * `planning` until started (`scheduled` while a start time is set); then `building` / `paused`; `ready` when nothing
 * is left to build (waits for the owner's approval); `released` once merged into the default branch, or `cancelled`
 * (docs/ARCHITECTURE.md §6 "Releases"). Unknown states (from a newer server) render as text.
 */
export type ReleaseStatus = 'planning' | 'scheduled' | 'building' | 'paused' | 'ready' | 'released' | 'cancelled';

/** Whether the release pull request merges cleanly into the default branch, as last checked. */
export type ReleaseMergeState = 'unknown' | 'clean' | 'conflict';

/** How approval merges the release (never squashed): `unavailable` when the repository only allows squash merges. */
export type ReleaseMergeMethod = 'rebase' | 'merge' | 'unavailable';
/** How a ready release reaches the default branch: the owner's approval, or Agern by itself once it is green. */
export type ReleaseMode = 'manual' | 'automatic';
/**
 * The checks on the release pull request's head commit. `awaiting`: none yet, but the commit is younger than the settle
 * period (CI may not have registered its checks); `none` (no checks for the whole period) counts as green.
 */
export type ReleaseChecksState = 'unknown' | 'awaiting' | 'none' | 'pending' | 'passed' | 'failed';
/**
 * The checks on a release pull request's head commit. `passed` / `total` count them (required checks that have not
 * reported included); `items` are the checks that have not passed (at most 50); `ruleBlockers` are other rules of the
 * target branch the merge would violate. Names, details and URLs come from GitHub (untrusted).
 */
export type ReleaseChecks = {
  state: ReleaseChecksState;
  detail: string | null;
  sha: string | null;
  passed?: number;
  total?: number;
  items?: RunCheckItem[];
  ruleBlockers?: string[];
};

/**
 * What the checks and GitHub's rules let a merge of a ready release do now (docs/ARCHITECTURE.md §6 "Releasing"):
 * `byRules` means GitHub's rules enforce it, so no approval can go over it. `reason` is the blocker for `blocked`.
 */
export type ReleaseGate = {
  state: 'clear' | 'waiting' | 'blocked';
  byRules: boolean;
  passed: number;
  total: number;
  reason: string | null;
};

/** An approval that waits for the checks ("Approved, waiting for checks"). */
export type ReleaseApproval = { by: Owner; at: string };

export type ReleaseEventKind =
  | 'approved'
  | 'approval_withdrawn'
  | 'checks_failed'
  | 'merge_refused'
  | 'released'
  | 'tagged'
  | 'tag_problem'
  | 'github_release';

/** One entry of a release's approval history; `actor` is a username (null: Agern). */
export type ReleaseEvent = { at: string; kind: ReleaseEventKind; actor: string | null; text: string };

/** A scheduled start that did not happen (docs/ARCHITECTURE.md §6 "Scheduled start"). */
export type ReleaseStartFailure = { at: string; owner: Owner; reason: string };

/** Where an issue is in its release's build. All issues of a `planning` release are `waiting`. */
export type ReleaseIssueState = 'waiting' | 'running' | 'merged' | 'held' | 'skipped';

/** An issue as planned in a release: title and kind as they were when it was assigned. */
export type ReleaseIssue = {
  number: number;
  title: string;
  kind: IssueKind;
  state: ReleaseIssueState;
  /** The issue's latest release run. */
  runId: string | null;
  /** Why it is held or skipped, or that it will be built again. */
  note: string | null;
  /** The pull request of its run into the release branch. */
  prNumber: number | null;
  prUrl: string | null;
  /** A waiting issue retried with `continue`, `step` or `update` from `runId`; null when it is built from scratch. */
  retryMode?: 'continue' | 'step' | 'update' | null;
  /** The member repository the issue's run targets; null without a run or for the project (workspace) repository. */
  targetRepo: string | null;
  /** That member's directory in the workspace; null like `targetRepo`. */
  targetDir: string | null;
  /** While the issue is `running` and its run waits for the network: that run's wait. */
  waiting?: RunWait | null;
  /** From its run: whether "Update and merge" can start now, the update rounds used and the limit. */
  updateAvailable?: boolean;
  updateRounds?: number;
  maxUpdateRounds?: number;
  /** The one-line summary of its run's latest update round, if it had one. */
  updateSummary?: string | null;
  /**
   * Open blockers of its run's structured escalation while that run needs a human; null otherwise or without blockers
   * (docs/ARCHITECTURE.md §6 "Escalation blockers").
   */
  openBlockers?: number | null;
  /** How many screenshots the linked run's reviewers attached; the row links to them when there are any. */
  screenshots?: number;
  /**
   * An external pull request in the build order (docs/ARCHITECTURE.md §6 "External pull requests"): `number` and `title`
   * are the pull request's, and `runId` is its latest review run of the release.
   */
  pull?: boolean;
};

/** The checks of an external pull request's head commit. */
export type ReleasePullChecks = { state: 'passed' | 'failed' | 'pending' | 'none' | 'unknown'; detail: string | null };

/**
 * A pull request against a release's branch that Agern did not open (docs/ARCHITECTURE.md §6 "External pull requests").
 * Title, author, head ref and checks detail are untrusted text from GitHub.
 */
export type ReleasePull = {
  repo: string;
  number: number;
  title: string;
  /** Only `https://`; null otherwise. */
  url: string | null;
  author: string;
  headRef: string;
  fork: boolean;
  /** `owner/name` of the fork; null for the same repository or a deleted fork. */
  headRepo: string | null;
  draft: boolean;
  state: 'open' | 'merged' | 'closed';
  checks: ReleasePullChecks | null;
  /** The newest review run of the pull request (release-linked or not); null when none, or for a member repository. */
  review: { runId: string; status: RunStatus } | null;
  /** An item of this release's order. */
  ordered: boolean;
  /** Why "Review" cannot start a review run now; null when it can, or when it is not open. */
  reviewBlocked: string | null;
};

/**
 * A run that lost the network (GitHub or the Claude API) and waits before it tries again (docs/ARCHITECTURE.md §6
 * "Transient failures"). `attempt`: failed attempts so far (≥ 1); `detail`: what failed. Instants are ISO-8601.
 */
export type RunWait = {
  reason: 'network';
  since: string;
  nextAttemptAt: string;
  attempt: number;
  detail: string;
};

/** The state of one repository's release pull request in a multi-repository release. */
export type ReleaseRepoState = 'none' | 'open' | 'merged';

/**
 * One repository of a release that spans several (a workspace project): its `release/<name>` branch and release pull
 * request. `accessible` false: the viewer cannot read the repository, so `prNumber`, `prUrl`, `checks` and
 * `mergeCommit` are null.
 */
export type ReleaseRepo = {
  repo: string;
  /** The member's directory in the workspace; null for the project (workspace) repository. */
  directory: string | null;
  submodule: boolean;
  baseBranch: string | null;
  /** `release/<name>`. */
  branch: string;
  state: ReleaseRepoState;
  prNumber: number | null;
  prUrl: string | null;
  mergeState: ReleaseMergeState;
  mergeMethod: ReleaseMergeMethod | null;
  checks: ReleaseChecks | null;
  mergedAt: string | null;
  mergeCommit: string | null;
  /** The merged issues built in this repository. */
  issues: number[];
  accessible: boolean;
};

export type ReleasePauseReason = 'manual' | 'usage_limit' | 'credentials' | 'network' | 'upgrade';

/**
 * The automatic upgrade the server knows about (`GET /api/admin/upgrade`, docs/ARCHITECTURE.md §9 "Automatic upgrades").
 * `installing`: an install is under way; `available`: a newer version waits (fresh report); `none`: the last check found
 * nothing newer; `unknown`: no check reported in the last 45 minutes. Instants are ISO.
 */
export type UpgradeState = 'installing' | 'available' | 'none' | 'unknown';

export type UpgradeStatus = {
  runningVersion: string;
  state: UpgradeState;
  availableVersion?: string | null;
  channel?: string | null;
  checkedAt?: string | null;
  /** Only in `available`: what the upgrade waits for, as a sentence fragment. */
  waitingFor?: string | null;
  activeRuns: number;
  busyAgents: number;
  /** Releases paused with reason `upgrade`. */
  pausedReleases: { id: string; repo: string; name: string }[];
  installingVersion?: string | null;
  installingSince?: string | null;
  /** The last failed upgrade, in any state. */
  failure?: { version: string; message: string; at: string } | null;
};

/** A named plan of issues for one project (docs/ARCHITECTURE.md §6 "Releases"). */
export type Release = {
  /** What an approval given now covers; sent back with it. */
  approvalKey?: string | null;
  headReview?: ReleaseHeadReview | null;
  id: string;
  repo: string;
  name: string;
  description: string;
  status: ReleaseStatus;
  createdBy: Owner;
  createdAt: string;
  /** Strictly increases on every change. */
  updatedAt: string;
  /** In build order. */
  issues: ReleaseIssue[];
  /** Who scheduled or started the release (its runs use this user's credentials); null while `planning`. */
  owner: Owner | null;
  /** `release/<name>` once started. */
  branch: string | null;
  startedAt: string | null;
  endedAt: string | null;
  /** Set while `paused`. */
  pause: {
    reason: ReleasePauseReason;
    note: string | null;
    resumeAt: string | null;
    /** Reason `network`: when the current streak of failed starts began, and how many failed. */
    since?: string | null;
    attempt?: number | null;
  } | null;
  /** ISO instant of the scheduled start; set exactly while `scheduled`. */
  scheduledAt: string | null;
  /** The release this one waits behind: only while `scheduled` and its time has come. */
  waitingFor: { id: string; name: string } | null;
  /** The last scheduled start that did not happen; kept until the release is scheduled again. */
  startFailure: ReleaseStartFailure | null;
  /** The release pull request (`release/<name>` → `targetBranch`), opened when the release is ready and complete. */
  prNumber: number | null;
  prUrl: string | null;
  /** The default branch the release pull request merges into. */
  targetBranch: string | null;
  mergeState: ReleaseMergeState;
  /** How approval will merge (while `ready`) or how it merged (`released`); null until known. */
  mergeMethod: ReleaseMergeMethod | null;
  /** The last problem to show on the release page. */
  notice: string | null;
  readyAt: string | null;
  releasedAt: string | null;
  /** Who approved it (an automatic release: its owner); null when its pull request was merged on GitHub outside Agern. */
  releasedBy: Owner | null;
  /** The default branch's commit after the release merge. */
  mergeCommit: string | null;
  /** `manual` (default): waits for the owner's approval; `automatic`: merged by Agern once ready, clean and green. */
  mode: ReleaseMode;
  /** True when Agern merged it by itself (automatic mode). */
  releasedAutomatically: boolean;
  /** The checks on the release pull request, as last read; null until it has one. */
  checks: ReleaseChecks | null;
  /** The project's current merge policy: `github` refuses Agern's approval; anything but `automatic` refuses automatic mode. */
  mergePolicy?: MergePolicy;
  /**
   * Empty unless the release spans several repositories: then member repositories in merge order (untouched last),
   * followed by the project repository (`directory` null). The fields above describe the project repository's PR.
   */
  repositories: ReleaseRepo[];
  /** Commits on `targetBranch` that are not on the release branch, as last compared; null = not known. */
  behindBy?: number | null;
  /** The last evaluation found migrations of the release branch that collide with `targetBranch`'s. */
  migrationConflict?: boolean;
  /** "Bring up to date" is offered: ready, one repository, and a conflict, a branch behind or a migration conflict. */
  syncNeeded?: boolean;
  /** The release's latest run that brought it up to date, or null. */
  sync?: ReleaseSync | null;
  /** Null unless ready, complete and every unmerged release pull request is open. */
  gate?: ReleaseGate | null;
  /** The owner's approval that waits for the checks; null when there is none. */
  approval?: ReleaseApproval | null;
  /** The approval history, newest first (at most 50); empty in lists. */
  history?: ReleaseEvent[];
  /** The tag of the merge commit; null when none was decided. */
  tag?: ReleaseTag | null;
  /** The GitHub release for the tag; null when off or no tag was decided. */
  githubRelease?: ReleaseGitHubRelease | null;
  /** Neither released nor cancelled: the tag the project's current settings would create; null when tagging is off. */
  plannedTag?: string | null;
  /**
   * The pull requests against `branch` that Agern did not open, in every repository of the release: open ones by
   * ascending number, then at most 50 merged and closed ones, newest first.
   */
  pulls?: ReleasePull[];
};

/**
 * `running` (queued, building, reviewing), `done` (merged), `failed` (failed or cancelled, nothing pushed) or
 * `unreviewed` (failed or cancelled after its merge was pushed).
 */
export type ReleaseSyncState = 'running' | 'done' | 'failed' | 'unreviewed';

export type ReleaseSync = {
  runId: string;
  state: ReleaseSyncState;
  by: Owner;
  startedAt: string;
  endedAt?: string | null;
  pushedSha?: string | null;
  error?: string | null;
};

/**
 * Building or paused: started and not yet ready. Not every one occupies a building slot of its project: one paused by a
 * person or for a missing credential is held and does not ([isReleaseHeld]).
 */
export const isReleaseActive = (r: Release) => r.status === 'building' || r.status === 'paused';

/** Pause reasons that wait for a person: such a release is held and occupies no building slot. */
export const HELD_PAUSE_REASONS: readonly string[] = ['manual', 'credentials'];

/** Paused by a person or for a missing credential: occupies no building slot (ARCHITECTURE §6 "Building slots"). */
export const isReleaseHeld = (r: Pick<Release, 'status' | 'pause'>) =>
  r.status === 'paused' && HELD_PAUSE_REASONS.includes(r.pause?.reason ?? '');

/** Released or cancelled: kept as history. */
export const isReleaseFinished = (r: Release) => r.status === 'released' || r.status === 'cancelled';

/** Can take issues (owner-only once started): not released or cancelled. A `ready` one builds again for them. */
export const isReleaseOpen = (r: Release) => !isReleaseFinished(r);

/**
 * A `ready` release: `complete` (something merged, nothing held — only this can be approved), `incomplete` (held
 * issues) or `empty` (nothing merged, nothing held).
 */
export function releaseReadiness(r: Release): 'complete' | 'incomplete' | 'empty' {
  if (r.issues.some((i) => i.state === 'held')) return 'incomplete';
  return r.issues.some((i) => i.state === 'merged') ? 'complete' : 'empty';
}

/** The seven pipeline roles. */
export type StageRole = 'spec-writer' | 'builder' | 'security' | 'ux' | 'ui-design' | 'code' | 'approver';
/** `advisor`: the agent the owner talks to while a run needs a human (docs/ARCHITECTURE.md §6 "Conversation"). */
export type SessionKind = 'chat' | 'advisor' | StageRole;

/** Roles whose running agent accepts messages from the run's owner (docs/ARCHITECTURE.md §6). */
export const STEERABLE_ROLES: StageRole[] = ['spec-writer', 'builder'];

/** Answer to a message for a running pipeline agent. Always `queued`; a `system` event with `messageId` confirms pickup. */
export type AgentMessage = {
  status: 'queued';
  messageId: string;
  sessionId: string;
  runId: string | null;
  role: StageRole;
  note: string;
};
export type SessionStatus = 'starting' | 'running' | 'idle' | 'done' | 'failed' | 'stopped';

export type Owner = { username: string; displayName: string };

/** A personal MCP token (docs/ARCHITECTURE.md §7 "Personal tokens"); never carries the secret. */
export type McpToken = {
  id: string;
  name: string;
  repo: string;
  owner: Owner;
  createdAt: string;
  lastUsedAt: string | null;
  expiresAt: string;
  expired: boolean;
  /** May start runs, write to running agents and change what a release builds; the others only read, plan and ask. */
  mayStartWork: boolean;
};

/** The answer to creating a token: the only place the secret ever appears. */
export type CreatedMcpToken = { token: McpToken; secret: string; mcpUrl: string; serverName: string };

export type AgentSession = {
  id: string;
  repo: string;
  kind: SessionKind;
  model: string;
  status: SessionStatus;
  owner: Owner;
  title: string | null;
  runId: string | null;
  parentSessionId: string | null;
  issueNumber: number | null;
  createdAt: string;
  updatedAt: string;
  endedAt: string | null;
  costUsd: number | null;
  numTurns: number | null;
  lastActivity: string | null;
  /** True while an agent process exists. A chat is `idle` both with a process (waiting for input) and without. */
  live: boolean;
};

export type StageStatus = 'pending' | 'running' | 'done' | 'failed' | 'skipped';
export type Verdict = 'PASS' | 'CHANGES' | 'APPROVE' | 'ESCALATE';
/**
 * A reviewer's finding (docs/ARCHITECTURE.md §6 "Verdicts"). `detail` is always set: the old free text, or composed from
 * the structured parts. `problem` is set for the structured format. `previous`: the 1-based number of the same finding
 * in the role's previous verdict. `diffAnchor`: `diff-<sha256(file)>`, for a link into the pull request's files.
 * All text is untrusted agent output: Markdown through the Markdown component, or plain text.
 */
export type Finding = {
  severity: string;
  file: string | null;
  detail: string;
  line?: number | null;
  endLine?: number | null;
  problem?: string | null;
  impact?: string | null;
  reproduce?: string[];
  fix?: string | null;
  previous?: number | null;
  diffAnchor?: string | null;
};

export type Stage = {
  id: string;
  role: StageRole;
  /** 0 = the initial build; fix rounds are 1..Run.maxRounds. */
  round: number;
  /** The model this stage runs (or ran) with. */
  model: string;
  status: StageStatus;
  verdict: Verdict | null;
  summary: string | null;
  findings: Finding[];
  sessionId: string | null;
  startedAt: string | null;
  endedAt: string | null;
  /** Screenshots the stage's reviewer attached (only `ux` and `ui-design`), in attach order; empty for every other stage. */
  screenshots: Screenshot[];
  /** Images the stage's agent generated (only the spec-writer and the builder can), oldest first. */
  images: GeneratedImage[];
  /**
   * A warning the server recorded on the stage without failing it, e.g. "UI change reviewed without screenshots: …"
   * on the ux and ui-design stages of a round (docs/ARCHITECTURE.md §6 "Screenshots"). Null or absent: none.
   */
  warning?: string | null;
  /** A structured verdict's one-sentence headline; null or absent for the old format. */
  headline?: string | null;
  /** Reviewers: what was verified and found fine. */
  checked?: string[];
  /** The approver: what was run or checked, and non-blocking remarks. */
  evidence?: string[];
  notes?: string[];
};

/** A warning on a run: the stage warnings of one round, by the roles that carry it. Never fails the run. */
export type RunWarning = { round: number; roles: StageRole[]; text: string };

/** Where a chat image is selected; `locked` while a run that took it is not failed or cancelled. */
export type ImageSelection = { issueNumber: number; name: string; usedByRunId: string | null; locked: boolean };

/** An image an agent generated; the bytes are at `api.imageUrl(id)`. Prompt and purpose are untrusted text. */
export type GeneratedImage = {
  id: string;
  repo: string;
  origin: 'chat' | 'run';
  sessionId: string;
  owner: { username: string; displayName: string };
  provider: string;
  model: string;
  prompt: string;
  purpose: string;
  /** image/png, image/jpeg or image/webp (sniffed by the server). */
  mediaType: string;
  size: number;
  width: number;
  height: number;
  transparent: boolean;
  createdAt: string;
  selection: ImageSelection | null;
};

export type ImageProviderInfo = {
  id: string;
  label: string;
  /** Suggestions; any model name may be saved. */
  models: string[];
  defaultModel: string;
  supportsTransparency: boolean;
  keyPlaceholder: string;
  /** `device_login`: connected by signing in (Codex), not with an API key. */
  auth: 'api_key' | 'device_login';
  /** False when the provider cannot be used on this server (e.g. the CLI is not installed). */
  available: boolean;
  unavailableReason: string | null;
};

/** The caller's Codex device login; the URL and code are present only while `pending`. */
export type CodexLogin = {
  status: 'none' | 'pending' | 'connected' | 'failed' | 'expired';
  verificationUrl?: string | null;
  userCode?: string | null;
  expiresAt?: string | null;
  error?: string | null;
};

/** Payload of an `images` event: one successful `factory_generate_image` call. */
export type ImagesPayload = {
  requestId: string;
  provider: string;
  providerLabel: string;
  model: string;
  prompt: string;
  purpose: string;
  issueNumber?: number;
  images: { id: string; mediaType: string; width: number; height: number; size: number }[];
};

/** A screenshot a UX or UI design reviewer attached to its stage; the image is at `api.screenshotUrl(runId, id)`. */
export type Screenshot = {
  id: string;
  /** One line saying what the screenshot shows (untrusted text: render as plain text). */
  caption: string;
  /** image/png, image/jpeg, image/gif or image/webp (sniffed by the server). */
  mediaType: string;
  size: number;
  width: number;
  height: number;
  createdAt: string;
  /**
   * One side of a before/after pair (docs/ARCHITECTURE.md §6 "Screenshots"): the pair id (scoped to run and role,
   * untrusted text) and the side. Both absent or null for a plain screenshot.
   */
  pair?: string | null;
  side?: 'before' | 'after' | null;
  /** Where a paired screenshot was taken, set by the server: the full commit sha and the ref name (untrusted text). */
  commit?: string | null;
  ref?: string | null;
};

export type RunStatus =
  | 'queued'
  | 'spec'
  | 'building'
  | 'reviewing'
  | 'approving'
  /** Approved; merges by itself once the checks on the pull request's head commit pass (docs/ARCHITECTURE.md §6). */
  | 'waiting_for_checks'
  | 'merged'
  | 'needs_human'
  | 'failed'
  | 'cancelled'
  /** Passed every reviewer under policy `github`: the pull request waits on GitHub (terminal; followed until merged or closed). */
  | 'ready'
  /** A review run whose reviewers asked for changes, or whose pull request cannot be merged as it is (terminal, not active). */
  | 'changes_requested';

export type Run = {
  /** Workflow files the owner must allow before Agern pushes the branch; null when none wait. */
  workflowReview?: RunWorkflowReview | null;
  /** What approving the run would merge; null while it does not wait or that is not known. */
  mergeTarget?: RunMergeTarget | null;
  id: string;
  repo: string;
  issueNumber: number;
  issueTitle: string;
  issueKind: IssueKind;
  status: RunStatus;
  /** Fix rounds so far: 0 while in the initial build/review, 1..maxRounds after reviewers asked for changes. */
  round: number;
  maxRounds: number;
  branch: string | null;
  prNumber: number | null;
  prUrl: string | null;
  owner: Owner;
  startedBySessionId: string | null;
  error: string | null;
  createdAt: string;
  updatedAt: string;
  endedAt: string | null;
  stages: Stage[];
  /** The run's sandbox decision, fixed when it starts; null before that and for runs from before sandboxes. */
  sandbox: RunSandbox | null;
  /** The release this run builds an issue of; null for a single run. */
  releaseId: string | null;
  /**
   * The branch the run branches from and merges into: the project's base branch, `release/<name>` for a release run, or
   * the member's base. Always set on runs started since base branches exist; null on older single runs (default branch).
   */
  baseBranch: string | null;
  /** The owner's conversation with the advisor while the run needs a human. Always present. */
  conversation: RunConversation;
  /** The failed run this one continues from its commits (docs/ARCHITECTURE.md §6 "Retrying a run"). */
  continuesRunId?: string | null;
  /** The newest run that continues this one. */
  continuedByRunId?: string | null;
  /** Why a failed run stopped. */
  failureKind?: FailureKind | null;
  /** The mechanical step after the builder that failed. */
  failedStep?: FailedStep | null;
  /** Warnings that never fail the run, per round, oldest round first (from the stages' `warning`). */
  warnings?: RunWarning[];
  /** A workspace run: the member repository and directory it changes (its `baseBranch` is the member's); null otherwise. */
  targetRepo?: string | null;
  targetDirectory?: string | null;
  /** The project's merge policy when the run started; never changes. */
  mergePolicy?: MergePolicy;
  /** The pull request was merged on GitHub, outside Agern. */
  mergedOnGitHub?: boolean;
  /** Who merged it on GitHub, when GitHub reports it. */
  mergedBy?: string | null;
  /** The checks on the pull request's head commit as last evaluated before a merge; null until the first evaluation. */
  checks?: RunChecks | null;
  /** The checks Agern re-ran once on a head commit (cancelled, timed out, infrastructure), oldest first. Always present. */
  checkReruns: RunCheckRerun[];
  /** Set while the run waits for the network before trying again; it keeps its status meanwhile. */
  waiting?: RunWait | null;
  /**
   * `issue`; `sync` for a run that brings a release up to date; `review` for a review run of a pull request a person opened
   * on GitHub (both belong to no issue: `issueNumber` is 0).
   */
  kind?: RunKind;
  /** A sync run: the commit it last pushed to its release branch. */
  syncPushedSha?: string | null;
  /** The run's sandbox VM decision and its human preview (docs/SANDBOX-VMS.md); null for sync runs and older runs. */
  sandboxVm?: RunSandboxVm | null;
  /** Update rounds ("Update and merge") started on the run, and its limit. */
  updateRounds?: number;
  maxUpdateRounds?: number;
  /** True when the owner can start an update round now. */
  updateAvailable?: boolean;
  /** The run's update rounds, oldest first. */
  updates?: RunUpdate[];
  /** True when the owner can bring the branch up to date with its target now ("Update from base branch"). */
  updateOnDemand?: boolean;
  /** Other active runs of the project when this run started (a warning). Issue titles and paths are untrusted text. */
  overlaps?: RunOverlap[];
  /** A partial delivery (docs/ARCHITECTURE.md §6 "Partial delivery"): merging it leaves the issue open. */
  partial?: boolean;
  /** Who marked the run partial or complete on the run page; null when the spec decided. */
  partialSetBy?: string | null;
  /** The spec's Delivery plan; null when the spec has none. Untrusted text from the agent: plain text only. */
  delivery?: RunDelivery | null;
  /** The project files the run got, fixed when it starts; null for older runs. */
  projectFiles?: RunProjectFiles | null;
  /** The approver's structured escalation with the owner's progress on its blockers; null without one. Kept after the run ends. */
  escalation?: RunEscalation | null;
  /** A review run: the pull request it reviews; null (or absent) for other kinds. */
  review?: RunReview | null;
};

/**
 * The pull request a review run reviews (docs/ARCHITECTURE.md §6 "Review runs"). Author and refs come from GitHub
 * (untrusted): render them as plain text. `headSha` is the reviewed commit; `linkedIssue` the issue the body closes.
 */
export type RunReview = {
  author: string;
  headRef: string;
  headSha: string;
  baseRef: string;
  linkedIssue: number | null;
};

/** A structured escalation of the approver (docs/ARCHITECTURE.md §6 "Escalation blockers"). Agent text is untrusted. */
export type RunEscalation = {
  headline: string;
  evidence: string[];
  notes: string[];
  blockers: RunBlocker[];
};

export type BlockerState = 'open' | 'resolved' | 'confirmed';

export type RunBlocker = {
  title: string;
  why: string | null;
  resolve: string | null;
  commands: string[];
  /** A judgement only a person can make: confirmed with the decision's text. */
  decision: boolean;
  state: BlockerState;
  /** The owner's note, or the decision text. */
  note: string | null;
  /** Username and time of the last state change. */
  by: string | null;
  at: string | null;
  /** The latest "Run in sandbox". */
  check: BlockerCheck | null;
};

export type BlockerCheckState = 'running' | 'passed' | 'failed' | 'error' | 'stopped';

export type BlockerCheck = {
  state: BlockerCheckState;
  by: string;
  startedAt: string;
  endedAt: string | null;
  /** Why it could not run, or was stopped. */
  message: string | null;
  results: BlockerCheckResult[];
};

/** One command of a check; `output` is the last 4000 characters of its output. */
export type BlockerCheckResult = {
  command: string;
  exitCode: number | null;
  timedOut: boolean;
  durationMs: number;
  output: string;
  truncated: boolean;
};

/** A spec's Delivery plan: what this run delivers and the steps that remain. */
export type RunDelivery = {
  delivers: string;
  remaining: string[];
};

/** Another run that was active in the same project when a run started. */
export type RunOverlap = {
  runId: string;
  issueNumber: number;
  issueTitle: string;
  owner: string;
  /** Its status when this run started. */
  status: RunStatus;
  /** This issue names that run's issue, or that run's spec names this issue. */
  references: boolean;
  /** Paths both specs name (filled in after this run's spec). */
  files: string[];
};

/** A pull request merged into the target that came in with an update round. Title untrusted; `url` only https. */
export type RunUpdatePull = { number: number; title: string; url?: string | null };

/**
 * One update round: Agern merged `target` into the run's branch, the builder resolved what conflicted, and the reviewers
 * and the approver ran again. Subjects, paths, problems and errors come from the repository: render them as text only.
 */
export type RunUpdate = {
  number: number;
  round: number;
  maxRounds: number;
  /** `release`: started automatically by a building release; `base_moved`: started by Agern because the target moved. */
  trigger: 'owner' | 'release' | 'base_moved';
  target: string;
  reason: string | null;
  status: 'running' | 'resolved' | 'failed' | 'cancelled';
  mergeStatus: 'up_to_date' | 'merged' | 'conflict' | null;
  targetSha: string | null;
  incomingCount: number;
  /** Subjects of the first-parent commits that came in, newest first. */
  incoming: string[];
  conflicts: string[];
  migrations: string[];
  /** The builder's commits, `<short sha> <subject>`, oldest first. */
  commits: string[];
  error: string | null;
  startedAt: string;
  endedAt: string | null;
  /** One line, composed by the server. */
  summary: string;
  /** The pull requests merged into the target that came in with the merge (at most 10). */
  pulls?: RunUpdatePull[];
};


export type RunKind = 'issue' | 'sync' | 'review';

/** A run that brings a release up to date (docs/ARCHITECTURE.md §6 "Bringing a release up to date"). */
export const isSyncRun = (r: Pick<Run, 'kind'>) => r.kind === 'sync';

/** A run that reviews and merges a pull request a person opened on GitHub (docs/ARCHITECTURE.md §6 "Review runs"). */
export const isReviewRun = (r: Pick<Run, 'kind'>) => r.kind === 'review';

/** What [runRef] and [runLabel] read of a run. */
type RunNaming = { kind?: RunKind; issueNumber: number; prNumber?: number | null };

/**
 * How lists name a run: `#<issue>`; `PR #<n>` for a review run; `sync` for a run that belongs to no issue (never `#0`).
 */
export const runRef = (r: RunNaming) =>
  r.kind === 'review' ? (r.prNumber ? `PR #${r.prNumber}` : 'PR') : r.kind === 'sync' || r.issueNumber === 0 ? 'sync' : `#${r.issueNumber}`;

/**
 * A run's name with its title: `Review of PR #<n> <title>` for a review run, `#<issue> <title>`, or the title alone for a
 * sync run (its title names the release). The title is untrusted text: render the result as plain text.
 */
export const runLabel = (r: RunNaming & { issueTitle: string }) =>
  r.kind === 'review' ? `Review of ${runRef(r)} ${r.issueTitle}` : r.kind === 'sync' || r.issueNumber === 0 ? r.issueTitle : `${runRef(r)} ${r.issueTitle}`;

/** One check that has not passed. Name and URL come from GitHub (untrusted); `url` is only ever an `https://` URL. */
export type RunCheckItem = {
  name: string;
  state: 'failed' | 'pending';
  conclusion: string | null;
  url: string | null;
  /** The target branch's rules require this check. */
  required?: boolean;
  /** Required, but it has not reported on the commit at all ("not reported yet"). */
  expected?: boolean;
};

/** The checks a run's merge was decided on (docs/ARCHITECTURE.md §6 "Checks before a merge"). */
export type RunChecks = {
  state: 'awaiting' | 'pending' | 'passed' | 'failed' | 'none' | 'unknown';
  /** The head commit they were read for. */
  sha: string;
  detail: string;
  /** At most 50. */
  items: RunCheckItem[];
  /** Set only while `waiting_for_checks`. */
  waitingSince: string | null;
  deadline: string | null;
  /** Set when the owner merged anyway. */
  overriddenBy: string | null;
  overriddenAt: string | null;
  /** GitHub's rules on `base` require checks that have not passed: "Merge anyway" is not offered. */
  byRules?: boolean;
  /** The base branch the rules were read for. */
  base?: string | null;
  /**
   * Set only while Agern keeps watching the head commit after the run went to `needs_human` for failed checks: until then
   * it merges without a new approval when the checks pass.
   */
  watchUntil?: string | null;
};

/** Why Agern re-ran a failed check; other values may come from newer servers. */
export type RunCheckRerunReason = 'cancelled' | 'timed_out' | 'startup_failure' | 'infrastructure';

/** One check Agern re-ran. Name and marker come from GitHub (untrusted text: render as plain text). */
export type RunCheckRerunItem = {
  name: string;
  reason: RunCheckRerunReason | string;
  /** The infrastructure log marker found (reason `infrastructure`). */
  marker?: string | null;
};

/** The checks Agern re-ran once on a head commit. */
export type RunCheckRerun = {
  sha: string;
  at: string;
  items: RunCheckRerunItem[];
};

/** Checks states that block a merge (and that the owner may merge anyway). */
export const BLOCKING_CHECK_STATES: RunChecks['state'][] = ['failed', 'pending', 'awaiting', 'unknown'];

export type FailureKind =
  | 'time_limit' | 'usage_limit' | 'restart' | 'api_unreachable' | 'credentials' | 'blocked' | 'step' | 'other'
  | 'submodule_commit_missing' | 'checks' | 'migration_conflict' | 'merge_conflict'
  /** The builder committed a project file (they are never committed or sent to GitHub). */
  | 'project_file_committed'
  /** Nothing was pushed: the owner must allow the branch's workflow files first (`workflowReview`). */
  | 'workflows_unapproved';
export type FailedStep = 'push' | 'pull_request' | 'merge';

/**
 * `update`: merge the target into the branch and let the builder resolve the conflict, then review and merge ("Update and
 * merge"); `step`: retry the failed step on the same run; `continue`: a new run from its commits; `start_over`: from scratch.
 */
export type RetryMode = 'update' | 'step' | 'continue' | 'start_over';
export type RetryOption = { mode: RetryMode; available: boolean; detail: string };
/** How a run (or a held release issue) can be retried, and what is recommended, with a one-line reason. */
export type RetryOptions = {
  runId: string;
  recommended: RetryMode;
  reason: string;
  options: RetryOption[];
  step: FailedStep | null;
  commits: number | null;
  releaseId: string | null;
};

/** Follow-up review of changes made in the conversation: `required` = not reviewed yet, `running` = reviewers at work. */
export type ConversationReview = 'none' | 'required' | 'running';
export type RunConversation = {
  /** The advisor session, once the owner has sent a message. */
  sessionId: string | null;
  review: ConversationReview;
  /** First follow-up round; stage rounds >= it are follow-up rounds. */
  followUpFrom: number | null;
};

/**
 * Whether a run's builder got a sandbox (docs/ARCHITECTURE.md §5 "Sandboxes"). Only `approved` does:
 * `disabled` = FACTORY_SANDBOX is off; `none` = no `.agern/sandbox.yml`; `invalid`; `unapproved` = not approved, or changed since.
 */
export type RunSandboxState = 'disabled' | 'none' | 'invalid' | 'unapproved' | 'approved';
export type RunSandbox = {
  state: RunSandboxState;
  reason: string;
  sha256: string | null;
  image: string | null;
  /** The definition's platforms besides the default image (empty when none, and for older runs). */
  platforms: string[];
  /** Where the builder ran commands: `default` and platform names, in first-use order (only when there are platforms). */
  platformsUsed: string[];
  /** The ux and ui-design reviewers ran the app in a read-only review sandbox at least once (absent for older runs). */
  reviewUsed?: boolean;
  /**
   * Startup of the build sandbox, recorded at its first command (absent or null for older runs and before): milliseconds
   * from the first builder stage's start to that command (null when the start is unknown).
   */
  firstCommandMs?: number | null;
  /** How long creating the container that first command ran in took, in milliseconds. */
  createMs?: number | null;
  /** How that container was made: from a prepared image, setup ran and an image was stored, setup ran, or no setup script. */
  startedFrom?: SandboxStartedFrom | null;
  /** The prepared image's key (`reused` and `prepared`). */
  preparedKey?: string | null;
  /** Project files the definition requires (`files:`); absent for older runs. */
  files?: string[];
  /** The definition's `build:` mode (`approved` only); absent for older runs, which built in the sandbox. */
  build?: SandboxBuildMode;
  /** The first 50 commands the builder started in the build sandbox (first line, at most 200 characters); absent for older runs. */
  commands?: RunSandboxCommand[];
  /** How many commands the builder started in the build sandbox, all of them; absent for older runs. */
  commandCount?: number;
  /** The commit the definition was read from, pinned in the owner's clone when the decision was made; absent or null for older runs. */
  definitionCommit?: string | null;
};

export type SandboxStartedFrom = 'reused' | 'prepared' | 'setup' | 'plain';

/** `build:` in `.agern/sandbox.yml`: build and test in the sandbox (default) or on the factory host. */
export type SandboxBuildMode = 'sandbox' | 'host';

/** A command the builder started in the build sandbox. `platform`: the container, only when the definition has platforms. */
export type RunSandboxCommand = { command: string; platform: string | null };

/** A sidecar's readiness check: run inside the service until it exits 0, for at most `timeoutSeconds`. */
export type SandboxReady = { command: string; timeoutSeconds: number };

export type SandboxService = { name: string; image: string; env: Record<string, string>; ready: SandboxReady | null };

/** Another image the builder can run commands in. `setupInherited`: it uses the top-level `setup`. */
export type SandboxPlatform = { name: string; image: string; setup: string | null; setupInherited: boolean };

/** `user:` as written (`name` or `uid`) and the uid commands run as inside the container. */
export type SandboxUser = { name: string | null; uid: number };

/** A validated `.agern/sandbox.yml`. `limits`: effective per-container limits (the request, capped by the server). */
export type SandboxDefinition = {
  image: string;
  setup: string | null;
  env: Record<string, string>;
  services: SandboxService[];
  caches: string[];
  limits: { cpus: number; memory: string; requestedCpus: number | null; requestedMemory: string | null; capped: boolean };
  platforms: SandboxPlatform[];
  /** Null: commands run as root inside the container. */
  user: SandboxUser | null;
  /** Project files the sandbox needs (`files:`), by name. */
  files?: string[];
  /** Where the builder builds and runs plain tests (`build:`; `sandbox` when the key is absent). */
  build: SandboxBuildMode;
};

export type SandboxApproval = { sha256: string; content: string; approvedBy: Owner; approvedAt: string };

/** `GET /api/projects/{repo}/sandbox`: the definition on the default branch and the project's approval. */
export type SandboxStatus = {
  repo: string;
  /** FACTORY_SANDBOX is not off. Definitions can be approved either way. */
  enabled: boolean;
  path: string;
  /** The branch the file is read from (runs start from it). */
  branch: string;
  /** `pending`: valid, but this exact content is not approved. */
  state: 'none' | 'invalid' | 'pending' | 'approved';
  sha256: string | null;
  content: string | null;
  errors: string[];
  definition: SandboxDefinition | null;
  /** The project's approval, possibly of other content (compare `sha256`; its `content` allows a diff). */
  approval: SandboxApproval | null;
  /** Who can approve (the admins), so a non-admin knows whom to ask. */
  approvers: Owner[];
  /** Names in the definition's `files` that are not uploaded to the project's files. */
  missingFiles?: string[];
};

// ---------------------------------------------------------------- project files

/**
 * A file of the project's file store: uploaded once per project, handed read-only to every chat and run of the project,
 * never committed or sent to GitHub. `sha256` is computed by the server; a replacement keeps the id and bumps `version`.
 */
export type ProjectFile = {
  id: string;
  name: string;
  size: number;
  sha256: string;
  version: number;
  note: string | null;
  /** Whether people who can see the project may download it through the browser (default off). */
  downloadable: boolean;
  uploadedBy: Owner | null;
  uploadedAt: string;
};

/** An open (resumable) upload. `received`: bytes the server has, the offset of the next chunk. */
export type ProjectFileUpload = {
  id: string;
  name: string;
  size: number;
  received: number;
  /** The expected SHA-256 given when it was created. */
  sha256: string | null;
  note: string | null;
  createdBy: Owner | null;
  createdAt: string;
  touchedAt: string;
  expiresAt: string;
  /** The id of the file it replaces (same name). */
  replaces: string | null;
};

export type ProjectFilesUsage = { files: number; projectBytes: number; totalBytes: number };
export type ProjectFilesLimits = { maxFileBytes: number; maxProjectBytes: number; maxTotalBytes: number; maxFiles: number };

/** `GET /api/projects/{repo}/files`. `canManage`: an admin or one of `managers`. */
export type ProjectFiles = {
  repo: string;
  canManage: boolean;
  files: ProjectFile[];
  managers: Owner[];
  usage: ProjectFilesUsage;
  limits: ProjectFilesLimits;
  /** Open uploads (managers only). */
  uploads: ProjectFileUpload[];
};

/** A project file as a run got it. `required`: named by the sandbox definition; `previousSha256`: it changed since the previous run. */
export type RunProjectFile = { name: string; size: number; sha256: string; version: number; required: boolean; previousSha256: string | null };
export type RunProjectFiles = { repo: string; files: RunProjectFile[] };

export type AdminProjectFilesRepo = { repo: string; files: number; bytes: number };
export type AdminProjectFiles = { totalBytes: number; limits: ProjectFilesLimits; repos: AdminProjectFilesRepo[] };

/** A target of a valid `.agern/deploy.yml` (docs/DEPLOY.md). */
export type DeployTarget = {
  name: string;
  host: string;
  port: number;
  user: string;
  /** e.g. `ssh-ed25519`. */
  hostKeyType: string;
  /** OpenSSH style, `SHA256:…`. */
  hostKeyFingerprint: string;
  description: string | null;
};

export type DeployApproval = { sha256: string; content: string; approvedBy: Owner; approvedAt: string };

/** The project's deploy key pair: only the public half ever leaves the server. */
export type DeployKey = { publicKey: string; fingerprint: string; createdBy: Owner; createdAt: string };

/** `GET /api/projects/{repo}/deploy`: the deploy targets on the default branch, their approval and the project's key. */
export type DeployStatus = {
  repo: string;
  /** FACTORY_DEPLOY is not off. Files can be approved and keys generated either way. */
  enabled: boolean;
  /** `fake`: commands only pretend to run (development). */
  mode: 'ssh' | 'fake' | 'off';
  path: string;
  branch: string;
  /** `pending`: valid, but this exact content is not approved. */
  state: 'none' | 'invalid' | 'pending' | 'approved';
  sha256: string | null;
  content: string | null;
  errors: string[];
  /** The targets of a valid file (pending or approved); empty otherwise. */
  targets: DeployTarget[];
  approval: DeployApproval | null;
  approvers: Owner[];
  key: DeployKey | null;
};

/** `POST /api/projects/{repo}/deploy/targets/{name}/check`: connects, verifies the host key, authenticates, disconnects. */
export type DeployCheck = {
  target: string;
  ok: boolean;
  /** Where it stopped: `ok`, or the step that failed. */
  stage: 'connect' | 'host_key' | 'auth' | 'ok';
  message: string;
  durationMs: number;
};

/**
 * A run's sandbox VM decision (docs/SANDBOX-VMS.md), fixed when it starts, plus what happened with the VM since.
 * `disabled` = FACTORY_SANDBOX_VM is off; `none` = no `.agern/sandbox-vm.yml`; `invalid`; `unapproved`; `approved`.
 */
export type RunSandboxVmState = 'disabled' | 'none' | 'invalid' | 'unapproved' | 'approved';
export type RunSandboxVm = {
  state: RunSandboxVmState;
  reason: string;
  sha256: string | null;
  /** The VM's label, host, SSH user and URL (`approved` only). */
  name: string | null;
  host: string | null;
  user: string | null;
  url: string | null;
  /** The builder deployed to the VM at least once. */
  used: boolean;
  /** How long a human preview holds the VM (FACTORY_SANDBOX_VM_PREVIEW_MINUTES). */
  previewMinutes: number;
  /** The latest human preview of the run; null when nobody started one. */
  preview: SandboxVmPreview | null;
};

export type SandboxVmPreviewState = 'deploying' | 'ready' | 'failed' | 'released';

/** A human preview of a run on its sandbox VM (`POST /api/runs/{id}/sandbox-vm/preview`). */
export type SandboxVmPreview = {
  state: SandboxVmPreviewState;
  /** The commit deployed (or being deployed). */
  sha: string | null;
  url: string | null;
  startedBy: Owner | null;
  startedAt: string | null;
  /** `ready`: until when the preview holds the VM. */
  expiresAt: string | null;
  /** `released` / `failed`: when the preview ended. */
  endedAt: string | null;
  /** `released` because the preview time ran out. */
  expired: boolean;
  /** `failed`: `upload`, `checkout`, `setup`, `ready` or `connect`. */
  failedStep: string | null;
  error: string | null;
  /** `failed`: the tail of the failed step's output (at most 20,000 characters). */
  output: string | null;
};

/** The VM of a valid `.agern/sandbox-vm.yml`. */
export type SandboxVm = {
  name: string;
  host: string;
  port: number;
  user: string;
  hostKeyType: string;
  /** OpenSSH style, `SHA256:…`. */
  hostKeyFingerprint: string;
  description: string | null;
  url: string | null;
  checkout: string;
  setup: string | null;
  ready: SandboxReady | null;
  reset: string | null;
};

/** Who holds a sandbox VM now. `runId`, `repo` and `issueNumber` are withheld (`visible` false) from viewers who cannot see the holder's project. */
export type SandboxVmLease = {
  /** `build` (a run's builder) or `preview` (a human). */
  kind: 'build' | 'preview';
  state: 'held' | 'resetting';
  since: string;
  expiresAt: string | null;
  visible: boolean;
  runId: string | null;
  repo: string | null;
  issueNumber: number | null;
};

/** `GET /api/projects/{repo}/sandbox-vm`: the definition on the default branch, its approval, the key and the lease. */
export type SandboxVmStatus = {
  repo: string;
  /** FACTORY_SANDBOX_VM is not off. Definitions can be approved either way. */
  enabled: boolean;
  /** `fake`: commands only pretend to run (development). */
  mode: 'ssh' | 'fake' | 'off';
  path: string;
  branch: string;
  /** `pending`: valid, but this exact content is not approved. */
  state: 'none' | 'invalid' | 'pending' | 'approved';
  sha256: string | null;
  content: string | null;
  errors: string[];
  vm: SandboxVm | null;
  approval: SandboxApproval | null;
  approvers: Owner[];
  /** The project's deploy key (shared with deploy targets); null when it has none. */
  key: DeployKey | null;
  /** The VM's lease (keyed by host and port, so possibly held by another project's run); null when free. */
  lease: SandboxVmLease | null;
  previewMinutes: number;
};

/** `POST /api/projects/{repo}/sandbox-vm/check`: how far a connection got, and the readiness check. */
export type SandboxVmCheck = {
  ok: boolean;
  /** `ok`, or the step that failed. */
  stage: 'connect' | 'host_key' | 'auth' | 'ready' | 'ok';
  message: string;
  durationMs: number;
  /** Stage `ready`: the readiness command's exit code and output tail. */
  exitCode: number | null;
  output: string | null;
};

/** A sandbox that exists right now (`GET /api/admin/sandboxes`). */
export type RunningSandbox = {
  runId: string;
  repo: string;
  /** False when the admin cannot see the repository on GitHub: `issueTitle` is withheld and the UI does not link. */
  visible: boolean;
  issueNumber: number;
  issueTitle: string | null;
  /** The run's kind and pull request, so a review run reads `PR #<n>` (absent from servers that do not send them). */
  kind?: RunKind;
  prNumber?: number | null;
  runStatus: RunStatus;
  owner: Owner;
  image: string;
  /** Sidecar service names. */
  services: string[];
  /** The approved definition's hash. */
  sha256: string;
  createdAt: string;
  /** Per-container limits it runs with. */
  cpus: number;
  memory: string;
  /** The containers that run commands right now (`default` = the top-level image, or a platform); one slot each. */
  containers: SandboxContainer[];
  /** The definition's platforms (whether or not they exist right now). */
  platforms: string[];
  /** Slots of the server's cap this run holds (one per container). */
  slots: number;
  /** What all its containers may use together: `memory` × (containers + services). */
  memoryTotal: string;
};

/** `build`: the default image or a platform of the build sandbox; `review`: the review sandbox's container (platform `default`). */
export type SandboxContainer = { platform: string; image: string; createdAt: string; kind: 'build' | 'review' };

/** Admin overview of the sandbox runtime: its limits and the sandboxes that exist (oldest first). */
export type SandboxOverview = {
  enabled: boolean;
  /** `fake` is a development mode that only pretends to run commands. */
  runtime: 'off' | 'podman' | 'fake';
  /** Command containers that exist (slots in use), over all runs. */
  inUse: number;
  limits: {
    maxCpus: number;
    maxMemory: string;
    maxConcurrent: number;
    execTimeoutMinutes: number;
    registries: string[];
    maxPlatforms: number;
    /** Days a prepared image is reused (0: prepared images off). */
    preparedMaxAgeDays: number;
  };
  sandboxes: RunningSandbox[];
  /** Prepared images, newest first. */
  prepared: PreparedImage[];
  /** Their total size in bytes. */
  preparedBytes: number;
};

/**
 * A prepared image: a sandbox container committed after its setup script ran; later sandboxes of the project (same
 * definition, platform and base image) start from it. `sizeBytes` includes layers shared with the base image;
 * `expired`: older than the max age, so it is never used again.
 */
export type PreparedImage = {
  repo: string;
  platform: string;
  key: string;
  definition: string;
  baseImage: string;
  createdAt: string;
  sizeBytes: number;
  expired: boolean;
};

/** A project whose valid `.agern/sandbox.yml` is not approved in this exact version. */
export type PendingSandbox = {
  repo: string;
  sha256: string;
  image: string;
  /** The approved (older) version's hash, or null when none was ever approved. */
  approvedSha256: string | null;
};

/** On `system` events of sandbox commands: the full log (up to 1,000,000 characters, the tail). */
export type SandboxLog = {
  kind: 'setup' | 'exec';
  command: string;
  exitCode: number;
  timedOut: boolean;
  durationMs: number;
  output: string;
  outputTruncated: boolean;
  /** Where it ran: null when the definition has no platforms, else `default` or the platform's name. */
  platform?: string | null;
  /** Ran in the read-only review sandbox of the ux and ui-design reviewers. */
  review?: boolean;
};

/** On `system` events of deploy commands and copies in a chat: what ran on which target, and its full output. */
export type DeployLog = {
  kind: 'exec' | 'copy';
  target: string;
  host: string;
  port: number;
  user: string;
  command?: string;
  path?: string;
  dest?: string;
  bytes?: number;
  /** null: no exit status (a copy, a connection failure, a signal). */
  exitCode: number | null;
  timedOut: boolean;
  durationMs: number;
  output: string;
  outputTruncated: boolean;
  /** Why the operation failed before or instead of an exit status (connect, host key, authentication, transfer). */
  error: string | null;
};

/** On `system` events of a run's builder: one step of a sandbox VM deploy, a command, or a reset (docs/SANDBOX-VMS.md). */
export type SandboxVmLog = {
  kind: 'deploy' | 'exec' | 'reset';
  /** The deploy step; null for `exec` and `reset`. */
  step: 'upload' | 'checkout' | 'setup' | 'ready' | null;
  vm: string;
  host: string;
  port: number;
  user: string;
  command: string | null;
  sha: string | null;
  /** null: no exit status (an upload, a connection failure, a signal). */
  exitCode: number | null;
  timedOut: boolean;
  durationMs: number;
  output: string;
  outputTruncated: boolean;
  error: string | null;
};

export type EventType = 'user' | 'claude' | 'system' | 'status' | 'images' | 'checkout';

/**
 * Payload of a `checkout` event: the state of the owner's main checkout after the server synced it with
 * `origin/<defaultBranch>` (docs/ARCHITECTURE.md §8), the branch it follows: the project's base branch. `branch` null =
 * detached HEAD.
 */
export type CheckoutInfo = {
  branch: string | null;
  defaultBranch: string;
  commit: string;
  behind: number;
  ahead: number;
  status: 'current' | 'updated' | 'behind';
  reason: 'other_branch' | 'local_changes' | 'local_commits' | 'update_failed' | null;
  updatedFrom: string | null;
  /** The branch Agern switched the checkout from to the project's base branch (`defaultBranch`); absent or null otherwise. */
  switchedFrom?: string | null;
};

export type FactoryEvent = {
  seq: number;
  sessionId: string;
  ts: string;
  type: EventType;
  payload: unknown;
};

/** A file or image attached to a chat message (docs/ARCHITECTURE.md §8 "Attachments"). */
export type Attachment = {
  id: string;
  name: string;
  /** Decided by the server from the bytes, not from the browser's guess. */
  mediaType: string;
  size: number;
  /** `image`: png/jpeg/gif/webp, shown inline. `file`: anything else, download only. */
  kind: 'image' | 'file';
  width: number | null;
  height: number | null;
  /** How the model sees it: the original image, a downscaled copy, or not inline at all (file only). */
  inline: 'original' | 'downscaled' | 'none';
  /** Why an image was downscaled or is file only. */
  note: string | null;
};

export type ClientConfig = {
  attachments: { maxFileBytes: number; maxMessageBytes: number; maxCount: number; imageTypes: string[] };
  images: {
    providers: ImageProviderInfo[];
    limits: { maxPerRequest: number; maxPerTurn: number; maxPerStage: number; maxEdge: number };
  };
};

export type UserPayload = { text: string; username: string; attachments?: Attachment[] };
export type SystemPayload = { level: 'info' | 'warn' | 'error'; text: string; messageId?: string; sandbox?: SandboxLog; deploy?: DeployLog; sandboxVm?: SandboxVmLog };
export type StatusPayload = { status: SessionStatus };

export type Settings = {
  agentsMayInstallSoftware: boolean;
  chatModel: string;
  pipelineModels: Record<StageRole, string>;
  maxFixRounds: number;
};

/** Where an effective value comes from: the user's own choice, or the admin default. */
export type PreferenceSource = 'user' | 'default';

/** A user's own choices; null / missing = use the admin default (docs/ARCHITECTURE.md §6 "Whose models"). */
export type PreferenceOverrides = {
  chatModel: string | null;
  pipelineModels: Partial<Record<StageRole, string>>;
  maxFixRounds: number | null;
};

export type Preferences = {
  overrides: PreferenceOverrides;
  effective: {
    chatModel: { value: string; source: PreferenceSource };
    pipelineModels: Record<StageRole, { value: string; source: PreferenceSource }>;
    /** `max`: the admin default, also the highest allowed. `clamped`: the user's choice is above it and capped. */
    maxFixRounds: { value: number; source: PreferenceSource; max: number; clamped: boolean };
  };
  /** Model aliases to offer; any full model id is accepted too. */
  suggestions: string[];
};

/** One Claude limit window of the caller, as last reported while one of their agents ran (docs/ARCHITECTURE.md §5 "Claude usage"). */
export type UsageWindow = {
  /** `five_hour`, `seven_day`, `seven_day_opus`, …; unknown types arrive as they are. */
  type: string;
  /** Fraction used (1 = 100 %), may exceed 1; null when unknown. */
  utilization: number | null;
  /** `allowed` | `allowed_warning` | `rejected` | something new. */
  status: string | null;
  resetsAt: string | null;
  observedAt: string;
};

/** `GET /api/me/usage`: the caller's own usage. `windows` is empty unless the credential is an OAuth token. */
export type ClaudeUsage = {
  credentialKind: CredentialKind | null;
  windows: UsageWindow[];
  /** What the caller's agents cost through Agern; UTC day (`YYYY-MM-DD`) and month (`YYYY-MM`). */
  spend: { todayUsd: number; monthUsd: number; day: string; month: string };
};

// ---------------------------------------------------------------- time and cost (docs/ARCHITECTURE.md §6 "Time and cost")

/**
 * The cost of a set of agent sessions: the sum of each session's final `costUsd`, counted once. `apiKeyUsd` is the part
 * launched on an API key (actual API cost); `subscriptionUsd` the rest (OAuth token: API-equivalent, not what was
 * billed). `runningSessions` have no cost yet; `unknownSessions` ended without one, so `usd` is then a lower bound.
 */
export type Cost = {
  usd: number;
  apiKeyUsd: number;
  subscriptionUsd: number;
  sessions: number;
  turns: number;
  runningSessions: number;
  unknownSessions: number;
};

/** Elapsed time of a run, issue or release; working = some stage agent ran (parallel ones once), waiting = the rest. */
export type TotalsTime = {
  elapsedMs: number;
  workingMs: number;
  waitingMs: number;
  /** The window ends now: it grows. */
  running: boolean;
  /** A stage agent is starting or running. */
  working: boolean;
};

/** A breakdown row; `key` is a role or a kind of work. `agentMs` adds up each agent's own time. */
export type TotalsRow = { key: string; cost: Cost; agentMs: number };

export type WorkKind = 'build' | 'fix' | 'update' | 'retry' | 'conversation' | 'sync';

/** `GET /api/runs/{id}/totals`. */
export type RunTotals = { runId: string; time: TotalsTime; cost: Cost; byRole: TotalsRow[]; byWork: TotalsRow[] };

export type IssueTotals = { number: number; runs: number; time: TotalsTime; cost: Cost };

/** `GET /api/releases/{id}/totals`: `issues` in build order; the rest covers every run of the release. */
/**
 * `GET /api/releases/{id}/building` (ARCHITECTURE §6 "Building slots"): the project's limit of releases building at once,
 * how many occupy a slot now (this one included when it does), and the other releases that are building or paused,
 * oldest started first.
 */
export type ReleaseBuilding = {
  limit: number;
  inProgress: number;
  others: ReleaseBuildingOther[];
};

export type ReleaseBuildingOther = {
  id: string;
  name: string;
  status: 'building' | 'paused';
  pauseReason: string | null;
  /** Paused by a person or for a missing credential: occupies no building slot. */
  held: boolean;
  /** Username of its owner. */
  owner: string | null;
  /** Paths both releases' linked runs' specs name; sorted, at most 20. Empty while this release is not started. */
  files: string[];
};

export type ReleaseTotals = {
  releaseId: string;
  time: TotalsTime;
  cost: Cost;
  runs: number;
  runIds: string[];
  issues: IssueTotals[];
  /** Runs that belong to no issue in the list (sync runs, issues taken out); null when there are none. */
  other: { runs: number; cost: Cost } | null;
  byRole: TotalsRow[];
  byWork: TotalsRow[];
};

export type SoftwareRequest = {
  id: string;
  name: string;
  reason: string;
  repo: string;
  requestedBy: string;
  sessionId: string | null;
  status: 'pending' | 'installed' | 'denied';
  note: string | null;
  createdAt: string;
  resolvedAt: string | null;
};

export type FeedFrame =
  | { type: 'session'; session: AgentSession }
  | { type: 'run'; run: Run }
  /** An issue created through Agern, in list shape (no body). Event only: not replayed, not sent for changes made on GitHub. */
  | { type: 'issue'; repo: string; issue: Issue }
  /** A chat was closed (deleted) by its owner or an admin. */
  | { type: 'session_closed'; repo: string; sessionId: string }
  /** A release after any change (created, edited, issues added, removed, moved or reordered). */
  | { type: 'release'; repo: string; release: Release }
  | { type: 'release_deleted'; repo: string; releaseId: string }
  /** An admin approved (approval set) or revoked (null) the project's sandbox definition. */
  | { type: 'sandbox_approval'; repo: string; approval: SandboxApproval | null }
  /** Admins only: a container of a run's sandbox was created or removed, an admin stopped the sandbox, or prepared images changed. */
  | { type: 'sandboxes'; runId: string; change: 'created' | 'removed' | 'stopped' | 'prepared' }
  /** Private to the receiving user: their own Claude usage changed; reload `GET /api/me/usage`. */
  | { type: 'usage' }
  /** A project (repository) created through Agern, in list shape. Event only: not replayed, not sent for repositories created on GitHub. */
  | { type: 'project'; repo: string; project: Project };

/** A repository visibility on GitHub. */
export type RepoVisibility = 'private' | 'internal' | 'public';

/** `GET /api/project-options` (ARCHITECTURE §8 "New project"): what the "New project" dialog offers. */
export type NewProjectOptions = {
  org: string;
  /** Always private and public; internal when the organization appears to support it. */
  visibilities: RepoVisibility[];
  gitignoreTemplates: string[];
  licenses: { key: string; name: string }[];
  /** The organization's template repositories the caller can read, by name. */
  templates: { name: string; description: string | null; private: boolean }[];
  /** Every repository name the caller's token lists (archived included), to refuse a taken name before submitting. */
  existingNames: string[];
};

/** `POST /api/projects`: readme, gitignore and license apply without a template only. */
export type CreateProjectBody = {
  name: string;
  description?: string | null;
  visibility?: RepoVisibility;
  readme?: boolean;
  gitignore?: string | null;
  license?: string | null;
  template?: string | null;
};

/** `GET /api/github/status` (docs/ARCHITECTURE.md §6 "GitHub status"): whether GitHub works for this Agern. */
export type GitHubVerdictState = 'working' | 'degraded' | 'down';
export type GitHubCallCounts = { calls: number; serverErrors: number; network: number; rateLimited: number; auth: number };
export type GitHubRateLimit = { limit: number; remaining: number; resetAt: string; observedAt: string };
export type GitHubErrorClass = 'server_error' | 'network' | 'rate_limited' | 'auth';
export type GitHubKindStatus = {
  kind: string;
  label: string;
  last15m: GitHubCallCounts;
  last24h: GitHubCallCounts;
  lastError: { at: string; class: GitHubErrorClass; status: number | null; requestId: string | null; message: string } | null;
};
export type GitHubOfficialStatus = {
  state: 'ok' | 'unreachable' | 'disabled';
  /** null unless state = ok. */
  indicator: 'none' | 'minor' | 'major' | 'critical' | 'unknown' | null;
  description: string | null;
  /** Non-operational components only; `relevant`: one Agern depends on. */
  components: { name: string; status: string; relevant: boolean }[];
  incidents: { title: string; status: string; impact: string | null; updatedAt: string | null; url: string | null }[];
  /** When the cached answer (or failure) was obtained. */
  fetchedAt: string | null;
  /** Only for unreachable. */
  error: string | null;
};
export type GitHubStatus = {
  verdict: { state: GitHubVerdictState; reason: string };
  generatedAt: string;
  official: GitHubOfficialStatus;
  /** Empty with `brief`. */
  kinds: GitHubKindStatus[];
  /** null with `brief`. */
  rateLimits: {
    /** null: the caller has no GitHub token. */
    own: { rest: GitHubRateLimit | null; graphql: GitHubRateLimit | null } | null;
    /** Other tokens with a current REST observation. */
    otherTokens: number;
    /** The lowest remaining/limit among them (REST). */
    lowestOther: GitHubRateLimit | null;
  } | null;
};

/** Agents are working on these runs. */
export const WORKING_RUN_STATUSES: RunStatus[] = ['queued', 'spec', 'building', 'reviewing', 'approving', 'waiting_for_checks'];
/** Not finished: what `GET /api/runs?active=true` returns (working + needs_human). */
export const ACTIVE_RUN_STATUSES: RunStatus[] = [...WORKING_RUN_STATUSES, 'needs_human'];

export const isRunWorking = (r: Run) => WORKING_RUN_STATUSES.includes(r.status);
export const isRunActive = (r: Run) => ACTIVE_RUN_STATUSES.includes(r.status);
/** Same rule as `GET /api/agents?active=true`: a live process, or starting/running. */
export const isSessionActive = (s: AgentSession) => s.live || s.status === 'starting' || s.status === 'running';
/** Mid-turn (as opposed to `idle`: waiting for input). */
export const isSessionBusy = (s: { status: SessionStatus }) => s.status === 'starting' || s.status === 'running';
