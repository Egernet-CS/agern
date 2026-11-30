package dk.egernet.factory

import com.sun.net.httpserver.HttpServer
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.github.HttpGitHub
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [HttpGitHub]'s calls for the before/after screenshots comment: comments by id, and files on a branch via the Git Data API. */
class HttpGitHubScreenshotsTest {
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    /** The branch tip GitHub answers; null: the branch does not exist. */
    @Volatile private var tip: String? = null
    /** How many branch updates GitHub refuses (422) before it accepts one. */
    private val refuse = AtomicInteger(0)

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            val path = ex.requestURI.path
            requests += "${ex.requestMethod} $path" to body
            val (status, out) = when {
                ex.requestMethod == "POST" && path.endsWith("/issues/5/comments") -> 201 to """{"id":4242}"""
                ex.requestMethod == "PATCH" && path.endsWith("/issues/comments/4242") -> 200 to """{"id":4242}"""
                ex.requestMethod == "PATCH" && path.endsWith("/issues/comments/1") -> 404 to """{"message":"Not Found"}"""
                ex.requestMethod == "GET" && path.endsWith("/git/ref/heads/agern-screenshots") ->
                    tip?.let { 200 to """{"object":{"sha":"$it"}}""" } ?: (404 to """{"message":"Not Found"}""")
                ex.requestMethod == "GET" && path.contains("/git/commits/") -> 200 to """{"tree":{"sha":"tree-of-tip"}}"""
                path.endsWith("/git/blobs") -> 201 to """{"sha":"blob-${requests.count { it.first.endsWith("/git/blobs") }}"}"""
                path.endsWith("/git/trees") -> 201 to """{"sha":"new-tree"}"""
                path.endsWith("/git/commits") -> 201 to """{"sha":"new-commit-${requests.count { it.first.endsWith("POST /repos/acme/app/git/commits") }}"}"""
                path.endsWith("/git/refs") -> 201 to "{}"
                ex.requestMethod == "PATCH" && path.endsWith("/git/refs/heads/agern-screenshots") ->
                    if (refuse.getAndDecrement() > 0) { tip = "moved"; 422 to """{"message":"Update is not a fast forward"}""" } else 200 to "{}"
                else -> 500 to """{"message":"unexpected"}"""
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val client = HttpGitHub("http://127.0.0.1:${server.address.port}", "https://github.com").client("ghp_x")

    @AfterTest fun tearDown() = server.stop(0)

    private fun json(s: String) = AppJson.parseToJsonElement(s).jsonObject

    @Test
    fun `a comment is created with its id, edited, and a deleted one surfaces as 404`() {
        assertEquals(4242L, client.createComment("acme", "app", 5, "hello"))
        client.updateComment("acme", "app", 4242, "edited")
        assertEquals("edited", json(requests.last().second)["body"]!!.jsonPrimitive.content)
        assertEquals(404, assertFailsWith<GitHubException> { client.updateComment("acme", "app", 1, "x") }.status)
    }

    @Test
    fun `files go to a new branch as a root commit`() {
        val sha = client.uploadFiles("acme", "app", "agern-screenshots", mapOf("r/a.png" to byteArrayOf(1, 2), "r/b.png" to byteArrayOf(3)), "msg")
        assertEquals("new-commit-1", sha)
        val tree = json(requests.single { it.first.endsWith("/git/trees") }.second)
        assertTrue("base_tree" !in tree)
        assertEquals(listOf("r/a.png", "r/b.png"), tree["tree"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content })
        assertEquals(0, json(requests.single { it.first == "POST /repos/acme/app/git/commits" }.second)["parents"]!!.jsonArray.size)
        val ref = json(requests.single { it.first.endsWith("/git/refs") }.second)
        assertEquals("refs/heads/agern-screenshots", ref["ref"]!!.jsonPrimitive.content)
        assertEquals("AQI=", json(requests.first { it.first.endsWith("/git/blobs") }.second)["content"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an existing branch moves by fast-forward, retried from the new tip when it moved`() {
        tip = "old-tip"
        refuse.set(1)
        val sha = client.uploadFiles("acme", "app", "agern-screenshots", mapOf("r/a.png" to byteArrayOf(1)), "msg")
        assertEquals("new-commit-2", sha)
        val commits = requests.filter { it.first == "POST /repos/acme/app/git/commits" }.map { json(it.second) }
        assertEquals(listOf("old-tip", "moved"), commits.map { it["parents"]!!.jsonArray.single().jsonPrimitive.content })
        assertTrue(requests.filter { it.first.endsWith("/git/trees") }.all { json(it.second)["base_tree"]!!.jsonPrimitive.content == "tree-of-tip" })
        val updates = requests.filter { it.first.startsWith("PATCH") && it.first.endsWith("/git/refs/heads/agern-screenshots") }
        assertEquals(2, updates.size)
        assertTrue(updates.all { json(it.second)["force"]!!.jsonPrimitive.content == "false" })
        assertEquals(1, requests.count { it.first.endsWith("/git/blobs") }, "blobs are created once")
    }

    @Test
    fun `three refused moves give up`() {
        tip = "old-tip"
        refuse.set(5)
        assertEquals(422, assertFailsWith<GitHubException> {
            client.uploadFiles("acme", "app", "agern-screenshots", mapOf("r/a.png" to byteArrayOf(1)), "msg")
        }.status)
        assertEquals(3, requests.count { it.first.startsWith("PATCH") })
    }
}
