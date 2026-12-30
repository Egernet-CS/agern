package dk.egernet.factory.mcp

import dk.egernet.factory.security.Tokens
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * What an MCP bearer token may do. A per-process token belongs to one agent process ([sessionId]) of one owner in one
 * repo; a personal token ([personal]) belongs to a user and a project and has no session.
 */
data class McpGrant(
    val sessionId: UUID?,
    val ownerId: UUID,
    val repo: String,
    val runId: UUID?,
    val tools: Set<String>,
    val personal: PersonalTokenRef? = null,
    /**
     * Which of the run's sandboxes the `factory_sandbox_*` tools of this token address (docs/ARCHITECTURE.md §5 "Who gets
     * the tools"). Fixed by the server when the grant is issued, never taken from a tool's arguments.
     */
    val sandboxScope: SandboxScope = SandboxScope.BUILD,
    /** False for a personal token without that right: [McpRegistry.STARTS_WORK] is refused. */
    val mayStartWork: Boolean = true,
)

/**
 * [PLAN]: the spec-writer, `factory_sandbox_info` only; [BUILD]: the builder's read-write sandbox; [REVIEW]: the read-only
 * review sandbox of the ux and ui-design reviewers.
 */
enum class SandboxScope { PLAN, BUILD, REVIEW }

/** The personal token a grant comes from: for attribution only (never the token or its hash). */
data class PersonalTokenRef(val id: UUID, val name: String)

/** Per-process bearer tokens. Kept only in memory: they die with the process (and with the server). */
class McpRegistry {
    private val grants = ConcurrentHashMap<String, McpGrant>()

    fun issue(grant: McpGrant): String {
        val token = PREFIX + Tokens.random(32)
        grants[Tokens.sha256Hex(token)] = grant
        return token
    }

    fun lookup(token: String): McpGrant? = grants[Tokens.sha256Hex(token)]

    fun revoke(token: String) {
        grants.remove(Tokens.sha256Hex(token))
    }

    companion object {
        /** Makes a process token recognisable wherever it turns up ([dk.egernet.factory.security.Redactor]). */
        const val PREFIX = "agern_mcp_"
        val CHAT_TOOLS = setOf(
            "factory_list_issues", "factory_get_issue", "factory_create_issue", "factory_start_run", "factory_start_review_run",
            "factory_list_runs",
            "factory_get_run", "factory_approve_run", "factory_cancel_run", "factory_send_to_agent", "factory_request_software",
            "factory_list_releases", "factory_create_release", "factory_assign_issues", "factory_unassign_issues",
            "factory_approve_release", "factory_confirmation_status", "factory_generate_image", "factory_list_project_files",
            "factory_list_pulls", "factory_get_pull", "factory_fetch", "factory_push_branch", "factory_open_pull",
        )
        /**
         * What a personal token offers (docs/ARCHITECTURE.md §7 "Personal tokens"): the chat tools without the image tool,
         * which depends on a chat session (files on the server, selection in the chat, a budget per chat message), and
         * without the project files tool, whose paths are on the Agern server (docs/ARCHITECTURE.md §5 "Project files"), and
         * without the tools that work on a session's checkout.
         */
        val PERSONAL_TOOLS = CHAT_TOOLS - "factory_generate_image" - "factory_list_project_files" - "factory_fetch" - "factory_push_branch" - "factory_open_pull"
        /** What sets agents to work, or changes what they work on, without anybody confirming it in the web UI. */
        val STARTS_WORK = setOf(
            "factory_start_run", "factory_start_review_run", "factory_send_to_agent", "factory_assign_issues", "factory_unassign_issues",
        )
        val STAGE_TOOLS = setOf(
            "factory_get_issue", "factory_list_pulls", "factory_get_pull", "factory_fetch", "factory_request_software", "factory_list_project_files",
        )
    }
}
