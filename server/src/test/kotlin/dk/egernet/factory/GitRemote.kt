package dk.egernet.factory

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Git remotes over HTTP (`git http-backend`) on this host. Repositories below `org/` and `other/` need the token [token], those below
 * `public/` need none. [seen]: every request with its Authorization header.
 */
class GitRemote(val token: String = "token-x") : AutoCloseable {
    data class Seen(val path: String, val authorization: String?)

    private val root: Path = Files.createTempDirectory("agern-remote").toRealPath()
    val seen = CopyOnWriteArrayList<Seen>()
    /** Path prefix to the address a request for it is redirected to. */
    @Volatile var redirect: Pair<String, String>? = null
    private val pool = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = pool; createContext("/") { it.use(::serve) }; start() }
    val url = "http://127.0.0.1:${server.address.port}"

    private fun serve(x: HttpExchange) {
        val path = x.requestURI.path
        val auth = x.requestHeaders.getFirst("Authorization")
        seen += Seen(path, auth)
        val body = x.requestBody.readAllBytes()
        redirect?.takeIf { path.startsWith(it.first) }?.let { (from, to) ->
            x.responseHeaders["Location"] = to + path.removePrefix(from) + (x.requestURI.rawQuery?.let { "?$it" } ?: "")
            x.sendResponseHeaders(301, -1); return
        }
        if (!path.startsWith("/public/") && !auth.equals("basic " + Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray()), ignoreCase = true)) {
            x.responseHeaders["WWW-Authenticate"] = "Basic"; x.sendResponseHeaders(401, -1); return
        }
        val b = ProcessBuilder("git", "http-backend")
        b.environment() += mapOf(
            "GIT_PROJECT_ROOT" to "$root", "GIT_HTTP_EXPORT_ALL" to "1", "PATH_INFO" to path, "QUERY_STRING" to (x.requestURI.rawQuery ?: ""),
            "REQUEST_METHOD" to x.requestMethod, "CONTENT_TYPE" to (x.requestHeaders.getFirst("Content-Type") ?: ""), "CONTENT_LENGTH" to "${body.size}",
            "REMOTE_USER" to "t", "REMOTE_ADDR" to "x", "HTTP_CONTENT_ENCODING" to (x.requestHeaders.getFirst("Content-Encoding") ?: ""),
            "GIT_PROTOCOL" to (x.requestHeaders.getFirst("Git-Protocol") ?: ""),
        )
        val p = b.redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val w = Thread { runCatching { p.outputStream.use { it.write(body) } } }.apply { start() }
        val out = p.inputStream.readAllBytes(); w.join()
        val text = String(out, Charsets.ISO_8859_1)
        val end = text.indexOf("\r\n\r\n")
        var status = 200
        for (l in text.take(end).split("\r\n")) {
            val (k, v) = l.split(": ", limit = 2)
            if (k == "Status") status = v.take(3).toInt() else x.responseHeaders[k] = v
        }
        val data = out.copyOfRange(end + 4, out.size)
        x.sendResponseHeaders(status, if (data.isEmpty()) -1 else data.size.toLong())
        if (data.isNotEmpty()) x.responseBody.write(data)
    }

    private operator fun com.sun.net.httpserver.Headers.set(k: String, v: String) = this.set(k, listOf(v))

    fun dir(name: String): Path = root.resolve("$name.git")

    /** Runs git in the bare repository [name]. */
    fun git(name: String, vararg args: String): String = run(dir(name), *args)

    private fun run(cwd: Path, vararg args: String): String {
        val b = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "protocol.file.allow=always") + args).directory(cwd.toFile()).redirectErrorStream(true)
        b.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
        val p = b.start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "git ${args.toList()}: $out" }
        return out.trim()
    }

    /** Commits [files] on [branch] of [name] (created when missing), with [submodules] (path to address and commit); the new tip. */
    fun commit(name: String, files: Map<String, String>, branch: String = "main", submodules: Map<String, Pair<String, String>> = emptyMap(), message: String = "Change"): String {
        val bare = dir(name)
        if (!Files.exists(bare)) {
            Files.createDirectories(bare)
            run(bare, "init", "-q", "--bare", "-b", "main", ".")
            run(bare, "config", "http.receivepack", "true")
        }
        val tmp = Files.createTempDirectory("agern-remote-tree")
        try {
            run(tmp, "init", "-q", "-b", "tmp", ".")
            for (b in listOf(branch, "main")) if (runCatching { run(tmp, "fetch", "-q", "$bare", b); run(tmp, "reset", "-q", "--hard", "FETCH_HEAD") }.isSuccess) break
            for ((f, text) in files) { val p = tmp.resolve(f); Files.createDirectories(p.parent); Files.writeString(p, text) }
            for ((path, m) in submodules) {
                run(tmp, "config", "-f", ".gitmodules", "submodule.$path.path", path)
                run(tmp, "config", "-f", ".gitmodules", "submodule.$path.url", m.first)
                run(tmp, "add", ".gitmodules")
                run(tmp, "update-index", "--add", "--cacheinfo", "160000,${m.second},$path")
            }
            run(tmp, "add", "--", *files.keys.toTypedArray().ifEmpty { arrayOf(".gitmodules") })
            run(tmp, "commit", "-q", "-m", message)
            run(tmp, "push", "-q", "$bare", "HEAD:refs/heads/$branch")
            return run(tmp, "rev-parse", "HEAD")
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    fun tip(name: String, branch: String): String? = runCatching { git(name, "rev-parse", "--verify", "refs/heads/$branch") }.getOrNull()

    override fun close() { server.stop(0); pool.shutdownNow(); root.toFile().deleteRecursively() }
}
