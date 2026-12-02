package dk.egernet.factory.github

import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Which tokens GitHub refused (403) the check runs of a repository, for [ttl] (docs/ARCHITECTURE.md §6 "Releasing" ›
 * Checks): while a refusal is remembered, [ChecksSummary.read] goes straight to the Actions API instead of making a call
 * that fails on every poll. Keyed by the token's fingerprint ([GitHubHealth.fingerprint]) and the lower-cased
 * `org/repo`; the token itself is never kept. In process memory only, safe from several threads.
 */
class CheckRunsRefusals(private val clock: Clock = Clock.systemUTC(), private val ttl: Duration = Duration.ofHours(1)) {
    private val until = ConcurrentHashMap<String, Instant>()

    private fun key(fingerprint: String, org: String, repo: String) = "$fingerprint ${org.lowercase()}/${repo.lowercase()}"

    /** Whether a refusal for this token and repository is remembered and has not expired (an expired one is dropped). */
    fun refused(fingerprint: String, org: String, repo: String): Boolean {
        val k = key(fingerprint, org, repo)
        val end = until[k] ?: return false
        if (clock.instant().isBefore(end)) return true
        until.remove(k, end)
        return false
    }

    /** Remembers (or renews) a refusal for this token and repository for [ttl], and logs it once per call. */
    fun remember(fingerprint: String, org: String, repo: String) {
        until[key(fingerprint, org, repo)] = clock.instant().plus(ttl)
        log.info("Check runs of {}/{} cannot be read with this token (403); using the Actions API for the next {}", org, repo, describe(ttl))
    }

    /** Forgets every refusal (tests). */
    fun clear() = until.clear()

    private fun describe(d: Duration) = if (d == Duration.ofHours(1)) "hour" else "${d.toMinutes()} minutes"

    private companion object {
        private val log = LoggerFactory.getLogger(CheckRunsRefusals::class.java)
    }
}
