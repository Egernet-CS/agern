package dk.egernet.factory.pipeline

import dk.egernet.factory.github.GhComparison

/**
 * Files that decide what runs with a project's or Agern's rights, or what agents are told: a change to one is merged only
 * after a person confirmed that commit, whatever the merge policy (docs/ARCHITECTURE.md §6 "Protected files").
 */
object ProtectedPaths {
    /** Directories, at any depth (`a/.claude/x` too); `.github` counts for its workflows and actions. */
    private val DIRECTORIES = listOf(listOf(".github", "workflows"), listOf(".github", "actions"), listOf(".claude"), listOf(".agern"))
    /** File names, at any depth. */
    private val FILES = setOf("claude.md", "claude.local.md", "agents.md", ".mcp.json", ".gitmodules", "codeowners")
    /** How many paths are listed for people; the rest is counted. */
    const val MAX_LISTED = 50

    /** Compared without case: some file systems agents and tools run on do not know the difference. */
    fun matches(path: String): Boolean {
        val parts = path.lowercase().split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return false
        // The directory itself too: a submodule or a symbolic link can take its place.
        return parts.last() in FILES || DIRECTORIES.any { d -> parts.windowed(d.size).any { it == d } }
    }

    /** The protected files [cmp] changes, adds, deletes or renames (the old and the new name), sorted. */
    fun of(cmp: GhComparison): List<String> =
        cmp.files.flatMap { listOfNotNull(it.filename, it.previousFilename) }.filter { matches(it) }.distinct().sorted()

    /** [paths] for a sentence: at most ten, without control characters or backticks. */
    fun listed(paths: List<String>): String = paths.take(10).joinToString(", ") { p ->
        "`" + p.take(200).map { if (it.isISOControl() || it == '`') '?' else it }.joinToString("") + "`"
    } + if (paths.size > 10) " (and ${paths.size - 10} more)" else ""
}
