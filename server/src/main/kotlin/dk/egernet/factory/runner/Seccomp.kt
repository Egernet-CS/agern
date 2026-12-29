package dk.egernet.factory.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The system calls of agent containers: the distribution's profile for containers, which lets a process make its own user
 * namespace and be root with every capability in there, without that. Agents have no use for it, and much of the kernel can
 * only be reached that way. (A browser's own sandbox needs it too; the agent image starts its browser without one.)
 */
object Seccomp {
    const val DISTRIBUTION_PROFILE = "/usr/share/containers/seccomp.json"
    private val NAMESPACES = setOf(
        "clone", "clone3", "unshare", "setns", "mount", "mount_setattr", "umount", "umount2", "pivot_root",
        "fsopen", "fsconfig", "fsmount", "fspick", "move_mount", "open_tree",
    )
    /** CLONE_NEWNS, NEWCGROUP, NEWUTS, NEWIPC, NEWUSER, NEWPID and NEWNET. */
    private const val CLONE_NEW = 0x7E020000L
    private const val ENOSYS = 38
    private const val EPERM = 1

    fun withoutNamespaces(profile: String): String {
        val p = Json.parseToJsonElement(profile).jsonObject
        val rules = requireNotNull(p["syscalls"]) { "not a seccomp profile" }.jsonArray
        val syscalls = buildJsonArray {
            for (r in rules.map { it.jsonObject }) {
                val names = r["names"]!!.jsonArray.filter { it.jsonPrimitive.contentOrNull !in NAMESPACES }
                if (names.isNotEmpty()) add(JsonObject(r + ("names" to buildJsonArray { names.forEach(::add) })))
            }
            add(rule(listOf("clone"), "SCMP_ACT_ALLOW") {
                put("args", buildJsonArray {
                    add(buildJsonObject { put("index", 0); put("value", CLONE_NEW); put("valueTwo", 0); put("op", "SCMP_CMP_MASKED_EQ") })
                })
            })
            // Its flags are in memory, where a filter cannot look. libc then uses clone.
            add(rule(listOf("clone3"), "SCMP_ACT_ERRNO") { put("errnoRet", ENOSYS) })
            add(rule((NAMESPACES - setOf("clone", "clone3")).toList(), "SCMP_ACT_ERRNO") { put("errnoRet", EPERM) })
        }
        return JsonObject(p + ("syscalls" to syscalls)).toString()
    }

    private fun rule(names: List<String>, action: String, more: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("names", buildJsonArray { names.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("action", action)
        more()
    }
}
