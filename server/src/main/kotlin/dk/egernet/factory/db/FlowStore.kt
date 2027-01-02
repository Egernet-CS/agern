package dk.egernet.factory.db

import dk.egernet.factory.AppJson
import dk.egernet.factory.conflict
import dk.egernet.factory.flow.BuiltInFlows
import dk.egernet.factory.flow.CatalogRules
import dk.egernet.factory.flow.CatalogStatus
import dk.egernet.factory.flow.FlowDefinition
import dk.egernet.factory.flow.FlowSource
import dk.egernet.factory.notFound
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** A flow of [repo], built-in or stored. The built-in one has no id, owner, version or times. */
data class FlowRecord(
    val id: UUID?, val repo: String, val key: String, val name: String, val description: String, val ownerId: UUID?,
    val archived: Boolean,
    /** The version in use; null for a built-in flow and while the flow itself is only proposed or was rejected. */
    val currentVersion: Int?,
    val status: CatalogStatus, val createdVia: FlowSource?,
    val proposedBySessionId: UUID? = null, val decidedBy: UUID? = null, val decidedAt: Instant? = null,
    val createdAt: Instant? = null, val updatedAt: Instant? = null,
    val builtIn: Boolean = false,
)

/** One version of a flow. [definition] was valid when it was stored; the roles it names may have changed since. */
data class FlowVersionRecord(
    val flowId: UUID, val version: Int, val definition: JsonObject,
    /** Whether the version was accepted, not whether it is in use: that says [FlowRecord.currentVersion]. */
    val status: CatalogStatus,
    val createdBy: UUID, val createdAt: Instant,
    val proposedBySessionId: UUID?, val decidedBy: UUID?, val decidedAt: Instant?,
)

/**
 * The flows of each project and their versions (docs/ARCHITECTURE.md §6 "Flow definitions"): the built-in `standard` from
 * the code, then those in the database. Repository names are compared without regard to letter case; a workspace
 * project's flows belong to the workspace repository. The caller validates definitions and checks who may do what.
 */
class FlowStore(private val db: Db) {
    private fun map(rs: ResultSet) = FlowRecord(
        rs.uuid("id"), rs.getString("repo"), rs.getString("key"), rs.getString("name"), rs.getString("description"), rs.uuid("owner_id"),
        rs.getBoolean("archived"), rs.intOrNull("current_version"), rs.catalogStatus(),
        rs.getString("created_via").let { v -> FlowSource.entries.first { it.wire == v } },
        rs.uuidOrNull("proposed_by_session_id"), rs.uuidOrNull("decided_by"), rs.instantOrNull("decided_at"),
        rs.instant("created_at"), rs.instant("updated_at"),
    )

    private fun mapVersion(rs: ResultSet) = FlowVersionRecord(
        rs.uuid("flow_id"), rs.getInt("version"), AppJson.parseToJsonElement(rs.getString("definition")).jsonObject, rs.catalogStatus(),
        rs.uuid("created_by"), rs.instant("created_at"),
        rs.uuidOrNull("proposed_by_session_id"), rs.uuidOrNull("decided_by"), rs.instantOrNull("decided_at"),
    )

    private fun standard(repo: String) = FlowRecord(
        id = null, repo = repo, key = STANDARD, name = "Standard", description = "The built-in pipeline: spec, build, four reviews and approval.",
        ownerId = null, archived = false, currentVersion = null, status = CatalogStatus.ACTIVE, createdVia = null, builtIn = true,
    )

    // ------------------------------------------------------------ reading

    /** The flow of [repo] that has [key]; without one, the last proposal for it that was rejected. */
    fun get(repo: String, key: String): FlowRecord? = if (key == STANDARD) standard(repo) else db.queryOne(BY_KEY, repo, key, map = ::map)

    fun byId(id: UUID): FlowRecord? = db.queryOne("SELECT * FROM flows WHERE id = ?", id, map = ::map)

    /** `standard`, then the active and proposed flows of [repo] by key. */
    fun list(repo: String, includeArchived: Boolean = false): List<FlowRecord> = listOf(standard(repo)) + db.query(
        """SELECT * FROM flows WHERE lower(repo) = lower(?) AND key <> ? AND status <> 'rejected' AND (NOT archived OR ?)
           ORDER BY key COLLATE "C"""",
        repo, STANDARD, includeArchived, map = ::map,
    )

    /** Every version of a flow, oldest first; none for `standard`, which has no versions. */
    fun versions(repo: String, key: String): List<FlowVersionRecord> {
        val id = (get(repo, key) ?: throw unknown(key)).id ?: return emptyList()
        return db.query("SELECT * FROM flow_versions WHERE flow_id = ? ORDER BY version", id, map = ::mapVersion)
    }

    fun version(repo: String, key: String, version: Int): FlowVersionRecord {
        val id = (get(repo, key) ?: throw unknown(key)).id
        return id?.let { db.queryOne("SELECT * FROM flow_versions WHERE flow_id = ? AND version = ?", it, version, map = ::mapVersion) }
            ?: throw notFound("The flow \"$key\" has no version $version")
    }

    /** The definition in use. A flow that is only proposed has none. */
    fun definition(repo: String, key: String): JsonObject {
        val flow = get(repo, key) ?: throw unknown(key)
        if (flow.builtIn) return BuiltInFlows.standard.toJson()
        return version(repo, key, flow.currentVersion ?: throw notFound("The flow \"$key\" has no version in use")).definition
    }

    // ------------------------------------------------------------ changing

    fun create(
        repo: String, key: String, name: String, description: String, definition: FlowDefinition, ownerId: UUID, via: FlowSource,
    ): FlowRecord = insert(repo, key, name, description, definition, ownerId, via, CatalogStatus.ACTIVE, null)

    /** [sessionId]: the chat that proposes the flow, if it was one. */
    fun propose(
        repo: String, key: String, name: String, description: String, definition: FlowDefinition, ownerId: UUID, via: FlowSource, sessionId: UUID?,
    ): FlowRecord = insert(repo, key, name, description, definition, ownerId, via, CatalogStatus.PROPOSED, sessionId)

    private fun insert(
        repo: String, key: String, name: String, description: String, definition: FlowDefinition, ownerId: UUID, via: FlowSource,
        status: CatalogStatus, sessionId: UUID?,
    ): FlowRecord {
        CatalogRules.requireKey(key)
        if (key == STANDARD) throw conflict("The key \"$key\" is reserved", "key_reserved")
        CatalogRules.requireTexts(name, description)
        val id = UUID.randomUUID()
        return orKeyTaken("flow_key_taken", "A flow with the key \"$key\" already exists in this project") {
            db.tx { c ->
                c.run(
                    """INSERT INTO flows(id, repo, key, name, description, owner_id, status, created_via, proposed_by_session_id)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    id, repo, key, name, description, ownerId, status.wire, via.wire, sessionId,
                )
                insertVersion(c, id, definition, status, ownerId, sessionId)
                if (status == CatalogStatus.ACTIVE) c.run("UPDATE flows SET current_version = 1 WHERE id = ?", id)
                read(c, id)
            }
        }
    }

    /** Stores [definition] as the next version and puts it into use. */
    fun addVersion(repo: String, key: String, definition: FlowDefinition, by: UUID): FlowVersionRecord = change(repo, key) { c, flow ->
        requireOpen(flow)
        val version = insertVersion(c, flow.id!!, definition, CatalogStatus.ACTIVE, by, null)
        c.run("UPDATE flows SET current_version = ?, updated_at = now() WHERE id = ?", version.version, flow.id)
        version
    }

    /** Stores [definition] as the next version, which a person then accepts or rejects; the version in use stays. */
    fun proposeVersion(repo: String, key: String, definition: FlowDefinition, by: UUID, sessionId: UUID?): FlowVersionRecord =
        change(repo, key) { c, flow ->
            requireOpen(flow)
            if (proposedVersion(c, flow.id!!) != null) throw conflict("The flow already has an open proposal", "proposal_pending")
            insertVersion(c, flow.id, definition, CatalogStatus.PROPOSED, by, sessionId)
        }

    /** Accepts the open proposal and puts it into use, also when a newer version was saved in the meantime. */
    fun accept(repo: String, key: String, by: UUID): FlowRecord = decide(repo, key, by, CatalogStatus.ACTIVE)

    /** Rejects the open proposal: the proposed version, and the flow when it was only proposed itself. */
    fun reject(repo: String, key: String, by: UUID): FlowRecord = decide(repo, key, by, CatalogStatus.REJECTED)

    private fun decide(repo: String, key: String, by: UUID, status: CatalogStatus): FlowRecord = change(repo, key) { c, flow ->
        val version = proposedVersion(c, flow.id!!) ?: throw conflict("The flow has no open proposal", "not_proposed")
        val accepted = status == CatalogStatus.ACTIVE
        if (accepted) requireNotArchived(flow)
        c.run("UPDATE flow_versions SET status = ?, decided_by = ?, decided_at = now() WHERE flow_id = ? AND version = ?", status.wire, by, flow.id, version)
        if (flow.status == CatalogStatus.PROPOSED) {
            c.run("UPDATE flows SET status = ?, decided_by = ?, decided_at = now(), updated_at = now() WHERE id = ?", status.wire, by, flow.id)
        }
        if (accepted) c.run("UPDATE flows SET current_version = ?, updated_at = now() WHERE id = ?", version, flow.id)
        read(c, flow.id)
    }

    /** Takes a flow out of use. Its versions stay, because runs refer to them, and so does its key. */
    fun archive(repo: String, key: String): FlowRecord = change(repo, key) { c, flow ->
        requireActive(flow)
        c.run("UPDATE flows SET archived = true, updated_at = now() WHERE id = ? AND NOT archived", flow.id)
        read(c, flow.id!!)
    }

    /** Runs [block] with the flow's row locked, so that version numbers and decisions cannot race. */
    private fun <T> change(repo: String, key: String, block: (Connection, FlowRecord) -> T): T {
        if (key == STANDARD) throw conflict("The flow \"$key\" is built in; duplicate it to change it", "built_in")
        return db.tx { c -> block(c, c.one("$BY_KEY FOR UPDATE", repo, key, map = ::map) ?: throw unknown(key)) }
    }

    private fun requireActive(flow: FlowRecord) {
        if (flow.status != CatalogStatus.ACTIVE) throw conflict("The flow is not active", "not_active")
    }

    private fun requireNotArchived(flow: FlowRecord) {
        if (flow.archived) throw conflict("The flow is archived", "flow_archived")
    }

    private fun requireOpen(flow: FlowRecord) {
        requireActive(flow)
        requireNotArchived(flow)
    }

    private fun unknown(key: String) = notFound("This project has no flow \"$key\"")

    private fun read(c: Connection, id: UUID): FlowRecord = c.one("SELECT * FROM flows WHERE id = ?", id, map = ::map)!!

    private fun proposedVersion(c: Connection, id: UUID): Int? =
        c.one("SELECT version FROM flow_versions WHERE flow_id = ? AND status = 'proposed'", id) { it.getInt("version") }

    private fun insertVersion(
        c: Connection, id: UUID, definition: FlowDefinition, status: CatalogStatus, by: UUID, sessionId: UUID?,
    ): FlowVersionRecord = c.one(
        """INSERT INTO flow_versions(flow_id, version, definition, status, created_by, proposed_by_session_id)
           VALUES (?, (SELECT coalesce(max(version), 0) + 1 FROM flow_versions WHERE flow_id = ?), ?, ?, ?, ?) RETURNING *""",
        id, id, JsonbParam(definition.toJson().toString()), status.wire, by, sessionId, map = ::mapVersion,
    )!!

    private fun Connection.run(sql: String, vararg params: Any?): Int = prepare(sql, params).use { it.executeUpdate() }

    private fun <T> Connection.one(sql: String, vararg params: Any?, map: (ResultSet) -> T): T? =
        prepare(sql, params).use { ps -> ps.executeQuery().use { rs -> if (rs.next()) map(rs) else null } }

    companion object {
        /** The key of the built-in flow, reserved in every project. */
        const val STANDARD = "standard"

        private const val BY_KEY =
            "SELECT * FROM flows WHERE lower(repo) = lower(?) AND key = ? ORDER BY (status = 'rejected'), created_at DESC, id LIMIT 1"
    }
}
