package dk.egernet.factory.git

import dk.egernet.factory.AppJson
import dk.egernet.factory.runner.RefMap
import dk.egernet.factory.runner.Remote
import dk.egernet.factory.runner.RunnerException
import dk.egernet.factory.runner.WorkPaths
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Where a repository in a work tree came from, as the server recorded it: its [url] and the [base] branch it follows. */
@Serializable
data class Origin(val url: String, val base: String? = null)

/**
 * The [Origin] of every repository in the work trees. A repository's own config is the agent's to change, so it is never
 * asked. Kept in [file] (the server's data directory; null = in memory), so it survives a restart.
 */
class Origins(private val file: Path?) {
    private val log = LoggerFactory.getLogger(Origins::class.java)
    private val ser = MapSerializer(String.serializer(), Origin.serializer())
    private val known = ConcurrentHashMap<String, Origin>()

    init {
        if (file != null && Files.isRegularFile(file)) {
            runCatching { known.putAll(AppJson.decodeFromString(ser, Files.readString(file))) }.onFailure { log.error("{} cannot be read: {}", file, it.message) }
        }
    }

    operator fun get(dir: Path): Origin? = known["$dir"]

    /** A null [base] keeps the one that is known. */
    fun set(dir: Path, url: String, base: String? = null) {
        val old = known["$dir"]
        val new = Origin(url, base ?: old?.base?.takeIf { old.url == url })
        if (known.put("$dir", new) != new) save()
    }

    /** Forgets [dir] and what is in it. */
    fun forget(dir: Path) { if (known.keys.removeIf { it == "$dir" || it.startsWith("$dir/") }) save() }

    @Synchronized
    private fun save() {
        val f = file ?: return
        Files.createDirectories(f.parent)
        val tmp = f.resolveSibling("${f.fileName}.tmp")
        // A reviewer's copy does not outlive the server.
        Files.writeString(tmp, AppJson.encodeToString(ser, known.filterKeys { "/reviews/" !in it }.toSortedMap()))
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }
}

/**
 * Git with a GitHub token (docs/ARCHITECTURE.md §9 "Repositories of the server"). It only ever runs in the server's own
 * bare repositories at the runner, one per user and repository, which no agent can read or write. Its branches are GitHub's.
 * Commits move between them and the work trees as bundles, in containers without a network or a token. Blocking.
 */
internal class GitBroker(
    private val trees: WorkTrees, gitHost: String, private val org: String, val origins: Origins,
    /** Reports a `fetch` or `push` that spoke to GitHub: the command, its exit code (null = timed out) and output. */
    private val record: (String, Int?, String) -> Unit,
) {
    private val log = LoggerFactory.getLogger(GitBroker::class.java)
    private val host = gitHost.trimEnd('/')
    private val sshHost = host.substringAfter("://").substringBefore(':')
    private val locks = ConcurrentHashMap<Path, Any>()

    companion object {
        val SHA = Regex("[0-9a-f]{40}|[0-9a-f]{64}")
        val MISSING = Regex("(?i)not our ref|couldn'?t find remote ref|no such remote ref|not a valid object|unadvertised object")
        val REDIRECTED = Regex("returned error: 30\\d")
        private val PLAIN_URL = Regex("^https?://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~+%-]+)+/?$")
        const val IN = "refs/agern/in"
        fun branch(name: String): String {
            require(name.isNotBlank() && !name.startsWith("-") && name.none { it.isWhitespace() || it in ":^~?*[\\" }) { "Invalid branch name" }
            return name
        }
    }

    /** A repository of the server's: at [path], for [url] on GitHub. */
    data class Repo(val path: Path, val url: String)

    fun <T> locked(r: Repo, block: () -> T): T = synchronized(locks.computeIfAbsent(r.path) { Any() }) { wrapped(block) }

    /** What the runner refuses is a git failure to the callers. */
    private fun <T> wrapped(block: () -> T): T = try { block() } catch (e: RunnerException) { throw GitException(e.message ?: e.code) }

    /** [url] over HTTPS when it is an SSH address of the git host. */
    fun normal(url: String): String = when {
        url.startsWith("git@$sshHost:") -> "$host/${url.substringAfter(':')}"
        url.startsWith("ssh://git@$sshHost/") -> "$host/${url.removePrefix("ssh://git@$sshHost/")}"
        else -> url
    }

    /** Whether the user's token may be sent to [url]: the configured git host, and an address without tricks. */
    fun onHost(url: String): Boolean = url.startsWith("$host/") && PLAIN_URL.matches(url) && url.split('/').none { it == "." || it == ".." }

    private fun nameIn(url: String): String? {
        if (!onHost(url)) return null
        val parts = url.removePrefix("$host/").trimEnd('/').split('/')
        if (parts.size != 2 || !parts[0].equals(org, ignoreCase = true)) return null
        return parts[1].removeSuffix(".git").takeIf { it.isNotEmpty() && it != "." && it != ".." }
    }

    /** The address of the repository at [dir]. A clone's or a run's own path names it; for one inside them it is recorded. */
    fun url(dir: Path): String {
        origins[dir]?.let { return it.url }
        val (work, rest) = WorkPaths.split(dir)
        if (rest.isEmpty() && !work.startsWith("~")) return "$host/$org/${work.split('/')[1]}.git"
        throw GitException("The server does not know where the repository at $dir came from")
    }

    /** The server's repository for the one at [dir], of the same user. */
    fun of(dir: Path): Repo = of(WorkPaths.work(dir).substringBefore('/'), url(dir)) ?: throw GitException("The repository at $dir is not one of $org on $host")
    fun of(user: String, url: String): Repo? = nameIn(url)?.let { Repo(WorkPaths.broker(user, it), url) }

    fun git(r: Repo, vararg args: String, stdin: String? = null, timeoutSec: Long = 600): Pair<Int, String> {
        val (code, out) = wrapped { trees.broker(r.path, args.toList(), null, stdin, timeoutSec) }
        return (code ?: throw GitException("git ${args.first()} timed out")) to out
    }

    fun sha(r: Repo, ref: String): String? = git(r, "rev-parse", "--verify", "--quiet", "$ref^{commit}", timeoutSec = 60)
        .let { (c, o) -> o.trim().takeIf { c == 0 && SHA.matches(it) } }

    /** A command that talks to [r]'s address, with [token]; exit code (null = timed out) and output. */
    private fun remote(r: Repo, token: String?, args: List<String>, timeoutSec: Long, recorded: Boolean = true): Pair<Int?, String> {
        if (!PLAIN_URL.matches(r.url)) throw GitException("The address ${r.url.take(200)} cannot be used: only https addresses without a user name")
        val (code, out) = wrapped { trees.broker(r.path, args, Remote(r.url, token.takeIf { onHost(r.url) }), null, timeoutSec) }
        if (recorded && onHost(r.url)) record(args.first(), code, out)
        return code to out + if (REDIRECTED.containsMatchIn(out)) " (redirects are not followed: use the repository's present address)" else ""
    }

    private fun failure(cmd: String, code: Int?, out: String): GitException {
        if (code == null) return GitException("git $cmd timed out" + dk.egernet.factory.github.GitHubFailure.GIT_HINT)
        val cls = dk.egernet.factory.github.GitHubHealth.classifyGit(code, out)
        val hint = if (cls == dk.egernet.factory.github.CallClass.SERVER_ERROR || cls == dk.egernet.factory.github.CallClass.NETWORK) dk.egernet.factory.github.GitHubFailure.GIT_HINT else ""
        return GitException("git $cmd failed: ${out.takeLast(1000).trim()}$hint")
    }

    private val fetchArgs = listOf("fetch", "-q", "--no-write-fetch-head", "--no-tags")

    /** All branches and tags as they are on GitHub, and which one is the default. */
    fun fetchAll(r: Repo, token: String?, timeoutSec: Long = 600) = locked(r) {
        val (code, out) = remote(r, token, fetchArgs + listOf("--prune", r.url, "+refs/heads/*:refs/heads/*", "+refs/tags/*:refs/tags/*"), timeoutSec)
        if (code != 0) throw failure("fetch", code, out)
        val (c, o) = remote(r, token, listOf("ls-remote", "--symref", r.url, "HEAD"), 60, recorded = false)
        o.lineSequence().firstOrNull { c == 0 && it.startsWith("ref: refs/heads/") && it.endsWith("\tHEAD") }
            ?.let { git(r, "symbolic-ref", "HEAD", "refs/heads/" + branch(it.removePrefix("ref: refs/heads/").removeSuffix("\tHEAD"))) }
        Unit
    }

    /** Fetches [specs]; false when GitHub does not have one of them. */
    fun fetch(r: Repo, token: String?, specs: List<String>, timeoutSec: Long = 600): Boolean = locked(r) {
        val (code, out) = remote(r, token, fetchArgs + r.url + specs, timeoutSec, recorded = false)
        val missing = code != null && code != 0 && MISSING.containsMatchIn(out)
        // A branch that is not on GitHub (yet) is no failure of GitHub's.
        if (onHost(r.url)) record("fetch", if (missing) 0 else code, if (missing) "" else out)
        if (missing) return@locked false
        if (code != 0) throw failure("fetch", code, out)
        true
    }

    /** Fetches [branches]; false when one is missing (a branch that is gone on GitHub is not kept here either). */
    fun fetchBranches(r: Repo, token: String?, vararg branches: String, timeoutSec: Long = 600): Boolean = locked(r) {
        val ok = fetch(r, token, branches.map { "+refs/heads/${branch(it)}:refs/heads/$it" }, timeoutSec)
        if (!ok && branches.size == 1) git(r, "update-ref", "-d", "refs/heads/${branches[0]}", timeoutSec = 60)
        ok
    }

    /** The branches of [r] by name. */
    private fun branches(r: Repo): List<String> = refs(r, "refs/heads/").map { it.removePrefix("refs/heads/") }
    private fun refs(r: Repo, prefix: String): List<String> {
        val (code, out) = git(r, "for-each-ref", "--format=%(refname)", prefix)
        if (code != 0) throw GitException("git for-each-ref failed: ${out.takeLast(500)}")
        return out.lines().filter { it.startsWith(prefix) }
    }

    fun defaultBranch(r: Repo): String? = git(r, "symbolic-ref", "--quiet", "HEAD", timeoutSec = 60)
        .let { (c, o) -> o.trim().removePrefix("refs/heads/").takeIf { c == 0 && it.isNotEmpty() } }?.takeIf { sha(r, "refs/heads/$it") != null }

    /** Makes the `origin/` branches of the repository at [dir] (created when missing) GitHub's as last fetched, and adds the tags. */
    fun giveAll(r: Repo, dir: Path, extra: List<RefMap> = emptyList()) = locked(r) {
        trees.give(r.path, dir, branches(r).map { RefMap("refs/heads/$it", "refs/remotes/origin/$it") } + refs(r, "refs/tags/").map { RefMap(it, it) } + extra, prune = true)
    }

    fun give(r: Repo, dir: Path, vararg branches: String) = locked(r) {
        trees.give(r.path, dir, branches.map { RefMap("refs/heads/$it", "refs/remotes/origin/$it") })
    }

    /**
     * Brings [sha], HEAD of the repository at [worktree], here as `refs/agern/in/<sha>`. The ref stays until [push] or
     * [drop]; what is checked under it is what is pushed.
     */
    fun take(r: Repo, worktree: Path, sha: String): String = locked(r) {
        if (!SHA.matches(sha)) throw GitException("Invalid commit id")
        trees.take(worktree, sha, r.path)
        "$IN/$sha"
    }

    fun drop(r: Repo, sha: String) { runCatching { git(r, "update-ref", "-d", "$IN/$sha", timeoutSec = 60) } }

    /**
     * Pushes exactly [sha], taken from [worktree], to [branch] on GitHub: no force of any kind, so GitHub refuses what is no
     * fast-forward ([PushRejectedException]). Afterwards the branch here and `origin/<branch>` in the tree are at [sha].
     */
    fun push(r: Repo, token: String?, worktree: Path, sha: String, branch: String, rejected: Regex) = locked(r) {
        branch(branch)
        take(r, worktree, sha)
        try {
            val (code, out) = remote(r, token, listOf("push", "--no-verify", r.url, "$sha:refs/heads/$branch"), 600)
            if (code != 0) {
                val text = out.takeLast(1000).trim()
                if (code != null && rejected.containsMatchIn(text)) throw PushRejectedException(text)
                throw failure("push", code, out)
            }
            // GitHub has it: what fails from here on is made good by the next fetch.
            runCatching { git(r, "update-ref", "refs/heads/$branch", sha, timeoutSec = 60); give(r, worktree, branch) }
                .onFailure { log.warn("Noting the push of {} failed: {}", branch, it.message) }
        } finally {
            drop(r, sha)
        }
        Unit
    }

    /** Refs of an interrupted or refused push. */
    fun dropStale(r: Repo) = refs(r, "$IN/").forEach { drop(r, it.removePrefix("$IN/")) }

    /** Runs [block] with an empty repository of its own for [url], which is gone afterwards. */
    fun <T> throwAway(url: String, block: (Repo) -> T): T {
        val r = Repo(WorkPaths.ROOT.resolve(WorkPaths.GIT).resolve(UUID.randomUUID().toString()), url)
        try { return wrapped { block(r) } } finally { runCatching { trees.delete(r.path) }.onFailure { log.warn("Removing {} failed: {}", r.path, it.message) } }
    }

    /** (path, url) of every submodule that `.gitmodules` of [ref] names, with addresses resolved. */
    private fun submodulesOf(r: Repo, ref: String): Set<Pair<String, String>> {
        val (code, out) = git(r, "config", "--blob", "$ref:.gitmodules", "--null", "--get-regexp", "^submodule\\..*\\.(path|url)$", timeoutSec = 60)
        if (code != 0) return emptySet()
        val e = out.split('\u0000').filter { '\n' in it }.associate { it.substringBefore('\n') to it.substringAfter('\n') }
        return e.keys.filter { it.endsWith(".path") }.mapNotNullTo(HashSet()) { k ->
            e[k.removeSuffix(".path") + ".url"]?.let { e.getValue(k) to normal(resolveSubmoduleUrl(r.url, it)) }
        }
    }

    /** A submodule's address, and whether the user's access may be used for it; [own]: the server's repository for it. */
    data class Submodule(val url: String, val known: Boolean, val own: Repo?)

    /**
     * The submodule at [path] with [url] of a repository made from [parent]. The user's access is used only when the
     * default branch or [base] of the parent, as they are on GitHub, name the same submodule at the same address: one that
     * only the agent's branch has is fetched as anybody could.
     */
    fun submodule(user: String, parent: Repo?, base: String?, path: String, url: String): Submodule {
        val address = normal(url)
        val known = parent != null && locked(parent) {
            listOfNotNull(defaultBranch(parent), base).distinct().any { b -> sha(parent, "refs/heads/$b") != null && (path to address) in submodulesOf(parent, "refs/heads/$b") }
        }
        return Submodule(address, known, if (known) of(user, address) else null)
    }

    /** Fills the git directory [gitDir] in a work tree with [s] at commit [sha] (`refs/agern/sub` there). */
    fun fillSubmodule(s: Submodule, sha: String, gitDir: Path, token: String?) {
        fun fill(r: Repo, t: String?) {
            fun has() = git(r, "cat-file", "-e", "$sha^{commit}", timeoutSec = 60).first == 0
            if (r != s.own || !has()) fetch(r, t, listOf("+refs/heads/*:refs/heads/*", "+refs/tags/*:refs/tags/*"))
            if (!has() && !fetch(r, t, listOf("+$sha:refs/agern/sub/$sha"))) throw GitException("${s.url} has no commit $sha")
            git(r, "update-ref", "refs/agern/sub/$sha", sha, timeoutSec = 60)
            trees.give(r.path, gitDir, branches(r).map { RefMap("refs/heads/$it", "refs/remotes/origin/$it") } + RefMap("refs/agern/sub/$sha", "refs/agern/sub"), gitDir = true)
        }
        if (s.own != null) return locked(s.own) { fill(s.own, token) }
        try {
            throwAway(s.url) { fill(it, token.takeIf { s.known }) }
        } catch (e: GitException) {
            if (s.known || !onHost(s.url)) throw e
            throw GitException("${e.message} (not a submodule of the base branch, so it was fetched without the owner's access)")
        }
    }
}
