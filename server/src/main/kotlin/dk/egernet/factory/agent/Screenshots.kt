package dk.egernet.factory.agent

import dk.egernet.factory.ApiException
import dk.egernet.factory.Config
import dk.egernet.factory.SCREENSHOT_ROLES
import dk.egernet.factory.badRequest
import dk.egernet.factory.db.NewScreenshot
import dk.egernet.factory.db.RunStore
import dk.egernet.factory.db.ScreenshotInsertResult
import dk.egernet.factory.db.ScreenshotStore
import dk.egernet.factory.db.UserRecord
import dk.egernet.factory.forbidden
import dk.egernet.factory.images.ImageService
import dk.egernet.factory.images.SafeFiles
import dk.egernet.factory.sandbox.SandboxManager
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.UUID

/**
 * Where the reviewers of a run's current round work, recorded by the orchestrator when the round starts: the run's
 * target branch and the merge base of its base ref and HEAD (the "before" of a pair), the run's branch and its HEAD (the
 * "after"). A value that could not be determined is null.
 */
data class ReviewRefs(val baseName: String?, val baseSha: String?, val branch: String?, val headSha: String?)

/**
 * Screenshots the UX and UI design reviewers attach to their stage with `factory_attach_screenshot`
 * (docs/ARCHITECTURE.md §6 "Screenshots" and §7). Who may attach is derived from the MCP grant (session → stage →
 * role), never from tool arguments. Every refusal is an [ApiException], which the MCP server turns into a tool error.
 */
class Screenshots(
    private val cfg: Config,
    val store: ScreenshotStore,
    private val runs: RunStore,
    private val workspaces: Workspaces,
    private val publishRun: (UUID) -> Unit,
    /** The refs of the run's current review round (see [ReviewRefs]); null when none are recorded. */
    private val refs: (UUID) -> ReviewRefs? = { null },
) {
    companion object {
        /** The tool offered to `ux` and `ui-design` stage agents (in addition to the stage tools). */
        val TOOLS = setOf("factory_attach_screenshot")
        const val MAX_CAPTION = 200
        val PAIR_RE = Regex("^[a-z0-9][a-z0-9-]{0,39}$")

        /** How a review round is named in answers and notes: `build` for round 0, else `fix round <n>`. */
        fun roundName(round: Int) = if (round == 0) "build" else "fix round $round"

        /** One line: control and format characters removed, whitespace runs (newlines included) collapsed, trimmed. */
        fun sanitizeCaption(raw: String): String {
            val spaced = raw.replace(Regex("[\\s\\p{Z}]+"), " ")
            val clean = buildString {
                for (c in spaced) {
                    val t = Character.getType(c)
                    if (Character.isISOControl(c) || t == Character.FORMAT.toInt()) continue
                    append(c)
                }
            }
            return clean.replace(Regex(" {2,}"), " ").trim()
        }

        /** File name extension for a stored (sniffed) image type. */
        fun extension(mediaType: String) = when (mediaType) {
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            else -> "bin"
        }

        /** The directory below `.agern-run/` that holds each UI reviewer's own screenshot directory. */
        const val DIR = "screenshots"

        /** The screenshot directory of [role], relative to the agents' working directory (the run directory). */
        fun hostDir(role: String) = "${ImageService.RUN_DIR}/$DIR/$role"

        /** The review sandbox output directory of [role], relative to the working directory (`/run/agern-review/<role>` inside). */
        fun reviewDir(role: String) = "${SandboxManager.REVIEW_OUTPUT_HOST}/$role"

        /**
         * Empties and recreates `<root>/.agern-run/screenshots/<role>/` before a stage of [role] starts, so that the
         * reviewer starts with its own empty directory (docs/ARCHITECTURE.md §6 "Screenshots"). Touches nothing else and
         * never follows a symlink: [dk.egernet.factory.images.UnsafeDirectoryException] when `.agern-run` or a segment
         * below it is not a plain directory. Blocking.
         */
        fun prepareDir(root: Path, role: String): Path {
            // At the runner every reviewer has a new copy with an empty directory (Workspaces.prepareReview).
            if (root.startsWith(dk.egernet.factory.runner.WorkPaths.ROOT)) return root.resolve(hostDir(role))
            ImageService.ensureRunDir(root)
            val dir = SafeFiles.plainDirectories(root, ImageService.RUN_DIR, DIR, role)
            SafeFiles.deleteTree(dir)
            return SafeFiles.plainDirectories(root, ImageService.RUN_DIR, DIR, role)
        }

        /** The refusal for a file inside the working directory but outside the caller's own screenshot directories. */
        fun notOwnDirMessage(role: String) =
            "Save the screenshot in your own screenshot directory ${hostDir(role)}/ (in the review sandbox: " +
                "${SandboxManager.REVIEW_OUTPUT}/$role/, which is ${reviewDir(role)}/) and attach it from there. The reviewers " +
                "share the working directory, so a file elsewhere may be another reviewer's."

        private fun refused() = forbidden("Only the ux and ui-design reviewers can attach screenshots")
        private fun outside() = badRequest("path must be a file inside your working directory")
        private fun tooLarge(msg: String) = ApiException(HttpStatusCode.PayloadTooLarge, "screenshot_too_large", msg)
    }

    /**
     * Attaches the image at [path] (relative to the caller's screenshot directory or to the run directory, or absolute;
     * it must lie in the caller's own screenshot directory, see [read]) with [caption] to the stage the agent
     * session [sessionId] runs in. [runId] and [repo] come from the grant, [owner] is the grant's owner. Returns the
     * tool's answer; the source file is left untouched. [pair] and [side] (both or neither) make it one side of a
     * before/after pair (docs/ARCHITECTURE.md §6 "Screenshots"); where it was taken comes from [refs], never from the agent.
     */
    suspend fun attach(
        sessionId: UUID, runId: UUID?, repo: String, owner: UserRecord, path: String?, caption: String?,
        pair: String? = null, side: String? = null,
    ): String {
        // Authorisation first, before anything about the arguments is revealed.
        val run = runId?.let { runs.get(it) } ?: throw refused()
        if (run.repo != repo || run.ownerId != owner.id) throw refused()
        val stage = runs.stages(run.id).firstOrNull { it.sessionId == sessionId } ?: throw refused()
        if (stage.role !in SCREENSHOT_ROLES) throw refused()

        val given = path?.takeIf { it.isNotBlank() } ?: throw badRequest("path is required")
        val text = sanitizeCaption(caption ?: "")
        if (text.isEmpty()) throw badRequest("caption is required: say what the screenshot shows")
        if (text.codePointCount(0, text.length) > MAX_CAPTION) throw badRequest("caption is too long (at most $MAX_CAPTION characters)")
        val pairId = pair?.takeIf { it.isNotEmpty() }
        val sideName = side?.takeIf { it.isNotEmpty() }
        if ((pairId == null) != (sideName == null)) throw badRequest("pair and side go together: give both, or neither")
        if (sideName != null && sideName !in NewScreenshot.SIDES) throw badRequest("side must be \"before\" or \"after\"")
        if (pairId != null && !PAIR_RE.matches(pairId)) {
            throw badRequest("pair must be 1–40 characters: lowercase letters, digits and hyphens, starting with a letter or digit")
        }

        val bytes = withContext(Dispatchers.IO) { 
            val dir = workspaces.runDir(owner.username, run.repo, run.id)
            if (workspaces.trees.isolated) readIsolated(dir, workspaces.reviewDir(owner.username, run.repo, sessionId), stage.role, given)
            else read(dir, stage.role, given)
        }
        val type = Sniff.mediaType(bytes)
        val dims = if (type in INLINE_IMAGE_TYPES) Sniff.dimensions(type, bytes) else null
        if (dims == null) throw ApiException(HttpStatusCode.UnsupportedMediaType, "unsupported_type", "Only PNG, JPEG, GIF or WebP images are accepted")
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        val r = if (pairId != null) refs(run.id) else null
        val (refName, commit) = when (sideName) {
            NewScreenshot.BEFORE -> (r?.baseName ?: run.baseBranch) to r?.baseSha
            NewScreenshot.AFTER -> (r?.branch ?: run.branch) to r?.headSha
            else -> null to null
        }
        val res = withContext(Dispatchers.IO) {
            store.insert(
                run.id, stage.id,
                NewScreenshot(text, type, bytes, sha, dims.first, dims.second, pairId, sideName, commit, refName),
                cfg.screenshotMaxCount,
            )
        }
        return when (res) {
            is ScreenshotInsertResult.TooMany ->
                throw dk.egernet.factory.conflict("This stage already has ${res.count} screenshots (the maximum)")
            is ScreenshotInsertResult.DuplicateSide ->
                throw dk.egernet.factory.conflict("This stage already has a \"${res.side}\" screenshot for pair \"${res.pair}\"")
            is ScreenshotInsertResult.NoBefore ->
                throw dk.egernet.factory.conflict(
                    "Pair \"${res.pair}\" has no \"before\" screenshot yet: attach the before first, or attach this one without pair and side",
                )
            is ScreenshotInsertResult.Ok -> {
                publishRun(run.id)
                val m = res.meta
                val base = "Attached screenshot ${res.position} of at most ${cfg.screenshotMaxCount} for this stage: \"${m.caption}\" " +
                    "(${m.mediaType}, ${m.width}×${m.height}, ${Attachments.humanSize(m.size)})."
                val b = res.before
                when {
                    m.pair == null -> base
                    m.side == NewScreenshot.BEFORE -> "$base Pair \"${m.pair}\": before."
                    else -> "$base Pair \"${m.pair}\": after, paired with the before of ${roundName(res.beforeRound ?: 0)}." +
                        if (b != null && b.width != m.width) {
                            " Note: the before is ${b.width}×${b.height} and this image is ${m.width}×${m.height}; a pair should use the same viewport."
                        } else ""
                }
            }
        }
    }

    /**
     * [read] at the runner: the reviewer sees its copy [copy] at the run's path [worktree], and there the run's review
     * output, which is read from the run.
     */
    private fun readIsolated(worktree: Path, copy: Path, role: String, given: String): ByteArray {
        val p = try { Paths.get(given) } catch (e: InvalidPathException) { throw outside() }
        val rels = (if (p.isAbsolute) listOf(p) else listOf(worktree.resolve(hostDir(role)).resolve(p), worktree.resolve(p)))
            .map { it.normalize() }.filter { it.startsWith(worktree) }.map { worktree.relativize(it) }
        if (rels.isEmpty()) throw outside()
        val trees = workspaces.trees
        for (rel in rels) {
            val base = if (rel.startsWith(SandboxManager.REVIEW_OUTPUT_HOST)) worktree else copy
            val f = try { trees.resolve(base, base.resolve(rel)) } catch (e: dk.egernet.factory.git.OutsideTreeException) { throw outside() } ?: continue
            if (!f.isFile) throw outside()
            if (listOf(hostDir(role), reviewDir(role)).none { f.real.startsWith(base.resolve(it)) }) throw badRequest(notOwnDirMessage(role))
            val limit = cfg.screenshotMaxBytes
            val tooLarge = "The image is larger than ${Attachments.humanSize(limit)}"
            if (f.size > limit) throw tooLarge(tooLarge)
            val bytes = trees.read(f.real, limit + 1)
            if (bytes.size > limit) throw tooLarge(tooLarge)
            if (bytes.isEmpty()) throw badRequest("The file is empty")
            return bytes
        }
        throw ApiException(HttpStatusCode.NotFound, "not_found", "No such file: $given")
    }

    /**
     * The bytes of [given] for a reviewer of [role] working in [worktree] (the run directory). A relative path is
     * resolved against the role's screenshot directory first ([hostDir]) and, when nothing exists there, against
     * [worktree]; an absolute path is taken as given. The file's real path (symlinks followed) must be a regular file
     * inside the real [worktree], else "path must be a file inside your working directory", and inside the role's own
     * [hostDir] or [reviewDir], else [notOwnDirMessage]: the reviewers share the working directory, so a file elsewhere
     * may be another reviewer's. The size is checked before reading, and never more than the limit + 1 bytes are read.
     * Blocking.
     */
    private fun read(worktree: Path, role: String, given: String): ByteArray {
        val root = runCatching { worktree.toRealPath() }.getOrElse { throw outside() }
        val candidates = try {
            val p = Paths.get(given)
            if (p.isAbsolute) listOf(p) else listOf(root.resolve(hostDir(role)).resolve(p), root.resolve(p))
        } catch (e: InvalidPathException) {
            throw outside()
        }
        val candidate = candidates.firstOrNull { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } ?: candidates.last()
        val real = try {
            candidate.toRealPath()
        } catch (e: NoSuchFileException) {
            throw ApiException(HttpStatusCode.NotFound, "not_found", "No such file: $given")
        } catch (e: Exception) {
            throw outside()
        }
        if (!real.startsWith(root) || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS)) throw outside()
        val own = listOf(hostDir(role), reviewDir(role)).map { root.resolve(it).normalize() }
        if (own.none { real.startsWith(it) }) throw badRequest(notOwnDirMessage(role))
        val limit = cfg.screenshotMaxBytes
        val tooLarge = "The image is larger than ${Attachments.humanSize(limit)}"
        if (Files.size(real) > limit) throw tooLarge(tooLarge)
        // The file may grow between the check and the read: read at most limit + 1 bytes.
        val bytes = Files.newInputStream(real, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes((limit + 1).toInt()) }
        if (bytes.size > limit) throw tooLarge(tooLarge)
        if (bytes.isEmpty()) throw badRequest("The file is empty")
        return bytes
    }
}
