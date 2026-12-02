package dk.egernet.factory.db

import java.time.Instant

/** The single row of `upgrade_state` (docs/ARCHITECTURE.md §9 "Automatic upgrades"). All of it is advisory. */
data class UpgradeState(
    /** The newer version the upgrade service last reported for the channel; null after `none` or a successful upgrade. */
    val availableVersion: String? = null,
    val channel: String? = null,
    /** When the upgrade service last reported (`available` or `none`). */
    val checkedAt: Instant? = null,
    /** An install the upgrade service announced and the server accepted; cleared by its outcome. */
    val installingVersion: String? = null,
    val installingSince: Instant? = null,
    /** The last failed upgrade; cleared by a successful one. */
    val failedVersion: String? = null,
    val failedMessage: String? = null,
    val failedAt: Instant? = null,
)

/** Reads and writes the single row of `upgrade_state`, as [SettingsStore] does for `settings`. */
class UpgradeStateStore(private val db: Db) {
    fun get(): UpgradeState = db.queryOne("SELECT * FROM upgrade_state WHERE id = 1") {
        UpgradeState(
            it.getString("available_version"), it.getString("channel"), it.instantOrNull("checked_at"),
            it.getString("installing_version"), it.instantOrNull("installing_since"),
            it.getString("failed_version"), it.getString("failed_message"), it.instantOrNull("failed_at"),
        )
    } ?: UpgradeState()

    fun put(s: UpgradeState) {
        db.update(
            """INSERT INTO upgrade_state(id, available_version, channel, checked_at, installing_version, installing_since,
                 failed_version, failed_message, failed_at) VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (id) DO UPDATE SET available_version = EXCLUDED.available_version, channel = EXCLUDED.channel,
                 checked_at = EXCLUDED.checked_at, installing_version = EXCLUDED.installing_version,
                 installing_since = EXCLUDED.installing_since, failed_version = EXCLUDED.failed_version,
                 failed_message = EXCLUDED.failed_message, failed_at = EXCLUDED.failed_at""",
            s.availableVersion, s.channel, s.checkedAt, s.installingVersion, s.installingSince,
            s.failedVersion, s.failedMessage, s.failedAt,
        )
    }
}
