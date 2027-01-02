package dk.egernet.factory.flow

import dk.egernet.factory.badRequest

/** The state of a stored role, flow or flow version (docs/ARCHITECTURE.md §6 "Flow definitions"). */
enum class CatalogStatus(val wire: String) {
    ACTIVE("active"),

    /** Waits for a person's decision, which is final. */
    PROPOSED("proposed"),
    REJECTED("rejected"),
}

/** Where a flow came from. */
enum class FlowSource(val wire: String) {
    UI("ui"),
    API("api"),
    IMPORT("import"),
    MCP("mcp"),
}

/** What roles and flows have in common: the limits of their key, name and description. */
internal object CatalogRules {
    fun requireKey(key: String) {
        if (!SLUG_RE.matches(key)) throw badRequest("The key must be $SLUG")
    }

    /** The limits are those of a step's title and description in a flow definition. */
    fun requireTexts(name: String, description: String) {
        if (name.isBlank()) throw badRequest("The name must not be blank")
        requireLength("name", name, FlowDefinitions.TITLE_CAP)
        requireLength("description", description, FlowDefinitions.DESCRIPTION_CAP)
        requireStorable("name", name)
        requireStorable("description", description)
    }

    /** PostgreSQL cannot store U+0000. */
    fun requireStorable(field: String, text: String) {
        if ('\u0000' in text) throw badRequest("The $field must not contain the character U+0000")
    }

    private fun requireLength(field: String, text: String, cap: Int) {
        if (text.codePointCount(0, text.length) > cap) throw badRequest("The $field must be at most $cap characters")
    }
}
