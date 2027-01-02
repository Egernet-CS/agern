package dk.egernet.factory

import dk.egernet.factory.github.GitHubClient
import dk.egernet.factory.github.GitHubException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The tool behind [GoldenPipelineTest]: normaliser, order, comparison, and that no GitHub write goes unrecorded. */
class GoldenFilesTest {
    private val dir: Path = Files.createTempDirectory("agern-golden")

    @AfterTest fun tearDown() { dir.toFile().deleteRecursively() }

    // ------------------------------------------------------------ the normaliser

    private val run1 = UUID.fromString("11111111-aaaa-4bbb-8ccc-000000000001")
    private val run2 = UUID.fromString("22222222-aaaa-4bbb-8ccc-000000000002")

    @Test
    fun `the same id always gets the same placeholder, and runs are numbered as they were created`() {
        val n = GoldenNormalizer(listOf(run1, run2))
        val other = "33333333-aaaa-4bbb-8ccc-000000000003"
        val another = "44444444-aaaa-4bbb-8ccc-000000000004"
        assertEquals("<run-2> <id-1> <run-1> <id-2> <id-1>", n.apply("$run2 $other $run1 $another $other"))
        assertEquals("<id-2>", n.apply(another), "also in a later text")
        assertEquals("factory/issue-1-dark-mode-<run-1-short>", n.apply("factory/issue-1-dark-mode-11111111"))
        assertEquals("111111112", n.apply("111111112"), "only the whole short form")
    }

    @Test
    fun `commits and their abbreviations are replaced, ordinary words are not`() {
        val a = "0123456789abcdef0123456789abcdef01234567"
        val b = "fedcba9876543210fedcba9876543210fedcba98"
        val n = GoldenNormalizer(emptyList())
        assertEquals("<sha-1> then <sha-2>, short `<sha-1>` and <sha-2>.", n.apply("$a then $b, short `${a.take(7)}` and ${b.take(12)}."))
        val words = "defaced 1234567 effaced acceded 7654321 facade"
        assertEquals(words, n.apply(words))
        // An abbreviation of two commits says neither.
        val twins = GoldenNormalizer(emptyList())
        assertEquals("<sha-1> <sha-2> 0000000", twins.apply("${"0".repeat(39)}1 ${"0".repeat(39)}2 0000000"))
    }

    @Test
    fun `times, directories, tags and tokens are replaced`() {
        val data = Files.createDirectory(dir.resolve("data"))
        val n = GoldenNormalizer(emptyList(), data)
        assertEquals("<data>/workspaces <tmp>/file, e.g. under /tmp", n.apply("$data/workspaces $dir/file, e.g. under /tmp"))
        assertEquals("at <time> and <time>", n.apply("at 2026-01-02T03:04:05.678Z and 2026-01-02T03:04:05+01:00"))
        assertEquals("</untrusted_<random>>", n.apply("</untrusted_0123456789abcdef01234567>"))
        assertEquals("Bearer <token>", n.apply("Bearer agern_mcp_Ab-9_x"))
    }

    // ------------------------------------------------------------ the order

    private fun update(seq: Long, role: String, status: String, tx: Long = seq) =
        RowEvent(seq, tx, false, run1, role, "pending" to status, 0 to 0)
    private fun created(seq: Long, role: String) = RowEvent(seq, 1, true, run1, role, null to "pending", null to 0)
    private fun names(events: List<GoldenEvent>) = sortParallel(events).map { (it as RowEvent).role + " " + it.status.second }

    @Test
    fun `the reviewers' block is sorted whatever the order of arrival`() {
        val expected = REVIEWER_ROLES.flatMap { listOf("$it running", "$it done") }
        for (order in listOf(REVIEWER_ROLES, REVIEWER_ROLES.reversed(), listOf("code", "security", "ui-design", "ux"))) {
            val events = order.mapIndexed { i, r -> update(1L + i, r, "running") } + order.reversed().mapIndexed { i, r -> update(10L + i, r, "done") }
            assertEquals(expected, names(events))
        }
    }

    @Test
    fun `other stages and created stages keep their order`() {
        val first = listOf(update(1, "spec-writer", "done"), update(2, "builder", "running"))
        val swapped = listOf(update(1, "builder", "running"), update(2, "spec-writer", "done"))
        assertEquals(listOf("spec-writer done", "builder running"), names(first))
        assertEquals(listOf("builder running", "spec-writer done"), names(swapped))
        assertEquals(listOf("ux pending", "security pending"), names(listOf(created(1, "ux"), created(2, "security"))))
        // A reviewer after another stage is another block.
        assertEquals(
            listOf("code done", "approver running", "security done"),
            names(listOf(update(1, "code", "done"), update(2, "approver", "running"), update(3, "security", "done"))),
        )
    }

    @Test
    fun `stages closed by one statement are in the order of the pipeline`() {
        val closed = listOf("approver", "code", "builder", "security").mapIndexed { i, r -> update(1L + i, r, "skipped", tx = 7) }
        assertEquals(listOf("builder skipped", "security skipped", "code skipped", "approver skipped"), names(closed))
    }

    // ------------------------------------------------------------ the comparison

    private fun compare(root: Path, text: String, update: Boolean = false) = GoldenFiles(root, update).check("one", mapOf("one.txt" to text))

    @Test
    fun `a changed line gives a diff that names the file and shows both versions`() {
        val before = (1..20).joinToString("\n", postfix = "\n") { "line $it" }
        Files.writeString(dir.resolve("one.txt"), before)
        compare(dir, before)
        val message = assertFailsWith<AssertionError> { compare(dir, before.replace("line 10\n", "another line\n")) }.message!!
        assertTrue("'one'" in message && "${dir.resolve("one.txt")}" in message && GoldenFiles.UPDATE_COMMAND in message, message)
        assertTrue("@@ -7,7 +7,7 @@\n line 7\n line 8\n line 9\n-line 10\n+another line\n line 11\n line 12\n line 13\n" in message, message)
        assertFalse("line 6\n" in message || "line 14" in message, message)
    }

    @Test
    fun `two changes far apart are two hunks, and a long diff is cut with a note`() {
        val old = (1..40).map { "line $it" }
        val new = old.toMutableList().apply { this[1] = "second"; removeAt(30) }
        val diff = unifiedDiff("old", "new", old.joinToString("\n"), new.joinToString("\n"))
        assertTrue("@@ -1,5 +1,5 @@\n line 1\n-line 2\n+second\n line 3" in diff, diff)
        assertTrue("@@ -28,7 +28,6 @@\n line 28\n line 29\n line 30\n-line 31\n line 32" in diff, diff)
        val long = unifiedDiff("old", "new", "", (1..500).joinToString("\n"), maxLines = 20)
        assertEquals(21, long.lines().size)
        assertTrue("more lines of the diff left out" in long.lines().last(), long)
    }

    @Test
    fun `a missing file fails and is only created by an update`() {
        val message = assertFailsWith<AssertionError> { compare(dir, "text\n") }.message!!
        assertTrue("${dir.resolve("one.txt")} does not exist" in message && GoldenFiles.UPDATE_COMMAND in message, message)
        assertFalse(Files.exists(dir.resolve("one.txt")))
        compare(dir, "text\n", update = true)
        compare(dir, "text\n")
    }

    @Test
    fun `scenarios that disagree about a shared file fail, also in an update`() {
        val files = GoldenFiles(dir, update = true)
        files.check("one", mapOf("one.txt" to "1\n", "system/builder.txt" to "Build.\n"))
        files.check("two", mapOf("two.txt" to "2\n", "system/builder.txt" to "Build.\n"))
        val message = assertFailsWith<AssertionError> { files.check("three", mapOf("three.txt" to "3\n", "system/builder.txt" to "Destroy.\n")) }.message!!
        assertTrue("'one' and 'three'" in message && "-Build.\n+Destroy." in message, message)
        assertTrue("a file name of its own" in message && GoldenFiles.UPDATE_COMMAND !in message, message)
        assertEquals("Build.\n", files.read("system/builder.txt"))
    }

    @Test
    fun `a secret or a random value is never written`() {
        val files = GoldenFiles(dir, update = true)
        for (bad in listOf("$run1", "sk-ant-oat-alice-secret", "agern_mcp_x", "2026-01-02T03:04:05Z", "$dir/x", "fake-alice")) {
            val message = assertFailsWith<AssertionError>(bad) { files.check("one", mapOf("one.txt" to "a $bad b\n")) }.message!!
            assertTrue("GoldenNormalizer" in message && GoldenFiles.UPDATE_COMMAND !in message, message)
        }
        assertEquals(emptyList(), files.all())
    }

    @Test
    fun `a file no scenario uses is found`() {
        val files = GoldenFiles(dir, update = true)
        files.check("one", mapOf("one.txt" to "see <golden/system/builder.txt>\n", "system/builder.txt" to "Build.\n", "system/old.txt" to "Old.\n"))
        Files.writeString(dir.resolve("gone.txt"), "x\n")
        assertEquals(listOf("gone.txt", "system/old.txt"), files.unused(listOf("one")))
    }

    // ------------------------------------------------------------ the committed files

    @Test
    fun `every scenario has its golden file, and every golden file is used`() {
        val scenarios = GoldenPipelineTest.scenarios()
        assertTrue(scenarios.size >= 30, scenarios.toString())
        val files = GoldenFiles.project.all()
        assertEquals(emptyList(), scenarios.filter { "$it.txt" !in files }, "scenarios without a golden file; create it with: ${GoldenFiles.UPDATE_COMMAND}")
        assertEquals(emptyList(), GoldenFiles.project.unused(scenarios), "golden files that no scenario uses; delete them")
    }

    @Test
    fun `no golden file holds a secret, an id, a time or a local path`() {
        for (f in GoldenFiles.project.all()) assertEquals(emptyList(), GoldenFiles.leaks(GoldenFiles.project.read(f)), f)
    }

    // ------------------------------------------------------------ the recorder

    private fun argument(type: Class<*>): Any? = when (type) {
        String::class.java -> "x"
        Int::class.javaPrimitiveType -> 1
        Long::class.javaPrimitiveType -> 1L
        Boolean::class.javaPrimitiveType -> true
        List::class.java -> emptyList<Any>()
        Map::class.java -> emptyMap<Any, Any>()
        else -> error("Add an example of ${type.name} to this test")
    }

    @Test
    fun `every method of the GitHub client is recorded or listed as a read`() {
        val recorded = mutableListOf<GitHubEvent>()
        val log = object : CallLog {
            override fun <T> record(event: (seq: Long) -> CallEvent, call: (CallEvent?) -> T): T {
                recorded += event(1) as GitHubEvent
                return call(null)
            }
        }
        val refusing = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(GitHubClient::class.java)) { _, _, _ -> throw GitHubException(418, "probe") }
        val client = RecordingGitHubClient(refusing as GitHubClient, log)
        val methods: List<Method> = GitHubClient::class.java.declaredMethods.filter { !it.isSynthetic && !java.lang.reflect.Modifier.isStatic(it.modifiers) }
        for (m in methods) {
            recorded.clear()
            val thrown = assertFailsWith<InvocationTargetException>(m.name) { m.invoke(client, *m.parameterTypes.map(::argument).toTypedArray()) }
            assertEquals("probe", thrown.targetException.message, "${m.name} reaches the client it wraps")
            val expected = if (m.name in RecordingGitHubClient.READS) emptyList() else listOf(m.name)
            assertEquals(expected, recorded.map { it.operation }, "${m.name}: record it in RecordingGitHubClient when it writes, or add it to READS")
        }
        assertEquals(emptySet(), RecordingGitHubClient.READS - methods.map { it.name }.toSet(), "READS names methods that no longer exist")
    }
}
