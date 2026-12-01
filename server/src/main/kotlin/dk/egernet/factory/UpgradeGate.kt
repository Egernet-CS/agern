package dk.egernet.factory

import dk.egernet.factory.db.ReleaseStore
import dk.egernet.factory.db.RunStore
import dk.egernet.factory.db.SessionStore
import dk.egernet.factory.db.UpgradeState
import dk.egernet.factory.db.UpgradeStateStore
import dk.egernet.factory.db.iso
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * What the server knows about automatic upgrades, and the rules that use it (docs/ARCHITECTURE.md §9 "Automatic
 * upgrades"). The root-owned upgrade service reports what it found and announces its install
 * (`POST /api/internal/upgrade`); a building release stops between two issues while a newer version is waiting
 * ([pauseBeforeNextIssue]) and asks the service to come at once ([requestFile]); after the restart the releases resume
 * ([recoverAfterRestart]) or, when the upgrade failed, stay paused for a person.
 *
 * Everything here is advisory: a host-local caller faking these events can delay or pause work on this host, but the
 * server never chooses what is installed. One lock serialises the events and the decisions that depend on them.
 */
class UpgradeGate(
    private val store: UpgradeStateStore,
    private val runs: RunStore,
    private val sessions: SessionStore,
    private val releases: ReleaseStore,
    private val clock: Clock,
    dataDir: Path,
    /** The version this server runs; tests pass their own. */
    val runningVersion: String = BuildInfo.version,
    /** How long a release waits for an upgrade that has not started before it continues without it. */
    private val maxWait: Duration = Duration.ofMinutes(20),
    /** How old a report may be and still count. */
    private val freshness: Duration = Duration.ofMinutes(45),
    /** How long an accepted install may take before it counts as failed (the server kept running). */
    private val installTimeout: Duration = Duration.ofMinutes(30),
) {
    private val log = LoggerFactory.getLogger(UpgradeGate::class.java)
    private val lock = Any()

    /** The trigger the `agern-upgrade.path` unit watches; only its change matters, nothing in it is read. */
    val requestFile: Path = dataDir.resolve("upgrade-request")

    /** Announces a release whose pause changed on the feed; set by [Services]. */
    @Volatile var publishRelease: (UUID) -> Unit = {}

    /** Releases resumed from an `upgrade` pause without an upgrade: their next issue starts without waiting (once). */
    private val skipOnce = ConcurrentHashMap.newKeySet<UUID>()

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MILLIS)
    private fun fresh(s: UpgradeState, now: Instant) = s.checkedAt != null && !s.checkedAt.plus(freshness).isBefore(now)

    // ------------------------------------------------------------ events from the upgrade service

    /**
     * Handles one report of the upgrade service; 400 for anything invalid. The answer is `{"accepted":true}`, or for a
     * refused `installing` `{"accepted":false,"activeRuns":n,"busyAgents":m}`.
     */
    fun report(req: UpgradeReportReq): JsonObject {
        val event = req.event ?: throw badRequest("event is required")
        if (event !in EVENTS) throw badRequest("event must be one of available, none, installing, failed")
        val version = req.version
        if (event != "none") {
            if (version == null || !VERSION_RE.matches(version)) throw badRequest("version is required and must match ${VERSION_RE.pattern}")
        } else if (version != null && !VERSION_RE.matches(version)) {
            throw badRequest("version must match ${VERSION_RE.pattern}")
        }
        if (req.channel != null && req.channel !in CHANNELS) throw badRequest("channel must be stable or main")
        val accepted = buildJsonObject { put("accepted", true) }
        val toPublish: List<UUID>
        synchronized(lock) {
            val s = store.get()
            val now = now()
            when (event) {
                "available" -> {
                    store.put(s.copy(availableVersion = version, channel = req.channel ?: s.channel, checkedAt = now))
                    return accepted
                }
                "none" -> {
                    store.put(s.copy(availableVersion = null, channel = req.channel ?: s.channel, checkedAt = now))
                    return accepted
                }
                "installing" -> {
                    val active = runs.countInProgress()
                    val busy = sessions.countBusy()
                    if (active != 0 || busy != 0) {
                        log.info("Refused the announced install of {}: {} run(s) in progress, {} agent(s) working", version, active, busy)
                        return buildJsonObject { put("accepted", false); put("activeRuns", active); put("busyAgents", busy) }
                    }
                    store.put(s.copy(installingVersion = version, installingSince = now))
                    toPublish = releases.setUpgradePause(installingNote(version!!))
                    log.info("The upgrade service installs version {}; new runs wait", version)
                }
                else -> toPublish = failLocked(s, version!!, cleanMessage(req.message) ?: "no reason was given.")
            }
        }
        toPublish.forEach { runCatching { publishRelease(it) } }
        return accepted
    }

    /** Records a failed upgrade to [version] and leaves the upgrade-paused releases paused for a person. Under [lock]. */
    private fun failLocked(s: UpgradeState, version: String, message: String): List<UUID> {
        val msg = if (message.endsWith(".")) message else "$message."
        store.put(s.copy(installingVersion = null, installingSince = null, failedVersion = version, failedMessage = msg, failedAt = now()))
        log.warn("The upgrade to version {} failed: {}", version, msg)
        return releases.setUpgradePause(
            "The upgrade to version $version failed: $msg Agern still runs version $runningVersion. Resume the release when you are ready.",
        )
    }

    /** An install announced [installTimeout] ago and the server is still running: it failed. Called by the release ticker. */
    fun checkInstallTimeout() {
        val toPublish = synchronized(lock) {
            val s = store.get()
            val since = s.installingSince
            val version = s.installingVersion
            if (version == null || since == null || now().isBefore(since.plus(installTimeout))) return
            failLocked(s, version, "it did not finish within ${installTimeout.toMinutes()} minutes.")
        }
        toPublish.forEach { runCatching { publishRelease(it) } }
    }

    /**
     * On startup, before the releases continue: the running version is the one announced or available (success: the
     * upgrade state is cleared and the upgrade-paused releases resume), or an announced install did not end in it
     * (failure: they stay paused for a person). Otherwise nothing changes.
     */
    fun recoverAfterRestart() {
        val toPublish = synchronized(lock) {
            val s = store.get()
            if (runningVersion == s.installingVersion || runningVersion == s.availableVersion) {
                store.put(s.copy(availableVersion = null, installingVersion = null, installingSince = null, failedVersion = null, failedMessage = null, failedAt = null))
                val resumed = releases.pausedForUpgrade().filter { releases.resume(it.id) }
                log.info("Upgraded to version {}; {} release(s) paused for the upgrade continue", runningVersion, resumed.size)
                return
            }
            val version = s.installingVersion ?: return
            failLocked(s, version, RESTART_FAILURE)
        }
        toPublish.forEach { runCatching { publishRelease(it) } }
    }

    // ------------------------------------------------------------ the rules for work

    /** 409 `upgrade_in_progress` while an install is under way: no new run starts. */
    fun checkStart() {
        val v = store.get().installingVersion ?: return
        throw ApiException(
            HttpStatusCode.Conflict, "upgrade_in_progress",
            "Agern is installing version $v and restarts in a moment. Try again in a few minutes.",
        )
    }

    /**
     * Called by the release builder when building release [id] has settled its last issue and is about to start the
     * next one: pauses it (reason `upgrade`) while an install is under way, or while a newer version is waiting and no
     * other run is active. True when it paused; the caller publishes it.
     */
    fun pauseBeforeNextIssue(id: UUID): Boolean {
        val paused: Boolean
        val requested: Boolean
        synchronized(lock) {
            val skip = skipOnce.remove(id)
            val s = store.get()
            val now = now()
            val installing = s.installingVersion
            if (installing != null) {
                paused = releases.pause(id, PauseReason.UPGRADE, installingNote(installing), null)
                requested = false
            } else {
                val v = s.availableVersion
                if (v == null || skip || !fresh(s, now) || v == runningVersion || v == s.failedVersion) return false
                if (runs.countInProgress() != 0) return false
                paused = releases.pause(id, PauseReason.UPGRADE, "Waiting for Agern to upgrade to version $v.", now.plus(maxWait))
                requested = paused
                if (paused) log.info("Release {} waits for the upgrade to version {} before its next issue", id, v)
            }
        }
        if (requested) requestInstall()
        return paused
    }

    /** Release [id] was resumed from an `upgrade` pause without an upgrade: its next issue does not wait again. */
    fun markSkipOnce(id: UUID) {
        skipOnce += id
    }

    /** Overwrites [requestFile] in place, so the path unit starts the upgrade service now. Never throws. */
    fun requestInstall() {
        try {
            Files.writeString(requestFile, now().toString() + "\n")
        } catch (e: Exception) {
            log.warn("Could not write the upgrade trigger {}: {}", requestFile, e.message)
        }
    }

    // ------------------------------------------------------------ status

    fun status(): UpgradeStatusDto {
        val s = store.get()
        val now = now()
        val active = runs.countInProgress()
        val busy = sessions.countBusy()
        val paused = releases.pausedForUpgrade()
        val state = when {
            s.installingVersion != null -> "installing"
            s.availableVersion != null && fresh(s, now) && s.availableVersion != runningVersion -> "available"
            fresh(s, now) -> "none"
            else -> "unknown"
        }
        val waitingFor = if (state == "available") waitingFor(paused.map { it.name to it.repo }, active, busy) else null
        return UpgradeStatusDto(
            runningVersion = runningVersion,
            state = state,
            availableVersion = s.availableVersion?.takeIf { state == "available" || state == "installing" },
            channel = s.channel,
            checkedAt = s.checkedAt?.iso(),
            waitingFor = waitingFor,
            activeRuns = active,
            busyAgents = busy,
            pausedReleases = paused.map { UpgradeReleaseRefDto(it.id.toString(), it.repo, it.name) },
            installingVersion = s.installingVersion,
            installingSince = s.installingSince?.iso(),
            failure = if (s.failedVersion != null && s.failedAt != null) {
                UpgradeFailureDto(s.failedVersion, s.failedMessage ?: "", s.failedAt.iso())
            } else null,
        )
    }

    /** What an available upgrade waits for, as one plain sentence (docs/ARCHITECTURE.md §9). */
    private fun waitingFor(paused: List<Pair<String, String>>, active: Int, busy: Int): String {
        val text = when {
            paused.isNotEmpty() -> {
                val names = paused.joinToString(", ") { (name, repo) -> "$name of $repo" }
                if (paused.size == 1) "the upgrade service to install it; release $names is paused for it"
                else "the upgrade service to install it; releases $names are paused for it"
            }
            active > 0 || busy > 0 -> buildString {
                val parts = listOfNotNull(
                    active.takeIf { it > 0 }?.let { "$it ${if (it == 1) "run" else "runs"} in progress" },
                    busy.takeIf { it > 0 }?.let { "$it ${if (it == 1) "agent" else "agents"} working" },
                )
                append(parts.joinToString(" and "))
                val building = releases.building().firstNotNullOfOrNull { releases.get(it) }
                if (building != null) append("; it installs before the next issue of release ${building.name} if no other run is active then")
            }
            else -> "the next check of the upgrade service (every 15 minutes)"
        }
        return plain(text)
    }

    companion object {
        val EVENTS = setOf("available", "none", "installing", "failed")
        val CHANNELS = setOf("stable", "main")
        val VERSION_RE = Regex("^[0-9A-Za-z.+~-]{1,100}$")
        const val RESTART_FAILURE =
            "Agern restarted but the new version is not running; it failed to start or was rolled back (see 'agern auto-upgrade status' on the server)."

        fun installingNote(version: String) = "Agern is installing version $version. The release resumes by itself afterwards."

        /** Printable ASCII without `"` and `\`: safe in the CLI's output and as plain text anywhere. */
        private fun plain(text: String) = text.filter { it in ' '..'~' && it != '"' && it != '\\' }

        /** A reported failure message as one line of at most 300 characters, without control characters, `"` and `\`; null when empty. */
        fun cleanMessage(message: String?): String? {
            if (message == null) return null
            val cleaned = message.map { if (it.isISOControl()) ' ' else it }.filter { it != '"' && it != '\\' }.joinToString("")
                .replace(Regex("\\s+"), " ").trim().take(300).trim()
            return cleaned.ifEmpty { null }
        }
    }
}
