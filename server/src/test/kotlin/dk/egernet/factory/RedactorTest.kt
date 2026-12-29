package dk.egernet.factory

import dk.egernet.factory.agent.PartialRedactor
import dk.egernet.factory.security.Redactor
import dk.egernet.factory.security.Tokens
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.system.measureTimeMillis
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RedactorTest {
    private val secret = "p@ss/wörd+with \"quotes\" & more"
    private val r = Redactor().apply { register(secret) }
    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())
    private fun url64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

    private fun gone(text: String, vararg pieces: String) {
        val out = r.redact(text)
        assertTrue(Redactor.MARK in out, "nothing was found in: $text")
        for (p in pieces) assertFalse(p in out, out)
    }

    @Test
    fun `a value in use is found plain, escaped, URL-encoded and in base64 wherever it stands`() {
        gone("before $secret after", secret)
        assertEquals("before [redacted] after", r.redact("before $secret after"))
        gone(JsonPrimitive(JsonPrimitive(secret).toString()).toString(), "with")
        val url = URLEncoder.encode(secret, Charsets.UTF_8)
        for (u in listOf(url, url.replace("+", "%20"), Regex("%..").replace(url) { it.value.lowercase() })) gone("https://host/?q=$u&x=1", u)
        for (user in listOf("", "x", "me", "x-access-token", "someone")) for (after in listOf("", "\n", "@host and more")) {
            val plain = "$user:$secret$after"
            gone("Authorization: Basic ${b64(plain)}", b64(plain).drop(8).take(24))
            gone("x=${url64(plain)};", url64(plain).drop((user.length + 1) * 4 / 3 + 4).take(20))
        }
    }

    @Test
    fun `well-known tokens are found without being known`() {
        val x = "0123456789" + "abcdefghijklmnopqrstuvwxyzABCD"
        for (t in listOf("ghp_$x", "gho_$x", "ghs_$x", "github_pat_$x", "sk-ant-oat01-$x", "sk-proj-$x", "agern_pat_$x", "agern_mcp_$x", "agern_ses_$x",
            "AIza$x", "AKIA" + "ABCDEFGHIJKLMNOP", "xoxb-$x", "glpat-$x", "npm_$x", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6.$x")) {
            assertEquals("a [redacted], b", r.redact("a $t, b"))
            assertEquals("\\n[redacted]\\n", r.redact("\\n$t\\n"), "after an escaped line break")
        }
        assertEquals("Authorization: Bearer [redacted]\nx", r.redact("Authorization: Bearer $x\nx"))
        assertEquals("https://me:[redacted]@github.com/a", r.redact("https://me:hunter2@github.com/a"))
        val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nabc\ndef\n-----END OPENSSH PRIVATE KEY-----"
        assertEquals("x [redacted] y", r.redact("x $key y"))
        assertEquals("x [redacted]", r.redact("x ${key.take(45)}"), "cut off")
    }

    @Test
    fun `ordinary text stays as it is, and what is redacted stays redacted`() {
        val code = """
            val task-list = "sk-short"; https://example.com:8080/a@b http://localhost:8080 ghp_ short "Bearer token" Basic usage
            -----BEGIN CERTIFICATE-----
            eyJhIjoiYiJ9 is base64 of an object; a1b2c3d4e5f60718293a4b5c6d7e8f9001122334 is a commit; risk-assessment-of-a-very-long-kebab-case-name-here
        """.trimIndent()
        assertSame(code, r.redact(code))
        val once = r.redact("$secret https://a:$secret@b Bearer ${"x".repeat(30)}")
        assertEquals(once, r.redact(once))
        val plain = Redactor().apply { register("factory"); register("postgres"); register(null as String?) }
        assertEquals("the factory uses postgres", plain.redact("the factory uses postgres"))
    }

    @Test
    fun `JSON keeps its structure`() {
        val o = buildJsonObject { put("a", 1); put("t", secret); putJsonObject("n") { put("k $secret", JsonPrimitive("x")); put("b", true) } }
        val out = r.redact(o)
        assertEquals("""{"a":1,"t":"[redacted]","n":{"k [redacted]":"x","b":true}}""", out.toString())
        val clean = buildJsonObject { put("a", "b"); putJsonObject("n") { put("c", "d") } }
        assertSame(clean, r.redact(clean))
    }

    @Test
    fun `a secret split over pieces never shows, whatever the split`() {
        val token = "ghp_0123456789abcdefghijklmnopqrstuvwxyz"
        val pem = "-----BEGIN RSA PRIVATE KEY-----\nMIIabc\nMIIdef\n-----END RSA PRIVATE KEY-----"
        val text = "Here it is: $token and\n$pem\nthen some more text, " + "x".repeat(50) + " end."
        val random = Random(7)
        repeat(300) {
            val s = r.stream()
            val out = StringBuilder()
            var i = 0
            while (i < text.length) { val n = random.nextInt(1, 20).coerceAtMost(text.length - i); out.append(s.next(text.substring(i, i + n))); i += n }
            out.append(s.end())
            assertEquals(r.redact(text), out.toString())
        }
        // What needs a look at more than one word: a value with spaces, and a token only `Bearer` gives away.
        for (whole in listOf("it is $secret, yes", "Authorization: Bearer ${"q".repeat(40)} done")) for (at in 1 until whole.length) {
            val s = r.stream()
            assertEquals(r.redact(whole), s.next(whole.substring(0, at)) + s.next(whole.substring(at)) + s.end(), "split at $at")
        }
        // Prose is shown word by word, not held back.
        val s = Redactor().stream()
        assertEquals("Hello ", s.next("Hello wor"))
        assertEquals("world ", s.next("ld and").removeSuffix("and"))
        // Nor when a long value with white space is in use: only what may be its beginning waits.
        val lines = Redactor().apply { register((1..20).joinToString("\n") { "line $it of the value" }) }
        val live = lines.stream()
        assertEquals("1 2 3 ", live.next("1 ") + live.next("2 ") + live.next("3 "))
        assertEquals("", live.next("line 1 of ") + live.next("the value\nline 2 "))
        assertEquals("line 1 of the value\nline 2 is ", live.next("is ") + live.next("another ").let { it.removeSuffix("another ") })
        val long = "before line 1 " + (1..20).joinToString("\n") { "line $it of the value" } + "x after"
        repeat(300) {
            val s2 = lines.stream()
            val out = StringBuilder()
            var i = 0
            while (i < long.length) { val n = random.nextInt(1, 60).coerceAtMost(long.length - i); out.append(s2.next(long.substring(i, i + n))); i += n }
            assertEquals(lines.redact(long), out.toString() + s2.end())
        }
        // One endless word does not pile up.
        val endless = r.stream()
        var shown = 0
        repeat(200) { shown += endless.next("y".repeat(1000)).length }
        assertTrue(shown > 150_000)
    }

    @Test
    fun `stream events of an agent show the rest of a block when it ends`() {
        fun delta(text: String, index: Int = 0) = AppJson.parseToJsonElement(
            """{"type":"stream_event","event":{"type":"content_block_delta","index":$index,"delta":{"type":"text_delta","text":${JsonPrimitive(text)}}}}""",
        ).jsonObject
        fun JsonObject.text() = this["event"]!!.jsonObject["delta"]?.jsonObject?.get("text")?.jsonPrimitive?.content
        val p = PartialRedactor(Redactor())
        assertEquals(listOf("the "), p.next(delta("the ghp_0123456789")).map { it.text() })
        assertTrue(p.next(delta("other", index = 1)).isEmpty(), "blocks do not mix")
        assertTrue(p.next(delta("abcdefghijklmnopqrstuvwxyz")).isEmpty())
        val stop = AppJson.parseToJsonElement("""{"type":"stream_event","event":{"type":"content_block_stop","index":0}}""").jsonObject
        val last = p.next(stop)
        assertEquals("[redacted]", last.first().text())
        assertEquals(stop, last.last())
    }

    @Test
    fun `large output is quick`() {
        val many = Redactor().apply { repeat(60) { register(Tokens.random(32)) } }
        val text = buildString { val rnd = Random(1); while (length < 8_000_000) append("line ").append(rnd.nextLong()).append(" of some = output;\n") }
        many.redact(text)
        val ms = measureTimeMillis { assertSame(text, many.redact(text)) }
        assertTrue(ms < 2_000, "8 MB took $ms ms")
    }
}

/** What an agent writes, with the secrets it was given, on every way out. */
class AgentOutputRedactionTest {
    private val world = TestWorld()
    @AfterTest fun tearDown() = world.close()

    @Test
    fun `no secret in use reaches the stored events, the live stream or the run`() {
        val alice = world.user("alice")
        val s = world.services
        val claude = "sk-ant-oat-alice-secret"
        val github = "fake-alice"
        lateinit var mcp: String
        val live = CopyOnWriteArrayList<String>()
        world.launcher.chat = { p, _ ->
            mcp = Regex("Bearer ([A-Za-z0-9_-]+)").find(p.spec.mcpConfigJson)!!.groupValues[1]
            p.init()
            val all = "$claude $github $mcp ${Base64.getEncoder().encodeToString("x-access-token:$claude".toByteArray())}"
            fun event(json: String) = p.emit(AppJson.parseToJsonElement(json).jsonObject)
            for (part in all.chunked(7)) {
                event("""{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":${JsonPrimitive(part)}}}}""")
            }
            event("""{"type":"stream_event","event":{"type":"content_block_stop","index":0}}""")
            event("""{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t","content":[{"type":"text","text":${JsonPrimitive("env: $all")}}]}]},"toolUseResult":{"stdout":${JsonPrimitive(all)}}}""")
            p.emitRaw("not json: $all")
            p.result("the token is $all")
        }
        val chat = s.agents.createChat(alice, "demo-app", null)
        runBlocking {
            val collector = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { s.bus.session(chat.id).collect { live += it.payload.toString() } }
            s.agents.sendInput(alice, chat, "print your secrets")
            withTimeout(10_000) { while (live.none { "\"type\":\"result\"" in it }) delay(20) }
            collector.cancel()
        }
        val stored = s.events.list(chat.id, 0, 1000).map { it.payload.toString() }
        assertTrue(stored.any { "tool_result" in it && Redactor.MARK in it } && live.any { "stream_event" in it && Redactor.MARK in it })
        val encoded = Base64.getEncoder().encodeToString("x-access-token:$claude".toByteArray()).takeLast(16)
        for (text in stored + live + s.sessions.get(chat.id).toString()) for (leak in listOf(claude, github, mcp, encoded)) assertFalse(leak in text, "$leak in $text")
    }
}
