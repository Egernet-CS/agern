package dk.egernet.factory

import com.sun.net.httpserver.HttpServer
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.github.HttpGitHub
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [HttpGitHub]'s calls for an automatic re-run of failed checks (docs/ARCHITECTURE.md §6 "Automatic re-run"). */
class HttpGitHubRerunTest {
    private data class Seen(val method: String, val path: String, val auth: String?)
    private val seen = java.util.concurrent.CopyOnWriteArrayList<Seen>()

    /** The log served at the redirect target: a marker at the start, then filler, then the end. */
    private val bigLog = "E: Failed to fetch at the very start\n" + "x".repeat(300_000) + "\nthe end"

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val path = ex.requestURI.rawPath + (ex.requestURI.rawQuery?.let { "?$it" } ?: "")
            seen += Seen(ex.requestMethod, path, ex.requestHeaders.getFirst("Authorization"))
            val port = address.port
            val (status, out) = when {
                ex.requestMethod == "GET" && path == "/repos/acme/app/actions/runs/7/jobs?filter=latest&per_page=100&page=1" ->
                    200 to """{"total_count":2,"jobs":[{"id":11,"name":"build","status":"completed","conclusion":"failure","html_url":"https://github.com/j/11"},
                        {"id":12,"name":"lint","status":"completed","conclusion":"success"}]}"""
                ex.requestMethod == "POST" && path == "/repos/acme/app/actions/runs/7/rerun-failed-jobs" -> 201 to "{}"
                ex.requestMethod == "POST" && path == "/repos/acme/app/actions/runs/8/rerun" -> 201 to "{}"
                ex.requestMethod == "POST" && path == "/repos/acme/app/actions/runs/9/rerun-failed-jobs" ->
                    403 to """{"message":"Resource not accessible by personal access token"}"""
                ex.requestMethod == "GET" && path == "/repos/acme/app/actions/jobs/11/logs" -> {
                    ex.responseHeaders.add("Location", "http://127.0.0.1:$port/blob/log-11?sig=abc")
                    302 to ""
                }
                ex.requestMethod == "GET" && path == "/blob/log-11?sig=abc" -> 200 to bigLog
                else -> 404 to """{"message":"Not Found"}"""
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            ex.responseBody.use { if (bytes.isNotEmpty()) it.write(bytes) }
        }
        start()
    }
    private val gh = HttpGitHub("http://127.0.0.1:${server.address.port}", "https://github.com")
    private val client = gh.client("ghp_SECRETtoken0123456789")

    @AfterTest fun tearDown() = server.stop(0)

    @Test
    fun `workflowRunJobs reads the latest jobs of a workflow run`() {
        val jobs = client.workflowRunJobs("acme", "app", 7)
        assertEquals(listOf(11L to "failure", 12L to "success"), jobs.map { it.id to it.conclusion })
        assertEquals("GET" to "/repos/acme/app/actions/runs/7/jobs?filter=latest&per_page=100&page=1", seen.single().let { it.method to it.path })
    }

    @Test
    fun `rerunWorkflowRun posts rerun-failed-jobs or rerun, and a refusal throws`() {
        client.rerunWorkflowRun("acme", "app", 7, failedOnly = true)
        client.rerunWorkflowRun("acme", "app", 8, failedOnly = false)
        assertEquals(
            listOf("POST" to "/repos/acme/app/actions/runs/7/rerun-failed-jobs", "POST" to "/repos/acme/app/actions/runs/8/rerun"),
            seen.map { it.method to it.path },
        )
        val e = assertFailsWith<GitHubException> { client.rerunWorkflowRun("acme", "app", 9, failedOnly = true) }
        assertEquals(403, e.status)
    }

    @Test
    fun `the log redirect is followed by hand without the token, and only the tail is kept`() {
        val tail = client.jobLogTail("acme", "app", 11, 1024)!!
        assertEquals(1024, tail.length)
        assertTrue(tail.endsWith("\nthe end"))
        assertTrue("Failed to fetch" !in tail)
        assertEquals(2, seen.size)
        assertEquals("Bearer ghp_SECRETtoken0123456789", seen[0].auth)
        assertEquals("/blob/log-11?sig=abc", seen[1].path)
        assertNull(seen[1].auth, "the redirect target never gets the token")
    }

    @Test
    fun `a log GitHub no longer has is null`() {
        assertNull(client.jobLogTail("acme", "app", 99, 1024))
    }

    @Test
    fun `the tail keeps the end and stops reading at the cap`() {
        val tail = dk.egernet.factory.github.tailOf("abcdef".byteInputStream(), 3)
        assertEquals("def", tail)
        assertEquals("ab", dk.egernet.factory.github.tailOf("abcdef".byteInputStream(), 10, maxRead = 2))
    }
}
