package dk.egernet.factory.flow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What happens when every step succeeded; [wire] is the name in the JSON. */
enum class OnSuccess(val wire: String) {
    /** Merge, through the project's merge policy and the checks gate. */
    MERGE("merge"),

    /** Stop with the pull request open. */
    OPEN_PR("open-pr"),
}

/** How many fix rounds a review step may use. */
sealed interface MaxRounds {
    /** `"user"`: the run's `maxRounds`. */
    data object User : MaxRounds

    /** A number; the engine caps it by the admin's `maxFixRounds`. */
    data class Fixed(val rounds: Int) : MaxRounds
}

/** What a review step does on `CHANGES`: resume [fixStep], an earlier write step, for at most [maxRounds] rounds. */
data class OnChanges(val fixStep: String, val maxRounds: MaxRounds)

/** One step of a flow (docs/FLOWS.md). */
sealed interface FlowStep {
    val id: String
    val title: String
    val description: String?

    data class Agent(
        override val id: String, override val title: String, override val description: String? = null,
        val role: String, val inputs: List<String> = emptyList(), val postAsComment: Boolean = false,
    ) : FlowStep

    data class Review(
        override val id: String, override val title: String, override val description: String? = null,
        val roles: List<String>, val inputs: List<String> = emptyList(), val onChanges: OnChanges? = null,
    ) : FlowStep

    data class Approval(
        override val id: String, override val title: String, override val description: String? = null,
        val role: String, val inputs: List<String> = emptyList(),
    ) : FlowStep

    data class Human(
        override val id: String, override val title: String, override val description: String? = null,
    ) : FlowStep
}

/** A flow definition, `formatVersion` 1 (docs/FLOWS.md). [FlowDefinitions.parse] is what makes a valid one. */
data class FlowDefinition(val onSuccess: OnSuccess, val steps: List<FlowStep>) {
    /**
     * The definition in its JSON format, without absent optional fields and defaults. Parses back to an equal
     * definition. Not done by `AppJson`, which would write `"description": null`: the format refuses that.
     */
    fun toJson(): JsonObject = buildJsonObject {
        put("formatVersion", FlowDefinitions.FORMAT_VERSION)
        put("onSuccess", onSuccess.wire)
        put("steps", JsonArray(steps.map { stepJson(it) }))
    }

    private fun stepJson(step: FlowStep): JsonObject = buildJsonObject {
        put("id", step.id)
        put("kind", FlowDefinitions.kindOf(step))
        put("title", step.title)
        step.description?.let { put("description", it) }
        when (step) {
            is FlowStep.Agent -> {
                put("role", step.role)
                if (step.inputs.isNotEmpty()) put("inputs", strings(step.inputs))
                if (step.postAsComment) put("postAsComment", true)
            }
            is FlowStep.Review -> {
                put("roles", strings(step.roles))
                if (step.inputs.isNotEmpty()) put("inputs", strings(step.inputs))
                step.onChanges?.let { put("onChanges", onChangesJson(it)) }
            }
            is FlowStep.Approval -> {
                put("role", step.role)
                if (step.inputs.isNotEmpty()) put("inputs", strings(step.inputs))
            }
            is FlowStep.Human -> Unit
        }
    }

    private fun onChangesJson(onChanges: OnChanges): JsonObject = buildJsonObject {
        put("fixStep", onChanges.fixStep)
        when (val max = onChanges.maxRounds) {
            is MaxRounds.User -> put("maxRounds", FlowDefinitions.MAX_ROUNDS_USER)
            is MaxRounds.Fixed -> put("maxRounds", max.rounds)
        }
    }

    private fun strings(values: List<String>) = JsonArray(values.map { JsonPrimitive(it) })
}
