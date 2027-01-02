package dk.egernet.factory.flow

import dk.egernet.factory.REVIEWER_ROLES

/** Whether a role may change files and commit on the run branch. */
enum class RoleAccess(val wire: String) {
    READ_ONLY("read_only"),
    WRITE("write"),
}

/** What a role answers with: free text, or one of the structured verdicts (docs/ARCHITECTURE.md §6 "Verdicts"). */
enum class RoleOutput(val wire: String) {
    TEXT("text"),
    REVIEW("review"),
    APPROVAL("approval"),
}

/** What the flow validator needs to know about a role. */
data class FlowRole(val key: String, val access: RoleAccess, val output: RoleOutput)

/** The roles of today's pipeline, by key. */
val BUILT_IN_FLOW_ROLES: Map<String, FlowRole> = buildList<FlowRole> {
    add(FlowRole("spec-writer", RoleAccess.READ_ONLY, RoleOutput.TEXT))
    add(FlowRole("builder", RoleAccess.WRITE, RoleOutput.TEXT))
    REVIEWER_ROLES.forEach { add(FlowRole(it, RoleAccess.READ_ONLY, RoleOutput.REVIEW)) }
    add(FlowRole("approver", RoleAccess.READ_ONLY, RoleOutput.APPROVAL))
}.associateBy { it.key }
