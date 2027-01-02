package dk.egernet.factory.flow

import dk.egernet.factory.db.RoleRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * The flow a run was started with and every role it uses, as they were then (docs/ARCHITECTURE.md §6 "Flow definitions"):
 * editing a flow or a role never changes a run. [version] is null for a built-in flow.
 */
@Serializable
data class FlowSnapshot(val key: String, val name: String, val version: Int?, val definition: JsonObject, val roles: List<RoleSnapshot>)

@Serializable
data class RoleSnapshot(
    val key: String, val name: String, val description: String, val instructions: String, val defaultModel: String,
    val access: RoleAccess, val output: RoleOutput, val capabilities: RoleCapabilities,
) {
    companion object {
        fun of(role: RoleRecord) = RoleSnapshot(
            role.key, role.name, role.description, role.instructions, role.defaultModel, role.access, role.output, role.capabilities,
        )
    }
}
