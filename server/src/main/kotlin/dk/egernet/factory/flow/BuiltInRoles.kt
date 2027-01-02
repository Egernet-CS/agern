package dk.egernet.factory.flow

import dk.egernet.factory.ADVISOR_KIND
import dk.egernet.factory.DEFAULT_PIPELINE_MODELS
import dk.egernet.factory.PIPELINE_ROLES
import dk.egernet.factory.SCREENSHOT_ROLES
import dk.egernet.factory.STEERABLE_ROLES
import dk.egernet.factory.db.RoleRecord

/** The roles that ship with Agern, in pipeline order: their prompt files and today's defaults, so an upgrade updates them. */
object BuiltInRoles {
    /** Name and short description of each; the descriptions are those of the web app's pipeline view. */
    private val TEXTS = mapOf(
        "spec-writer" to ("Spec writer" to "Reads the issue and the repo, writes a spec and posts it on the issue."),
        "builder" to ("Builder" to "Implements the spec on the run branch, commits; resumed with findings on CHANGES."),
        "security" to ("Security" to "Read-only review for vulnerabilities, auth and secrets."),
        "ux" to ("UX" to "Read-only review of flows and behaviour from the user’s side."),
        "ui-design" to ("UI design" to "Read-only review of visual consistency and states."),
        "code" to ("Code quality" to "Read-only review of correctness, tests and maintainability."),
        "approver" to ("Approver" to "Final gate: APPROVE squash-merges, ESCALATE hands over to a human."),
    )

    val all: List<RoleRecord> by lazy { PIPELINE_ROLES.map(::role) }

    /** Keys no custom role can have: the built-in ones, and the session kinds that are not pipeline roles. */
    val RESERVED_KEYS: Set<String> = PIPELINE_ROLES.toSet() + "chat" + ADVISOR_KIND

    fun get(key: String): RoleRecord? = all.firstOrNull { it.key == key }

    private fun role(key: String): RoleRecord {
        val (name, description) = TEXTS.getValue(key)
        val role = BUILT_IN_FLOW_ROLES.getValue(key)
        return RoleRecord(
            id = null, key = key, name = name, description = description, instructions = prompt(key),
            defaultModel = DEFAULT_PIPELINE_MODELS.getValue(key), access = role.access, output = role.output, capabilities = capabilities(key),
            ownerId = null, status = CatalogStatus.ACTIVE, builtIn = true,
        )
    }

    /** What the orchestrator grants each role. */
    private fun capabilities(key: String) = RoleCapabilities(
        sandbox = when (key) {
            "spec-writer" -> RoleSandbox.PLAN
            "builder" -> RoleSandbox.BUILD
            in SCREENSHOT_ROLES -> RoleSandbox.REVIEW
            else -> RoleSandbox.NONE
        },
        screenshots = key in SCREENSHOT_ROLES,
        images = key == "spec-writer" || key == "builder",
        messages = key in STEERABLE_ROLES,
    )

    private fun prompt(key: String): String =
        javaClass.getResourceAsStream("/prompts/$key.md")?.bufferedReader()?.use { it.readText() } ?: error("Missing resource prompts/$key.md")
}
