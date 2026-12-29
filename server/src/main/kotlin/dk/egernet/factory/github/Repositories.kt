package dk.egernet.factory.github

import dk.egernet.factory.db.KnownRepository
import dk.egernet.factory.db.RepositoryStore
import org.slf4j.LoggerFactory
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Which GitHub repository each project name stands for (docs/ARCHITECTURE.md §4 "Repository identity"). Agern records
 * everything under the name, which GitHub gives to another repository once the first one is deleted or renamed. The first
 * contact records GitHub's numeric id; a name that has another id later is blocked until an admin decides.
 */
class Repositories(
    private val store: RepositoryStore,
    private val clock: Clock = Clock.systemUTC(),
    /** Called once for each repository that gets blocked. */
    private val onBlocked: (KnownRepository) -> Unit = {},
) {
    private val log = LoggerFactory.getLogger(Repositories::class.java)
    private val known = ConcurrentHashMap<String, KnownRepository>().apply { store.all().forEach { put(it.name.lowercase(), it) } }

    fun blocked(): List<KnownRepository> = known.values.filter { it.blockedId != null }.sortedBy { it.name.lowercase() }
    fun get(name: String): KnownRepository? = known[name.lowercase()]

    /** Whether nobody may use [name] now: another repository has it, or it is only the name of data put aside. */
    fun isBlocked(name: String): Boolean = get(name)?.let { it.blockedId != null || it.archived } ?: false

    /**
     * GitHub answered [repo] for [name] (the name it was asked for: GitHub follows renames). Records the id at the first
     * contact and returns whether the repository may be used under that name.
     */
    fun admit(name: String, repo: GhRepo): Boolean {
        val k = get(name)
        if (k != null && k.blockedId == null && !k.archived && k.githubId == repo.id) return true
        return synchronized(this) { decide(name, repo) }
    }

    private fun decide(name: String, repo: GhRepo): Boolean {
        val k = get(name)
        if (k?.archived == true) return false
        if (k?.githubId == repo.id) {
            // The old repository has its name back.
            if (k.blockedId != null) put(k.copy(blockedId = null, blockedSince = null))
            return true
        }
        val oldest = store.oldestData(name)
        // Data without an id is from before Agern recorded ids: it cannot belong to a repository younger than itself.
        val younger = oldest != null && repo.createdAt?.let { runCatching { Instant.parse(it) }.getOrNull() }?.let { it > oldest + CLOCK_SKEW } ?: true
        if (oldest == null || (k == null && !younger)) {
            put(KnownRepository(if (repo.name.equals(name, ignoreCase = true)) repo.name else name, repo.id, null, null, false))
            return true
        }
        if (k?.blockedId != repo.id) {
            val b = put(KnownRepository(k?.name ?: name, k?.githubId, repo.id, clock.instant(), false))
            log.warn("The name {} now belongs to another GitHub repository (id {}, before {}); blocked until an admin decides", b.name, repo.id, k?.githubId ?: "not recorded")
            onBlocked(b)
        }
        return false
    }

    private fun put(r: KnownRepository): KnownRepository {
        store.save(r)
        known[r.name.lowercase()] = r
        return r
    }

    /** An admin said that [name]'s data belongs to the repository [githubId], which replaced the old one on purpose. */
    fun adopt(name: String, githubId: Long): Unit = synchronized(this) {
        put(get(name)!!.copy(githubId = githubId, blockedId = null, blockedSince = null))
    }

    /** An admin said that [githubId] is another project: its data is put aside under [archived] ([RepositoryStore.separate]). */
    fun separate(name: String, archived: String, githubId: Long): Unit = synchronized(this) {
        store.separate(name, archived, get(name)!!.githubId, githubId)
        for (r in store.all()) known[r.name.lowercase()] = r
    }

    /**
     * [github] whose clients cannot use a blocked repository: it is missing from lists, and every call that names it
     * answers like one that does not exist, whoever makes the call.
     */
    fun guard(github: GitHub): GitHub = object : GitHub by github {
        override fun client(token: String): GitHubClient = guard(github.client(token))
    }

    private fun guard(client: GitHubClient): GitHubClient =
        Proxy.newProxyInstance(GitHubClient::class.java.classLoader, arrayOf(GitHubClient::class.java)) { _, m, args -> call(client, m, args ?: emptyArray()) } as GitHubClient

    private fun call(client: GitHubClient, m: Method, args: Array<Any?>): Any? {
        // Every method about one repository starts with (org, repo); those that make one have no repository yet.
        val repo = if (m.name in CREATES || args.getOrNull(0) !is String) null else args.getOrNull(1) as? String
        // Blocked repositories are still looked up by getRepo: the old one may have its name back.
        if (repo != null && m.name != "getRepo" && isBlocked(repo)) throw GitHubException(404, "Not Found")
        if (repo != null && get(repo)?.archived == true) return null
        val result = try {
            m.invoke(client, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
        return when {
            m.name == "getRepo" && result is GhRepo -> result.takeIf { admit(repo!!, it) }
            m.name == "listOrgRepos" && result is List<*> -> result.filter { it is GhRepo && admit(it.name, it) }
            else -> result
        }
    }

    companion object {
        /** How far GitHub's clock and the server's may be apart. */
        private val CLOCK_SKEW: Duration = Duration.ofMinutes(10)
        private val CREATES = setOf("createOrgRepo", "createRepoFromTemplate")
    }
}
