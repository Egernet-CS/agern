package dk.egernet.factory.pipeline

import dk.egernet.factory.Config
import dk.egernet.factory.ReleaseIssueState
import dk.egernet.factory.ReleaseStatus
import dk.egernet.factory.RunStatus
import dk.egernet.factory.db.PullSeen
import dk.egernet.factory.db.ReleasePullState
import dk.egernet.factory.db.ReleaseRecord
import dk.egernet.factory.db.ReleaseStore
import dk.egernet.factory.db.RunRecord
import dk.egernet.factory.db.RunStore
import dk.egernet.factory.db.UserStore
import dk.egernet.factory.github.Access
import dk.egernet.factory.github.ChecksSummary
import dk.egernet.factory.github.GhPullInfo
import dk.egernet.factory.github.GhPullListItem
import dk.egernet.factory.github.GitHubClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The external pull requests of started releases (docs/ARCHITECTURE.md §6 "External pull requests"): pull requests a
 * person opened on GitHub against `release/<name>`, in every repository of the release. GitHub sends Agern no webhook, so
 * they are polled: a ticker every [intervalMillis], a throttled background refresh when someone opens the release page
 * ([refreshLater]), and a forced one when a review run against the release branch ends ([onReviewRunChanged]). Every
 * GitHub call uses the release owner's token. Changes to items of the order go through [ReleaseBuilder].
 */
class ReleasePulls(
    private val cfg: Config,
    private val store: ReleaseStore,
    private val runs: RunStore,
    private val users: UserStore,
    private val access: Access,
    private val builder: ReleaseBuilder,
    private val scope: CoroutineScope,
    /** How often the ticker refreshes every refreshable release (tests shorten it). */
    @Volatile var intervalMillis: Long = 60_000L,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(ReleasePulls::class.java)
    private val org get() = cfg.githubOrg

    /** One refresh per release at a time. */
    private val refreshing = ConcurrentHashMap<UUID, Mutex>()
    /** When [refreshLater] last started a refresh of each release (epoch ms). */
    private val lastLazy = ConcurrentHashMap<UUID, Long>()
    /** The last status [onReviewRunChanged] saw of each review run. */
    private val lastStatus = ConcurrentHashMap<UUID, String>()

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /**
     * A refresh in the background after the release page read release [id], at most once per [LAZY_MS] per release;
     * the answer never waits for it.
     */
    fun refreshLater(id: UUID) {
        val now = clock.millis()
        var due = false
        lastLazy.compute(id) { _, last -> if (last == null || now - last >= LAZY_MS) { due = true; now } else last }
        if (!due) return
        scope.launch {
            try {
                refresh(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Release {}: refreshing its external pull requests failed: {}", id, Transient.describe(e))
            }
        }
    }

    /**
     * The orchestrator publishes review run [run]: when its status changed and its base is the branch of a started
     * release, that release is published (the row shows the run's state); when it ended, the release is refreshed. Never
     * blocks.
     */
    fun onReviewRunChanged(run: RunRecord) {
        val base = run.baseBranch ?: return
        if (!base.startsWith("release/")) return
        if (lastStatus.put(run.id, run.status) == run.status) return
        scope.launch {
            try {
                val id = io { store.byBranch(run.repo, base) } ?: return@launch
                val status = io { store.get(id) }?.status ?: return@launch
                if (status !in REFRESHABLE) return@launch
                builder.publish(id)
                if (run.status in RunStatus.TERMINAL) refresh(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Release of review run {}: could not follow its change: {}", run.id, Transient.describe(e))
            }
        }
    }

    /** Refreshes every refreshable release every [intervalMillis]. */
    fun startTicker(): Job = scope.launch {
        while (isActive) {
            delay(intervalMillis)
            tick()
        }
    }

    /** One round of the ticker. */
    suspend fun tick() {
        for (id in io { store.refreshable() }) {
            try {
                refresh(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Release {}: refreshing its external pull requests failed: {}", id, Transient.describe(e))
            }
        }
    }

    /**
     * One refresh of release [id] (a `building`, `paused` or `ready` release with a branch whose owner has a GitHub
     * token; otherwise nothing): lists the pull requests against its branch in each of its repositories, stores the
     * external ones, settles stored open ones the listing no longer returns, reads checks, reconciles pull items, and
     * publishes the release once when anything changed. Returns whether anything changed.
     */
    suspend fun refresh(id: UUID): Boolean = refreshing.computeIfAbsent(id) { Mutex() }.withLock { refreshLocked(id) }

    private suspend fun refreshLocked(id: UUID): Boolean {
        val r = io { store.get(id) } ?: return false
        val branch = r.branch ?: return false
        if (r.status !in REFRESHABLE) return false
        val owner = r.ownerId?.let { io { users.byId(it) } } ?: return false
        val client = access.client(owner) ?: return false
        var changed = false
        val repos = listOf(r.repo to r.branchDeleted) + r.repos.map { it.repo to it.branchDeleted }
        for ((repo, deleted) in repos) {
            if (deleted) continue
            changed = io { refreshRepo(r, repo, branch, client) } || changed
        }
        val itemsChanged = builder.reconcilePulls(id)
        if (changed || itemsChanged) builder.publish(id)
        val after = io { store.get(id) } ?: return changed || itemsChanged
        val nothingRunning = after.issues.none { it.state == ReleaseIssueState.RUNNING }
        val firstWaiting = after.issues.firstOrNull { it.state == ReleaseIssueState.WAITING }
        when {
            // A draft (or a pull request under review elsewhere) may be ready now; or an item was settled from GitHub.
            after.status == ReleaseStatus.BUILDING && nothingRunning && (firstWaiting?.pull == true || itemsChanged) -> builder.advance(id)
            after.status == ReleaseStatus.READY && itemsChanged -> builder.advance(id)
        }
        return changed || itemsChanged
    }

    /** The listing, the settling of vanished open pull requests and the checks of one repository of [r]. Blocking. */
    private fun refreshRepo(r: ReleaseRecord, repo: String, branch: String, client: GitHubClient): Boolean {
        val listed = try {
            client.listPulls(org, repo, branch, "all")
        } catch (e: Exception) {
            // A failed read never changes what is stored (and never marks anything closed).
            log.warn("Release {}: could not list the pull requests against {} in {}: {}", r.id, branch, repo, Transient.describe(e))
            return false
        }
        var changed = false
        val own by lazy { runs.ownPullNumbers(repo) + store.ownPullNumbers(repo) }
        val listedNumbers = mutableSetOf<Int>()
        for (p in listed) {
            if (p.base.ref != branch) continue
            val same = sameRepo(p.head.repo?.fullName, repo)
            if (Orchestrator.openedByAgern(same, p.head.ref) { p.number in own }) continue
            listedNumbers += p.number
            if (store.upsertPull(r.id, seen(org, repo, p))) changed = true
        }
        // An open pull request that is no longer listed: merged, closed or retargeted (or beyond the listing's pages).
        for (row in store.openPulls(r.id).filter { it.repo == repo && it.number !in listedNumbers }) {
            val info = try {
                client.getPull(org, repo, row.number)
            } catch (e: Exception) {
                log.warn("Release {}: could not read pull request {}#{}: {}", r.id, repo, row.number, Transient.describe(e))
                continue
            }
            val state = when {
                info == null -> ReleasePullState.CLOSED
                info.merged -> ReleasePullState.MERGED
                info.state != "open" -> ReleasePullState.CLOSED
                info.base.ref != branch -> ReleasePullState.CLOSED
                else -> null
            }
            if (state != null && store.setPullState(r.id, repo, row.number, state)) changed = true
        }
        return readChecks(r, repo, branch, client) || changed
    }

    /**
     * The checks of the open external pull requests of [repo] whose stored checks are due, at most [MAX_CHECK_READS]
     * per round: ordered items first, then by ascending number. Blocking.
     */
    private fun readChecks(r: ReleaseRecord, repo: String, branch: String, client: GitHubClient): Boolean {
        val now = clock.instant()
        val ordered = if (repo == r.repo) r.issues.filter { it.pull }.map { it.number }.toSet() else emptySet()
        val due = store.openPulls(r.id).filter { it.repo == repo && it.headSha != null }.filter {
            it.checksSha != it.headSha || it.checksState == null || it.checksState == "pending" || it.checksState == "unknown" ||
                it.checksAt == null || it.checksAt.isBefore(now.minus(CHECKS_MAX_AGE))
        }.sortedWith(compareBy({ it.number !in ordered }, { it.number })).take(MAX_CHECK_READS)
        var changed = false
        for (p in due) {
            val sha = p.headSha!!
            val (state, detail) = try {
                val sum = ChecksSummary.read(client, org, repo, sha, base = branch, pr = p.number)
                sum.state to sum.detail
            } catch (e: Exception) {
                "unknown" to "Could not read the checks: ${e.message ?: e.javaClass.simpleName}".take(500)
            }
            if (store.setPullChecks(r.id, repo, p.number, state, detail, sha, now)) changed = true
        }
        return changed
    }

    companion object {
        /** Releases whose external pull requests are refreshed. */
        val REFRESHABLE = setOf(ReleaseStatus.BUILDING, ReleaseStatus.PAUSED, ReleaseStatus.READY)
        /** The background refresh after a page read happens at most this often per release. */
        const val LAZY_MS = 15_000L
        /** How many open pull requests' checks one round reads per repository at most. */
        const val MAX_CHECK_READS = 20
        /** Checks older than this are read again. */
        val CHECKS_MAX_AGE: Duration = Duration.ofMinutes(5)

        private fun sameRepo(headRepo: String?, repo: String, org: String) =
            headRepo != null && headRepo.isNotBlank() && headRepo.equals("$org/$repo", ignoreCase = true)

        private fun state(merged: Boolean, state: String) = when {
            merged -> ReleasePullState.MERGED
            state == "open" -> ReleasePullState.OPEN
            else -> ReleasePullState.CLOSED
        }

        /** What a listing item says about a pull request of [repo]. */
        fun seen(org: String, repo: String, p: GhPullListItem): PullSeen {
            val headRepo = p.head.repo?.fullName?.takeIf { it.isNotBlank() }
            val fork = !sameRepo(headRepo, repo, org)
            return PullSeen(
                repo, p.number, p.title.ifBlank { "Pull request #${p.number}" }, p.htmlUrl, p.user?.login ?: "unknown", p.head.ref,
                p.head.sha.ifBlank { null }, headRepo.takeIf { fork }, fork, p.draft, state(p.merged, p.state),
            )
        }

        /**
         * What a read of one pull request of [repo] says; [sameBase] false: it no longer targets the release branch and is
         * stored as `closed` (it is no longer a pull request against it).
         */
        fun seen(org: String, repo: String, p: GhPullInfo, sameBase: Boolean = true): PullSeen {
            val headRepo = p.head.repo?.fullName?.takeIf { it.isNotBlank() }
            val fork = !sameRepo(headRepo, repo, org)
            val st = state(p.merged, p.state).let { if (!sameBase && it == ReleasePullState.OPEN) ReleasePullState.CLOSED else it }
            return PullSeen(
                repo, p.number, p.title.ifBlank { "Pull request #${p.number}" }, p.htmlUrl, p.user?.login ?: "unknown", p.head.ref,
                p.head.sha.ifBlank { null }, headRepo.takeIf { fork }, fork, p.draft, st,
            )
        }
    }

    private fun sameRepo(headRepo: String?, repo: String) = Companion.sameRepo(headRepo, repo, org)
}
