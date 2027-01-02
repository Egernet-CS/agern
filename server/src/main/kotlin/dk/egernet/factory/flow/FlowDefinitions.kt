package dk.egernet.factory.flow

import dk.egernet.factory.AppJson
import dk.egernet.factory.pipeline.Verdicts
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal

/** One problem of a flow definition: [path] is where (`steps[2].onChanges.fixStep`, `""` for the whole), [message] what is allowed. */
@Serializable
data class FlowError(val path: String, val message: String)

sealed interface ParsedFlow {
    data class Valid(val definition: FlowDefinition) : ParsedFlow

    /** [errors] is never empty. */
    data class Invalid(val errors: List<FlowError>) : ParsedFlow
}

/**
 * Parses and strictly validates flow definitions (docs/FLOWS.md): every problem is listed with its path, and invalid
 * input never throws. Pure: the roles come from the caller's lookup.
 */
object FlowDefinitions {
    const val FORMAT_VERSION = 1
    const val MAX_BYTES = 256 * 1024
    const val MAX_STEPS = 20
    const val MAX_REVIEW_ROLES = 8
    const val TITLE_CAP = 80
    const val DESCRIPTION_CAP = 2000

    /** Largest `maxRounds` number: the range of the admin setting `maxFixRounds`. */
    const val MAX_ROUNDS = 10

    /** `maxRounds` that stands for the run's own `maxRounds`. */
    const val MAX_ROUNDS_USER = "user"

    /** User-supplied text in messages and paths is cut to this. */
    const val ECHO_CAP = 80

    const val AGENT = "agent"
    const val REVIEW = "review"
    const val APPROVAL = "approval"
    const val HUMAN = "human"

    fun kindOf(step: FlowStep): String = when (step) {
        is FlowStep.Agent -> AGENT
        is FlowStep.Review -> REVIEW
        is FlowStep.Approval -> APPROVAL
        is FlowStep.Human -> HUMAN
    }

    /** [role] finds a role by its key; null when there is none. It is only asked for well-formed keys. */
    fun parse(text: String, role: (String) -> FlowRole?): ParsedFlow {
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return invalid("Must be at most ${MAX_BYTES / 1024} KiB")
        val json = try {
            AppJson.parseToJsonElement(text)
        } catch (e: Exception) {
            // The parser's own message quotes the input, so only the position is taken from it.
            val offset = Regex("at offset (\\d+)").find(e.message.orEmpty())?.groupValues?.get(1)
            return invalid("Not valid JSON" + (offset?.let { " (at offset $it)" } ?: ""))
        } catch (e: StackOverflowError) {
            // kotlinx.serialization reads nested arrays recursively.
            return invalid("Nested too deeply")
        }
        return parse(json, role)
    }

    /** As above, for callers that already have JSON. */
    fun parse(json: JsonElement, role: (String) -> FlowRole?): ParsedFlow {
        val root = json as? JsonObject ?: return invalid("Must be a JSON object")
        return FlowValidation(role).validate(root)
    }

    private fun invalid(message: String) = ParsedFlow.Invalid(listOf(FlowError("", message)))
}

/** Step ids, role keys and flow keys: the role pattern of `runner/Protocol.kt`. */
internal val SLUG_RE = Regex("^[a-z][a-z0-9-]{0,40}$")
internal const val SLUG = "a lower-case letter followed by at most 40 lower-case letters, digits or `-`"

/** One validation: collects [errors] in order while it walks the JSON. */
private class FlowValidation(private val findRole: (String) -> FlowRole?) {
    private val errors = mutableListOf<FlowError>()
    private val lookedUp = mutableMapOf<String, FlowRole?>()

    /** What later steps and the flow-wide rules need to know about a step, read before the steps are validated. */
    private class StepInfo(val kind: String?, val mayWrite: Boolean)

    private var infos = emptyList<StepInfo>()

    /** The first step with each raw `id`: a later one with the same id is the error. */
    private val indexById = mutableMapOf<String, Int>()
    private var firstWriteStep: Int? = null

    fun validate(root: JsonObject): ParsedFlow {
        unknownFields(root, TOP_FIELDS, "")
        formatVersion(root)
        val onSuccess = choice(root, "onSuccess", "", OnSuccess.entries.map { it.wire })
        val steps = steps(root)
        if (errors.isNotEmpty()) return ParsedFlow.Invalid(errors)
        return ParsedFlow.Valid(FlowDefinition(OnSuccess.entries.first { it.wire == onSuccess }, steps))
    }

    private fun formatVersion(root: JsonObject) {
        val what = "the integer ${FlowDefinitions.FORMAT_VERSION}"
        val value = required(root, "formatVersion", "", what) ?: return
        val version = integer(value)
        if (version == null) {
            error("formatVersion", "Must be $what")
        } else if (version.compareTo(BigDecimal(FlowDefinitions.FORMAT_VERSION)) != 0) {
            error("formatVersion", "Unsupported format version ${quote((value as JsonPrimitive).content)}; must be $what")
        }
    }

    private fun steps(root: JsonObject): List<FlowStep> {
        val what = "an array of 1 to ${FlowDefinitions.MAX_STEPS} steps"
        val value = required(root, "steps", "", what) ?: return emptyList()
        if (value !is JsonArray) {
            error("steps", "Must be $what")
            return emptyList()
        }
        if (value.isEmpty() || value.size > FlowDefinitions.MAX_STEPS) error("steps", "Must be $what")
        if (value.isEmpty()) return emptyList()

        infos = value.mapIndexed { i, step ->
            string((step as? JsonObject)?.get("id"))?.let { indexById.putIfAbsent(it, i) }
            stepInfo(step)
        }
        firstWriteStep = infos.indexOfFirst { it.mayWrite }.takeIf { it >= 0 }
        val steps = value.mapIndexedNotNull { i, json -> step(json, i) }
        if (firstWriteStep == null) {
            error("steps", "Must have at least one write step (an `agent` step whose role has `write` access)")
        }
        return steps
    }

    /**
     * A step whose kind or role is not known may be meant as a write step: it counts as one, so that the one mistake is
     * not reported again at every step that depends on it.
     */
    private fun stepInfo(step: JsonElement): StepInfo {
        val kind = string((step as? JsonObject)?.get("kind"))?.takeIf { it in KIND_FIELDS }
        val mayWrite = when (kind) {
            null -> true
            FlowDefinitions.AGENT -> string((step as JsonObject)["role"])?.let { lookUp(it) }?.let { it.access == RoleAccess.WRITE } ?: true
            else -> false
        }
        return StepInfo(kind, mayWrite)
    }

    private fun step(json: JsonElement, index: Int): FlowStep? {
        val path = "steps[$index]"
        if (json !is JsonObject) {
            error(path, "Must be an object")
            return null
        }
        val kind = infos[index].kind
        unknownFields(json, COMMON_FIELDS + (kind?.let { KIND_FIELDS[it] } ?: KIND_FIELDS.values.flatten().distinct()), "$path.")
        val id = id(json, index, path)
        choice(json, "kind", "$path.", KIND_FIELDS.keys.toList())
        val title = title(json, path)
        val description = description(json, path)
        val step = when (kind) {
            FlowDefinitions.AGENT -> {
                val role = role(json, FlowDefinitions.AGENT, path)
                val inputs = inputs(json, index, path)
                val postAsComment = postAsComment(json, path)
                FlowStep.Agent(id, title, description, role, inputs, postAsComment)
            }
            FlowDefinitions.REVIEW -> {
                val roles = roles(json, FlowDefinitions.REVIEW, path)
                val inputs = inputs(json, index, path)
                val onChanges = onChanges(json, index, path)
                FlowStep.Review(id, title, description, roles, inputs, onChanges)
            }
            FlowDefinitions.APPROVAL -> {
                val role = role(json, FlowDefinitions.APPROVAL, path)
                val inputs = inputs(json, index, path)
                FlowStep.Approval(id, title, description, role, inputs)
            }
            FlowDefinitions.HUMAN -> FlowStep.Human(id, title, description)
            else -> null
        }
        val firstWrite = firstWriteStep
        if ((kind == FlowDefinitions.REVIEW || kind == FlowDefinitions.APPROVAL) && firstWrite != null && index < firstWrite) {
            val article = if (kind == FlowDefinitions.APPROVAL) "An" else "A"
            error(path, "$article `$kind` step must come after the first write step (an `agent` step whose role has `write` access)")
        }
        return step
    }

    // The functions below report what is wrong and then return a stand-in (an empty string or list): a definition is only
    // built from their results when there was no error at all.

    private fun id(step: JsonObject, index: Int, path: String): String {
        val value = required(step, "id", "$path.", SLUG) ?: return ""
        val id = string(value)
        if (id == null || !SLUG_RE.matches(id)) error("$path.id", "Must be $SLUG")
        if (id == null) return ""
        if (indexById[id] != index) error("$path.id", "Must be unique; ${quote(id)} is already the id of steps[${indexById[id]}]")
        return id
    }

    private fun title(step: JsonObject, path: String): String {
        val value = required(step, "title", "$path.", "a string of 1 to ${FlowDefinitions.TITLE_CAP} characters") ?: return ""
        val title = string(value)
        when {
            title == null -> error("$path.title", "Must be a string")
            title.isBlank() -> error("$path.title", "Must not be blank")
            else -> {
                if (length(title) > FlowDefinitions.TITLE_CAP) error("$path.title", "Must be at most ${FlowDefinitions.TITLE_CAP} characters")
                if (title.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) {
                    error("$path.title", "Must not contain control characters or line breaks")
                }
            }
        }
        return title.orEmpty()
    }

    private fun description(step: JsonObject, path: String): String? {
        val value = step["description"] ?: return null
        val description = string(value)
        if (description == null) {
            error("$path.description", "Must be a string")
            return null
        }
        if (length(description) > FlowDefinitions.DESCRIPTION_CAP) {
            error("$path.description", "Must be at most ${FlowDefinitions.DESCRIPTION_CAP} characters")
        }
        // PostgreSQL's jsonb cannot store it.
        if ('\u0000' in description) error("$path.description", "Must not contain the character U+0000")
        return description
    }

    private fun role(step: JsonObject, kind: String, path: String): String {
        val value = required(step, "role", "$path.", "a role key") ?: return ""
        return checkRole(value, kind, "$path.role")
    }

    private fun roles(step: JsonObject, kind: String, path: String): List<String> {
        val what = "an array of 1 to ${FlowDefinitions.MAX_REVIEW_ROLES} role keys"
        val value = required(step, "roles", "$path.", what) ?: return emptyList()
        if (value !is JsonArray) {
            error("$path.roles", "Must be $what")
            return emptyList()
        }
        if (value.isEmpty() || value.size > FlowDefinitions.MAX_REVIEW_ROLES) error("$path.roles", "Must be $what")
        return eachOnce(value, "$path.roles") { item, itemPath -> checkRole(item, kind, itemPath) }
    }

    private fun checkRole(value: JsonElement, kind: String, path: String): String {
        val key = string(value)
        if (key == null || !SLUG_RE.matches(key)) {
            error(path, "Must be a role key: $SLUG")
            return ""
        }
        val found = lookUp(key)
        if (found == null) {
            error(path, "Unknown role ${quote(key)}")
            return key
        }
        val output = when (kind) {
            FlowDefinitions.REVIEW -> RoleOutput.REVIEW
            FlowDefinitions.APPROVAL -> RoleOutput.APPROVAL
            else -> RoleOutput.TEXT
        }
        if (found.output != output) {
            error(path, "Must be a role with output `${output.wire}`; ${quote(key)} has output `${found.output.wire}`")
        }
        // A reviewer or approver that commits would change what was reviewed.
        if (output != RoleOutput.TEXT && found.access != RoleAccess.READ_ONLY) {
            error(path, "Must be a role with `${RoleAccess.READ_ONLY.wire}` access; ${quote(key)} has `${found.access.wire}` access")
        }
        return key
    }

    private fun inputs(step: JsonObject, index: Int, path: String): List<String> {
        val value = step["inputs"] ?: return emptyList()
        if (value !is JsonArray) {
            error("$path.inputs", "Must be an array of step ids")
            return emptyList()
        }
        return eachOnce(value, "$path.inputs") { item, itemPath ->
            val target = earlierStep(item, index, itemPath)
            if (target != null && infos[target].kind == FlowDefinitions.HUMAN) {
                error(itemPath, "Must name a step with an output; ${quote(string(item).orEmpty())} is a `human` step")
            }
            string(item).orEmpty()
        }
    }

    private fun postAsComment(step: JsonObject, path: String): Boolean {
        val value = step["postAsComment"] ?: return false
        // Not `booleanOrNull`, which also takes "true" and TRUE.
        val literal = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content
        if (literal != "true" && literal != "false") error("$path.postAsComment", "Must be `true` or `false`")
        return literal == "true"
    }

    private fun onChanges(step: JsonObject, index: Int, stepPath: String): OnChanges? {
        val path = "$stepPath.onChanges"
        val value = step["onChanges"] ?: return null
        if (value !is JsonObject) {
            error(path, "Must be an object with `fixStep` and `maxRounds`")
            return null
        }
        unknownFields(value, ON_CHANGES_FIELDS, "$path.")
        val fixStep = required(value, "fixStep", "$path.", "the id of an earlier write step")
        if (fixStep != null) {
            val target = earlierStep(fixStep, index, "$path.fixStep")
            if (target != null && !infos[target].mayWrite) {
                error(
                    "$path.fixStep",
                    "Must name a write step (an `agent` step whose role has `write` access); ${quote(string(fixStep).orEmpty())} is not one",
                )
            }
        }
        return OnChanges(string(fixStep).orEmpty(), maxRounds(value, path))
    }

    private fun maxRounds(onChanges: JsonObject, path: String): MaxRounds {
        val what = "an integer from 0 to ${FlowDefinitions.MAX_ROUNDS}, or `\"${FlowDefinitions.MAX_ROUNDS_USER}\"`"
        val value = required(onChanges, "maxRounds", "$path.", what) ?: return MaxRounds.User
        if (string(value) == FlowDefinitions.MAX_ROUNDS_USER) return MaxRounds.User
        val rounds = integer(value)?.takeIf { it >= BigDecimal.ZERO && it <= BigDecimal(FlowDefinitions.MAX_ROUNDS) }
        if (rounds == null) {
            error("$path.maxRounds", "Must be $what")
            return MaxRounds.User
        }
        return MaxRounds.Fixed(rounds.toInt())
    }

    /** The index of the step that [reference] names when it comes before step [index]; otherwise reports why not. */
    private fun earlierStep(reference: JsonElement, index: Int, path: String): Int? {
        val id = string(reference)
        if (id == null) {
            error(path, "Must be a step id (a string)")
            return null
        }
        val target = indexById[id]
        when {
            target == null -> error(path, "Must name an earlier step; there is no step ${quote(id)}")
            target == index -> error(path, "Must name an earlier step; ${quote(id)} is this step itself")
            target > index -> error(path, "Must name an earlier step; ${quote(id)} comes later")
            else -> return target
        }
        return null
    }

    /** [check]s each item of [array]; an item that repeats an earlier string is only reported as a duplicate. */
    private fun eachOnce(array: JsonArray, path: String, check: (JsonElement, String) -> String): List<String> {
        val seen = mutableSetOf<String>()
        return array.mapIndexed { i, item ->
            val text = string(item)
            if (text != null && !seen.add(text)) {
                error("$path[$i]", "Must not be listed twice: ${quote(text)}")
                text
            } else {
                check(item, "$path[$i]")
            }
        }
    }

    /** The string at [name], which must be one of [allowed]. */
    private fun choice(o: JsonObject, name: String, prefix: String, allowed: List<String>): String? {
        val what = allowed.dropLast(1).joinToString(", ") { "`$it`" } + " or `${allowed.last()}`"
        val value = required(o, name, prefix, what) ?: return null
        val text = string(value)?.takeIf { it in allowed }
        if (text == null) error("$prefix$name", "Must be $what")
        return text
    }

    private fun required(o: JsonObject, name: String, prefix: String, what: String): JsonElement? {
        val value = o[name]
        if (value == null) error("$prefix$name", "Required; must be $what")
        return value
    }

    private fun unknownFields(o: JsonObject, allowed: List<String>, prefix: String) {
        for (key in o.keys) {
            if (key !in allowed) {
                error(prefix + Verdicts.cap(key, FlowDefinitions.ECHO_CAP), "Unknown field; allowed here: ${allowed.joinToString(", ") { "`$it`" }}")
            }
        }
    }

    private fun lookUp(key: String): FlowRole? {
        if (!SLUG_RE.matches(key)) return null
        if (key !in lookedUp) lookedUp[key] = findRole(key)
        return lookedUp[key]
    }

    private fun string(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * The value of an integral JSON number (`1`, `1.0`, `1e1`). The literal itself is checked, because the JSON parser
     * keeps any unquoted text as a primitive; its length is limited, because reading a huge number is slow.
     */
    private fun integer(value: JsonElement): BigDecimal? {
        val literal = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content ?: return null
        if (literal.length > MAX_NUMBER_CHARS || !NUMBER_RE.matches(literal)) return null
        return try {
            BigDecimal(literal).takeIf { it.stripTrailingZeros().scale() <= 0 }
        } catch (e: ArithmeticException) {
            null // the exponent is out of range
        } catch (e: NumberFormatException) {
            null // likewise
        }
    }

    /** Unicode code points, as JSON Schema counts. */
    private fun length(s: String): Int = s.codePointCount(0, s.length)

    private fun quote(s: String): String = "`${Verdicts.cap(s, FlowDefinitions.ECHO_CAP)}`"

    private fun error(path: String, message: String) {
        errors += FlowError(path, message)
    }

    private companion object {
        const val MAX_NUMBER_CHARS = 100
        val NUMBER_RE = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

        val TOP_FIELDS = listOf("formatVersion", "onSuccess", "steps")
        val COMMON_FIELDS = listOf("id", "kind", "title", "description")
        val KIND_FIELDS = mapOf(
            FlowDefinitions.AGENT to listOf("role", "inputs", "postAsComment"),
            FlowDefinitions.REVIEW to listOf("roles", "inputs", "onChanges"),
            FlowDefinitions.APPROVAL to listOf("role", "inputs"),
            FlowDefinitions.HUMAN to emptyList<String>(),
        )
        val ON_CHANGES_FIELDS = listOf("fixStep", "maxRounds")
    }
}
