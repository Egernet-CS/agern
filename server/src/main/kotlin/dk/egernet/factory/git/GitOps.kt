package dk.egernet.factory.git

import dk.egernet.factory.agent.AgentCommand
import dk.egernet.factory.agent.AgentIdentity
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

open class GitException(message: String) : RuntimeException(message)

/** More output than is read; nothing of it can be used. */
class GitOutputTooLarge(message: String) : GitException(message)

/** The head commit fetched for a pull request is not the one GitHub reported ([GitOps.createReviewWorktree]). */
class PullHeadMismatch(message: String) : GitException(message)

/**
 * [GitOps.push] or [GitOps.pushFastForward] was refused because the branch on the remote is not an ancestor of what was
 * pushed (it moved meanwhile). Nothing on the remote changed. [output] is git's output.
 */
class PushRejectedException(val output: String) : GitException("push rejected: $output")

/**
 * The state of a worktree after a merge ([GitOps.mergeState]): its [head], whether it contains the start commit and the
 * merged ref, and whether the merge is [unfinished] (a merge in progress, unmerged paths or uncommitted changes to
 * tracked files).
 */
data class MergeCheck(val head: String, val containsStart: Boolean, val containsMerged: Boolean, val unfinished: Boolean)

/** [BaseMerge.status] values (the same words as `run_updates.merge_status`). */
const val UPDATE_UP_TO_DATE = "up_to_date"
const val UPDATE_MERGED = "merged"
const val UPDATE_CONFLICT = "conflict"

/** One entry of `git worktree list`: its path as git reports it and its branch (null when detached). */
data class WorktreeInfo(val path: Path, val branch: String?)

/** One file [headBranch] changes relative to its merge base with a base branch: [status] `A`, `M` or `D`. */
data class FileChange(val status: Char, val path: String)

/**
 * [GitOps.compareBranches]: the files on the base branch's tip under the directories of interest, and what the head
 * changes (relative to the merge base) in them. Renames are a removal plus an addition. [behind]: the commits on the
 * base that are not on the head.
 */
data class BranchComparison(val baseFiles: List<String>, val changes: List<FileChange>, val behind: Int = 0)

/**
 * A submodule pointer (gitlink) a branch adds or moves ([GitOps.changedGitlinks]): the submodule at [path] now points
 * at commit [sha]. [url] is the submodule's URL from `.gitmodules` on the head, relative URLs resolved against the
 * parent's `origin`; null when `.gitmodules` names none for [path].
 */
data class GitlinkChange(val path: String, val sha: String, val url: String?)

/** A submodule of a checkout ([GitOps.unpushedSubmodules]) at [path] whose HEAD or local branches hold [commits] commits found on none of its remote-tracking branches. */
data class UnpushedSubmodule(val path: String, val head: String, val commits: Int)

/**
 * The state of a main checkout relative to `origin/<defaultBranch>` after [GitOps.syncCheckout]
 * (docs/ARCHITECTURE.md §5 "Workspaces"); [defaultBranch] is the branch the checkout follows (a project's base branch).
 * [branch] is null for a detached HEAD; [head] is the full HEAD sha after the sync. [status] is `current`, `updated`
 * (fast-forwarded or switched from [updatedFrom]) or `behind` (not updated because of [reason]: `other_branch`,
 * `local_changes`, `local_commits` or `update_failed`). [newCommits]: how many commits a fast-forward brought in (the
 * `behind` before it); 0 otherwise. [switchedFrom]: the branch Agern switched the checkout from to [defaultBranch].
 */
data class CheckoutState(
    val branch: String?, val defaultBranch: String, val head: String, val behind: Int, val ahead: Int,
    val status: String, val reason: String?, val updatedFrom: String?, val newCommits: Int = 0,
    val switchedFrom: String? = null,
)

/**
 * [GitOps.mergeBase]: what merging the target branch into a run's worktree did. [status] is `up_to_date` (the branch
 * already contains [targetSha]), `merged` (a clean merge, committed) or `conflict` (the worktree is left mid-merge
 * with [conflicts]). [headBefore]: HEAD before; [head]: HEAD after (the merge commit, or [headBefore] when nothing was
 * committed). [incomingCount]: commits of the target the branch did not have; [incoming]: the subjects of the first-parent
 * ones, newest first (at most 50).
 */
data class BaseMerge(
    val status: String, val targetSha: String, val headBefore: String, val head: String, val incomingCount: Int,
    val incoming: List<String>, val conflicts: List<String>,
)

/** One commit that came in with [GitOps.integrateRemote]: its full [sha] and its subject line. */
data class OutsideCommit(val sha: String, val subject: String)

/**
 * [GitOps.integrateRemote]: what merging the run branch as it is on the remote into the worktree did. [status] is
 * `up_to_date` (nothing on the remote the worktree lacks, or no such remote branch: [remoteSha] null), `merged` (a
 * fast-forward or a clean merge commit) or `conflict` (the worktree is left mid-merge with [conflicts]). [headBefore] and
 * [head]: HEAD before and after. [count]: the outside commits, not counting merge commits unless the range holds only
 * merge commits; [commits]: those commits, oldest first (at most 50).
 */
data class RemoteIntegration(
    val status: String, val remoteSha: String?, val headBefore: String, val head: String,
    val commits: List<OutsideCommit>, val count: Int, val conflicts: List<String>,
)

/**
 * [GitOps.mergeState]: whether a merge is still in progress ([merging]), the paths still unmerged, whether tracked files
 * have uncommitted changes ([dirty]), whether the target commit is contained in HEAD, and HEAD.
 */
data class MergeState(val merging: Boolean, val unmerged: List<String>, val dirty: Boolean, val containsTarget: Boolean, val head: String)

/**
 * [GitOps.pushPreview]: [paths] are what the branch changes since it left the base branch, [remote] its tip on GitHub, null
 * when it is not there. [outdated]: workflow and action files of the commit that the branch did not change, but that are not
 * the base branch's current ones; GitHub runs them as they are in the commit.
 */
data class PushPreview(val paths: List<String>, val remote: String?, val fastForward: Boolean, val commits: Int, val outdated: List<String>)

/**
 * A file below `.github/workflows` or `.github/actions` in which a commit is not like its base branch ([GitOps.workflowFiles]).
 * [change]: [CHANGED] or [DELETED] by the branch, or [OUTDATED]: the branch left it alone and the base branch has another
 * version, or none, by now. [mode] and [blob] are the commit's (zeros when deleted).
 */
@kotlinx.serialization.Serializable
data class WorkflowFile(val path: String, val change: String, val mode: String, val blob: String) {
    companion object { const val CHANGED = "changed"; const val DELETED = "deleted"; const val OUTDATED = "outdated" }
}

/** What one file differs in ([GitOps.fileDiffs]); a mode is zeros where there is no such file. */
class FileDiff(val oldMode: String, val newMode: String, val text: String)

/** A blob a branch adds ([GitOps.newBlobs]): its git object id, size in bytes and the first path it was seen under. */
data class NewBlob(val sha: String, val size: Long, val path: String)

/** Git operations the server performs itself (the agents run git on their own). */
interface GitOps {
    /**
     * Clones the repo into [dir] or fetches if it is already there. A fresh clone checks out [branch] (null: the remote's
     * default branch) and fetches its submodules ([updateSubmodules]; a failure is only logged).
     */
    fun ensureClone(id: AgentIdentity, cloneUrl: String, dir: Path, home: Path, branch: String? = null)
    /**
     * Adds a detached worktree at [worktree] of the clone [mainDir] at the up-to-date [baseBranch] (a workspace run's
     * root and context members). Returns the base ref used. Throws [GitException] when the branch does not exist.
     */
    fun addDetachedWorktree(id: AgentIdentity, mainDir: Path, worktree: Path, baseBranch: String, home: Path): String {
        Files.createDirectories(worktree)
        return baseRef(baseBranch)
    }
    /**
     * `git submodule update --init --recursive` in the checkout [dir] when it has a `.gitmodules` file, with [id]'s git
     * authentication: only the submodules at the paths [only] when it is not empty, and never those at the paths
     * [skip] (left uninitialised: a workspace run's submodule target). Null when there is nothing to do or it worked,
     * else git's output. Never throws.
     */
    fun updateSubmodules(id: AgentIdentity?, dir: Path, home: Path, only: List<String> = emptyList(), skip: List<String> = emptyList()): String? = null
    /**
     * Creates a worktree on a new branch from the up-to-date [baseBranch] (the default branch, or `release/<name>`
     * for a release run). Returns the base ref used. With [startFrom] the branch starts at the tip of that branch
     * instead — its local branch, else the remote one (fetched) — while the returned base ref is still [baseBranch]'s:
     * a run that continues another run's commits, or a step retry that re-creates its own worktree ([startFrom] =
     * [branch]). Throws [GitException] when [startFrom] exists neither locally nor on the remote.
     */
    fun createWorktree(
        id: AgentIdentity, mainDir: Path, worktree: Path, branch: String, baseBranch: String, home: Path, startFrom: String? = null,
    ): String
    /**
     * The number of commits on [branch] (local, else remote-tracking after a best-effort fetch with [id]) that are not
     * on [baseBranch]; null when the branch is found neither locally nor on the remote. Never throws.
     */
    fun branchCommits(id: AgentIdentity?, mainDir: Path, branch: String, baseBranch: String, home: Path): Int? = null
    /**
     * Creates a review run's worktree (docs/ARCHITECTURE.md §6 "Review runs") on the new local [branch] at the head commit
     * of pull request [prNumber]: fetches [baseBranch] and `refs/pull/<prNumber>/head` from origin (never another remote)
     * and refuses ([GitException]) when the fetched commit is not [headSha], the head GitHub reported. Returns the base ref.
     * In fake-GitHub mode (no remote) the worktree starts at the local branch [headRef] when it exists, else at
     * [baseBranch]. Nothing from the pull request is ever used as a git option or remote.
     */
    fun createReviewWorktree(
        id: AgentIdentity, mainDir: Path, worktree: Path, branch: String, baseBranch: String, prNumber: Int, headSha: String,
        headRef: String, home: Path,
    ): String = createWorktree(id, mainDir, worktree, branch, baseBranch, home)
    /**
     * The distinct commit authors of `<baseRef>..HEAD` in [worktree] as `Name <email>`, in order of first appearance, at
     * most [max]; names and emails without control characters, `<`, `>` or line breaks, each at most 200 characters;
     * authors without an email are left out. Empty when it cannot be told.
     */
    fun authors(worktree: Path, baseRef: String, home: Path, max: Int = 50): List<String> = emptyList()
    fun commitsAhead(worktree: Path, baseRef: String, home: Path): Int
    /** The commit the worktree has checked out (`git rev-parse HEAD`). */
    fun head(worktree: Path, home: Path): String

    /** The commits reachable from [head] but from none of [known] (commits or refs), newest first. Blocking. */
    fun newCommits(worktree: Path, head: String, known: List<String>, home: Path): List<String> = emptyList()
    /**
     * Writes `git archive --format=tar.gz <sha>` of [worktree] to [file] (a sandbox VM deploy, docs/SANDBOX-VMS.md):
     * only committed content, no submodule content. [sha] is a full commit id. Throws [GitException] when git fails.
     */
    fun archiveHead(worktree: Path, sha: String, file: Path, home: Path) {
        throw GitException("git archive is not supported here")
    }
    /**
     * The full commit id [ref] names in the repository at [dir] (`git rev-parse --verify <ref>^{commit}`). [dir] is the
     * owner's clone (or a workspace member's), never a run's worktree: a run's sandbox definition is pinned with it when
     * the sandbox decision is made (docs/ARCHITECTURE.md §5 "The run's decision"). Throws [GitException] when the ref
     * is invalid or names no commit.
     */
    fun resolveCommit(dir: Path, ref: String, home: Path): String {
        throw GitException("Not supported")
    }
    /**
     * Writes the committed tree of [commit] (a full commit id, looked up in the repository at [dir]) into the new, empty
     * directory [dest] (`git archive` extracted with `tar`): only committed content, nothing of a worktree's uncommitted
     * or untracked files, no submodule content, with git's replace objects and grafts disabled. [dir] is the owner's
     * clone, never a run's worktree. Returns the commit id, which is [commit]. Used to prepare a sandbox image from the
     * commit pinned at the run's sandbox decision (docs/ARCHITECTURE.md §5 "Prepared images"). Throws [GitException]
     * when [commit] is no full id, is not a commit of the repository, or git or tar fails.
     */
    fun exportTree(dir: Path, commit: String, dest: Path, home: Path): String {
        Files.createDirectories(dest)
        return commit
    }
    /** True when `git status --porcelain` of [worktree] lists anything (uncommitted or untracked changes). */
    fun isDirty(worktree: Path, home: Path): Boolean = false
    /**
     * Commits every uncommitted change of [worktree] (`git add -A`, so ignored files stay out) as Agern, without hooks,
     * with [message] (docs/ARCHITECTURE.md §6 "Worktrees and branches"). Returns the new HEAD; null when there is nothing
     * to commit or a merge is in progress (`MERGE_HEAD` or unmerged paths). Throws [GitException] when git fails.
     */
    fun commitAll(worktree: Path, message: String, home: Path): String? = null
    /**
     * The paths HEAD of [worktree] changes relative to its merge base with [baseRef] (`git diff --name-only
     * <baseRef>...HEAD`, renames as their new path, deletions included). Null when it cannot be told (the default for
     * implementations that do not support it); throws [GitException] when git fails.
     */
    fun changedFiles(worktree: Path, baseRef: String, home: Path): List<String>? = null
    /**
     * The merge base of [baseRef] and HEAD of [worktree] (`git merge-base <baseRef> HEAD`): the commit a run's branch
     * started from, as far as the base is concerned. Null when it cannot be told (the default for implementations that
     * do not support it); throws [GitException] when git fails.
     */
    fun mergeBaseSha(worktree: Path, baseRef: String, home: Path): String? = null
    /** The ref a worktree on [baseBranch] is created from: `origin/<baseBranch>`, or the local branch without a remote. */
    fun baseRef(baseBranch: String): String
    /**
     * Pushes the `HEAD` of [worktree] to the run branch [branch] on origin, as a fast-forward only: never forced
     * (docs/ARCHITECTURE.md §6 "Worktrees and branches"). Throws [PushRejectedException] when the remote branch has
     * commits `HEAD` lacks (nothing on the remote changes), [GitException] for any other failure. A no-op in fake-GitHub
     * mode.
     */
    fun push(id: AgentIdentity, worktree: Path, branch: String, home: Path)
    /** As [push], of exactly the commit [sha], which must be HEAD of [worktree]: what was checked is what is pushed. */
    fun pushCommit(id: AgentIdentity, worktree: Path, branch: String, sha: String, home: Path) = push(id, worktree, branch, home)
    /**
     * Fetches the run branch [branch] from origin and merges the commits on it that `HEAD` of [worktree] lacks (commits
     * pushed outside Agern) with a real merge as [id]: a fast-forward where possible, else a merge commit; never a rebase
     * or reset. A conflict leaves the worktree mid-merge ([RemoteIntegration]). A branch the remote does not have counts
     * as up to date. Throws [GitException] when the fetch fails or the merge fails without conflicts (it is aborted). Up
     * to date in fake-GitHub mode and by default.
     */
    fun integrateRemote(id: AgentIdentity, worktree: Path, branch: String, home: Path): RemoteIntegration {
        val head = head(worktree, home)
        return RemoteIntegration(UPDATE_UP_TO_DATE, null, head, head, emptyList(), 0, emptyList())
    }
    /** The worktrees registered in [mainDir] (the main working tree included). Prunes stale entries first. */
    fun listWorktrees(mainDir: Path, home: Path): List<WorktreeInfo>
    /**
     * Removes [worktree] (registered or not), prunes stale worktree entries and deletes the worktree's local branch,
     * unless [keepUnpushed] is set and the branch holds commits that are on no other local branch and no
     * remote-tracking branch (work that exists nowhere else). Never throws.
     */
    fun removeWorktree(mainDir: Path, worktree: Path, home: Path, keepUnpushed: Boolean = true)
    /**
     * The file at [path] in commit [ref] of the repository at [dir] (raw blob bytes as UTF-8), or null when it does not
     * exist there. Throws [GitException] when it is larger than [maxBytes] or git fails.
     */
    fun readFile(dir: Path, ref: String, path: String, home: Path, maxBytes: Int): String?
    /**
     * Forgets a branch that is gone on GitHub (a released release's `release/<name>`) in the clone at [mainDir]: its
     * remote-tracking ref, and its local branch unless a worktree has it checked out or it holds commits found on no
     * other local branch and no remote-tracking branch. Never throws.
     */
    fun forgetBranch(mainDir: Path, branch: String, home: Path) {}
    /**
     * Fetches [branch] from origin into its remote-tracking ref in the clone at [mainDir], so `origin/<branch>` is
     * current (a member release run reads its sandbox definition there). A failed fetch is logged; never throws.
     */
    fun fetchBranch(id: AgentIdentity?, mainDir: Path, branch: String, home: Path) {}
    /**
     * Compares [headBranch] with [baseBranch] in the clone at [mainDir], both as they are on GitHub (fetched first with
     * [githubToken]): what the head changes relative to their merge base, and the files on the base's tip. Only paths
     * for which [dirOf] names a directory count; the base is listed only under the directories the changes touch, and
     * not at all when no change counts. Null when the comparison cannot be made (no clone, a branch is missing);
     * throws [GitException] when git fails.
     */
    fun compareBranches(
        mainDir: Path, baseBranch: String, headBranch: String, home: Path, githubToken: String?, dirOf: (String) -> String?,
    ): BranchComparison? = null
    /**
     * As [compareBranches], for the `HEAD` of [worktree] against the local ref [baseRef] (e.g. `origin/main`), without
     * fetching. Null when a ref is missing; throws [GitException] when git fails.
     */
    fun compareWorktree(worktree: Path, baseRef: String, home: Path, dirOf: (String) -> String?): BranchComparison? = null
    /**
     * After a merge of [mergedRef] in [worktree] that started at commit [startSha]: see [MergeCheck]. Throws
     * [GitException] when git fails.
     */
    fun mergeState(worktree: Path, startSha: String, mergedRef: String, home: Path): MergeCheck =
        MergeCheck(head(worktree, home), containsStart = true, containsMerged = true, unfinished = false)
    /**
     * Pushes the `HEAD` of [worktree] to [branch] on origin as a fast-forward only: never `--force` or
     * `--force-with-lease` (a sync run, docs/ARCHITECTURE.md §6 "Bringing a release up to date"). In fake-GitHub mode
     * the local branch is moved instead, also only as a fast-forward. Throws [PushRejectedException] when the branch is
     * not an ancestor of `HEAD` (it moved meanwhile), [GitException] for any other failure.
     */
    fun pushFastForward(id: AgentIdentity, worktree: Path, branch: String, home: Path) {
        push(id, worktree, branch, home)
    }
    /** As [pushFastForward], of exactly the commit [sha], which must be HEAD of [worktree]. */
    fun pushFastForwardCommit(id: AgentIdentity, worktree: Path, branch: String, sha: String, home: Path) = pushFastForward(id, worktree, branch, home)

    /** Records that the repository at [dir] is a clone of [url] whose base branch is [base] (null: as recorded before). */
    fun setOrigin(dir: Path, url: String, base: String? = null) {}
    /**
     * Fetches [branch] from GitHub and makes `origin/<branch>` of the repository at [dir] (a clone, a run's or a reviewer's
     * tree) that commit, which is returned. Throws [GitException] when the branch is missing or the fetch fails.
     */
    fun fetchInto(id: AgentIdentity, dir: Path, branch: String, home: Path): String = throw GitException("There is no remote to fetch from")
    /** As [fetchInto], for the head of pull request [number], as `refs/agern/pull/<number>`. */
    fun fetchPullInto(id: AgentIdentity, dir: Path, number: Int, home: Path): String = throw GitException("There is no remote to fetch from")
    /** The branch checked out in [dir]; null when HEAD is detached. */
    fun currentBranch(dir: Path, home: Path): String? = null
    /**
     * What [sha], HEAD of [worktree], changes relative to its merge base with [baseBranch] as it is on GitHub: paths (a
     * rename is two), whether it contains the tip of [branch] on GitHub, and how many commits are new there.
     */
    fun pushPreview(id: AgentIdentity, worktree: Path, sha: String, branch: String, baseBranch: String, home: Path): PushPreview = throw GitException("There is no remote to push to")
    /**
     * Brings the main checkout at [mainDir] up to date with `origin/<defaultBranch>` when that is safe: fetches that
     * branch first when [fetch] is set (a failed fetch is ignored), then fast-forwards only when the checkout is on
     * [defaultBranch], clean and without local commits. With [switchFrom] (the repository's default branch), a checkout
     * that is still on the branch Agern followed last (git config `agern.followed-branch`, else [switchFrom]), clean and
     * without commits beyond `origin/<that branch>`, is first switched to [defaultBranch] (a project's base branch).
     * Never modifies the checkout otherwise. Null when there is no clone or no `origin/<defaultBranch>`; throws
     * [IllegalArgumentException] for an invalid branch name.
     */
    fun syncCheckout(
        id: AgentIdentity?, mainDir: Path, defaultBranch: String, home: Path, fetch: Boolean, switchFrom: String? = null,
    ): CheckoutState? = null
    /**
     * The submodule pointers [headBranch] adds or moves relative to its merge base with [baseBranch], both as they are
     * on GitHub (fetched first with [githubToken], as in [compareBranches]); removed submodules do not count. Null when
     * the comparison cannot be made (no clone, a branch is missing); throws [GitException] when git fails.
     */
    fun changedGitlinks(mainDir: Path, baseBranch: String, headBranch: String, home: Path, githubToken: String?): List<GitlinkChange>? = emptyList()
    /**
     * Whether the repository at [url] has commit [sha] (reachable from any of its refs): fetched by sha into a
     * throw-away repository, commit object only where the server supports filters, authenticated with [githubToken]
     * for the git host (whose SSH URLs go over its HTTPS base). Throws [GitException] when the answer cannot be had
     * (the remote cannot be reached, git fails otherwise).
     */
    fun remoteHasCommit(url: String, sha: String, home: Path, githubToken: String?): Boolean = true
    /**
     * The initialised submodules of the checkout [dir] (recursively) with commits on their HEAD or local branches that
     * are on none of their remote-tracking branches: work that exists only in this checkout. Never throws.
     */
    fun unpushedSubmodules(dir: Path, home: Path): List<UnpushedSubmodule> = emptyList()
    /**
     * Writes the commits of submodule [sub] of the checkout [dir] that are on none of its remote-tracking branches
     * (HEAD and local branches) to the bundle [file]. Throws [GitException] when git fails.
     */
    fun bundleSubmodule(dir: Path, sub: String, file: Path, home: Path) {}
    /**
     * Merges [baseBranch] as it is on GitHub (fetched first; the local branch in fake-GitHub mode) into the branch checked
     * out in [worktree] with a real merge (`git merge`, never a rebase or reset), committed as [id] when it is clean; a
     * conflict leaves the worktree mid-merge ([BaseMerge]). Throws [GitException] when the worktree has uncommitted
     * changes to tracked files, or when git fails otherwise (a failed merge without conflicts is aborted first).
     */
    fun mergeBase(id: AgentIdentity, worktree: Path, baseBranch: String, home: Path): BaseMerge =
        throw GitException("Merging a base branch is not supported")
    /** The state of [worktree] after a merge of [targetSha] ([MergeState]). Throws [GitException] when git fails. */
    fun mergeState(worktree: Path, targetSha: String, home: Path): MergeState = throw GitException("Not supported")
    /** Aborts a merge in progress in [worktree] and resets it hard to [sha] (a commit it already has). Never throws. */
    fun restore(worktree: Path, sha: String, home: Path) {}
    /** `<short sha> <subject>` of the first-parent commits from [from] (exclusive) to HEAD of [worktree], oldest first, at most [max]. */
    fun commitSubjects(worktree: Path, from: String, home: Path, max: Int): List<String> = emptyList()
    /**
     * Fake-GitHub development mode only (docs/ARCHITECTURE.md §6 "Update and merge", `.agern-fake/land-merges`): applies
     * the merged [branch] to the local [target] branch of the clone at [mainDir] as one squash commit titled [title], so
     * that later runs see their base move. When [target] is checked out in [mainDir], its working tree follows the new
     * commit if it was clean, and nothing happens when it was dirty. True when the target moved; a conflict or any git
     * failure is logged and answered false. A no-op outside that mode.
     */
    fun landSquash(mainDir: Path, target: String, branch: String, title: String, home: Path): Boolean = false

    /**
     * The blobs reachable from HEAD of [worktree] that are reachable neither from [baseRef] nor from any `origin`
     * remote-tracking ref: what a push of the branch would publish for the first time (docs/ARCHITECTURE.md §6 "Project
     * file guard"). Every commit counts, also one whose blob a later commit deleted.
     */
    fun newBlobs(worktree: Path, baseRef: String, home: Path): List<NewBlob> = emptyList()
    /** As [newBlobs], of the commit [sha], which must be HEAD of [worktree]. */
    fun newBlobsOf(worktree: Path, sha: String, baseRef: String, home: Path): List<NewBlob> = newBlobs(worktree, baseRef, home)

    /**
     * The workflow and action files of commit [sha] of [worktree] that are not as on [baseBranch], fetched now with [id]: what
     * the branch changed, and what is outdated. A file the commit lacks counts only when the branch deleted it. Files that are
     * as on [alsoFrom] are left out (a merge of that branch).
     */
    fun workflowFiles(id: AgentIdentity, worktree: Path, sha: String, baseBranch: String, alsoFrom: String?, home: Path): List<WorkflowFile> = emptyList()
    /** The full difference of [paths] from [baseBranch], as [workflowFiles] fetched it, to [sha]; binary files as text. */
    fun workflowDiff(worktree: Path, sha: String, baseBranch: String, paths: List<String>, home: Path): String = ""
    /** [workflowDiff] by file, for those of [paths] that differ from [baseBranch] as last fetched; null when it is too much to read. */
    fun fileDiffs(worktree: Path, sha: String, baseBranch: String, paths: List<String>, home: Path): Map<String, FileDiff>? = throw GitException("Not supported")
    /** Forgets the commit [sha] that a check ([pushPreview], [newBlobsOf]) took into the server's repository; a push takes it again. */
    fun dropTaken(worktree: Path, sha: String) {}

    /** A fresh repository at [copy] with [worktree]'s committed state, for a reviewer (only with isolated work trees). */
    fun reviewCopy(id: AgentIdentity, worktree: Path, copy: Path, home: Path): Unit = throw GitException("Not supported")
    /** The git object id [file] would have as a blob in [worktree]'s repository (its object format), without writing it. */
    fun blobId(worktree: Path, file: Path, home: Path): String = throw GitException("Not supported")
}

/**
 * The URL of a submodule whose `.gitmodules` URL is [url], in a repository whose `origin` is [parentUrl]: a relative
 * URL (`./x`, `../x`) is resolved against the parent's URL as git does (each `../` drops one path segment; for an
 * scp-like `git@host:org/repo.git` the `:` counts as a separator); any other URL is returned as it is.
 */
fun resolveSubmoduleUrl(parentUrl: String, url: String): String {
    if (!url.startsWith("./") && !url.startsWith("../")) return url
    var base = parentUrl.trimEnd('/')
    var rel = url
    var sep = '/'
    while (true) {
        when {
            rel.startsWith("./") -> rel = rel.removePrefix("./")
            rel.startsWith("../") -> {
                rel = rel.removePrefix("../")
                val i = maxOf(base.lastIndexOf('/'), base.lastIndexOf(':'))
                if (i < 0) break
                sep = base[i]
                base = base.substring(0, i)
            }
            else -> break
        }
    }
    return "$base$sep$rel"
}

/**
 * Runs the git CLI with an environment built from scratch (auth via `GIT_CONFIG_*` env only).
 * With [localOnly] (fake GitHub dev mode) a clone is replaced by `git init` and pushes are skipped. Without it, every
 * `clone`, `fetch` and `push` is reported to [health] (docs/ARCHITECTURE.md §6 "GitHub status").
 */
class CliGitOps(
    private val path: String,
    private val gitHost: String,
    private val localOnly: Boolean = false,
    private val health: dk.egernet.factory.github.GitHubHealth? = null,
    /** Where the repositories are: on this host, or at the runner. Nothing here opens a work tree in another way. */
    private val trees: WorkTrees = HostWorkTrees(path),
    /** The GitHub organisation, to know a repository's address by its name. */
    private val org: String? = null,
    /** Where the origins of the repositories at the runner are recorded; null = in memory. */
    originsFile: Path? = null,
) : GitOps {
    private val log = LoggerFactory.getLogger(CliGitOps::class.java)

    /**
     * Trees at the runner: everything that needs the token happens in the server's own repositories, never in a tree. Null
     * for fake GitHub (nothing to talk to) and for trees on this host (development only).
     */
    private val broker: GitBroker? =
        if (trees.isolated && !localOnly) GitBroker(trees, gitHost, requireNotNull(org) { "the GitHub organisation is needed" }, Origins(originsFile)) { cmd, code, out -> health?.recordGit(cmd, code, out) }
        else null

    private companion object {
        /** Git config key in a main clone: the branch Agern made the checkout follow last ([syncCheckout]). */
        const val FOLLOWED_KEY = "agern.followed-branch"
        /** The mode of a gitlink (a submodule pointer) in a tree. */
        const val GITLINK_MODE = "160000"
        val SHA_RE = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        private val FILE_START = Regex("(?md)^(?=diff --git )")
        /** A pull request's head ref Agern may look up as a local branch (fake-GitHub mode only). */
        val REVIEW_REF_RE = Regex("[A-Za-z0-9][A-Za-z0-9._/-]{0,199}")
        /** The git commands that talk to the remote and are recorded (docs/ARCHITECTURE.md §6 "GitHub status"). */
        val RECORDED_COMMANDS = setOf("clone", "fetch", "push")
        /** What git and the servers say when a fetched commit does not exist there (as opposed to a remote it cannot reach). */
        val MISSING_COMMIT_RE = Regex("(?i)not our ref|couldn'?t find remote ref|no such remote ref|not a valid object|unadvertised object")
        /** What git says when a push is refused because it is not a fast-forward of the remote branch. */
        val PUSH_REJECTED_RE = Regex("(?i)\\[rejected]|non-fast-forward|fetch first|stale info")
        /** At most this many commits are listed by [integrateRemote]. */
        const val MAX_OUTSIDE_COMMITS = 50
    }

    private fun git(cwd: Path?, home: Path, id: AgentIdentity?, vararg args: String, timeoutSec: Long = 600, token: String? = null): String {
        val (code, out) = gitStatus(cwd, home, id, *args, timeoutSec = timeoutSec, token = token)
        if (code != 0) throw failure(args, code, out)
        return out
    }

    /** The [GitException] for git [args] that exited with [code] and printed [out]; network failures carry the hint. */
    private fun failure(args: Array<out String>, code: Int, out: String): GitException {
        val cls = dk.egernet.factory.github.GitHubHealth.classifyGit(code, out)
        val hint = if (cls == dk.egernet.factory.github.CallClass.SERVER_ERROR || cls == dk.egernet.factory.github.CallClass.NETWORK) {
            dk.egernet.factory.github.GitHubFailure.GIT_HINT
        } else ""
        return GitException("git ${args.take(2).joinToString(" ")} failed: ${out.takeLast(1000).trim()}$hint")
    }

    /** The git command of [args]: the first argument that is no option and not the value of a `-c`. */
    private fun commandOf(args: Array<out String>): String? {
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a == "-c" || a == "-C") { i += 2; continue }
            if (!a.startsWith("-")) return a
            i++
        }
        return null
    }

    /** Reports a `clone`/`fetch`/`push` against the remote; [code] null = timed out. Not in [localOnly] mode. */
    private fun record(args: Array<out String>, code: Int?, out: String) {
        if (localOnly || health == null) return
        val cmd = commandOf(args) ?: return
        if (cmd in RECORDED_COMMANDS) health.recordGit(cmd, code, out)
    }

    /**
     * Runs git and returns its exit code and output instead of throwing on a non-zero exit. [token]: authenticate with
     * this GitHub token where there is no [id] (a fetch on the server's own behalf). [recorded]: false for commands that
     * may talk to other hosts than GitHub (a submodule's URL), which are not reported to [health].
     */
    private fun gitStatus(
        cwd: Path?, home: Path, id: AgentIdentity?, vararg args: String, timeoutSec: Long = 600, token: String? = null,
        env: Map<String, String> = emptyMap(), recorded: Boolean = true,
    ): Pair<Int, String> {
        val e = gitEnv(home, id, token) + env
        val (code, out) = trees.git(cwd, args.toList(), e, timeoutSec = timeoutSec)
        if (recorded) record(args, code, out)
        if (code == null) throw GitException("git ${args.firstOrNull()} timed out" + dk.egernet.factory.github.GitHubFailure.GIT_HINT)
        return code to out
    }

    private fun gitEnv(home: Path, id: AgentIdentity?, token: String?): Map<String, String> {
        val e = linkedMapOf("HOME" to home.toString(), "LANG" to "en_US.UTF-8", "GIT_TERMINAL_PROMPT" to "0")
        if (id != null) e += AgentCommand.gitEnvironment(id)
        else {
            e["GIT_AUTHOR_NAME"] = "Agern"; e["GIT_COMMITTER_NAME"] = "Agern"
            e["GIT_AUTHOR_EMAIL"] = "agern@agern.local"; e["GIT_COMMITTER_EMAIL"] = "agern@agern.local"
        }
        // At the runner a command in a tree never gets a token ([broker] does the rest).
        if (!trees.isolated) e += AgentCommand.gitAuthEnvironment(id?.githubToken ?: token, gitHost)
        return e
    }

    /**
     * Adds the checkout [worktree] of [mainDir]'s repository at [start], on [branch] (detached when null): a linked
     * worktree on this host, a repository of its own at the runner (docs/ARCHITECTURE.md §9 "Isolation").
     */
    private fun addTree(id: AgentIdentity, mainDir: Path, worktree: Path, branch: String?, start: String, home: Path, base: String? = null) {
        if (!trees.isolated) {
            Files.createDirectories(worktree.parent)
            val how = if (branch == null) listOf("--detach") else listOf("-B", branch)
            git(mainDir, home, id, "worktree", "add", *how.toTypedArray(), worktree.toString(), start)
            return
        }
        val b = broker
        if (b != null) return addBrokerTree(b, mainDir, worktree, branch, start, base, home)
        val sha = git(mainDir, home, null, "rev-parse", "--verify", "$start^{commit}", timeoutSec = 60).trim()
        if (!SHA_RE.matches(sha)) throw GitException("git rev-parse $start: unexpected output")
        // HEAD of a review is on no branch: a ref makes the commit part of the copy.
        git(mainDir, home, null, "update-ref", "refs/heads/agern-start", sha, timeoutSec = 60)
        trees.transfer(mainDir, worktree)
        git(mainDir, home, null, "update-ref", "-d", "refs/heads/agern-start", timeoutSec = 60)
        checkOut(worktree, branch, sha, home)
        git(worktree, home, null, "branch", "-q", "-D", "agern-start", timeoutSec = 60)
    }

    private fun checkOut(dir: Path, branch: String?, sha: String, home: Path) {
        val how = if (branch == null) listOf("--detach") else listOf("-B", branch)
        git(dir, home, null, "checkout", "-q", "-f", *how.toTypedArray(), sha, "--")
    }

    /** The repository at [dir] says where it came from, for people and tools that read it; the server does not ask it. */
    private fun nameOrigin(dir: Path, url: String, home: Path) {
        git(dir, home, null, "config", "--replace-all", "remote.origin.url", url, timeoutSec = 60)
        git(dir, home, null, "config", "--replace-all", "remote.origin.fetch", "+refs/heads/*:refs/remotes/origin/*", timeoutSec = 60)
    }

    /**
     * [addTree] from the server's repository: the tree gets GitHub's branches from there and never what an agent made of
     * them in the clone. Only a local branch to start from ([start] is `refs/heads/...`) comes from the clone.
     */
    private fun addBrokerTree(b: GitBroker, mainDir: Path, worktree: Path, branch: String?, start: String, base: String?, home: Path) {
        val r = b.of(mainDir)
        b.origins.set(worktree, r.url, base ?: b.origins[mainDir]?.base)
        val local = start.startsWith("refs/heads/")
        val pull = start.takeIf { it.startsWith("refs/agern/pull/") }?.let { listOf(dk.egernet.factory.runner.RefMap(it, it)) }.orEmpty()
        b.giveAll(r, worktree, pull)
        val sha = if (local) {
            trees.transfer(mainDir, worktree, start.removePrefix("refs/heads/"))
            git(worktree, home, null, "rev-parse", "--verify", "$start^{commit}", timeoutSec = 60).trim()
        } else b.sha(r, brokerRef(start)) ?: throw GitException("$start names no commit")
        if (!SHA_RE.matches(sha)) throw GitException("git rev-parse $start: unexpected output")
        nameOrigin(worktree, r.url, home)
        checkOut(worktree, branch, sha, home)
    }

    /** `origin/<branch>` (or its full name) of a tree as the server's repository calls it; other refs as they are. */
    private fun brokerRef(ref: String): String = when {
        ref.startsWith("origin/") -> "refs/heads/" + ref.removePrefix("origin/")
        ref.startsWith("refs/remotes/origin/") -> "refs/heads/" + ref.removePrefix("refs/remotes/origin/")
        else -> ref
    }

    /**
     * Where to read [ref] of the repository at [dir], and as what: GitHub's branches and the commits known from them in the
     * server's own repository, since the tree's are the agent's to change; anything else in the tree.
     */
    private fun source(dir: Path, ref: String, home: Path): Pair<Path, String> {
        val b = broker ?: return dir to ref
        if (dk.egernet.factory.runner.WorkPaths.isBroker(dir)) return dir to ref
        val mapped = brokerRef(ref)
        if (mapped != ref) return b.of(dir).path to mapped
        if (SHA_RE.matches(ref)) b.of(dir).let { r -> if (b.git(r, "cat-file", "-e", "$ref^{commit}", timeoutSec = 60).first == 0) return r.path to ref }
        return dir to ref
    }

    /** Fetches [branch] into `origin/<branch>` of the repository at [dir]. */
    private fun fetchBase(id: AgentIdentity?, dir: Path, branch: String, home: Path, timeoutSec: Long = 600, token: String? = null) {
        val b = broker
        if (b == null) {
            git(dir, home, id, "fetch", "--no-tags", "origin", "+refs/heads/$branch:refs/remotes/origin/$branch", timeoutSec = timeoutSec, token = token)
            return
        }
        val r = b.of(dir)
        if (!b.fetchBranches(r, id?.githubToken ?: token, branch, timeoutSec = timeoutSec)) throw GitException("git fetch failed: couldn't find remote ref refs/heads/$branch")
        b.give(r, dir, branch)
    }

    override fun setOrigin(dir: Path, url: String, base: String?) { broker?.origins?.set(dir, url, base) }

    override fun fetchInto(id: AgentIdentity, dir: Path, branch: String, home: Path): String {
        GitBroker.branch(branch)
        if (localOnly) throw GitException("There is no remote to fetch from")
        fetchBase(id, dir, branch, home)
        return resolveCommit(dir, "origin/$branch", home)
    }

    override fun fetchPullInto(id: AgentIdentity, dir: Path, number: Int, home: Path): String {
        require(number > 0) { "Invalid pull request number" }
        if (localOnly) throw GitException("There is no remote to fetch from")
        val ref = "refs/agern/pull/$number"
        val b = broker
        if (b == null) {
            git(dir, home, id, "fetch", "--no-tags", "origin", "+refs/pull/$number/head:$ref")
            return git(dir, home, null, "rev-parse", "--verify", "$ref^{commit}", timeoutSec = 60).trim()
        }
        val r = b.of(dir)
        if (!b.fetch(r, id.githubToken, listOf("+refs/pull/$number/head:$ref"))) throw GitException("GitHub has no pull request #$number")
        trees.give(r.path, dir, listOf(dk.egernet.factory.runner.RefMap(ref, ref)))
        return b.sha(r, ref) ?: throw GitException("$ref names no commit")
    }

    override fun currentBranch(dir: Path, home: Path): String? =
        gitStatus(dir, home, null, "symbolic-ref", "--quiet", "--short", "HEAD", timeoutSec = 60).let { (c, o) -> o.trim().takeIf { c == 0 && it.isNotEmpty() && !it.startsWith("-") } }

    override fun pushPreview(id: AgentIdentity, worktree: Path, sha: String, branch: String, baseBranch: String, home: Path): PushPreview {
        GitBroker.branch(branch); GitBroker.branch(baseBranch)
        val b = broker ?: throw GitException("Pushing for a conversation needs the agent runner")
        val r = b.of(worktree)
        if (!b.fetchBranches(r, id.githubToken, baseBranch)) throw GitException("GitHub has no branch $baseBranch")
        val remote = if (b.fetchBranches(r, id.githubToken, branch)) b.sha(r, "refs/heads/$branch") else null
        b.take(r, worktree, sha)
        fun diff(vararg args: String) = git(r.path, home, null, "diff", "--name-only", "--no-renames", "-z", *args).split('\u0000').filter { it.isNotEmpty() }
        val paths = diff("refs/heads/$baseBranch...$sha", "--")
        // Asked for again on every push, also when GitHub has them on the branch already. A file the commit lacks runs nothing.
        val outdated = diff("--diff-filter=d", "refs/heads/$baseBranch", sha, "--", ".github/workflows", ".github/actions") - paths.toSet()
        val ff = remote == null || b.git(r, "merge-base", "--is-ancestor", remote, sha, timeoutSec = 120).first == 0
        val count = git(r.path, home, null, "rev-list", "--count", sha, "--not", remote ?: "refs/heads/$baseBranch").trim().toIntOrNull() ?: 0
        return PushPreview(paths, remote, ff, count, outdated)
    }

    /** Where [workflowFiles] compares, and how it calls [branch] there: the server's own repository when there is one. */
    private fun comparedAt(worktree: Path, branch: String): Pair<Path, String> = when {
        broker != null -> broker.of(worktree).path to "refs/heads/$branch"
        localOnly -> worktree to "refs/heads/$branch"
        else -> worktree to "refs/remotes/origin/$branch"
    }

    override fun workflowFiles(id: AgentIdentity, worktree: Path, sha: String, baseBranch: String, alsoFrom: String?, home: Path): List<WorkflowFile> {
        if (!SHA_RE.matches(sha)) throw GitException("Invalid commit id")
        for (branch in listOfNotNull(baseBranch, alsoFrom)) {
            GitBroker.branch(branch)
            val b = broker
            if (b != null) { if (!b.fetchBranches(b.of(worktree), id.githubToken, branch)) throw GitException("GitHub has no branch $branch") }
            else if (!localOnly) fetchBase(id, worktree, branch, home)
        }
        broker?.let { it.take(it.of(worktree), worktree, sha) }
        val (dir, base) = comparedAt(worktree, baseBranch)
        /** Path to the mode and blob in [sha], for what differs in [range]; mode 000000 for a file it lacks. */
        fun differing(vararg range: String): Map<String, Pair<String, String>> =
            git(dir, home, null, "diff", "--raw", "--no-abbrev", "--no-renames", "--ignore-submodules=none", "-z", *range, "--", ".github/workflows", ".github/actions")
                .split('\u0000').filter { it.isNotEmpty() }.chunked(2).associate { (meta, path) -> meta.split(' ').let { path to (it[1] to it[3]) } }
        val now = differing(base, sha)
        if (now.isEmpty()) return emptyList()
        val byBranch = differing("$base...$sha").keys
        val also = alsoFrom?.let { differing(comparedAt(worktree, it).second, sha).keys }
        return now.filterKeys { also == null || it in also }.mapNotNull { (path, new) ->
            val gone = new.first == "000000"
            when {
                path in byBranch -> WorkflowFile(path, if (gone) WorkflowFile.DELETED else WorkflowFile.CHANGED, new.first, new.second)
                gone -> null
                else -> WorkflowFile(path, WorkflowFile.OUTDATED, new.first, new.second)
            }
        }.sortedBy { it.path }
    }

    override fun workflowDiff(worktree: Path, sha: String, baseBranch: String, paths: List<String>, home: Path): String {
        val (dir, base) = comparedAt(worktree, baseBranch)
        return git(dir, home, null, "diff", "--no-color", "--no-ext-diff", "--no-textconv", "--text", "--no-renames", "--ignore-submodules=none", base, sha, "--",
            *paths.map { ":(literal)$it" }.toTypedArray())
    }

    override fun fileDiffs(worktree: Path, sha: String, baseBranch: String, paths: List<String>, home: Path): Map<String, FileDiff>? {
        val (dir, base) = comparedAt(worktree, baseBranch)
        // Without the paths, so that one git cannot find by its name does not pass for one that is the same.
        val raw = git(dir, home, null, "diff", "--raw", "--no-abbrev", "--no-renames", "--ignore-submodules=none", "-z", base, sha, "--")
            .split('\u0000').filter { it.isNotEmpty() }.chunked(2).filter { (_, path) -> paths.any { path == it || path.startsWith("$it/") } }
        if (raw.isEmpty()) return emptyMap()
        val text = try { workflowDiff(worktree, sha, baseBranch, paths, home) } catch (e: GitOutputTooLarge) { return null }
        // Only a header starts like this: every line of a file has a character of git's before it. In git's order, as [raw].
        val parts = text.split(FILE_START).filter { it.isNotEmpty() }.toMutableList()
        val files = raw.associate { (meta, path) ->
            val m = meta.removePrefix(":").split(' ')
            // A file that becomes a link or a submodule is shown as deleted and added.
            val own = List(if (m[4] == "T") 2 else 1) { parts.removeFirstOrNull() ?: throw GitException("The difference of the protected files could not be read") }
            path to FileDiff(m[0], m[1], own.joinToString(""))
        }
        if (parts.isNotEmpty()) throw GitException("The difference of the protected files could not be read")
        return files.filterKeys { it in paths }
    }

    override fun dropTaken(worktree: Path, sha: String) { broker?.let { it.drop(it.of(worktree), sha) } }

    /** A fresh repository at [copy] with the committed state of [worktree], checked out as it is there. */
    override fun reviewCopy(id: AgentIdentity, worktree: Path, copy: Path, home: Path) {
        val head = head(worktree, home)
        if (!SHA_RE.matches(head)) throw GitException("git rev-parse HEAD: unexpected output")
        val branch = currentBranch(worktree, home)
        trees.transfer(worktree, copy)
        broker?.let { b ->
            // What the reviewer compares with is GitHub's, not what the reviewed tree calls so.
            val r = b.of(worktree)
            b.origins.set(copy, r.url, b.origins[worktree]?.base)
            b.giveAll(r, copy)
            nameOrigin(copy, r.url, home)
        }
        checkOut(copy, branch, head, home)
        updateSubmodules(id, copy, home)?.let { log.warn("Submodules of the review copy could not be fetched: {}", it.take(300)) }
    }

    /** [ensureClone] with the server's repository in between: the clone has no access of its own and never had. */
    private fun ensureBrokerClone(b: GitBroker, id: AgentIdentity, cloneUrl: String, dir: Path, home: Path, branch: String?) {
        b.origins.set(dir, cloneUrl, branch)
        val r = b.of(dir)
        val there = trees.exists(dir.resolve(".git"))
        // A repository without a commit and without files is a clone the server was stopped in.
        if (there && (gitStatus(dir, home, null, "rev-parse", "--verify", "--quiet", "HEAD^{commit}", timeoutSec = 60).first == 0 || trees.list(dir).any { it != ".git" })) {
            runCatching { b.dropStale(r); b.fetchAll(r, id.githubToken); b.giveAll(r, dir); nameOrigin(dir, cloneUrl, home) }
                .onFailure { log.warn("git fetch failed in {}: {}", dir, it.message) }
            return
        }
        require(branch == null || (branch.isNotBlank() && !branch.startsWith("-"))) { "Invalid branch name" }
        b.fetchAll(r, id.githubToken)
        val main = branch ?: b.defaultBranch(r)
        val sha = main?.let { b.sha(r, "refs/heads/$it") ?: throw GitException("Remote branch $it not found") }
        try {
            trees.mkdirs(dir)
            b.giveAll(r, dir)
            nameOrigin(dir, cloneUrl, home)
            b.defaultBranch(r)?.let { git(dir, home, null, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/$it", timeoutSec = 60) }
            if (sha != null) git(dir, home, null, "checkout", "-q", "-B", main, "--track", "origin/$main", "--")
        } catch (e: Exception) {
            trees.list(dir).forEach { trees.delete(dir.resolve(it)) }
            throw e
        }
        updateSubmodules(id, dir, home)?.let { log.warn("Submodules of {} could not be fetched: {}", dir, it) }
    }

    /**
     * [updateSubmodules] with the server's repositories: each submodule's git directory is filled from there, and only then
     * is it checked out, without a network. Answers what failed, or null.
     */
    private fun brokerSubmodules(b: GitBroker, token: String?, dir: Path, gitDir: Path, home: Path, only: List<String>, skip: List<String>, parent: GitBroker.Repo?, parentUrl: String, base: String?, depth: Int): String? {
        if (depth > 5) return "submodules are nested too deeply at $dir"
        if (!trees.isRegularFile(dir.resolve(".gitmodules"))) return null
        val (code, out) = gitStatus(dir, home, null, "config", "-f", ".gitmodules", "-z", "--get-regexp", "^submodule\\..*\\.(path|url)$", timeoutSec = 60)
        if (code != 0) return null
        val cfg = out.split('\u0000').filter { '\n' in it }.associate { it.substringBefore('\n') to it.substringAfter('\n') }
        val pinned = git(dir, home, null, "ls-files", "-s", "-z", timeoutSec = 120).split('\u0000').filter { it.startsWith("$GITLINK_MODE ") }
            .associate { it.substringAfter('\t') to it.split(' ')[1] }
        // ` <sha> <path>`: checked out as pinned.
        val current = gitStatus(dir, home, null, "submodule", "status", timeoutSec = 120).let { (c, o) -> if (c != 0) emptySet() else o.lines().filter { it.startsWith(" ") }.map { it.trim().substringAfter(' ').substringBeforeLast(" (") }.toSet() }
        val user = dk.egernet.factory.runner.WorkPaths.work(dir).substringBefore('/')
        val failed = mutableListOf<String>()
        for ((key, path) in cfg) {
            if (!key.endsWith(".path")) continue
            val name = key.removePrefix("submodule.").removeSuffix(".path")
            if ((only.isNotEmpty() && path !in only) || path in skip) continue
            val sha = pinned[path] ?: continue
            try {
                dk.egernet.factory.runner.Names.relative(name, false); dk.egernet.factory.runner.Names.relative(path, false)
                val url = resolveSubmoduleUrl(parentUrl, cfg["submodule.$name.url"] ?: throw GitException("no address"))
                val sub = b.submodule(user, parent, base, path, url)
                val into = gitDir.resolve("modules").resolve(name)
                if (path !in current) {
                    b.fillSubmodule(sub, sha, into, token)
                    git(into, home, null, "config", "--file", "config", "remote.origin.url", sub.url, timeoutSec = 60)
                    git(into, home, null, "config", "--file", "config", "remote.origin.fetch", "+refs/heads/*:refs/remotes/origin/*", timeoutSec = 60)
                    git(dir, home, null, "config", "submodule.$name.url", sub.url, timeoutSec = 60)
                    git(dir, home, null, "submodule", "update", "--init", "--no-fetch", "--", path)
                }
                brokerSubmodules(b, token, dir.resolve(path), into, home, emptyList(), emptyList(), sub.own, sub.url, null, depth + 1)?.let { failed += it }
            } catch (e: Exception) {
                failed += "$path: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return failed.joinToString("\n").ifEmpty { null }
    }

    /** The git directory of the checkout at [dir]: `.git`, or what that file names (a submodule's lies in its parent's). */
    private fun gitDirOf(dir: Path): Path {
        val g = dir.resolve(".git")
        if (!trees.isRegularFile(g)) return g
        return dir.resolve(String(trees.read(g, 8192)).trim().removePrefix("gitdir:").trim()).normalize()
    }

    override fun ensureClone(id: AgentIdentity, cloneUrl: String, dir: Path, home: Path, branch: String?) {
        broker?.let { return ensureBrokerClone(it, id, cloneUrl, dir, home, branch) }
        if (trees.exists(dir.resolve(".git"))) {
            if (!localOnly) runCatching { git(dir, home, id, "fetch", "--prune", "origin") }
                .onFailure { log.warn("git fetch failed in {}: {}", dir, it.message) }
            return
        }
        require(branch == null || (branch.isNotBlank() && !branch.startsWith("-"))) { "Invalid branch name" }
        if (!trees.isolated) Files.createDirectories(dir.parent)
        if (localOnly) {
            trees.mkdirs(dir)
            git(dir, home, id, "init", "-q", "-b", branch ?: "main")
            trees.write(dir.resolve("README.md"), "# ${dir.parent.fileName}\n\nLocal fake repository (FACTORY_DEV_FAKE_GITHUB).\n".toByteArray())
            git(dir, home, id, "add", "README.md")
            git(dir, home, id, "commit", "-q", "-m", "Initial commit")
        } else {
            val args = listOf("clone", "-q") + (if (branch != null) listOf("--branch", branch) else emptyList()) +
                listOf("--", cloneUrl, dir.fileName.toString())
            git(dir.parent, home, id, *args.toTypedArray())
            updateSubmodules(id, dir, home)?.let { log.warn("Submodules of {} could not be fetched: {}", dir, it) }
        }
    }

    override fun addDetachedWorktree(id: AgentIdentity, mainDir: Path, worktree: Path, baseBranch: String, home: Path): String {
        require(baseBranch.isNotBlank() && !baseBranch.startsWith("-")) { "Invalid branch name" }
        if (localOnly) {
            if (runCatching { git(mainDir, home, id, "rev-parse", "--verify", "--quiet", "refs/heads/$baseBranch") }.isFailure) {
                git(mainDir, home, id, "branch", baseBranch, "HEAD")
            }
        } else {
            fetchBase(id, mainDir, baseBranch, home)
        }
        val base = baseRef(baseBranch)
        addTree(id, mainDir, worktree, null, base, home, baseBranch)
        return base
    }

    override fun updateSubmodules(id: AgentIdentity?, dir: Path, home: Path, only: List<String>, skip: List<String>): String? {
        // Fake GitHub: local repositories have no remotes to fetch submodules from.
        if (localOnly || !trees.isRegularFile(dir.resolve(".gitmodules"))) return null
        return try {
            require((only + skip).none { it.isBlank() || it.startsWith("-") || it.startsWith(":") }) { "Invalid submodule path" }
            broker?.let { b ->
                val url = b.url(dir)
                val user = dk.egernet.factory.runner.WorkPaths.work(dir).substringBefore('/')
                return brokerSubmodules(b, id?.githubToken, dir, gitDirOf(dir), home, only, skip, b.of(user, url), url, b.origins[dir]?.base, 0)
            }
            // A skipped submodule is turned off for this command only (`submodule.<name>.update=none`).
            val off = if (skip.isEmpty()) emptyList() else submoduleNames(dir, home).filter { (_, path) -> path in skip }
                .flatMap { (name, _) -> listOf("-c", "submodule.$name.update=none") }
            val args = off + listOf("submodule", "update", "--init", "--recursive") + (if (only.isEmpty()) emptyList() else listOf("--") + only)
            val (code, out) = gitStatus(dir, home, id, *args.toTypedArray())
            if (code == 0) null else out.trim().ifEmpty { "git submodule update failed with exit code $code" }
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        }
    }

    /** (name, path) of every submodule `.gitmodules` in [dir] declares. */
    private fun submoduleNames(dir: Path, home: Path): List<Pair<String, String>> {
        val (code, out) = gitStatus(dir, home, null, "config", "-f", ".gitmodules", "-z", "--get-regexp", "^submodule\\..*\\.path$", timeoutSec = 60)
        if (code != 0) return emptyList()
        // -z: "<key>\n<value>\u0000" per entry.
        return out.split('\u0000').filter { it.isNotEmpty() }.mapNotNull { e ->
            val key = e.substringBefore('\n')
            val value = e.substringAfter('\n', "").takeIf { '\n' in e } ?: return@mapNotNull null
            key.removePrefix("submodule.").removeSuffix(".path") to value
        }
    }

    override fun createWorktree(
        id: AgentIdentity, mainDir: Path, worktree: Path, branch: String, baseBranch: String, home: Path, startFrom: String?,
    ): String {
        val base = if (localOnly) {
            // Fake GitHub: a release branch exists only on the fake; create it locally from the clone's HEAD.
            if (runCatching { git(mainDir, home, id, "rev-parse", "--verify", "--quiet", "refs/heads/$baseBranch") }.isFailure) {
                git(mainDir, home, id, "branch", baseBranch, "HEAD")
            }
            baseRef(baseBranch)
        } else {
            fetchBase(id, mainDir, baseBranch, home)
            baseRef(baseBranch)
        }
        val start = if (startFrom == null) base else branchRef(id, mainDir, startFrom, home)
            ?: throw GitException("Branch $startFrom was found neither locally nor on the remote")
        addTree(id, mainDir, worktree, branch, start, home, baseBranch)
        return base
    }

    override fun createReviewWorktree(
        id: AgentIdentity, mainDir: Path, worktree: Path, branch: String, baseBranch: String, prNumber: Int, headSha: String,
        headRef: String, home: Path,
    ): String {
        require(prNumber > 0) { "Invalid pull request number" }
        require(baseBranch.isNotBlank() && !baseBranch.startsWith("-")) { "Invalid branch name" }
        require(branch.isNotBlank() && !branch.startsWith("-")) { "Invalid branch name" }
        val start: String
        val base: String
        if (localOnly) {
            if (runCatching { git(mainDir, home, id, "rev-parse", "--verify", "--quiet", "refs/heads/$baseBranch") }.isFailure) {
                git(mainDir, home, id, "branch", baseBranch, "HEAD")
            }
            base = baseRef(baseBranch)
            val headOk = REVIEW_REF_RE.matches(headRef) && ".." !in headRef && !headRef.startsWith("-") &&
                gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "refs/heads/$headRef^{commit}", timeoutSec = 60).first == 0
            start = if (headOk) "refs/heads/$headRef" else "refs/heads/$baseBranch"
        } else {
            if (!SHA_RE.matches(headSha)) throw GitException("Invalid head commit of pull request #$prNumber")
            fetchBase(id, mainDir, baseBranch, home)
            base = baseRef(baseBranch)
            val fetched = fetchPullInto(id, mainDir, prNumber, home)
            if (fetched != headSha) {
                throw PullHeadMismatch("Pull request #$prNumber is at ${fetched.take(12)} on origin, not at ${headSha.take(12)} as GitHub reported")
            }
            start = if (broker != null) "refs/agern/pull/$prNumber" else headSha
        }
        addTree(id, mainDir, worktree, branch, start, home, baseBranch)
        return base
    }

    override fun authors(worktree: Path, baseRef: String, home: Path, max: Int): List<String> = try {
        require(baseRef.isNotBlank() && !baseRef.startsWith("-")) { "Invalid ref" }
        val out = git(worktree, home, null, "log", "--reverse", "--format=%aN%x00%aE%x00", "$baseRef..HEAD", "--", timeoutSec = 120)
        fun clean(s: String) = s.filter { !it.isISOControl() && it != '<' && it != '>' }.trim().take(200)
        val parts = out.split('\u0000')
        val seen = LinkedHashSet<String>()
        var i = 0
        while (i + 1 < parts.size && seen.size < max) {
            val name = clean(parts[i])
            val email = clean(parts[i + 1])
            i += 2
            if (email.isEmpty()) continue
            seen += if (name.isEmpty()) "<$email>" else "$name <$email>"
        }
        seen.toList()
    } catch (e: Exception) {
        log.warn("Listing the commit authors in {} failed: {}", worktree, e.message)
        emptyList()
    }

    /** `refs/heads/<branch>` when it exists, else `refs/remotes/origin/<branch>` (fetched first when [id] is given), else null. */
    private fun branchRef(id: AgentIdentity?, mainDir: Path, branch: String, home: Path): String? {
        require(!branch.startsWith("-") && branch.isNotBlank()) { "Invalid branch" }
        fun exists(ref: String) = gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "$ref^{commit}", timeoutSec = 60).first == 0
        if (exists("refs/heads/$branch")) return "refs/heads/$branch"
        if (localOnly) return null
        if (id != null) {
            runCatching { fetchBase(id, mainDir, branch, home) }
                .onFailure { log.info("Fetching {} failed: {}", branch, it.message) }
        }
        return "refs/remotes/origin/$branch".takeIf { exists(it) }
    }

    override fun branchCommits(id: AgentIdentity?, mainDir: Path, branch: String, baseBranch: String, home: Path): Int? = try {
        if (!trees.exists(mainDir.resolve(".git")) || baseBranch.startsWith("-")) null
        else branchRef(id, mainDir, branch, home)?.let { ref ->
            val base = if (localOnly) "refs/heads/$baseBranch" else "refs/remotes/origin/$baseBranch"
            val (code, out) = gitStatus(mainDir, home, null, "rev-list", "--count", ref, "--not", base, timeoutSec = 60)
            if (code == 0) out.trim().toIntOrNull() else null
        }
    } catch (e: Exception) {
        log.warn("Counting the commits of {} failed: {}", branch, e.message)
        null
    }

    override fun commitsAhead(worktree: Path, baseRef: String, home: Path): Int =
        git(worktree, home, null, "rev-list", "--count", "$baseRef..HEAD").trim().toIntOrNull() ?: 0

    override fun head(worktree: Path, home: Path): String = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()

    override fun newCommits(worktree: Path, head: String, known: List<String>, home: Path): List<String> =
        git(worktree, home, null, "rev-list", head, "--not", *known.toTypedArray(), "--", timeoutSec = 120).lines().map { it.trim() }.filter { it.isNotEmpty() }

    override fun archiveHead(worktree: Path, sha: String, file: Path, home: Path) {
        require(SHA_RE.matches(sha)) { "Invalid commit id" }
        val (code, err) = trees.gitToFile(worktree, listOf("archive", "--format=tar.gz", sha), gitEnv(home, null, null), file, 600)
        if (code != 0) throw GitException("git archive failed: ${err.takeLast(1000).trim()}")
    }

    override fun resolveCommit(dir: Path, ref: String, home: Path): String {
        if (ref.isBlank() || ref.startsWith("-") || '\u0000' in ref) throw GitException("Invalid ref")
        val (at, name) = source(dir, ref, home)
        val (code, out) = gitStatus(at, home, null, "rev-parse", "--verify", "--quiet", "$name^{commit}", timeoutSec = 60)
        if (code != 0) throw GitException("$ref names no commit")
        val sha = out.trim()
        if (!SHA_RE.matches(sha)) throw GitException("git rev-parse $ref: unexpected output")
        return sha
    }

    override fun exportTree(dir: Path, commit: String, dest: Path, home: Path): String {
        if (!SHA_RE.matches(commit)) throw GitException("Invalid commit id")
        // Replace objects and grafts are off for both steps: refs/replace/<commit> must not swap the pinned content.
        val noReplace = mapOf("GIT_NO_REPLACE_OBJECTS" to "1")
        val from = source(dir, commit, home).first
        val (code, out) = gitStatus(
            from, home, null, *(if (from == dir) arrayOf("--no-replace-objects") else emptyArray()), "rev-parse", "--verify", "--quiet", "$commit^{commit}", timeoutSec = 60, env = noReplace,
        )
        if (code != 0 || out.trim() != commit) throw GitException("$commit is not a commit of the repository")
        if (trees.isolated) {
            try {
                trees.export(from, commit, dest)
            } catch (e: RuntimeException) {
                throw GitException("git archive failed: ${e.message}")
            }
            return commit
        }
        Files.createDirectories(dest)
        val tar = Files.createTempFile(dest.toAbsolutePath().parent, "export-", ".tar")
        try {
            val (ac, aout) = gitStatus(
                dir, home, null, "--no-replace-objects", "archive", "--format=tar", "-o", tar.toAbsolutePath().toString(), commit,
                timeoutSec = 600, env = noReplace,
            )
            if (ac != 0) throw GitException("git archive failed: ${aout.takeLast(1000).trim()}")
            val p = ProcessBuilder("tar", "-x", "--no-same-owner", "-f", tar.toAbsolutePath().toString(), "-C", dest.toAbsolutePath().toString())
                .redirectErrorStream(true).also { it.environment().clear(); it.environment()["PATH"] = path }.start()
            val tout = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(600, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                throw GitException("tar timed out while extracting $commit")
            }
            if (p.exitValue() != 0) throw GitException("tar failed while extracting $commit: ${tout.takeLast(1000).trim()}")
        } finally {
            Files.deleteIfExists(tar)
        }
        return commit
    }

    override fun isDirty(worktree: Path, home: Path): Boolean =
        git(worktree, home, null, "status", "--porcelain", timeoutSec = 120).isNotBlank()

    override fun commitAll(worktree: Path, message: String, home: Path): String? {
        if (gitStatus(worktree, home, null, "rev-parse", "-q", "--verify", "MERGE_HEAD", timeoutSec = 60).first == 0) return null
        if (unmergedPaths(worktree, home).isNotEmpty()) return null
        if (git(worktree, home, null, "status", "--porcelain", timeoutSec = 120).isBlank()) return null
        git(worktree, home, null, "add", "-A", timeoutSec = 300)
        if (gitStatus(worktree, home, null, "diff", "--cached", "--quiet", timeoutSec = 120).first == 0) return null
        // The message is one argv element: no shell sees it.
        git(worktree, home, null, "commit", "--no-verify", "-q", "-m", message, timeoutSec = 300)
        return git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
    }

    override fun changedFiles(worktree: Path, baseRef: String, home: Path): List<String> {
        require(!baseRef.startsWith("-")) { "Invalid ref" }
        return git(worktree, home, null, "diff", "--name-only", "-z", "$baseRef...HEAD", "--", timeoutSec = 120)
            .split('\u0000').filter { it.isNotEmpty() }
    }

    override fun mergeBaseSha(worktree: Path, baseRef: String, home: Path): String? {
        require(!baseRef.startsWith("-")) { "Invalid ref" }
        val out = git(worktree, home, null, "merge-base", baseRef, "HEAD", timeoutSec = 60).trim()
        return out.takeIf { SHA_RE.matches(it) }
    }

    override fun baseRef(baseBranch: String): String = if (localOnly) baseBranch else "origin/$baseBranch"

    override fun push(id: AgentIdentity, worktree: Path, branch: String, home: Path) = pushRun(id, worktree, branch, null, home)
    override fun pushCommit(id: AgentIdentity, worktree: Path, branch: String, sha: String, home: Path) = pushRun(id, worktree, branch, sha, home)

    private fun pushRun(id: AgentIdentity, worktree: Path, branch: String, sha: String?, home: Path) {
        require(branch.isNotBlank() && !branch.startsWith("-")) { "Invalid branch name" }
        if (localOnly) return
        pushFastForwardOnly(id, worktree, branch, sha, home)
    }

    /**
     * Pushes HEAD, which must be [sha] unless that is null, to `refs/heads/<branch>`: no force of any kind, so the remote
     * refuses anything that is not a fast-forward. A refusal is a [PushRejectedException], any other failure a [GitException].
     */
    private fun pushFastForwardOnly(id: AgentIdentity, worktree: Path, branch: String, sha: String?, home: Path) {
        broker?.let { b -> return b.push(b.of(worktree), id.githubToken, worktree, sha ?: head(worktree, home), branch, PUSH_REJECTED_RE) }
        if (sha != null && head(worktree, home) != sha) throw GitException("the worktree is not at the expected commit any more")
        val args = arrayOf("push", "origin", "${sha ?: "HEAD"}:refs/heads/$branch")
        val (code, out) = gitStatus(worktree, home, id, *args)
        if (code == 0) return
        val text = out.takeLast(1000).trim()
        if (PUSH_REJECTED_RE.containsMatchIn(text)) throw PushRejectedException(text)
        throw failure(args, code, out)
    }

    /** Fetches [branch] into the tree and answers its tip on the remote; null when it is not there (no failure). */
    private fun fetchOrMissing(id: AgentIdentity, worktree: Path, branch: String, home: Path): String? {
        broker?.let { b ->
            val r = b.of(worktree)
            if (!b.fetchBranches(r, id.githubToken, branch)) return null
            b.give(r, worktree, branch)
            return b.sha(r, "refs/heads/$branch") ?: throw GitException("refs/heads/$branch names no commit")
        }
        val fetch = arrayOf("fetch", "--no-tags", "origin", "+refs/heads/$branch:refs/remotes/origin/$branch")
        // Recorded below: a branch that is not on GitHub yet (the first push) is no failure of GitHub's.
        val (fetched, out) = gitStatus(worktree, home, id, *fetch, recorded = false)
        if (fetched != 0 && MISSING_COMMIT_RE.containsMatchIn(out)) {
            record(fetch, 0, "")
            return null
        }
        record(fetch, fetched, out)
        if (fetched != 0) throw failure(fetch, fetched, out)
        return git(worktree, home, null, "rev-parse", "--verify", "refs/remotes/origin/$branch^{commit}", timeoutSec = 60).trim()
    }

    override fun integrateRemote(id: AgentIdentity, worktree: Path, branch: String, home: Path): RemoteIntegration {
        require(branch.isNotBlank() && !branch.startsWith("-")) { "Invalid branch name" }
        val before = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        fun upToDate(remote: String?) = RemoteIntegration(UPDATE_UP_TO_DATE, remote, before, before, emptyList(), 0, emptyList())
        if (localOnly) return upToDate(null)
        val remote = fetchOrMissing(id, worktree, branch, home) ?: return upToDate(null)
        val count = git(worktree, home, null, "rev-list", "--count", "HEAD..$remote", timeoutSec = 120).trim().toIntOrNull() ?: 0
        if (count == 0) return upToDate(remote)
        fun listed(vararg filter: String): List<OutsideCommit> =
            git(worktree, home, null, "log", "--reverse", *filter, "--format=%H%x09%s", "HEAD..$remote", timeoutSec = 120)
                .lines().filter { it.isNotBlank() }
                .map { OutsideCommit(it.substringBefore('\t'), it.substringAfter('\t', "")) }
        // Merge commits are counted and listed only when the range holds nothing else.
        val all = listed("--no-merges").ifEmpty { listed() }
        val commits = all.take(MAX_OUTSIDE_COMMITS)
        // A real merge (fast-forward allowed; no rebase, no reset): the push that follows is a fast-forward. Hooks are off.
        val (code, merged) = gitStatus(
            worktree, home, id, "-c", "core.hooksPath=/dev/null", "merge", "--no-edit",
            "-m", "Merge commits pushed to $branch outside Agern", remote,
        )
        if (code == 0) {
            val head = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
            return RemoteIntegration(UPDATE_MERGED, remote, before, head, commits, all.size, emptyList())
        }
        val conflicts = unmergedPaths(worktree, home)
        if (conflicts.isEmpty()) {
            gitStatus(worktree, home, null, "merge", "--abort", timeoutSec = 60)
            throw GitException("git merge failed: ${merged.takeLast(1000).trim()}")
        }
        return RemoteIntegration(UPDATE_CONFLICT, remote, before, before, commits, all.size, conflicts)
    }

    override fun readFile(dir: Path, ref: String, path: String, home: Path, maxBytes: Int): String? {
        require(!ref.startsWith("-") && !path.startsWith("-") && ':' !in path) { "Invalid ref or path" }
        val (at, name) = source(dir, ref, home)
        val obj = "$name:$path"
        // `cat-file -e` exits 0 when the object exists, non-zero (without output on stdout) when it does not.
        if (gitStatus(at, home, null, "cat-file", "-e", obj, timeoutSec = 60).first != 0) return null
        if (git(at, home, null, "cat-file", "-t", obj, timeoutSec = 60).trim() != "blob") return null
        val size = git(at, home, null, "cat-file", "-s", obj, timeoutSec = 60).trim().toLongOrNull() ?: throw GitException("git cat-file -s gave no size")
        if (size > maxBytes) throw GitException("$path is larger than ${maxBytes / 1024} KiB")
        return git(at, home, null, "cat-file", "blob", obj, timeoutSec = 60)
    }

    override fun listWorktrees(mainDir: Path, home: Path): List<WorktreeInfo> {
        // At the runner a run has a repository of its own.
        if (trees.isolated) return emptyList()
        if (!trees.exists(mainDir.resolve(".git"))) return emptyList()
        git(mainDir, home, null, "worktree", "prune")
        val out = git(mainDir, home, null, "worktree", "list", "--porcelain")
        return out.split(Regex("\n\\s*\n")).mapNotNull { block ->
            val lines = block.lines()
            val path = lines.firstOrNull { it.startsWith("worktree ") }?.removePrefix("worktree ") ?: return@mapNotNull null
            val branch = lines.firstOrNull { it.startsWith("branch ") }?.removePrefix("branch ")?.removePrefix("refs/heads/")
            WorktreeInfo(Path.of(path), branch)
        }
    }

    override fun fetchBranch(id: AgentIdentity?, mainDir: Path, branch: String, home: Path) {
        if (localOnly || branch.isBlank() || branch.startsWith("-") || !trees.exists(mainDir.resolve(".git"))) return
        runCatching { fetchBase(id, mainDir, branch, home, timeoutSec = 60) }
            .onFailure { log.warn("git fetch of {} failed in {}: {}", branch, mainDir, it.message) }
    }

    override fun forgetBranch(mainDir: Path, branch: String, home: Path) {
        try {
            if (!trees.exists(mainDir.resolve(".git")) || branch.startsWith("-")) return
            broker?.let { b -> b.git(b.of(mainDir), "update-ref", "-d", "refs/heads/$branch", timeoutSec = 60) }
            runCatching { git(mainDir, home, null, "update-ref", "-d", "refs/remotes/origin/$branch") }
            if (gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "refs/heads/$branch").first != 0) return
            if (listWorktrees(mainDir, home).any { it.branch == branch }) {
                log.info("Keeping local branch {}: a worktree has it checked out", branch)
                return
            }
            val unique = runCatching {
                git(mainDir, home, null, "rev-list", "--count", "refs/heads/$branch", "--not", "--exclude=$branch", "--branches", "--remotes")
                    .trim().toInt()
            }.getOrDefault(1)
            if (unique > 0) {
                log.info("Keeping local branch {}: it has {} commit(s) found on no other branch", branch, unique)
                return
            }
            runCatching { git(mainDir, home, null, "branch", "-D", branch) }
                .onFailure { log.warn("Could not delete local branch {}: {}", branch, it.message) }
        } catch (e: Exception) {
            log.warn("Forgetting branch {} failed: {}", branch, e.message)
        }
    }

    /**
     * Fetches [baseBranch] and [headBranch] from GitHub (local branches in fake-GitHub mode) and returns their refs in
     * the repository that has them (the clone, or the server's own); null when there is no clone or a branch is missing.
     */
    private fun fetchPair(mainDir: Path, baseBranch: String, headBranch: String, home: Path, githubToken: String?): Triple<Path, String, String>? {
        if (!trees.exists(mainDir.resolve(".git"))) return null
        require(!baseBranch.startsWith("-") && !headBranch.startsWith("-")) { "Invalid branch name" }
        broker?.let { b ->
            val r = b.of(mainDir)
            val names = listOf(baseBranch, headBranch).distinct()
            if (!b.fetchBranches(r, githubToken, *names.toTypedArray())) throw GitException("git fetch failed: couldn't find remote ref of ${names.joinToString(" or ")}")
            return Triple(r.path, "refs/heads/$baseBranch", "refs/heads/$headBranch")
        }
        val (base, head) = if (localOnly) {
            "refs/heads/$baseBranch" to "refs/heads/$headBranch"
        } else {
            git(
                mainDir, home, null, "fetch", "--no-tags", "origin",
                "+refs/heads/$baseBranch:refs/remotes/origin/$baseBranch", "+refs/heads/$headBranch:refs/remotes/origin/$headBranch",
                token = githubToken,
            )
            "refs/remotes/origin/$baseBranch" to "refs/remotes/origin/$headBranch"
        }
        for (ref in listOf(base, head)) {
            if (gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "$ref^{commit}", timeoutSec = 60).first != 0) return null
        }
        return Triple(mainDir, base, head)
    }

    override fun compareBranches(
        mainDir: Path, baseBranch: String, headBranch: String, home: Path, githubToken: String?, dirOf: (String) -> String?,
    ): BranchComparison? {
        val (at, base, head) = fetchPair(mainDir, baseBranch, headBranch, home, githubToken) ?: return null
        return compareRefs(at, base, head, home, dirOf)
    }

    override fun compareWorktree(worktree: Path, baseRef: String, home: Path, dirOf: (String) -> String?): BranchComparison? {
        require(baseRef.isNotBlank() && !baseRef.startsWith("-")) { "Invalid ref" }
        broker?.let { b ->
            // Both sides in the server's repository, where neither history nor `origin/` is the agent's to rewrite.
            val r = b.of(worktree)
            val base = brokerRef(baseRef)
            if (b.sha(r, base) == null) return null
            val head = head(worktree, home)
            b.take(r, worktree, head)
            try { return compareRefs(r.path, base, head, home, dirOf) } finally { b.drop(r, head) }
        }
        for (ref in listOf(baseRef, "HEAD")) {
            if (gitStatus(worktree, home, null, "rev-parse", "--verify", "--quiet", "$ref^{commit}", timeoutSec = 60).first != 0) return null
        }
        return compareRefs(worktree, baseRef, "HEAD", home, dirOf)
    }

    /** The comparison of [compareBranches] between two existing refs [base] and [head] of the repository at [dir]. */
    private fun compareRefs(dir: Path, base: String, head: String, home: Path, dirOf: (String) -> String?): BranchComparison {
        val behind = git(dir, home, null, "rev-list", "--count", "$head..$base", timeoutSec = 120).trim().toIntOrNull()
            ?: throw GitException("git rev-list gave no count")
        // NUL-separated: <status> NUL <path> NUL ...
        val fields = git(dir, home, null, "diff", "--name-status", "--no-renames", "-z", "$base...$head", "--").split('\u0000')
        val changes = (0 until fields.size - 1 step 2).mapNotNull { i ->
            val path = fields[i + 1]
            if (dirOf(path) == null) return@mapNotNull null
            val status = when (fields[i].firstOrNull()) { 'A' -> 'A'; 'D' -> 'D'; else -> 'M' }
            FileChange(status, path)
        }
        val dirs = changes.mapNotNull { dirOf(it.path) }.distinct().sorted()
        if (dirs.isEmpty()) return BranchComparison(emptyList(), emptyList(), behind)
        val baseFiles = git(dir, home, null, "ls-tree", "-r", "-z", "--name-only", base, "--", *dirs.toTypedArray())
            .split('\u0000').filter { it.isNotEmpty() && dirOf(it) != null }
        return BranchComparison(baseFiles, changes, behind)
    }

    override fun mergeState(worktree: Path, startSha: String, mergedRef: String, home: Path): MergeCheck {
        require(SHA_RE.matches(startSha)) { "Invalid commit id" }
        require(mergedRef.isNotBlank() && !mergedRef.startsWith("-")) { "Invalid ref" }
        val head = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        fun ancestor(ref: String): Boolean {
            val (code, out) = gitStatus(worktree, home, null, "merge-base", "--is-ancestor", ref, "HEAD", timeoutSec = 120)
            return when (code) {
                0 -> true
                1 -> false
                else -> throw GitException("git merge-base failed: ${out.takeLast(500).trim()}")
            }
        }
        val mergeInProgress = gitStatus(worktree, home, null, "rev-parse", "-q", "--verify", "MERGE_HEAD", timeoutSec = 60).first == 0
        val unmerged = git(worktree, home, null, "ls-files", "-u", timeoutSec = 60).isNotBlank()
        val dirty = git(worktree, home, null, "status", "--porcelain", "--untracked-files=no", timeoutSec = 120).isNotBlank()
        return MergeCheck(head, ancestor(startSha), ancestor(mergedRef), mergeInProgress || unmerged || dirty)
    }

    override fun pushFastForward(id: AgentIdentity, worktree: Path, branch: String, home: Path) = pushSync(id, worktree, branch, null, home)
    override fun pushFastForwardCommit(id: AgentIdentity, worktree: Path, branch: String, sha: String, home: Path) = pushSync(id, worktree, branch, sha, home)

    private fun pushSync(id: AgentIdentity, worktree: Path, branch: String, sha: String?, home: Path) {
        require(branch.isNotBlank() && !branch.startsWith("-")) { "Invalid branch name" }
        val head = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        if (localOnly) {
            // Fake GitHub: the release branch is a local branch of the clone; move it only as a fast-forward.
            val ref = "refs/heads/$branch"
            val old = gitStatus(worktree, home, null, "rev-parse", "--verify", "--quiet", "$ref^{commit}", timeoutSec = 60)
                .let { (code, out) -> if (code == 0) out.trim() else null }
            if (old != null && gitStatus(worktree, home, null, "merge-base", "--is-ancestor", old, head, timeoutSec = 120).first != 0) {
                throw PushRejectedException("! [rejected] HEAD -> $branch (non-fast-forward)")
            }
            // Compare-and-swap: refused when the branch moved since it was read.
            val (code, out) = gitStatus(worktree, home, null, "update-ref", ref, head, old ?: "", timeoutSec = 60)
            if (code != 0) throw PushRejectedException(out.takeLast(1000).trim())
            return
        }
        pushFastForwardOnly(id, worktree, branch, sha, home)
    }

    override fun changedGitlinks(mainDir: Path, baseBranch: String, headBranch: String, home: Path, githubToken: String?): List<GitlinkChange>? {
        // Fake GitHub: local repositories have no submodule remotes.
        if (localOnly) return emptyList()
        val (at, base, head) = fetchPair(mainDir, baseBranch, headBranch, home, githubToken) ?: return null
        // NUL-separated: ":<old mode> <new mode> <old sha> <new sha> <status>" NUL <path> NUL ...
        val fields = git(at, home, null, "diff", "--raw", "--no-renames", "--no-abbrev", "-z", "$base...$head", "--").split('\u0000')
        val links = (0 until fields.size - 1 step 2).mapNotNull { i ->
            val meta = fields[i].removePrefix(":").split(' ')
            if (meta.size < 5 || meta[1] != GITLINK_MODE) null else fields[i + 1] to meta[3]
        }
        if (links.isEmpty()) return emptyList()
        val urls = submoduleUrls(at, head, home)
        val origin = broker?.url(mainDir) ?: gitStatus(mainDir, home, null, "remote", "get-url", "origin", timeoutSec = 60)
            .let { (code, out) -> if (code == 0) out.trim().takeIf { it.isNotEmpty() } else null }
        return links.map { (path, sha) ->
            val url = urls[path]?.let { u -> if (origin != null) resolveSubmoduleUrl(origin, u) else u.takeUnless { it.startsWith(".") } }
            GitlinkChange(path, sha, url)
        }
    }

    /** Submodule path to URL as `.gitmodules` in commit [ref] names them; empty when it has none. */
    private fun submoduleUrls(dir: Path, ref: String, home: Path): Map<String, String> {
        val (code, out) = gitStatus(
            dir, home, null, "config", "--blob", "$ref:.gitmodules", "--null", "--get-regexp", "^submodule\\..*\\.(path|url)$", timeoutSec = 60,
        )
        if (code != 0) return emptyMap()
        val paths = mutableMapOf<String, String>()
        val urls = mutableMapOf<String, String>()
        // NUL-terminated entries: <key> LF <value>.
        for (entry in out.split('\u0000')) {
            val key = entry.substringBefore('\n')
            if (key == entry) continue
            val name = key.removePrefix("submodule.").substringBeforeLast('.')
            when (key.substringAfterLast('.')) {
                "path" -> paths[name] = entry.substringAfter('\n')
                "url" -> urls[name] = entry.substringAfter('\n')
            }
        }
        return paths.mapNotNull { (name, path) -> urls[name]?.let { path to it } }.toMap()
    }

    override fun remoteHasCommit(url: String, sha: String, home: Path, githubToken: String?): Boolean {
        if (!SHA_RE.matches(sha)) throw GitException("Invalid commit id")
        if (url.isBlank() || url.startsWith("-")) throw GitException("Invalid submodule URL")
        broker?.let { b ->
            val address = b.normal(url)
            // The commit object alone, or with its files where the server supports no filters.
            return b.throwAway(address) { r -> b.fetch(r, githubToken, listOf("--depth=1", "--filter=tree:0", "+$sha:refs/agern/sub/$sha"), 300) }
        }
        Files.createDirectories(home)
        val tmp = Files.createTempDirectory(home, "agern-submodule-check-")
        try {
            git(tmp, home, null, "init", "-q", "--bare", timeoutSec = 60)
            git(tmp, home, null, "remote", "add", "origin", url, timeoutSec = 60)
            // A partial clone: only the commit object is fetched where the server supports filters.
            git(tmp, home, null, "config", "extensions.partialClone", "origin", timeoutSec = 60)
            git(tmp, home, null, "config", "remote.origin.promisor", "true", timeoutSec = 60)
            // As `git submodule` does: URLs from a repository may not use protocols that are only allowed for a user's own
            // commands (`file`, unless the home's git config allows it), so no other repository on this server is read.
            val (code, out) = gitStatus(
                tmp, home, null, "fetch", "-q", "--no-tags", "--depth=1", "--filter=tree:0", "origin", sha,
                timeoutSec = 300, token = githubToken, env = mapOf("GIT_PROTOCOL_FROM_USER" to "0"), recorded = false,
            )
            if (code == 0) return true
            if (MISSING_COMMIT_RE.containsMatchIn(out)) return false
            throw GitException("git fetch failed: ${out.takeLast(500).trim()}")
        } finally {
            trees.delete(tmp)
        }
    }

    override fun unpushedSubmodules(dir: Path, home: Path): List<UnpushedSubmodule> = try {
        if (localOnly || !trees.isRegularFile(dir.resolve(".gitmodules"))) emptyList()
        else git(dir, home, null, "submodule", "status", "--recursive", timeoutSec = 120).lines().mapNotNull { line ->
            // "<flag><sha> <path>[ (<describe>)]"; flag `-`: not initialised.
            if (line.length < 2 || line[0] == '-') return@mapNotNull null
            val rest = line.substring(1).trim()
            val path = rest.substringAfter(' ', "").let { if (it.endsWith(")") && " (" in it) it.substringBeforeLast(" (") else it }
            if (path.isEmpty()) return@mapNotNull null
            val sub = dir.resolve(path)
            val (code, out) = gitStatus(sub, home, null, "rev-list", "--count", "HEAD", "--branches", "--not", "--remotes", timeoutSec = 60)
            val n = if (code == 0) out.trim().toIntOrNull() ?: 0 else 0
            if (n == 0) null else UnpushedSubmodule(path, git(sub, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim(), n)
        }
    } catch (e: Exception) {
        log.warn("Listing the unpushed submodule commits of {} failed: {}", dir, e.message)
        emptyList()
    }

    override fun bundleSubmodule(dir: Path, sub: String, file: Path, home: Path) {
        Files.createDirectories(file.parent)
        val (code, err) = trees.gitToFile(dir.resolve(sub), listOf("bundle", "create", "-q", "-", "HEAD", "--branches", "--not", "--remotes"), gitEnv(home, null, null), file, 300)
        if (code != 0) { Files.deleteIfExists(file); throw GitException("git bundle failed: ${err.takeLast(1000).trim()}") }
    }

    override fun mergeBase(id: AgentIdentity, worktree: Path, baseBranch: String, home: Path): BaseMerge {
        require(baseBranch.isNotBlank() && !baseBranch.startsWith("-")) { "Invalid branch name" }
        if (git(worktree, home, null, "status", "--porcelain", "--untracked-files=no", timeoutSec = 120).isNotBlank()) {
            throw GitException("the run's worktree has uncommitted changes")
        }
        val ref = if (localOnly) "refs/heads/$baseBranch" else {
            fetchBase(id, worktree, baseBranch, home)
            "refs/remotes/origin/$baseBranch"
        }
        val targetSha = resolveCommit(worktree, ref, home)
        val before = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        val count = git(worktree, home, null, "rev-list", "--count", "HEAD..$targetSha", timeoutSec = 120).trim().toIntOrNull() ?: 0
        if (count == 0) return BaseMerge(UPDATE_UP_TO_DATE, targetSha, before, before, 0, emptyList(), emptyList())
        val incoming = git(worktree, home, null, "log", "--first-parent", "-n", "50", "--format=%s", "HEAD..$targetSha", timeoutSec = 120)
            .lines().filter { it.isNotBlank() }
        // A real merge (no rebase, no reset): the later push is a fast-forward of the remote branch. Hooks are off.
        val (code, out) = gitStatus(worktree, home, id, "-c", "core.hooksPath=/dev/null", "merge", "--no-edit", targetSha)
        if (code == 0) {
            val head = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
            return BaseMerge(UPDATE_MERGED, targetSha, before, head, count, incoming, emptyList())
        }
        val conflicts = unmergedPaths(worktree, home)
        if (conflicts.isEmpty()) {
            gitStatus(worktree, home, null, "merge", "--abort", timeoutSec = 60)
            throw GitException("git merge failed: ${out.takeLast(1000).trim()}")
        }
        return BaseMerge(UPDATE_CONFLICT, targetSha, before, before, count, incoming, conflicts)
    }

    private fun unmergedPaths(worktree: Path, home: Path): List<String> =
        git(worktree, home, null, "diff", "--name-only", "--diff-filter=U", "-z", timeoutSec = 120).split('\u0000').filter { it.isNotEmpty() }.distinct()

    override fun mergeState(worktree: Path, targetSha: String, home: Path): MergeState {
        require(!targetSha.startsWith("-")) { "Invalid commit" }
        val merging = gitStatus(worktree, home, null, "rev-parse", "-q", "--verify", "MERGE_HEAD", timeoutSec = 60).first == 0
        val unmerged = unmergedPaths(worktree, home)
        val dirty = git(worktree, home, null, "status", "--porcelain", "--untracked-files=no", timeoutSec = 120).isNotBlank()
        val contains = gitStatus(worktree, home, null, "merge-base", "--is-ancestor", targetSha, "HEAD", timeoutSec = 60).first == 0
        val head = git(worktree, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        return MergeState(merging, unmerged, dirty, contains, head)
    }

    override fun restore(worktree: Path, sha: String, home: Path) {
        try {
            if (sha.isBlank() || sha.startsWith("-")) return
            if (gitStatus(worktree, home, null, "rev-parse", "-q", "--verify", "MERGE_HEAD", timeoutSec = 60).first == 0) {
                gitStatus(worktree, home, null, "merge", "--abort", timeoutSec = 60)
            }
            val (code, out) = gitStatus(worktree, home, null, "reset", "-q", "--hard", sha, timeoutSec = 120)
            if (code != 0) log.warn("Resetting {} to {} failed: {}", worktree, sha, out.takeLast(300).trim())
        } catch (e: Exception) {
            log.warn("Restoring {} to {} failed: {}", worktree, sha, e.message)
        }
    }

    override fun newBlobs(worktree: Path, baseRef: String, home: Path): List<NewBlob> = newBlobsOf(worktree, head(worktree, home), baseRef, home)

    override fun newBlobsOf(worktree: Path, sha: String, baseRef: String, home: Path): List<NewBlob> {
        require(baseRef.isNotBlank() && !baseRef.startsWith("-")) { "Invalid ref" }
        val b = broker ?: return listBlobs(worktree, listOf(sha, "--not", baseRef, "--remotes=origin"), home)
        val r = b.of(worktree)
        // In the server's repository, from the very objects a push would send. The ref stays for that push.
        b.take(r, worktree, sha)
        return listBlobs(r.path, listOf(sha, "--not", brokerRef(baseRef), "--branches"), home)
    }

    private fun listBlobs(worktree: Path, revs: List<String>, home: Path): List<NewBlob> {
        val listed = git(worktree, home, null, "rev-list", "--objects", *revs.toTypedArray(), timeoutSec = 600)
        val paths = LinkedHashMap<String, String>()
        for (line in listed.lineSequence()) {
            val sha = line.substringBefore(' ').trim()
            if (!SHA_RE.matches(sha)) continue
            paths.putIfAbsent(sha, if (' ' in line) line.substringAfter(' ') else "")
        }
        if (paths.isEmpty()) return emptyList()
        val out = gitWithInput(worktree, home, paths.keys.joinToString("\n", postfix = "\n"),
            "cat-file", "--batch-check=%(objectname) %(objecttype) %(objectsize)")
        return out.lineSequence().mapNotNull { line ->
            val parts = line.trim().split(' ')
            if (parts.size != 3 || parts[1] != "blob") return@mapNotNull null
            val size = parts[2].toLongOrNull() ?: return@mapNotNull null
            NewBlob(parts[0], size, paths[parts[0]].orEmpty())
        }.toList()
    }

    override fun blobId(worktree: Path, file: Path, home: Path): String {
        if (trees.isolated) {
            // [file] is the server's own (a project file), so the server hashes it: git's id of a blob.
            val md = java.security.MessageDigest.getInstance("SHA-1")
            md.update("blob ${Files.size(file)}\u0000".toByteArray())
            java.security.DigestInputStream(Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS), md).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
        val out = git(worktree, home, null, "hash-object", "--no-filters", "--", file.toAbsolutePath().toString(), timeoutSec = 600).trim()
        require(SHA_RE.matches(out)) { "Unexpected output of git hash-object" }
        return out
    }

    /** Runs a local git command with [input] on its standard input (written while the output is read); throws on failure. */
    private fun gitWithInput(cwd: Path, home: Path, input: String, vararg args: String, timeoutSec: Long = 600): String {
        val (code, out) = trees.git(cwd, args.toList(), mapOf("HOME" to home.toString(), "LANG" to "en_US.UTF-8", "GIT_TERMINAL_PROMPT" to "0"), input, timeoutSec)
        if (code == null) throw GitException("git ${args.firstOrNull()} timed out")
        if (code != 0) throw GitException("git ${args.take(2).joinToString(" ")} failed: ${out.takeLast(1000).trim()}")
        return out
    }

    override fun commitSubjects(worktree: Path, from: String, home: Path, max: Int): List<String> {
        require(!from.startsWith("-")) { "Invalid commit" }
        return git(worktree, home, null, "log", "--first-parent", "-n", max.toString(), "--format=%h %s", "$from..HEAD", timeoutSec = 120)
            .lines().filter { it.isNotBlank() }.reversed()
    }

    override fun landSquash(mainDir: Path, target: String, branch: String, title: String, home: Path): Boolean {
        if (!localOnly || trees.isolated) return false
        require(target.isNotBlank() && !target.startsWith("-") && branch.isNotBlank() && !branch.startsWith("-")) { "Invalid branch name" }
        if (!trees.exists(mainDir.resolve(".git"))) return false
        val targetRef = "refs/heads/$target"
        fun sha(ref: String) = gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "$ref^{commit}", timeoutSec = 60)
            .let { (code, out) -> if (code == 0) out.trim() else null }
        val old = sha(targetRef) ?: return false.also { log.info("Landing {}: branch {} not found", branch, target) }
        sha("refs/heads/$branch") ?: return false.also { log.info("Landing {}: the branch is gone", branch) }
        val checkedOut = gitStatus(mainDir, home, null, "symbolic-ref", "--quiet", "HEAD", timeoutSec = 60)
            .let { (code, out) -> code == 0 && out.trim() == targetRef }
        if (checkedOut && git(mainDir, home, null, "status", "--porcelain", "--untracked-files=no", timeoutSec = 120).isNotBlank()) {
            log.info("Not landing {} on {}: its checkout in {} has uncommitted changes", branch, target, mainDir)
            return false
        }
        val tmp = Files.createTempDirectory("agern-land-")
        val wt = tmp.resolve("wt")
        try {
            git(mainDir, home, null, "worktree", "add", "-q", "--detach", wt.toString(), old)
            val (code, out) = gitStatus(wt, home, null, "-c", "core.hooksPath=/dev/null", "merge", "--squash", "--quiet", "refs/heads/$branch", timeoutSec = 120)
            if (code != 0) {
                log.info("Not landing {} on {}: the squash merge failed: {}", branch, target, out.takeLast(300).trim())
                return false
            }
            if (gitStatus(wt, home, null, "diff", "--cached", "--quiet", timeoutSec = 60).first == 0) return false
            git(wt, home, null, "-c", "core.hooksPath=/dev/null", "commit", "-q", "--no-verify", "-m", title, timeoutSec = 120)
            val new = git(wt, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
            if (checkedOut) {
                // A fast-forward of the clean checkout: its working tree ends at the new commit.
                git(mainDir, home, null, "-c", "core.hooksPath=/dev/null", "merge", "--ff-only", "--quiet", new, timeoutSec = 120)
            } else {
                // Compare-and-swap: refused when the branch moved meanwhile.
                git(mainDir, home, null, "update-ref", targetRef, new, old, timeoutSec = 60)
            }
            return true
        } catch (e: Exception) {
            log.warn("Landing {} on {} failed: {}", branch, target, e.message)
            return false
        } finally {
            gitStatus(mainDir, home, null, "worktree", "remove", "--force", "--force", wt.toString(), timeoutSec = 60)
            tmp.toFile().deleteRecursively()
            gitStatus(mainDir, home, null, "worktree", "prune", timeoutSec = 60)
        }
    }

    override fun syncCheckout(
        id: AgentIdentity?, mainDir: Path, defaultBranch: String, home: Path, fetch: Boolean, switchFrom: String?,
    ): CheckoutState? {
        require(defaultBranch.isNotBlank() && !defaultBranch.startsWith("-")) { "Invalid branch name" }
        require(switchFrom == null || (switchFrom.isNotBlank() && !switchFrom.startsWith("-"))) { "Invalid branch name" }
        if (!trees.exists(mainDir.resolve(".git"))) return null
        var branch = gitStatus(mainDir, home, null, "symbolic-ref", "--quiet", "--short", "HEAD", timeoutSec = 60)
            .let { (code, out) -> if (code == 0) out.trim().takeIf { it.isNotEmpty() } else null }
        var head = git(mainDir, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        // Fake GitHub: there is no remote to follow.
        if (localOnly) return CheckoutState(branch, defaultBranch, head, 0, 0, "current", null, null)

        val remote = "refs/remotes/origin/$defaultBranch"
        if (fetch) {
            runCatching { fetchBase(id, mainDir, defaultBranch, home, timeoutSec = 30) }
                .onFailure { log.warn("git fetch of {} failed in {}: {}", defaultBranch, mainDir, it.message) }
        }
        if (gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "$remote^{commit}", timeoutSec = 60).first != 0) return null
        val headBefore = head
        val switchedFrom = branch?.takeIf { switchFrom != null && it != defaultBranch && switchToFollowed(id, mainDir, it, defaultBranch, switchFrom, home) }
        if (switchedFrom != null) {
            branch = defaultBranch
            head = git(mainDir, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        } else if (branch == defaultBranch) {
            rememberFollowed(mainDir, defaultBranch, home)
        }
        val counts = git(mainDir, home, null, "rev-list", "--left-right", "--count", "HEAD...$remote", timeoutSec = 60)
            .trim().split(Regex("\\s+"))
        val ahead = counts.getOrNull(0)?.toIntOrNull() ?: throw GitException("git rev-list gave no counts")
        val behind = counts.getOrNull(1)?.toIntOrNull() ?: throw GitException("git rev-list gave no counts")
        if (behind == 0) {
            // A switch alone changed the files: reported like an update, from the HEAD before the switch.
            return if (switchedFrom != null) CheckoutState(branch, defaultBranch, head, 0, ahead, "updated", null, headBefore, switchedFrom = switchedFrom)
            else CheckoutState(branch, defaultBranch, head, 0, ahead, "current", null, null)
        }
        return fastForward(id, mainDir, branch, defaultBranch, remote, head, headBefore, behind, ahead, switchedFrom, home)
    }

    /**
     * The checkout at [mainDir] is on [cur], not on [base]: switches it to [base] when [cur] is the branch Agern followed
     * last (git config `agern.followed-branch`, else [defaultBranch]) and nothing of the user's can be lost (a clean tree,
     * no commits beyond `origin/<cur>`). Hooks are off. True when it switched; a failure is logged and leaves it as it was.
     */
    private fun switchToFollowed(id: AgentIdentity?, mainDir: Path, cur: String, base: String, defaultBranch: String, home: Path): Boolean {
        val followed = gitStatus(mainDir, home, null, "config", "--get", FOLLOWED_KEY, timeoutSec = 60)
            .let { (code, out) -> if (code == 0) out.trim().takeIf { it.isNotEmpty() } else null } ?: defaultBranch
        if (cur != followed) return false
        if (git(mainDir, home, null, "status", "--porcelain", timeoutSec = 60).isNotBlank()) return false
        val curRemote = "refs/remotes/origin/$cur"
        if (gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "$curRemote^{commit}", timeoutSec = 60).first != 0) return false
        val unpushed = git(mainDir, home, null, "rev-list", "--count", "$curRemote..HEAD", timeoutSec = 60).trim().toIntOrNull() ?: return false
        if (unpushed > 0) return false
        val hasLocal = gitStatus(mainDir, home, null, "rev-parse", "--verify", "--quiet", "refs/heads/$base", timeoutSec = 60).first == 0
        val args = if (hasLocal) listOf("checkout", "--quiet", base) else listOf("checkout", "--quiet", "-b", base, "--track", "origin/$base")
        val (code, out) = gitStatus(mainDir, home, null, "-c", "core.hooksPath=/dev/null", *args.toTypedArray(), timeoutSec = 60)
        if (code != 0) {
            log.warn("Switching {} from {} to {} failed: {}", mainDir, cur, base, out.takeLast(500).trim())
            return false
        }
        log.info("Switched {} from {} to {}, the branch it follows", mainDir, cur, base)
        updateSubmodules(id, mainDir, home)?.let { log.warn("Submodules of {} could not be updated: {}", mainDir, it) }
        rememberFollowed(mainDir, base, home)
        return true
    }

    /** Records [branch] as the branch the checkout at [mainDir] follows (git config `agern.followed-branch`). Never throws. */
    private fun rememberFollowed(mainDir: Path, branch: String, home: Path) {
        val now = gitStatus(mainDir, home, null, "config", "--get", FOLLOWED_KEY, timeoutSec = 60)
            .let { (code, out) -> if (code == 0) out.trim() else null }
        if (now == branch) return
        val (code, out) = gitStatus(mainDir, home, null, "config", FOLLOWED_KEY, branch, timeoutSec = 60)
        if (code != 0) log.warn("Recording the followed branch of {} failed: {}", mainDir, out.takeLast(300).trim())
    }

    /** The fast-forward part of [syncCheckout]: [behind] > 0. */
    private fun fastForward(
        id: AgentIdentity?, mainDir: Path, branch: String?, defaultBranch: String, remote: String, head: String, headBefore: String,
        behind: Int, ahead: Int, switchedFrom: String?, home: Path,
    ): CheckoutState {

        val dirty = git(mainDir, home, null, "status", "--porcelain", timeoutSec = 60).isNotBlank()
        val reason = when {
            branch != defaultBranch -> "other_branch"
            dirty -> "local_changes"
            ahead > 0 -> "local_commits"
            else -> null
        }
        if (reason != null) return CheckoutState(branch, defaultBranch, head, behind, ahead, "behind", reason, null, switchedFrom = switchedFrom)

        // The only command of the sync that changes the working tree, the index or a local ref; hooks are off.
        val (code, out) = gitStatus(
            mainDir, home, null, "-c", "core.hooksPath=/dev/null", "merge", "--ff-only", "--quiet", remote, timeoutSec = 60,
        )
        if (code != 0) {
            log.warn("Fast-forwarding {} in {} failed: {}", defaultBranch, mainDir, out.takeLast(500).trim())
            return CheckoutState(branch, defaultBranch, head, behind, ahead, "behind", "update_failed", null, switchedFrom = switchedFrom)
        }
        val newHead = git(mainDir, home, null, "rev-parse", "HEAD", timeoutSec = 60).trim()
        updateSubmodules(id, mainDir, home)?.let { log.warn("Submodules of {} could not be updated: {}", mainDir, it) }
        return CheckoutState(branch, defaultBranch, newHead, 0, 0, "updated", null, headBefore, newCommits = behind, switchedFrom = switchedFrom)
    }

    /** [worktree]'s path from its last `runs/<uuid>` segments on; its last two segments when there are none. */
    private fun runSuffix(worktree: Path): Path {
        val names = (0 until worktree.nameCount).map { worktree.getName(it).toString() }
        val i = names.indices.lastOrNull { k ->
            names[k] == "runs" && k + 1 < names.size && runCatching { java.util.UUID.fromString(names[k + 1]) }.isSuccess
        } ?: (names.size - 2).coerceAtLeast(0)
        return Path.of(names[i], *names.drop(i + 1).toTypedArray())
    }

    override fun removeWorktree(mainDir: Path, worktree: Path, home: Path, keepUnpushed: Boolean) {
        if (trees.isolated) return removeTree(mainDir, worktree, home, keepUnpushed)
        try {
            // Match by the path from the `runs` segment on (`runs/<runId>`, or `runs/<runId>/<member directory>` in a
            // workspace member's clone): git may report the path with symlinks resolved.
            val suffix = runSuffix(worktree)
            val entry = runCatching { listWorktrees(mainDir, home) }.getOrDefault(emptyList())
                .firstOrNull { it.path.endsWith(suffix) }
            if (entry != null) {
                runCatching { git(mainDir, home, null, "worktree", "remove", "--force", "--force", entry.path.toString()) }
                    .onFailure { log.warn("Could not remove worktree {}: {}", worktree, it.message) }
            }
            // A directory git does not know (any more), or could not remove, goes too.
            trees.delete(worktree)
            if (trees.exists(mainDir.resolve(".git"))) runCatching { git(mainDir, home, null, "worktree", "prune") }
            val branch = entry?.branch ?: return
            if (keepUnpushed) {
                val unique = runCatching {
                    git(mainDir, home, null, "rev-list", "--count", "refs/heads/$branch", "--not", "--exclude=$branch", "--branches", "--remotes")
                        .trim().toInt()
                }.getOrDefault(1)
                if (unique > 0) {
                    log.info("Keeping local branch {}: it has {} commit(s) found on no other branch", branch, unique)
                    return
                }
            }
            runCatching { git(mainDir, home, null, "branch", "-D", branch) }
                .onFailure { log.warn("Could not delete local branch {}: {}", branch, it.message) }
        } catch (e: Exception) {
            log.warn("Cleaning up worktree {} failed: {}", worktree, e.message)
        }
    }

    /**
     * [removeWorktree] at the runner. Commits that are on no remote branch go back to the owner's clone as the same local
     * branch first; if that fails the tree stays, so nothing is lost.
     */
    private fun removeTree(mainDir: Path, worktree: Path, home: Path, keepUnpushed: Boolean) {
        try {
            if (!trees.exists(worktree)) return
            val branch = if (!trees.exists(worktree.resolve(".git"))) null
            else gitStatus(worktree, home, null, "symbolic-ref", "--quiet", "--short", "HEAD", timeoutSec = 60).let { (c, o) -> o.trim().takeIf { c == 0 && it.isNotEmpty() } }
            if (keepUnpushed && branch != null) {
                val base = if (localOnly) listOf("--exclude=$branch", "--branches") else listOf("--remotes")
                val (code, out) = gitStatus(worktree, home, null, "rev-list", "--count", "HEAD", "--not", *base.toTypedArray(), timeoutSec = 120)
                if (code != 0 || out.trim() != "0") {
                    log.info("Keeping local branch {}: it has commits found on no other branch", branch)
                    trees.transfer(worktree, mainDir, branch)
                }
            }
            trees.delete(worktree)
            broker?.origins?.forget(worktree)
        } catch (e: Exception) {
            log.warn("Cleaning up work tree {} failed: {}", worktree, e.message)
        }
    }
}
