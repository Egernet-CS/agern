package dk.egernet.factory

import dk.egernet.factory.flow.BUILT_IN_FLOW_ROLES
import dk.egernet.factory.flow.BuiltInFlows
import dk.egernet.factory.flow.FlowDefinition
import dk.egernet.factory.flow.FlowDefinitions
import dk.egernet.factory.flow.FlowError
import dk.egernet.factory.flow.FlowRole
import dk.egernet.factory.flow.FlowStep
import dk.egernet.factory.flow.MaxRounds
import dk.egernet.factory.flow.OnChanges
import dk.egernet.factory.flow.OnSuccess
import dk.egernet.factory.flow.ParsedFlow
import dk.egernet.factory.flow.RoleAccess
import dk.egernet.factory.flow.RoleOutput
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The flow definition format (docs/FLOWS.md): parsing, every validation rule and the built-in `standard`, pure. */
class FlowDefinitionTest {
    private val slug = "a lower-case letter followed by at most 40 lower-case letters, digits or `-`"
    private val writeStep = "(an `agent` step whose role has `write` access)"
    private val stepCount = "Must be an array of 1 to 20 steps"
    private val noWriteStep = "Must have at least one write step $writeStep"
    private val maxRounds = "an integer from 0 to 10, or `\"user\"`"

    /** The built-in roles, and verdict roles that (wrongly) may write. */
    private val roles = BUILT_IN_FLOW_ROLES + listOf(
        FlowRole("writing-reviewer", RoleAccess.WRITE, RoleOutput.REVIEW),
        FlowRole("writing-approver", RoleAccess.WRITE, RoleOutput.APPROVAL),
    ).associateBy { it.key }

    private val build = """{"id":"build","kind":"agent","title":"Build","role":"builder"}"""
    private val plan = """{"id":"plan","kind":"agent","title":"Plan","role":"spec-writer"}"""
    private val wait = """{"id":"wait","kind":"human","title":"Wait"}"""
    private val review = """{"id":"review","kind":"review","title":"Review","roles":["code"]}"""
    private val approve = """{"id":"approve","kind":"approval","title":"Approve","role":"approver"}"""

    private fun flow(vararg steps: String) = """{"formatVersion":1,"onSuccess":"merge","steps":[${steps.joinToString(",")}]}"""

    /** A build step with [fields] added. */
    private fun build(fields: String) = build.dropLast(1) + ",$fields}"
    private fun review(fields: String) = review.dropLast(1) + ",$fields}"
    private fun reviewBy(roles: String) = review.replace("""["code"]""", roles)
    private fun fix(fixStep: String, rounds: String = "1") = review(""""onChanges":{"fixStep":"$fixStep","maxRounds":$rounds}""")
    private fun titled(title: String) = build.replace("\"Build\"", title)

    private fun parse(json: String) = FlowDefinitions.parse(json) { roles[it] }

    private fun valid(json: String): FlowDefinition {
        val parsed = parse(json)
        return assertIs<ParsedFlow.Valid>(parsed, parsed.toString()).definition
    }

    private fun assertErrors(json: String, vararg errors: Pair<String, String>) {
        val parsed = assertIs<ParsedFlow.Invalid>(parse(json))
        assertEquals(errors.map { FlowError(it.first, it.second) }, parsed.errors)
    }

    @Test
    fun `standard is today's pipeline`() {
        val expected = FlowDefinition(
            OnSuccess.MERGE,
            listOf(
                FlowStep.Agent(
                    "spec", "Write spec", "Read the issue and the repo and write a short spec.", role = "spec-writer", postAsComment = true,
                ),
                FlowStep.Agent("build", "Build", "Implement the spec on the run branch.", role = "builder", inputs = listOf("spec")),
                FlowStep.Review(
                    "review", "Review", roles = REVIEWER_ROLES, inputs = listOf("spec", "build"),
                    onChanges = OnChanges("build", MaxRounds.User),
                ),
                FlowStep.Approval("approve", "Approve", role = "approver", inputs = listOf("spec", "review")),
            ),
        )
        assertEquals(expected, BuiltInFlows.standard)
        val inOrder = BuiltInFlows.standard.steps.flatMap {
            when (it) {
                is FlowStep.Agent -> listOf(it.role)
                is FlowStep.Review -> it.roles
                is FlowStep.Approval -> listOf(it.role)
                is FlowStep.Human -> emptyList()
            }
        }
        assertEquals(PIPELINE_ROLES, inOrder)
        assertEquals(PIPELINE_ROLES.toSet(), BUILT_IN_FLOW_ROLES.keys)
    }

    @Test
    fun `toJson leaves out defaults and parses back to an equal definition`() {
        for (json in FlowSamples.valid) {
            val definition = valid(json)
            assertEquals(ParsedFlow.Valid(definition), FlowDefinitions.parse(definition.toJson()) { roles[it] })
        }
        assertEquals(AppJson.parseToJsonElement(flow(build, review, approve)), valid(flow(build, review, approve)).toJson())
        assertEquals(
            AppJson.parseToJsonElement(flow(build)),
            valid(flow(build(""""inputs":[],"postAsComment":false"""))).toJson(),
        )
    }

    @Test
    fun `valid flows are accepted`() {
        FlowSamples.valid.forEach { valid(it) }
        assertEquals(OnSuccess.OPEN_PR, valid(flow(build).replace("merge", "open-pr")).onSuccess)
    }

    @Test
    fun `text that is no JSON object gives one error at the root`() {
        for (text in listOf("", "{", "{\"a\":1} x", "\u0000")) {
            val error = assertIs<ParsedFlow.Invalid>(parse(text)).errors.single()
            assertEquals("", error.path)
            assertTrue(error.message.startsWith("Not valid JSON"), error.message)
        }
        for (text in listOf("[]", "1", "null", "\"x\"")) assertErrors(text, "" to "Must be a JSON object")
    }

    @Test
    fun `very deep nesting never throws`() {
        assertIs<ParsedFlow.Invalid>(parse("[".repeat(200_000)))
        assertIs<ParsedFlow.Invalid>(parse("{\"a\":".repeat(40_000)))
    }

    @Test
    fun `text over 256 KiB is refused, counted in bytes`() {
        val json = flow(build)
        valid(json + " ".repeat(FlowDefinitions.MAX_BYTES - json.length))
        assertErrors(json + " ".repeat(FlowDefinitions.MAX_BYTES - json.length + 1), "" to "Must be at most 256 KiB")
        assertErrors("\"" + "é".repeat(FlowDefinitions.MAX_BYTES / 2) + "\"", "" to "Must be at most 256 KiB")
    }

    @Test
    fun `missing top-level fields`() {
        assertErrors(
            "{}",
            "formatVersion" to "Required; must be the integer 1",
            "onSuccess" to "Required; must be `merge` or `open-pr`",
            "steps" to "Required; must be an array of 1 to 20 steps",
        )
    }

    @Test
    fun `missing step fields`() {
        val kind = "Required; must be `agent`, `review`, `approval` or `human`"
        val title = "Required; must be a string of 1 to 80 characters"
        assertErrors(
            flow(build, "{}"),
            "steps[1].id" to "Required; must be $slug",
            "steps[1].kind" to kind,
            "steps[1].title" to title,
        )
        assertErrors(flow(build, """{"id":"a","kind":"agent","title":"A"}"""), "steps[1].role" to "Required; must be a role key")
        assertErrors(
            flow(build, """{"id":"a","kind":"review","title":"A"}"""),
            "steps[1].roles" to "Required; must be an array of 1 to 8 role keys",
        )
        assertErrors(flow(build, """{"id":"a","kind":"approval","title":"A"}"""), "steps[1].role" to "Required; must be a role key")
        assertErrors(
            flow(build, review(""""onChanges":{}""")),
            "steps[1].onChanges.fixStep" to "Required; must be the id of an earlier write step",
            "steps[1].onChanges.maxRounds" to "Required; must be $maxRounds",
        )
    }

    @Test
    fun `unknown fields at each level, and fields of another kind`() {
        assertErrors(flow(build).dropLast(1) + ""","name":"x"}""", "name" to "Unknown field; allowed here: `formatVersion`, `onSuccess`, `steps`")
        assertErrors(
            flow(build(""""model":"opus"""")),
            "steps[0].model" to "Unknown field; allowed here: `id`, `kind`, `title`, `description`, `role`, `inputs`, `postAsComment`",
        )
        assertErrors(
            flow(build, review(""""postAsComment":true""")),
            "steps[1].postAsComment" to "Unknown field; allowed here: `id`, `kind`, `title`, `description`, `roles`, `inputs`, `onChanges`",
        )
        assertErrors(
            flow(build, approve.dropLast(1) + ""","onChanges":{}}"""),
            "steps[1].onChanges" to "Unknown field; allowed here: `id`, `kind`, `title`, `description`, `role`, `inputs`",
        )
        assertErrors(
            flow(build, wait.dropLast(1) + ""","inputs":[]}"""),
            "steps[1].inputs" to "Unknown field; allowed here: `id`, `kind`, `title`, `description`",
        )
        assertErrors(
            flow(build, review(""""onChanges":{"fixStep":"build","maxRounds":1,"x":1}""")),
            "steps[1].onChanges.x" to "Unknown field; allowed here: `fixStep`, `maxRounds`",
        )
    }

    @Test
    fun `wrong types, and null is one`() {
        for (wrong in listOf("null", "7", "true", "[]", "{}", "abc")) {
            assertErrors(flow(build).replace("\"merge\"", wrong), "onSuccess" to "Must be `merge` or `open-pr`")
            assertErrors(flow(build, wait.replace("\"wait\"", wrong)), "steps[1].id" to "Must be $slug")
            assertErrors(
                flow(build, wait.replace("\"human\"", wrong)), "steps[1].kind" to "Must be `agent`, `review`, `approval` or `human`",
            )
            assertErrors(flow(titled(wrong)), "steps[0].title" to "Must be a string")
            assertErrors(flow(build(""""description":$wrong""")), "steps[0].description" to "Must be a string")
            assertErrors(flow(build, approve.replace("\"approver\"", wrong)), "steps[1].role" to "Must be a role key: $slug")
            assertErrors(flow(build, reviewBy("[$wrong]")), "steps[1].roles[0]" to "Must be a role key: $slug")
            assertErrors(flow(build, build(""""inputs":[$wrong]""").replace("\"id\":\"build\"", "\"id\":\"b\"")), "steps[1].inputs[0]" to "Must be a step id (a string)")
            assertErrors(
                flow(build, review(""""onChanges":{"fixStep":$wrong,"maxRounds":1}""")),
                "steps[1].onChanges.fixStep" to "Must be a step id (a string)",
            )
        }
        for (wrong in listOf("null", "7", "\"x\"", "{}")) {
            assertErrors("""{"formatVersion":1,"onSuccess":"merge","steps":$wrong}""", "steps" to stepCount)
            assertErrors(flow(build(""""inputs":$wrong""")), "steps[0].inputs" to "Must be an array of step ids")
            assertErrors(flow(build, reviewBy(wrong)), "steps[1].roles" to "Must be an array of 1 to 8 role keys")
        }
        for (wrong in listOf("null", "7", "\"x\"", "[]")) {
            assertErrors(flow(build, wrong), "steps[1]" to "Must be an object")
            assertErrors(flow(build, review(""""onChanges":$wrong""")), "steps[1].onChanges" to "Must be an object with `fixStep` and `maxRounds`")
        }
        for (wrong in listOf("null", "1", "\"true\"", "TRUE", "[]", "{}")) {
            assertErrors(flow(build(""""postAsComment":$wrong""")), "steps[0].postAsComment" to "Must be `true` or `false`")
        }
    }

    @Test
    fun `formatVersion is the integer 1`() {
        fun version(v: String) = flow(build).replace("\"formatVersion\":1", "\"formatVersion\":$v")
        for (v in listOf("1", "1.0", "10e-1")) valid(version(v))
        assertErrors(version("2"), "formatVersion" to "Unsupported format version `2`; must be the integer 1")
        for (v in listOf("\"1\"", "1.5", "true", "null", "01", "1e9999999999", "100e2147483647", "1".repeat(101))) {
            assertErrors(version(v), "formatVersion" to "Must be the integer 1")
        }
        assertErrors(version("1e999999999"), "formatVersion" to "Unsupported format version `1e999999999`; must be the integer 1")
    }

    @Test
    fun `unknown onSuccess and kind`() {
        assertErrors(flow(build).replace("\"merge\"", "\"deploy\""), "onSuccess" to "Must be `merge` or `open-pr`")
        assertErrors(flow(build, wait.replace("human", "robot")), "steps[1].kind" to "Must be `agent`, `review`, `approval` or `human`")
    }

    @Test
    fun `ids are unique slugs`() {
        fun id(id: String) = wait.replace("\"wait\"", "\"$id\"")
        valid(flow(build, id("a" + "b".repeat(40))))
        for (bad in listOf("", "Wait", "1a", "a_b", "a b", "a\\n", "a" + "b".repeat(41))) {
            assertErrors(flow(build, id(bad)), "steps[1].id" to "Must be $slug")
        }
        assertErrors(flow(build, wait, id("build")), "steps[2].id" to "Must be unique; `build` is already the id of steps[0]")
    }

    @Test
    fun `1 to 20 steps`() {
        fun steps(n: Int) = flow(build, *Array(n - 1) { wait.replace("\"wait\"", "\"w$it\"") })
        assertEquals(20, valid(steps(20)).steps.size)
        assertErrors(steps(21), "steps" to stepCount)
        assertErrors(flow(), "steps" to stepCount)
    }

    @Test
    fun `1 to 8 roles in a review step, each once`() {
        val reviewers = (1..9).map { FlowRole("r$it", RoleAccess.READ_ONLY, RoleOutput.REVIEW) }.associateBy { it.key }
        fun errors(n: Int): List<FlowError> {
            val json = flow(build, reviewBy((1..n).joinToString(",", "[", "]") { "\"r$it\"" }))
            return when (val parsed = FlowDefinitions.parse(json) { reviewers[it] ?: roles[it] }) {
                is ParsedFlow.Valid -> emptyList()
                is ParsedFlow.Invalid -> parsed.errors
            }
        }
        val count = listOf(FlowError("steps[1].roles", "Must be an array of 1 to 8 role keys"))
        assertEquals(emptyList(), errors(8))
        assertEquals(count, errors(0))
        assertEquals(count, errors(9))
        assertErrors(flow(build, reviewBy("""["code","ux","code"]""")), "steps[1].roles[2]" to "Must not be listed twice: `code`")
    }

    @Test
    fun `title is one short line`() {
        valid(flow(titled("\"${"x".repeat(80)}\"")))
        valid(flow(titled("\"${"🌰".repeat(80)}\"")))
        assertErrors(flow(titled("\"${"x".repeat(81)}\"")), "steps[0].title" to "Must be at most 80 characters")
        for (blank in listOf("", "   ", "\\n")) assertErrors(flow(titled("\"$blank\"")), "steps[0].title" to "Must not be blank")
        for (c in listOf("\\n", "\\r", "\\t", "\\u0000", "\\u007f", "\\u0085", "\\u2028")) {
            assertErrors(flow(titled("\"a${c}b\"")), "steps[0].title" to "Must not contain control characters or line breaks")
        }
    }

    @Test
    fun `description is capped and has no NUL`() {
        fun description(text: String) = flow(build(""""description":"$text""""))
        valid(description("x".repeat(2000)))
        valid(description("🌰".repeat(2000)))
        valid(description("two\\nlines"))
        assertErrors(description("x".repeat(2001)), "steps[0].description" to "Must be at most 2000 characters")
        assertErrors(description("a\\u0000b"), "steps[0].description" to "Must not contain the character U+0000")
    }

    @Test
    fun `maxRounds is 0 to 10 or user`() {
        fun parsed(rounds: String) = (valid(flow(build, fix("build", rounds))).steps[1] as FlowStep.Review).onChanges?.maxRounds
        assertEquals(MaxRounds.Fixed(0), parsed("0"))
        assertEquals(MaxRounds.Fixed(10), parsed("10"))
        assertEquals(MaxRounds.Fixed(2), parsed("2.0"))
        assertEquals(MaxRounds.User, parsed("\"user\""))
        for (bad in listOf("11", "-1", "1.5", "\"admin\"", "\"1\"", "null", "true", "user")) {
            assertErrors(flow(build, fix("build", bad)), "steps[1].onChanges.maxRounds" to "Must be $maxRounds")
        }
    }

    @Test
    fun `roles exist, and malformed keys are not looked up`() {
        assertErrors(flow(build, reviewBy("""["foo"]""")), "steps[1].roles[0]" to "Unknown role `foo`")
        assertErrors(flow(build, approve.replace("approver", "foo")), "steps[1].role" to "Unknown role `foo`")
        val asked = mutableListOf<String>()
        val parsed = FlowDefinitions.parse(flow(build, reviewBy("""["../x","code"]"""))) { asked += it; roles[it] }
        assertEquals(listOf(FlowError("steps[1].roles[0]", "Must be a role key: $slug")), assertIs<ParsedFlow.Invalid>(parsed).errors)
        assertEquals(listOf("builder", "code"), asked)
    }

    @Test
    fun `roles have the output the kind needs`() {
        assertErrors(
            flow(build, plan.replace("spec-writer", "code")),
            "steps[1].role" to "Must be a role with output `text`; `code` has output `review`",
        )
        assertErrors(
            flow(build, reviewBy("""["approver"]""")),
            "steps[1].roles[0]" to "Must be a role with output `review`; `approver` has output `approval`",
        )
        assertErrors(
            flow(build, approve.replace("approver", "spec-writer")),
            "steps[1].role" to "Must be a role with output `approval`; `spec-writer` has output `text`",
        )
    }

    @Test
    fun `verdict roles are read-only`() {
        assertErrors(
            flow(build, reviewBy("""["writing-reviewer"]""")),
            "steps[1].roles[0]" to "Must be a role with `read_only` access; `writing-reviewer` has `write` access",
        )
        assertErrors(
            flow(build, approve.replace("approver", "writing-approver")),
            "steps[1].role" to "Must be a role with `read_only` access; `writing-approver` has `write` access",
        )
    }

    @Test
    fun `inputs name earlier steps with an output, each once`() {
        fun inputs(ids: String) = flow(build, wait, review(""""inputs":[$ids]"""), approve)
        valid(inputs("\"build\""))
        assertErrors(inputs("\"nope\""), "steps[2].inputs[0]" to "Must name an earlier step; there is no step `nope`")
        assertErrors(inputs("\"build\",\"approve\""), "steps[2].inputs[1]" to "Must name an earlier step; `approve` comes later")
        assertErrors(inputs("\"review\""), "steps[2].inputs[0]" to "Must name an earlier step; `review` is this step itself")
        assertErrors(inputs("\"build\",\"build\""), "steps[2].inputs[1]" to "Must not be listed twice: `build`")
        assertErrors(inputs("\"wait\""), "steps[2].inputs[0]" to "Must name a step with an output; `wait` is a `human` step")
    }

    @Test
    fun `fixStep names an earlier write step`() {
        fun fixBy(id: String) = flow(plan, build, fix(id), build.replace("\"build\"", "\"polish\""))
        val path = "steps[2].onChanges.fixStep"
        valid(fixBy("build"))
        assertErrors(fixBy("nope"), path to "Must name an earlier step; there is no step `nope`")
        assertErrors(fixBy("polish"), path to "Must name an earlier step; `polish` comes later")
        assertErrors(fixBy("review"), path to "Must name an earlier step; `review` is this step itself")
        assertErrors(fixBy("plan"), path to "Must name a write step $writeStep; `plan` is not one")
    }

    @Test
    fun `there is a write step, and a missing one is the only error`() {
        assertErrors(flow(plan, review, approve), "steps" to noWriteStep)
        assertErrors(flow(wait), "steps" to noWriteStep)
    }

    @Test
    fun `no review or approval before the first write step`() {
        assertErrors(flow(plan, review, build), "steps[1]" to "A `review` step must come after the first write step $writeStep")
        assertErrors(flow(approve, build), "steps[0]" to "An `approval` step must come after the first write step $writeStep")
    }

    @Test
    fun `one mistake does not cause errors in other steps`() {
        // The role of the write step is unknown, missing or malformed.
        assertErrors(flow(build.replace("builder", "foo"), fix("build"), approve), "steps[0].role" to "Unknown role `foo`")
        assertErrors(
            flow(build.replace(""","role":"builder"""", ""), fix("build"), approve), "steps[0].role" to "Required; must be a role key",
        )
        // Its kind is unknown: only fields that no kind has are reported.
        assertErrors(
            flow(build("\"model\":1").replace("agent", "agnet"), fix("build"), approve),
            "steps[0].model" to "Unknown field; allowed here: `id`, `kind`, `title`, `description`, `role`, `inputs`, `postAsComment`, `roles`, `onChanges`",
            "steps[0].kind" to "Must be `agent`, `review`, `approval` or `human`",
        )
        // Its id breaks the rule, but the reference to it is right.
        assertErrors(flow(build.replace("\"build\"", "\"Build\""), fix("Build")), "steps[0].id" to "Must be $slug")
    }

    @Test
    fun `long user text is cut in messages and paths`() {
        val long = "x".repeat(500)
        val cut = "x".repeat(79) + "…"
        assertErrors(flow(build(""""inputs":["$long"]""")), "steps[0].inputs[0]" to "Must name an earlier step; there is no step `$cut`")
        assertErrors(flow(build).dropLast(1) + ""","$long":1}""", cut to "Unknown field; allowed here: `formatVersion`, `onSuccess`, `steps`")
    }

    @Test
    fun `all errors are returned, in order`() {
        assertErrors(
            """{"formatVersion":2,"onSuccess":"deploy","name":"x","steps":[
                {"id":"Plan","kind":"agent","title":" ","role":"spec-writer"},
                {"id":"review","kind":"review","title":"Review","roles":["code","foo"],"inputs":["later"],
                 "onChanges":{"fixStep":"Plan","maxRounds":11}},
                {"id":"review","kind":"human","title":"Wait","role":"builder"},
                7,
                {"id":"later","kind":"agent","title":"Later","role":"spec-writer","postAsComment":"yes"}]}""",
            "name" to "Unknown field; allowed here: `formatVersion`, `onSuccess`, `steps`",
            "formatVersion" to "Unsupported format version `2`; must be the integer 1",
            "onSuccess" to "Must be `merge` or `open-pr`",
            "steps[0].id" to "Must be $slug",
            "steps[0].title" to "Must not be blank",
            "steps[1].roles[1]" to "Unknown role `foo`",
            "steps[1].inputs[0]" to "Must name an earlier step; `later` comes later",
            "steps[1].onChanges.fixStep" to "Must name a write step $writeStep; `Plan` is not one",
            "steps[1].onChanges.maxRounds" to "Must be $maxRounds",
            "steps[1]" to "A `review` step must come after the first write step $writeStep",
            "steps[2].role" to "Unknown field; allowed here: `id`, `kind`, `title`, `description`",
            "steps[2].id" to "Must be unique; `review` is already the id of steps[1]",
            "steps[3]" to "Must be an object",
            "steps[4].postAsComment" to "Must be `true` or `false`",
        )
        // The missing write step comes last.
        assertErrors(
            flow(plan, wait.replace("\"Wait\"", "\"\"")),
            "steps[1].title" to "Must not be blank",
            "steps" to noWriteStep,
        )
    }

    @Test
    fun `callers that have JSON get the same answer`() {
        val lookup = { key: String -> roles[key] }
        assertEquals(ParsedFlow.Valid(valid(flow(build))), FlowDefinitions.parse(AppJson.parseToJsonElement(flow(build)), lookup))
        assertEquals(
            ParsedFlow.Invalid(listOf(FlowError("", "Must be a JSON object"))),
            FlowDefinitions.parse(JsonArray(listOf(JsonPrimitive(1))), lookup),
        )
    }
}
