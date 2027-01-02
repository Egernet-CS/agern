package dk.egernet.factory.db

import dk.egernet.factory.AppJson
import dk.egernet.factory.badRequest
import dk.egernet.factory.conflict
import dk.egernet.factory.flow.BuiltInRoles
import dk.egernet.factory.flow.CatalogRules
import dk.egernet.factory.flow.CatalogStatus
import dk.egernet.factory.flow.FlowRole
import dk.egernet.factory.flow.RoleAccess
import dk.egernet.factory.flow.RoleCapabilities
import dk.egernet.factory.flow.RoleOutput
import dk.egernet.factory.flow.RoleSandbox
import dk.egernet.factory.notFound
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/** A role, built-in or stored. A built-in one has no id, owner or times. */
data class RoleRecord(
    val id: UUID?, val key: String, val name: String, val description: String, val instructions: String, val defaultModel: String,
    val access: RoleAccess, val output: RoleOutput, val capabilities: RoleCapabilities,
    val ownerId: UUID?, val status: CatalogStatus,
    val proposedBySessionId: UUID? = null, val decidedBy: UUID? = null, val decidedAt: Instant? = null,
    val createdAt: Instant? = null, val updatedAt: Instant? = null,
    val builtIn: Boolean = false,
)

/** What a person or an agent writes about a role: everything but its key. */
data class RoleContent(
    val name: String, val description: String, val instructions: String, val defaultModel: String,
    val access: RoleAccess, val output: RoleOutput, val capabilities: RoleCapabilities = RoleCapabilities(),
)

/**
 * The library of roles all projects share (docs/ARCHITECTURE.md §6 "Flow definitions"): the built-in ones from the code,
 * then those in the database. A built-in role wins over a row with its key. The caller checks who may do what.
 */
class RoleStore(private val db: Db) {
    private fun map(rs: ResultSet) = RoleRecord(
        rs.uuid("id"), rs.getString("key"), rs.getString("name"), rs.getString("description"), rs.getString("instructions"),
        rs.getString("default_model"), rs.getString("access").let { v -> RoleAccess.entries.first { it.wire == v } },
        rs.getString("output").let { v -> RoleOutput.entries.first { it.wire == v } },
        AppJson.decodeFromString(RoleCapabilities.serializer(), rs.getString("capabilities")),
        rs.uuid("owner_id"), rs.catalogStatus(), rs.uuidOrNull("proposed_by_session_id"), rs.uuidOrNull("decided_by"), rs.instantOrNull("decided_at"),
        rs.instant("created_at"), rs.instant("updated_at"),
    )

    /** The role that has [key]; without one, the last proposal for it that was rejected. */
    fun get(key: String): RoleRecord? = BuiltInRoles.get(key)
        ?: db.queryOne("SELECT * FROM roles WHERE key = ? ORDER BY (status = 'rejected'), created_at DESC, id LIMIT 1", key, map = ::map)

    /** The built-in roles in pipeline order, then the active and proposed ones by key. */
    fun list(): List<RoleRecord> = BuiltInRoles.all +
        db.query("SELECT * FROM roles WHERE status <> 'rejected' ORDER BY key COLLATE \"C\"", map = ::map).filter { BuiltInRoles.get(it.key) == null }

    /** The lookup for `FlowDefinitions.parse`: active roles only. */
    fun flowRole(key: String): FlowRole? =
        get(key)?.takeIf { it.status == CatalogStatus.ACTIVE }?.let { FlowRole(it.key, it.access, it.output) }

    fun create(key: String, content: RoleContent, ownerId: UUID): RoleRecord = insert(key, content, ownerId, CatalogStatus.ACTIVE, null)

    /** [sessionId]: the chat that proposes the role, if it was one. */
    fun propose(key: String, content: RoleContent, ownerId: UUID, sessionId: UUID?): RoleRecord =
        insert(key, content, ownerId, CatalogStatus.PROPOSED, sessionId)

    private fun insert(key: String, content: RoleContent, ownerId: UUID, status: CatalogStatus, sessionId: UUID?): RoleRecord {
        CatalogRules.requireKey(key)
        if (key in BuiltInRoles.RESERVED_KEYS) throw conflict("The key \"$key\" is reserved", "key_reserved")
        validate(content)
        return orKeyTaken("role_key_taken", "A role with the key \"$key\" already exists") {
            db.queryOne(
                """INSERT INTO roles(id, key, name, description, instructions, default_model, access, output, capabilities, owner_id, status, proposed_by_session_id)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING *""",
                UUID.randomUUID(), key, *columns(content), ownerId, status.wire, sessionId, map = ::map,
            )!!
        }
    }

    /** Replaces everything but the key of an active role. */
    fun update(key: String, content: RoleContent): RoleRecord {
        refuseBuiltIn(key)
        validate(content)
        return db.queryOne(
            """UPDATE roles SET name = ?, description = ?, instructions = ?, default_model = ?, access = ?, output = ?, capabilities = ?, updated_at = now()
               WHERE key = ? AND status = 'active' RETURNING *""",
            *columns(content), key, map = ::map,
        ) ?: throw refused(key, "The role is not active", "not_active")
    }

    fun delete(key: String) {
        refuseBuiltIn(key)
        if (db.update("DELETE FROM roles WHERE key = ? AND status = 'active'", key) == 0) throw refused(key, "The role is not active", "not_active")
    }

    fun accept(key: String, by: UUID): RoleRecord = decide(key, by, CatalogStatus.ACTIVE)
    fun reject(key: String, by: UUID): RoleRecord = decide(key, by, CatalogStatus.REJECTED)

    private fun decide(key: String, by: UUID, status: CatalogStatus): RoleRecord {
        refuseBuiltIn(key)
        return db.queryOne(
            "UPDATE roles SET status = ?, decided_by = ?, decided_at = now(), updated_at = now() WHERE key = ? AND status = 'proposed' RETURNING *",
            status.wire, by, key, map = ::map,
        ) ?: throw refused(key, "The role has no open proposal", "not_proposed")
    }

    private fun refuseBuiltIn(key: String) {
        if (BuiltInRoles.get(key) != null) throw conflict("The role \"$key\" is built in; duplicate it to change it", "built_in")
    }

    /** Why nothing was changed: there is no such role, or its status does not allow it. */
    private fun refused(key: String, message: String, code: String) =
        if (get(key) == null) notFound("There is no role \"$key\"") else conflict(message, code)

    /** In the order name, description, instructions, default_model, access, output, capabilities. */
    private fun columns(r: RoleContent): Array<Any?> = arrayOf(
        r.name, r.description, r.instructions, r.defaultModel, r.access.wire, r.output.wire,
        JsonbParam(AppJson.encodeToString(RoleCapabilities.serializer(), r.capabilities)),
    )

    private fun validate(r: RoleContent) {
        CatalogRules.requireTexts(r.name, r.description)
        if (r.instructions.isBlank()) throw badRequest("The instructions must not be blank")
        if (r.instructions.toByteArray(Charsets.UTF_8).size > MAX_INSTRUCTIONS_BYTES) {
            throw badRequest("The instructions must be at most ${MAX_INSTRUCTIONS_BYTES / 1024} KiB")
        }
        CatalogRules.requireStorable("instructions", r.instructions)
        if (!MODEL_RE.matches(r.defaultModel)) throw badRequest("Invalid model")
        // A reviewer or approver that commits would change what was reviewed.
        if (r.output != RoleOutput.TEXT && r.access != RoleAccess.READ_ONLY) {
            throw badRequest("A role with output `${r.output.wire}` must have `${RoleAccess.READ_ONLY.wire}` access")
        }
        if (r.capabilities.sandbox == RoleSandbox.BUILD && r.access != RoleAccess.WRITE) {
            throw badRequest("The sandbox `build` needs `${RoleAccess.WRITE.wire}` access")
        }
        if (r.capabilities.messages && r.output != RoleOutput.TEXT) {
            throw badRequest("A role with output `${r.output.wire}` cannot accept messages")
        }
    }

    companion object {
        const val MAX_INSTRUCTIONS_BYTES = 64 * 1024
    }
}

internal fun ResultSet.catalogStatus(): CatalogStatus = getString("status").let { v -> CatalogStatus.entries.first { it.wire == v } }

/** Runs [block], whose unique index on keys says that a key is in use. */
internal fun <T> orKeyTaken(code: String, message: String, block: () -> T): T = try {
    block()
} catch (e: SQLException) {
    if (e.sqlState == "23505") throw conflict(message, code)
    throw e
}
