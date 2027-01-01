package dk.egernet.factory.agent

import dk.egernet.factory.security.Redactor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Redacts the `stream_event`s of one agent process. A secret may be split over several deltas, so each content block has a
 * [Redactor.Stream]: a delta is sent on with what may be shown now, and the end of its block brings the rest.
 */
internal class PartialRedactor(private val redactor: Redactor) {
    private class Block(val text: Redactor.Stream, var last: JsonObject, val field: String)
    private val blocks = HashMap<String, Block>()

    /** The events to send instead of [o]; none while everything it brought is held back. */
    fun next(o: JsonObject): List<JsonObject> {
        val event = o["event"] as? JsonObject ?: return listOf(redactor.redact(o))
        val block = "${(o["parent_tool_use_id"] as? JsonPrimitive)?.contentOrNull}/${event["index"]}"
        when ((event["type"] as? JsonPrimitive)?.contentOrNull) {
            "message_start" -> blocks.keys.removeAll { it.substringBeforeLast('/') == block.substringBeforeLast('/') }
            "content_block_delta" -> {
                val delta = event["delta"] as? JsonObject
                val field = FIELDS.firstOrNull { (delta?.get(it) as? JsonPrimitive)?.isString == true }
                if (delta != null && field != null) {
                    val b = blocks.getOrPut(block) { Block(redactor.stream(), o, field) }
                    b.last = o
                    val text = b.text.next((delta[field] as JsonPrimitive).content)
                    return if (text.isEmpty()) emptyList() else listOf(withText(o, field, text))
                }
            }
            "content_block_stop" -> blocks.remove(block)?.let { b ->
                val rest = b.text.end()
                return listOfNotNull(if (rest.isEmpty()) null else withText(b.last, b.field, rest), redactor.redact(o))
            }
        }
        return listOf(redactor.redact(o))
    }

    private fun withText(o: JsonObject, field: String, text: String): JsonObject {
        val event = o["event"] as JsonObject
        val delta = JsonObject((event["delta"] as JsonObject) + (field to JsonPrimitive(text)))
        return JsonObject(o + ("event" to JsonObject(event + ("delta" to delta))))
    }

    private companion object { val FIELDS = listOf("text", "partial_json", "thinking") }
}
