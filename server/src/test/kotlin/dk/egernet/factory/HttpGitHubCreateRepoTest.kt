package dk.egernet.factory

import com.sun.net.httpserver.HttpServer
import dk.egernet.factory.github.GitHubException
import dk.egernet.factory.github.HttpGitHub
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [HttpGitHub]'s repository-creating calls against a local HTTP server: method, path, JSON body and refusal details. */
class HttpGitHubCreateRepoTest {
    private data class Seen(val method: String, val path: String, val body: String)
    private val seen = java.util.concurrent.CopyOnWriteArrayList<Seen>()

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            seen += Seen(ex.requestMethod, ex.requestURI.toString(), body)
            val path = ex.requestURI.path
            val name = runCatching { AppJson.parseToJsonElement(body).jsonObject["name"]!!.jsonPrimitive.content }.getOrNull()
            val (status, out) = when {
                name == "taken" && path.endsWith("/generate") ->
                    422 to """{"message":"Unprocessable Entity","errors":["Could not clone: Name already exists on this account"]}"""
                name == "taken" ->
                    422 to """{"message":"Repository creation failed.","errors":[{"resource":"Repository","code":"custom","field":"name","message":"name already exists on this account"}]}"""
                ex.requestMethod == "POST" -> 201 to
                    """{"id":1,"name":"$name","full_name":"acme/$name","private":true,"visibility":"private","html_url":"https://github.com/acme/$name","default_branch":"main"}"""
                path == "/gitignore/templates" -> 200 to """["Go","Kotlin"]"""
                path == "/licenses" -> 200 to """[{"key":"mit","name":"MIT License","spdx_id":"MIT"}]"""
                path == "/orgs/acme" -> 200 to """{"login":"acme","members_can_create_internal_repositories":true}"""
                else -> 404 to """{"message":"Not Found"}"""
            }
            val bytes = out.toByteArray()
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        start()
    }
    private val client = HttpGitHub("http://127.0.0.1:${server.address.port}", "https://github.com").client("ghp_SECRETtoken0123456789")

    @AfterTest fun tearDown() = server.stop(0)

    private fun body(s: Seen) = AppJson.parseToJsonElement(s.body).jsonObject.mapValues { it.value.jsonPrimitive.content }

    @Test
    fun `createOrgRepo posts to the organization with the chosen options`() {
        val r = client.createOrgRepo("acme", "new-app", "A new app", "internal", true, "Kotlin", "mit")
        assertEquals("new-app", r.name)
        assertEquals("private", r.visibility)
        val s = seen.single()
        assertEquals("POST" to "/orgs/acme/repos", s.method to s.path)
        assertEquals(
            mapOf(
                "name" to "new-app", "description" to "A new app", "visibility" to "internal", "private" to "true",
                "auto_init" to "true", "gitignore_template" to "Kotlin", "license_template" to "mit",
            ),
            body(s),
        )
        seen.clear()
        client.createOrgRepo("acme", "pub", null, "public", false, null, null)
        assertEquals(mapOf("name" to "pub", "visibility" to "public", "private" to "false", "auto_init" to "false"), body(seen.single()))
    }

    @Test
    fun `createRepoFromTemplate generates from the template in the organization`() {
        client.createRepoFromTemplate("acme", "tpl", "from-tpl", null, false)
        val s = seen.single()
        assertEquals("POST" to "/repos/acme/tpl/generate", s.method to s.path)
        assertEquals(mapOf("owner" to "acme", "name" to "from-tpl", "private" to "false", "include_all_branches" to "false"), body(s))
    }

    @Test
    fun `refusals carry GitHub's errors as details, objects and strings alike`() {
        val e1 = assertFailsWith<GitHubException> { client.createOrgRepo("acme", "taken", null, "private", true, null, null) }
        assertEquals(422, e1.status)
        assertEquals(listOf("name: name already exists on this account"), e1.details)
        assertEquals("GitHub create repository failed: 422 Repository creation failed.", e1.message)
        val e2 = assertFailsWith<GitHubException> { client.createRepoFromTemplate("acme", "tpl", "taken", null, true) }
        assertEquals(listOf("Could not clone: Name already exists on this account"), e2.details)
    }

    @Test
    fun `option lists and the internal hint`() {
        assertEquals(listOf("Go", "Kotlin"), client.gitignoreTemplates())
        assertEquals("mit", client.licenses().single().key)
        assertTrue(client.orgAllowsInternal("acme"))
        assertFalse(client.orgAllowsInternal("other"))
        assertTrue(seen.any { it.path == "/licenses?per_page=100" })
    }
}
