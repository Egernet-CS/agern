package dk.egernet.factory.flow

/** The flow definitions and the JSON Schema that ship with Agern (`resources/flows/`). */
object BuiltInFlows {
    /** Today's pipeline. An invalid resource is a programming error, so reading it throws. */
    val standard: FlowDefinition by lazy {
        when (val parsed = FlowDefinitions.parse(resource("standard.json")) { BUILT_IN_FLOW_ROLES[it] }) {
            is ParsedFlow.Valid -> parsed.definition
            is ParsedFlow.Invalid -> error("flows/standard.json is invalid: ${parsed.errors.joinToString("; ") { "${it.path}: ${it.message}" }}")
        }
    }

    /** The JSON Schema (draft 2020-12) of the format's structure; see docs/FLOWS.md for what it does not check. */
    val schema: String by lazy { resource("flow.schema.json") }

    private fun resource(name: String): String =
        javaClass.getResourceAsStream("/flows/$name")?.bufferedReader()?.use { it.readText() } ?: error("Missing resource flows/$name")
}
