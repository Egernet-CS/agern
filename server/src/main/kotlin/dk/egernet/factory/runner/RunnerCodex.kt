package dk.egernet.factory.runner

import dk.egernet.factory.images.CodexCall
import dk.egernet.factory.images.CodexImageProvider
import dk.egernet.factory.images.ImageService
import java.util.UUID

/** One call of the Codex CLI at the runner: an empty work tree and home of its own, both removed by [close]. */
class RunnerCodexCall(private val client: RunnerClient) : CodexCall {
    private val id = UUID.randomUUID().toString()
    private val tree = RunnerWorkTrees(client).scratch()
    private val work = WorkPaths.work(tree)
    private var auth: String? = null
    private var starts = 0
    override val workPath: String get() = tree.toString()

    override fun writeAuth(secret: String) { auth = secret }

    override fun start(args: List<String>): Process {
        starts++
        return RunnerProcess(client.stream(AgentStart(
            session = id, role = "codex", work = work, home = id, tool = "codex", args = args, merge = true,
            env = mapOf("CODEX_HOME" to HOME, "LANG" to "C.UTF-8", "TERM" to "dumb", "NO_COLOR" to "1"),
            homeFiles = auth?.let { mapOf("auth.json" to it) } ?: emptyMap(),
        )), id)
    }

    private fun home(path: String, max: Long): ByteArray? =
        runCatching { client.run(HomeRead(work, id, path, max), limit = max.toInt(), head = true).takeIf { it.exit.code == 0 }?.out }.getOrNull()

    override fun readAuth(): String? =
        home("auth.json", CodexImageProvider.MAX_AUTH_BYTES + 1L)?.let { String(it) }?.takeIf { CodexImageProvider.usableAuth(it) }

    override fun files(): List<ByteArray> {
        // "<time> <path>" entries, NUL-terminated.
        val listed = runCatching { client.run(HomeList(work, id, "generated_images")) }.getOrNull()?.takeIf { it.exit.code == 0 }?.text().orEmpty()
        return listed.split('\u0000').filter { ' ' in it }.map { it.substringBefore(' ').toDoubleOrNull().let { t -> t ?: 0.0 } to it.substringAfter(' ') }
            .sortedWith(compareBy({ it.first }, { it.second })).take(50)
            .mapNotNull { (_, p) -> home("generated_images/$p", ImageService.MAX_IMAGE_BYTES + 1) }
    }

    override fun close() { runCatching { client.call(WorkRemove(work)) } }

    private companion object { const val HOME = "/home/agent" }
}
