package dk.egernet.factory

import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaId
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import dk.egernet.factory.flow.BUILT_IN_FLOW_ROLES
import dk.egernet.factory.flow.BuiltInFlows
import dk.egernet.factory.flow.FlowDefinitions
import dk.egernet.factory.flow.ParsedFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Valid flows that together use every kind and optional field, for the validator and the JSON Schema. */
internal object FlowSamples {
    private const val BUILD = """{"id":"build","kind":"agent","title":"Build","role":"builder"}"""
    private const val PLAN = """{"id":"plan","kind":"agent","title":"Plan","role":"spec-writer"}"""
    private const val WAIT = """{"id":"wait","kind":"human","title":"Wait"}"""
    private const val REVIEW = """{"id":"review","kind":"review","title":"Review","roles":["code"]}"""

    val standard: String = checkNotNull(javaClass.getResourceAsStream("/flows/standard.json")).bufferedReader().use { it.readText() }

    /** Every kind, with every optional field. */
    const val FULL = """{"formatVersion":1,"onSuccess":"open-pr","steps":[
        {"id":"plan","kind":"agent","title":"Plan","description":"Two\nlines","role":"spec-writer","inputs":[],"postAsComment":true},
        {"id":"ok","kind":"human","title":"Look at the plan","description":""},
        {"id":"build","kind":"agent","title":"Build","description":"Build it","role":"builder","inputs":["plan"],"postAsComment":false},
        {"id":"review","kind":"review","title":"Review 🌰","description":"Read it","roles":["code","ux"],"inputs":["plan","build"],
         "onChanges":{"fixStep":"build","maxRounds":3}},
        {"id":"approve","kind":"approval","title":"Approve","description":"Decide","role":"approver","inputs":["review"]}]}"""

    val valid: List<String> = listOf(
        standard,
        FULL,
        flow(BUILD),
        // A human and a read-only agent before the first write step
        flow(WAIT, PLAN, BUILD, REVIEW),
        // Two write steps
        flow(BUILD, REVIEW, BUILD.replace("\"build\"", "\"polish\"")),
        // Two review steps, one without onChanges
        flow(
            BUILD, REVIEW,
            """{"id":"again","kind":"review","title":"Again","roles":["ux"],"onChanges":{"fixStep":"build","maxRounds":0}}""",
        ),
        flow(BUILD).replace("merge", "open-pr"),
        // Integral numbers in another notation
        flow(BUILD, REVIEW.dropLast(1) + ""","onChanges":{"fixStep":"build","maxRounds":2.0}}""").replace("\"formatVersion\":1", "\"formatVersion\":1.0"),
    )

    fun flow(vararg steps: String) = """{"formatVersion":1,"onSuccess":"merge","steps":[${steps.joinToString(",")}]}"""
}

/** `flows/flow.schema.json` (docs/FLOWS.md "JSON Schema"): what the validator accepts passes, structural errors fail. */
class FlowSchemaTest {
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
    /** `losslessNarrowing`: 1.0 is an integer, as draft 2020-12 says. */
    private val schema = factory.getSchema(BuiltInFlows.schema, SchemaValidatorsConfig.builder().losslessNarrowing(true).build())

    private fun problems(json: String) = schema.validate(json, InputFormat.JSON).map { it.toString() }

    private fun assertRefused(json: String) {
        assertTrue(problems(json).isNotEmpty(), "The schema accepts $json")
        assertIs<ParsedFlow.Invalid>(FlowDefinitions.parse(json) { BUILT_IN_FLOW_ROLES[it] })
    }

    /** [FlowSamples.FULL] with one change that must hit. */
    private fun full(old: String, new: String): String {
        assertTrue(old in FlowSamples.FULL, old)
        return FlowSamples.FULL.replaceFirst(old, new)
    }

    @Test
    fun `the schema is valid against the draft 2020-12 meta-schema`() {
        val meta = factory.getSchema(SchemaLocation.of(SchemaId.V202012))
        assertEquals(emptyList(), meta.validate(BuiltInFlows.schema, InputFormat.JSON).map { it.toString() })
    }

    @Test
    fun `valid flows pass, as written and as toJson writes them`() {
        for (json in FlowSamples.valid) {
            assertEquals(emptyList(), problems(json), json)
            val parsed = assertIs<ParsedFlow.Valid>(FlowDefinitions.parse(json) { BUILT_IN_FLOW_ROLES[it] })
            assertEquals(emptyList(), problems(parsed.definition.toJson().toString()), json)
        }
    }

    @Test
    fun `unknown and missing fields fail`() {
        assertRefused(full("\"onSuccess\"", "\"name\":\"x\",\"onSuccess\""))
        assertRefused(full("\"kind\":\"human\"", "\"kind\":\"human\",\"inputs\":[]"))
        assertRefused(full("\"fixStep\"", "\"x\":1,\"fixStep\""))
        assertRefused(full("\"title\":\"Build\",", ""))
        assertRefused(full("\"onSuccess\":\"open-pr\",", ""))
    }

    @Test
    fun `wrong types and values fail`() {
        assertRefused(full("\"formatVersion\":1", "\"formatVersion\":\"1\""))
        assertRefused(full("\"formatVersion\":1", "\"formatVersion\":2"))
        assertRefused(full("open-pr", "deploy"))
        assertRefused(full("\"human\"", "\"robot\""))
        assertRefused(full("\"postAsComment\":true", "\"postAsComment\":\"true\""))
        assertRefused(full("\"Build it\"", "null"))
        for (rounds in listOf("11", "-1", "1.5", "\"admin\"", "null")) assertRefused(full("\"maxRounds\":3", "\"maxRounds\":$rounds"))
    }

    @Test
    fun `bad ids, titles and descriptions fail`() {
        for (id in listOf("Ok", "1a", "a_b", "a" + "b".repeat(41))) assertRefused(full("\"id\":\"ok\"", "\"id\":\"$id\""))
        for (title in listOf("", "  ", "a\\nb", "x".repeat(81))) assertRefused(full("\"title\":\"Build\"", "\"title\":\"$title\""))
        for (text in listOf("a\\u0000b", "x".repeat(2001))) assertRefused(full("Build it", text))
    }

    @Test
    fun `too many steps, and too many, no or repeated roles fail`() {
        val build = """{"id":"build","kind":"agent","title":"Build","role":"builder"}"""
        val waits = Array(20) { """{"id":"w$it","kind":"human","title":"Wait"}""" }
        assertRefused(FlowSamples.flow())
        assertRefused(FlowSamples.flow(build, *waits))
        for (roles in listOf("[]", (1..9).joinToString(",", "[", "]") { "\"r$it\"" }, """["code","code"]""")) {
            assertRefused(full("""["code","ux"]""", roles))
        }
    }
}
