package dk.egernet.factory.agent

import dk.egernet.factory.Config
import dk.egernet.factory.AppJson
import dk.egernet.factory.git.CheckoutState
import dk.egernet.factory.git.GitException
import dk.egernet.factory.git.GitOps
import dk.egernet.factory.git.HostWorkTrees
import dk.egernet.factory.git.WorkTrees
import dk.egernet.factory.github.GitHub
import dk.egernet.factory.workspace.WorkspaceDefinitions
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

val REPO_NAME_RE = Regex("^[A-Za-z0-9._-]{1,100}$")

fun requireSafeSegment(s: String, what: String): String {
    require(REPO_NAME_RE.matches(s) && s != "." && s != "..") { "Invalid $what" }
    return s
}

/**
 * A workspace member to check out: its validated [directory], [repository] and effective [baseBranch]. [submodule]: the
 * member is a git submodule of the workspace repository at [directory] (docs/ARCHITECTURE.md §5 "Workspace projects").
 */
data class MemberCheckout(val directory: String, val repository: String, val baseBranch: String, val submodule: Boolean = false)

/** A member left out of a checkout, and why (for the agents and the logs). */
data class LeftOut(val directory: String, val repository: String, val reason: String)

/** What [Workspaces.ensureWorkspace] cloned (or found) and what it left out. */
data class WorkspaceCheckout(val checkedOut: List<MemberCheckout>, val leftOut: List<LeftOut>)

/**
 * A workspace run's checkout ([Workspaces.prepareRunCheckout]): [root] is the agents' working directory, [worktree]
 * the target member's worktree on the run branch, created from [baseRef]. [members]: every member checked out for
 * the run (the target first); [submoduleErrors]: (directory or repository, git's output) per failed submodule update.
 */
data class RunCheckout(
    val root: Path, val worktree: Path, val baseRef: String, val members: List<MemberCheckout>, val leftOut: List<LeftOut>,
    val submoduleErrors: List<Pair<String, String>>,
)

/**
 * Commits of a run's submodule that existed nowhere else, saved when the run's checkout was removed
 * ([Workspaces.removeRunCheckout]): the submodule at [path] (relative to the run's checkout root) had [commits] such
 * commits up to [head]; they are in the git bundle [file].
 */
data class SubmoduleBundle(val path: String, val head: String, val commits: Int, val file: Path)

/**
 * One entry of `members.json`: a member directory Agern has cloned into the workspace clone, or ([submodule]) a
 * submodule checkout of the workspace clone that Agern uses as a member's clone. Either is the clone run worktrees of
 * that member are added to and removed from.
 */
@Serializable
data class ClonedMember(val directory: String, val repository: String, val submodule: Boolean = false) {
    fun sameAs(m: MemberCheckout) = directory == m.directory && repository == m.repository && submodule == m.submodule
}

/**
 * Layout under FACTORY_DATA_DIR: homes/<user>, workspaces/<user>/<repo>/{main,runs/<runId>}. A workspace project adds
 * `main/<member directory>` (member clones), `members.json` and `runs/<runId>/<member directory>` (member worktrees);
 * docs/ARCHITECTURE.md §5 "Workspace projects".
 */
class Workspaces(
    private val cfg: Config, val git: GitOps, private val github: GitHub,
    /** The only way to what is below [root]: agents write there. */
    val trees: WorkTrees = HostWorkTrees(cfg.agentPath),
) {
    private val log = LoggerFactory.getLogger(Workspaces::class.java)
    private val locks = ConcurrentHashMap<String, Any>()
    /** When each clone (`<user>/<repo>`) was last fetched by [ensureMain] or [syncMain], in epoch milliseconds. */
    private val lastFetch = ConcurrentHashMap<String, Long>()

    /** [syncMain] fetches only when the clone was not fetched within this interval (tests set 0). */
    @Volatile var mainFetchMinIntervalMs = 30_000L

    /** `workspaces/` in the data directory, or, at the runner, where containers see the trees ([dk.egernet.factory.runner.WorkPaths]). */
    val root: Path = if (trees.isolated) dk.egernet.factory.runner.WorkPaths.ROOT else cfg.dataDir.resolve("workspaces")

    /** The tree of review session [sessionId] (isolated work trees only). */
    fun reviewDir(username: String, repo: String, sessionId: UUID): Path = repoDir(username, repo).resolve("reviews").resolve(sessionId.toString())

    fun home(username: String): Path = cfg.dataDir.resolve("homes").resolve(requireSafeSegment(username, "username"))
    fun repoDir(username: String, repo: String): Path =
        root.resolve(requireSafeSegment(username, "username")).resolve(requireSafeSegment(repo, "repository"))
    /** The server's own records of a clone: always in its data directory. */
    private fun recordsDir(username: String, repo: String): Path =
        cfg.dataDir.resolve("workspaces").resolve(requireSafeSegment(username, "username")).resolve(requireSafeSegment(repo, "repository"))
    /** The trees at the runner for [repo], as from and to when it is renamed to [archived]; none when trees are on this host. */
    fun treesOf(repo: String, archived: String): List<Pair<Path, Path>> =
        (trees as? dk.egernet.factory.runner.RunnerWorkTrees)?.ofRepo(repo, requireSafeSegment(archived, "repository")).orEmpty()

    /** Every user's directory for [repo] on this host (with isolated trees: the server's records), also those of accounts that are closed. */
    fun dirsOf(repo: String): List<Path> {
        requireSafeSegment(repo, "repository")
        val root = cfg.dataDir.resolve("workspaces")
        if (!Files.isDirectory(root)) return emptyList()
        return Files.list(root).use { users -> users.map { it.resolve(repo) }.filter { Files.isDirectory(it) }.toList() }
    }
    fun mainDir(username: String, repo: String): Path = repoDir(username, repo).resolve("main")
    fun runDir(username: String, repo: String, runId: UUID): Path = repoDir(username, repo).resolve("runs").resolve(runId.toString())
    /** Where unpushed submodule commits of run [runId] are saved when its checkout is removed ([removeRunCheckout]). */
    fun bundleDir(username: String, repo: String, runId: UUID): Path = recordsDir(username, repo).resolve("bundles").resolve(runId.toString())

    /**
     * The owner's clone used by chat (and as the base of run worktrees). A fresh clone is checked out on [branch] (the
     * project's base branch; null = the default branch); when that fails, it is cloned once more without one. Blocking.
     */
    fun ensureMain(id: AgentIdentity, repo: String, branch: String? = null): Path {
        val dir = mainDir(id.username, repo)
        synchronized(locks.computeIfAbsent("${id.username}/$repo") { Any() }) {
            Files.createDirectories(home(id.username))
            val url = github.cloneUrl(cfg.githubOrg, repo)
            try {
                git.ensureClone(id, url, dir, home(id.username), branch)
            } catch (e: dk.egernet.factory.git.GitException) {
                if (branch == null) throw e
                log.warn("Cloning {} on branch {} failed, cloning its default branch instead: {}", repo, branch, e.message)
                git.ensureClone(id, url, dir, home(id.username))
            }
            lastFetch["${id.username}/$repo"] = System.currentTimeMillis()
        }
        return dir
    }

    /**
     * [GitOps.syncCheckout] of the owner's main clone of [repo] under the clone's lock: fast-forwards it to
     * `origin/<baseBranch>` (the project's base branch) when safe, switching it there first from the branch it followed
     * before (else [defaultBranch]) when nothing of the user's can be lost (docs/ARCHITECTURE.md §5 "Workspaces").
     * Fetches unless the clone was fetched within [mainFetchMinIntervalMs]. Blocking.
     */
    fun syncMain(id: AgentIdentity, repo: String, baseBranch: String, defaultBranch: String): CheckoutState? = withRepoLock(id.username, repo) {
        val key = "${id.username}/$repo"
        val now = System.currentTimeMillis()
        val fetch = now - (lastFetch[key] ?: 0L) >= mainFetchMinIntervalMs
        if (fetch) lastFetch[key] = now
        git.syncCheckout(id, mainDir(id.username, repo), baseBranch, home(id.username), fetch, switchFrom = defaultBranch)
    }

    // ------------------------------------------------------------ workspace members

    /**
     * [base]/[directory] for a member directory, which must be valid ([WorkspaceDefinitions.validDirectory]) and stay
     * inside [base] after normalisation.
     */
    fun memberPath(base: Path, directory: String): Path {
        require(WorkspaceDefinitions.validDirectory(directory)) { "Invalid member directory" }
        val b = base.normalize()
        val p = b.resolve(directory).normalize()
        require(p.startsWith(b) && p != b) { "Invalid member directory" }
        return p
    }

    /** Whether [target] is reached from [base] without a symbolic link. Blocking. */
    fun plainPath(base: Path, target: Path): Boolean = noSymlinks(base, target)

    /** No existing path component from [base] (exclusive) to [target] is a symbolic link the repository could have planted. */
    private fun noSymlinks(base: Path, target: Path): Boolean {
        var p: Path? = target
        while (p != null && p != base && p.startsWith(base)) {
            // Anything that is there and is no directory blocks the way, a link too; the target itself may be a file.
            if (trees.isolated) { if (trees.stat(p)?.let { !it.isDirectory && !it.isFile } == true) return false } else if (Files.isSymbolicLink(p)) return false
            p = p.parent
        }
        return true
    }

    private fun membersFile(username: String, repo: String): Path = recordsDir(username, repo).resolve("members.json")
    private val membersSer = ListSerializer(ClonedMember.serializer())

    /** The member directories Agern has cloned for [username]'s workspace [repo], re-validated (invalid entries are dropped). */
    fun clonedMembers(username: String, repo: String): List<ClonedMember> {
        val f = membersFile(username, repo)
        if (!Files.isRegularFile(f)) return emptyList()
        return runCatching { AppJson.decodeFromString(membersSer, Files.readString(f)) }
            .onFailure { log.warn("Ignoring unreadable {}: {}", f, it.message) }.getOrDefault(emptyList())
            .filter { WorkspaceDefinitions.validDirectory(it.directory) && REPO_NAME_RE.matches(it.repository) && it.repository !in setOf(".", "..") }
    }

    private fun recordMember(username: String, repo: String, m: ClonedMember) {
        val current = clonedMembers(username, repo)
        if (m in current) return
        Files.createDirectories(membersFile(username, repo).parent)
        val list = current.filter { it.directory != m.directory } + m
        Files.writeString(membersFile(username, repo), AppJson.encodeToString(membersSer, list))
    }

    private fun forgetMember(username: String, repo: String, m: ClonedMember) {
        val current = clonedMembers(username, repo)
        if (m !in current) return
        Files.writeString(membersFile(username, repo), AppJson.encodeToString(membersSer, current - m))
    }

    /**
     * The repositories of every member clone in [username]'s workspace clone of [repo] (from `members.json`, whose
     * directory exists), whatever the current definition says: what an agent working in `main/` can read. A chat
     * records them all on its session (docs/ARCHITECTURE.md §4 "Visibility"). Blocking; under the clone's lock.
     */
    fun clonesOnDisk(username: String, repo: String): List<String> = withRepoLock(username, repo) {
        val main = mainDir(username, repo)
        clonedMembers(username, repo)
            .filter { m -> runCatching { memberPath(main, m.directory) }.getOrNull()?.let { trees.exists(it) } == true }
            .map { it.repository }.distinct()
    }

    /** Adds `/<directory>/` to the workspace clone's `info/exclude` (once), so git never reports a member as a local change. */
    private fun exclude(main: Path, directory: String) {
        val gitDir = main.resolve(".git")
        if (!trees.isDirectory(gitDir)) return
        val f = gitDir.resolve("info").resolve("exclude")
        val line = "/$directory/"
        val old = if (trees.isRegularFile(f)) String(trees.read(f, 1L shl 20)) else ""
        if (line in old.lines().map { it.trim() }) return
        trees.append(f, (if (old.isEmpty() || old.endsWith("\n")) "" else "\n") + line + "\n")
    }

    /**
     * The clone of member [m] in [username]'s workspace [repo] when Agern has cloned it there (or, for a submodule
     * member, uses the submodule checkout there), else null.
     */
    private fun memberClone(username: String, repo: String, m: MemberCheckout): Path? {
        val dir = memberPath(mainDir(username, repo), m.directory)
        return dir.takeIf { clonedMembers(username, repo).any { c -> c.sameAs(m) } && trees.isDirectory(it) }
    }

    /** Whether [dir] is the top of a git checkout: a `.git` directory (a clone) or file (a submodule or worktree). */
    private fun isCheckout(dir: Path): Boolean = trees.exists(dir.resolve(".git"))

    /** An empty directory, as git leaves a submodule that is not checked out. */
    private fun isEmptyDir(dir: Path): Boolean =
        trees.isDirectory(dir) && trees.list(dir).isEmpty()

    /**
     * Makes the submodule checkout at `main/<directory>` member [m]'s clone: initialised with
     * `git submodule update --init` when it is not checked out yet (in fake-GitHub mode, where local repositories have no
     * submodules, a local repository stands in for it). Returns why it cannot be used, or null. Under the clone's lock.
     */
    private fun ensureSubmoduleClone(id: AgentIdentity, repo: String, main: Path, dir: Path, m: MemberCheckout): String? {
        if (trees.exists(dir) && !trees.isDirectory(dir)) {
            return "the directory is occupied: it is not a submodule checkout of ${m.repository}"
        }
        if (!isCheckout(dir) && memberClone(id.username, repo, m) == null) {
            val err = git.updateSubmodules(id, main, home(id.username), only = listOf(m.directory))
            if (!isCheckout(dir)) {
                // Fake GitHub: the workspace clone is a local repository without submodules; a local one stands in.
                if (!github.isFake || trees.isRegularFile(main.resolve(".gitmodules"))) {
                    return "the submodule could not be fetched" + (err?.let { ": ${it.trim().takeLast(300)}" } ?: "")
                }
                if (trees.exists(dir) && !isEmptyDir(dir)) return "the directory is occupied: it is not a submodule checkout of ${m.repository}"
                try {
                    git.ensureClone(id, github.cloneUrl(cfg.githubOrg, m.repository), dir, home(id.username), m.baseBranch)
                } catch (e: Exception) {
                    return "it could not be checked out: ${e.message?.take(300)}"
                }
            }
        }
        // Runs of the member are made from it, so the server notes whose clone it is.
        git.setOrigin(dir, github.cloneUrl(cfg.githubOrg, m.repository), m.baseBranch)
        recordMember(id.username, repo, ClonedMember(m.directory, m.repository, submodule = true))
        return null
    }

    /**
     * Ensures a clone of every member in [members] (those the owner's token can read) at `main/<directory>` of the
     * workspace clone of [repo] ([ensureMain] first), on its base branch when freshly cloned; existing clones are left
     * as they are (syncs and run worktrees fetch). A member whose directory is occupied (exists and is not Agern's
     * clone of that repository) or whose clone fails is left out. Blocking; under the clone's lock.
     */
    fun ensureWorkspace(id: AgentIdentity, repo: String, members: List<MemberCheckout>): WorkspaceCheckout {
        val main = mainDir(id.username, repo)
        return withRepoLock(id.username, repo) {
            val home = home(id.username)
            val ok = mutableListOf<MemberCheckout>()
            val left = mutableListOf<LeftOut>()
            for (m in members) {
                val dir = memberPath(main, m.directory)
                val ours = memberClone(id.username, repo, m) != null
                when {
                    !noSymlinks(main, dir) ->
                        left += LeftOut(m.directory, m.repository, "a symbolic link in the workspace repository is in the way")
                    m.submodule -> when (val why = ensureSubmoduleClone(id, repo, main, dir, m)) {
                        null -> ok += m
                        else -> left += LeftOut(m.directory, m.repository, why)
                    }
                    ours -> {
                        exclude(main, m.directory)
                        ok += m
                    }
                    trees.exists(dir) ->
                        left += LeftOut(m.directory, m.repository, "the directory is occupied: it exists in the workspace and is not Agern's clone of ${m.repository}")
                    else -> try {
                        exclude(main, m.directory)
                        // Recorded before the clone starts, so that a clone interrupted by a crash is still known to
                        // the clean-up and to the chats' visibility record; a failed clone is undone below.
                        recordMember(id.username, repo, ClonedMember(m.directory, m.repository))
                        git.ensureClone(id, github.cloneUrl(cfg.githubOrg, m.repository), dir, home, m.baseBranch)
                        ok += m
                    } catch (e: Exception) {
                        log.warn("Cloning member {} ({}) of {} failed: {}", m.directory, m.repository, repo, e.message)
                        // Nothing half-cloned stays behind as "Agern's clone" (the directory did not exist before).
                        if (noSymlinks(main, dir)) trees.delete(dir)
                        forgetMember(id.username, repo, ClonedMember(m.directory, m.repository))
                        left += LeftOut(m.directory, m.repository, "it could not be cloned: ${e.message?.take(300)}")
                    }
                }
            }
            left.forEach { log.warn("Workspace {} of {}: member {} ({}) left out: {}", repo, id.username, it.directory, it.repository, it.reason) }
            WorkspaceCheckout(ok, left)
        }
    }

    /**
     * [GitOps.syncCheckout] of each member clone in [members] that Agern has cloned, against `origin/<base>`, under the
     * clone's lock. Fetches unless that member was fetched within [mainFetchMinIntervalMs]. Never throws per member.
     */
    fun syncMembers(id: AgentIdentity, repo: String, members: List<MemberCheckout>): List<Pair<MemberCheckout, CheckoutState?>> =
        withRepoLock(id.username, repo) {
            // A submodule member follows the commit the workspace repository pins (synced with it), not its base branch.
            members.filter { !it.submodule }.mapNotNull { m ->
                val dir = memberClone(id.username, repo, m) ?: return@mapNotNull null
                val key = "${id.username}/$repo/${m.directory}"
                val now = System.currentTimeMillis()
                val fetch = now - (lastFetch[key] ?: 0L) >= mainFetchMinIntervalMs
                if (fetch) lastFetch[key] = now
                m to runCatching { git.syncCheckout(id, dir, m.baseBranch, home(id.username), fetch) }
                    .onFailure { log.warn("Syncing member {} of {} failed: {}", m.directory, repo, it.message) }.getOrNull()
            }
        }

    /**
     * Creates the checkout of workspace run [runId] (docs/ARCHITECTURE.md §5 "Workspace projects"): `runs/<runId>/` as
     * a detached worktree of the workspace clone at [defaultBranch], `runs/<runId>/<target>` on [branch] from the
     * target's base branch (or [startFrom], see [GitOps.createWorktree]), and a detached worktree at its base branch
     * for every member of [others] Agern has cloned. Submodules are fetched in each; failures are returned. Throws
     * [GitException] when the root or the target cannot be created. Blocking; under the clone's lock.
     */
    fun prepareRunCheckout(
        id: AgentIdentity, repo: String, runId: UUID, defaultBranch: String, target: MemberCheckout, branch: String,
        startFrom: String?, others: List<MemberCheckout>,
    ): RunCheckout = withRepoLock(id.username, repo) {
        val main = mainDir(id.username, repo)
        val root = runDir(id.username, repo, runId)
        val home = home(id.username)
        val subs = mutableListOf<Pair<String, String>>()
        git.addDetachedWorktree(id, main, root, defaultBranch, home)
        // A submodule target is not fetched into the root: its directory becomes a worktree of the submodule's clone.
        git.updateSubmodules(id, root, home, skip = listOfNotNull(target.directory.takeIf { target.submodule }))?.let { subs += repo to it }
        val tClone = memberClone(id.username, repo, target)
            ?: throw GitException("Member `${target.directory}` (${target.repository}) is not checked out in the workspace")
        val tWt = memberPath(root, target.directory)
        if (!noSymlinks(root, tWt) || (trees.exists(tWt) && !(target.submodule && isEmptyDir(tWt)))) {
            throw GitException("The directory `${target.directory}` is occupied in the workspace repository")
        }
        val baseRef = git.createWorktree(id, tClone, tWt, branch, target.baseBranch, home, startFrom)
        git.updateSubmodules(id, tWt, home)?.let { subs += target.directory to it }
        val members = mutableListOf(target)
        val left = mutableListOf<LeftOut>()
        for (o in others) {
            try {
                val wt = memberPath(root, o.directory)
                // A submodule member is context at the commit the workspace pins: the root's submodule checkout.
                if (o.submodule && noSymlinks(root, wt) && isCheckout(wt)) {
                    members += o
                    continue
                }
                val clone = memberClone(id.username, repo, o) ?: throw GitException("it is not checked out in the workspace")
                if (!noSymlinks(root, wt) || (trees.exists(wt) && !(o.submodule && isEmptyDir(wt)))) {
                    throw GitException("the directory is occupied in the workspace repository")
                }
                git.addDetachedWorktree(id, clone, wt, o.baseBranch, home)
                git.updateSubmodules(id, wt, home)?.let { subs += o.directory to it }
                members += o
            } catch (e: Exception) {
                log.warn("Run {}: member {} left out: {}", runId, o.directory, e.message)
                left += LeftOut(o.directory, o.repository, e.message?.take(300) ?: "it could not be checked out")
            }
        }
        RunCheckout(root, tWt, baseRef, members, left, subs)
    }

    /**
     * Removes run [runId]'s checkout from [username]'s clone of [repo]: every member worktree (found through
     * `members.json`) from its member clone, then the root worktree and the directory ([GitOps.removeWorktree] rules,
     * [keepUnpushed] for the local branches). A submodule's git data lives in its worktree's administrative directory and
     * goes with it, so first the commits of every submodule found on none of its remote-tracking branches are saved as a
     * git bundle in [bundleDir] (docs/ARCHITECTURE.md §6 "Submodule pointers"); returns those bundles. Blocking; under
     * the clone's lock.
     */
    fun removeRunCheckout(username: String, repo: String, runId: UUID, keepUnpushed: Boolean): List<SubmoduleBundle> = withRepoLock(username, repo) {
        val main = mainDir(username, repo)
        val root = runDir(username, repo, runId)
        val home = home(username)
        val out = bundleDir(username, repo, runId)
        val bundles = mutableListOf<SubmoduleBundle>()
        for (m in clonedMembers(username, repo)) {
            val clone = runCatching { memberPath(main, m.directory) }.getOrNull() ?: continue
            if (!trees.isDirectory(clone)) continue
            val wt = memberPath(root, m.directory)
            // A symbolic link of the workspace repository at a member path was never a worktree of ours: never follow it
            // (removing the root worktree removes the link itself).
            if (!noSymlinks(root, wt)) continue
            // A submodule checkout of the root (context, not a worktree of the member's clone) goes with the root,
            // whose unpushed submodule commits are bundled below.
            if (m.submodule && isSubmoduleCheckout(wt)) continue
            bundles += bundleUnpushed(wt, "${m.directory}/", out, home)
            git.removeWorktree(clone, wt, home, keepUnpushed)
        }
        bundles += bundleUnpushed(root, "", out, home)
        git.removeWorktree(main, root, home, keepUnpushed)
        bundles.forEach { log.warn("Run {}: {} unpushed commit(s) of submodule {} saved in {}", runId, it.commits, it.path, it.file) }
        bundles
    }

    /** [GitOps.bundleSubmodule] of each of [checkout]'s [GitOps.unpushedSubmodules] into [out]; paths get [prefix]. Never throws. */
    private fun bundleUnpushed(checkout: Path, prefix: String, out: Path, home: Path): List<SubmoduleBundle> {
        if (!trees.isDirectory(checkout)) return emptyList()
        return git.unpushedSubmodules(checkout, home).mapNotNull { s ->
            val path = prefix + s.path
            val file = out.resolve(path.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".bundle")
            runCatching { git.bundleSubmodule(checkout, s.path, file, home) }
                .onFailure { log.warn("Bundling the unpushed commits of submodule {} in {} failed: {}", s.path, checkout, it.message) }
                .getOrNull()?.let { SubmoduleBundle(path, s.head, s.commits, file) }
        }
    }

    /**
     * Whether [wt] is a submodule checkout (its `.git` file points into a `modules/` directory) rather than a linked
     * worktree (`…/worktrees/<name>`). False when it does not exist or cannot be read.
     */
    private fun isSubmoduleCheckout(wt: Path): Boolean {
        val f = wt.resolve(".git")
        if (!trees.isRegularFile(f)) return false
        val gitdir = runCatching { String(trees.read(f, 8192)).trim() }.getOrNull()?.removePrefix("gitdir:")?.trim() ?: return false
        return Path.of(gitdir).parent?.fileName?.toString() != "worktrees"
    }

    /**
     * Fills [reviewDir] of [sessionId] with the committed state of the run checkout [runRoot] (with the members of a
     * workspace run) and gives [role] its empty screenshot directory. Blocking.
     */
    fun prepareReview(id: AgentIdentity, repo: String, runRoot: Path, sessionId: UUID, role: String) {
        val copy = reviewDir(id.username, repo, sessionId)
        withRepoLock(id.username, repo) {
            git.reviewCopy(id, runRoot, copy, home(id.username))
            for (m in clonedMembers(id.username, repo)) {
                val wt = memberPath(runRoot, m.directory)
                if (!noSymlinks(runRoot, wt) || !isCheckout(wt) || (m.submodule && isSubmoduleCheckout(wt))) continue
                val to = memberPath(copy, m.directory)
                if (!noSymlinks(copy, to)) continue
                trees.delete(to)
                git.reviewCopy(id, wt, to, home(id.username))
            }
        }
        trees.write(copy.resolve(".agern-run").resolve(".gitignore"), "*\n".toByteArray())
        trees.mkdirs(copy.resolve(Screenshots.hostDir(role)))
    }

    /** Set by the server when the runner keeps the agents' homes; removes the home of a closed chat. */
    var removeHome: ((work: Path, home: UUID) -> Unit)? = null
    fun forgetHome(username: String, repo: String, sessionId: UUID) { removeHome?.invoke(mainDir(username, repo), sessionId) }

    fun <T> withRepoLock(username: String, repo: String, block: () -> T): T =
        synchronized(locks.computeIfAbsent("$username/$repo") { Any() }) { block() }

    /**
     * Removes every run worktree of [username]'s clone of [repo] whose run is not [live] — registered with git or
     * only left on disk — and prunes stale worktree entries (docs/ARCHITECTURE.md §6 "Worktrees and branches").
     * Local branches holding commits that exist nowhere else are kept. Blocking; returns the run ids removed.
     */
    fun reapRunWorktrees(username: String, repo: String, live: (UUID) -> Boolean): List<UUID> = withRepoLock(username, repo) {
        val main = mainDir(username, repo)
        val home = home(username)
        val removed = mutableListOf<UUID>()
        val registered = runCatching { git.listWorktrees(main, home) }.getOrDefault(emptyList())
            .mapNotNull { wt -> runIdOf(wt.path)?.let { it to wt } } +
            // Worktrees of runs registered in member clones (`runs/<runId>/<member directory>`).
            clonedMembers(username, repo).flatMap { m ->
                val clone = runCatching { memberPath(main, m.directory) }.getOrNull()?.takeIf { trees.isDirectory(it) } ?: return@flatMap emptyList()
                runCatching { git.listWorktrees(clone, home) }.getOrDefault(emptyList())
                    .mapNotNull { wt -> runIdIn(wt.path)?.let { it to wt } }
            }
        val onDisk = runCatching {
            val runs = repoDir(username, repo).resolve("runs")
            trees.list(runs).mapNotNull { runIdOf(runs.resolve(it)) }
        }.getOrDefault(emptyList())
        for (id in (registered.map { it.first } + onDisk).distinct()) {
            if (live(id)) continue
            removeRunCheckout(username, repo, id, keepUnpushed = true)
            removed += id
        }
        removed
    }

    /** [GitOps.forgetBranch] in [username]'s clone of [repo], under the clone's lock. Blocking. */
    fun forgetBranch(username: String, repo: String, branch: String) = withRepoLock(username, repo) {
        git.forgetBranch(mainDir(username, repo), branch, home(username))
    }

    /** [GitOps.forgetBranch] in [username]'s clone of member [directory] of workspace [repo], under the clone's lock. Blocking. */
    fun forgetMemberBranch(username: String, repo: String, directory: String, branch: String) = withRepoLock(username, repo) {
        git.forgetBranch(memberPath(mainDir(username, repo), directory), branch, home(username))
    }

    /** [reapRunWorktrees] for every user's clone of every repository on disk (at server start). */
    fun reapAllRunWorktrees(live: (UUID) -> Boolean): List<UUID> {
        val removed = mutableListOf<UUID>()
        for (user in trees.list(root)) {
            if (user in setOf(dk.egernet.factory.runner.WorkPaths.SCRATCH, dk.egernet.factory.runner.WorkPaths.GIT) && trees.isolated) { trees.list(root.resolve(user)).forEach { runCatching { trees.delete(root.resolve(user).resolve(it)) } }; continue }
            val userDir = root.resolve(user)
            if (!trees.isolated && !trees.isDirectory(userDir) || runCatching { requireSafeSegment(user, "username") }.isFailure) continue
            for (repo in trees.list(userDir)) {
                if (!trees.isolated && !trees.isDirectory(userDir.resolve(repo)) || runCatching { requireSafeSegment(repo, "repository") }.isFailure) continue
                // Trees of one session or one image build: no agent survives a restart, so none is in use.
                if (trees.isolated) for (kind in listOf("reviews", "exports")) {
                    val d = userDir.resolve(repo).resolve(kind)
                    trees.list(d).forEach { runCatching { trees.delete(d.resolve(it)) } }
                }
                removed += reapRunWorktrees(user, repo, live)
            }
        }
        return removed
    }

    /** The run id of a member worktree path `…/runs/<runId>/<directory…>` (the last such segments), else null. */
    private fun runIdIn(p: Path): UUID? {
        val names = (0 until p.nameCount).map { p.getName(it).toString() }
        for (k in names.indices.reversed()) {
            if (names[k] != "runs" || k + 1 >= names.size) continue
            val id = runCatching { UUID.fromString(names[k + 1]) }.getOrNull()?.takeIf { it.toString() == names[k + 1] } ?: continue
            if (k + 2 < names.size) return id
        }
        return null
    }

    /** The run id of a worktree path `…/runs/<runId>`, else null. */
    private fun runIdOf(p: Path): UUID? =
        if (p.parent?.fileName?.toString() != "runs") null
        else runCatching { UUID.fromString(p.fileName.toString()) }.getOrNull()?.takeIf { it.toString() == p.fileName.toString() }
}
