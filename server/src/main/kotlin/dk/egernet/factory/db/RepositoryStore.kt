package dk.egernet.factory.db

import dk.egernet.factory.BlockedDataDto
import dk.egernet.factory.RunStatus
import java.sql.Connection
import java.time.Instant

/** One row of `repositories` (docs/ARCHITECTURE.md §4 "Repository identity"). */
data class KnownRepository(
    val name: String, val githubId: Long?, val blockedId: Long?, val blockedSince: Instant?, val archived: Boolean,
)

/** The identities of repositories, and what Agern stores under a repository's name. */
class RepositoryStore(private val db: Db) {
    fun all(): List<KnownRepository> = db.query("SELECT * FROM repositories ORDER BY lower(name)") { rs ->
        KnownRepository(
            rs.getString("name"), rs.getLong("github_id").takeUnless { rs.wasNull() },
            rs.getLong("blocked_id").takeUnless { rs.wasNull() }, rs.instantOrNull("blocked_since"), rs.getBoolean("archived"),
        )
    }

    fun save(r: KnownRepository) {
        db.update(
            """INSERT INTO repositories(name, github_id, blocked_id, blocked_since, archived) VALUES (?, ?, ?, ?, ?)
               ON CONFLICT (lower(name)) DO UPDATE SET github_id = EXCLUDED.github_id, blocked_id = EXCLUDED.blocked_id,
                 blocked_since = EXCLUDED.blocked_since, archived = EXCLUDED.archived""",
            r.name, r.githubId, r.blockedId, r.blockedSince, r.archived,
        )
    }

    /** When the oldest thing recorded under [name] was made; null without any. */
    fun oldestData(name: String): Instant? = db.queryOne(
        "SELECT min(at) AS at FROM (" +
            DATED.joinToString(" UNION ALL ") { (table, column) -> "SELECT min($column) AS at FROM $table WHERE lower(repo) = lower(?)" } + ") x",
        *Array(DATED.size) { name },
    ) { it.instantOrNull("at") }

    /** What is recorded under [name], for the admin who decides about it. */
    fun data(name: String): BlockedDataDto {
        fun count(table: String, more: String = "") =
            db.queryOne("SELECT count(*) AS n FROM $table WHERE lower(repo) = lower(?) $more", name) { it.getInt("n") } ?: 0
        return BlockedDataDto(
            runs = count("runs"), releases = count("releases"), files = count("project_files"),
            tokens = count("mcp_tokens", "AND revoked_at IS NULL"), deployKey = count("deploy_keys") > 0,
            deployApproval = count("deploy_approvals") + count("sandbox_vm_approvals") > 0, settings = count("project_settings") > 0,
        )
    }

    /** Whether a run of [name] is being worked on. */
    fun busy(name: String): Boolean = (
        db.queryOne(
            "SELECT count(*) AS n FROM runs WHERE (lower(repo) = lower(?) OR lower(target_repo) = lower(?)) AND status IN " +
                WORKING.joinToString(", ", "(", ")") { "'$it'" },
            name, name,
        ) { it.getInt("n") } ?: 0
        ) > 0

    /**
     * Puts everything recorded under [name] aside under [archived] and gives [name] to the repository [githubId]. What
     * grants something (deploy key, approvals, tokens) ends; what is not finished is cancelled. One transaction.
     */
    fun separate(name: String, archived: String, old: Long?, githubId: Long) = db.tx { c ->
        fun run(sql: String, vararg params: Any?) = c.prepare(sql, params).use { it.executeUpdate() }
        for (t in GRANTS) run("DELETE FROM $t WHERE lower(repo) = lower(?)", name)
        run("UPDATE mcp_tokens SET revoked_at = now() WHERE lower(repo) = lower(?) AND revoked_at IS NULL", name)
        run(
            "UPDATE runs SET status = 'cancelled', ended_at = coalesce(ended_at, now()) WHERE lower(repo) = lower(?) AND status IN " +
                RunStatus.ACTIVE.joinToString(", ", "(", ")") { "'$it'" },
            name,
        )
        run("UPDATE releases SET status = 'cancelled' WHERE lower(repo) = lower(?) AND status NOT IN ('released', 'cancelled')", name)
        for ((table, column) in NAMED) run("UPDATE $table SET $column = ? WHERE lower($column) = lower(?)", archived, name)
        for (table in LISTED) renameInLists(c, table, name, archived)
        run("UPDATE repositories SET github_id = ?, blocked_id = NULL, blocked_since = NULL WHERE lower(name) = lower(?)", githubId, name)
        run("INSERT INTO repositories(name, github_id, archived) VALUES (?, ?, true)", archived, old)
    }

    /** `context_repos` holds a comma-separated list. */
    private fun renameInLists(c: Connection, table: String, name: String, archived: String) {
        val rows = c.prepare("SELECT id, context_repos FROM $table WHERE context_repos <> ''", emptyArray()).use { ps ->
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.uuid("id") to splitRepos(rs.getString("context_repos"))) } }
        }
        for ((id, repos) in rows) {
            if (repos.none { it.equals(name, ignoreCase = true) }) continue
            val renamed = joinRepos(repos.map { if (it.equals(name, ignoreCase = true)) archived else it })
            c.prepare("UPDATE $table SET context_repos = ? WHERE id = ?", arrayOf(renamed, id)).use { it.executeUpdate() }
        }
    }

    companion object {
        /** What gives a repository something: never handed on. */
        val GRANTS = listOf("deploy_keys", "deploy_approvals", "sandbox_approvals", "sandbox_vm_approvals", "chat_branches")

        /** Every column with the name of one repository, besides [GRANTS] and `repositories`; RepositoriesTest finds new ones. */
        val NAMED = listOf(
            "runs" to "repo", "runs" to "target_repo", "agent_sessions" to "repo", "software_requests" to "repo", "releases" to "repo",
            "release_issues" to "repo", "release_repos" to "repo", "release_pulls" to "repo", "release_commits" to "repo",
            "generated_images" to "repo", "project_icons" to "repo", "mcp_tokens" to "repo", "project_settings" to "repo",
            "project_settings_archive" to "repo", "sandbox_vm_leases" to "repo", "project_files" to "repo", "project_file_uploads" to "repo",
            "project_file_managers" to "repo", "confirmations" to "repo", "flows" to "repo",
        )

        /** Tables with a `context_repos` list. */
        val LISTED = listOf("runs", "agent_sessions")

        /** Columns that tell how old a name's data is at most. */
        private val DATED = listOf(
            "runs" to "created_at", "agent_sessions" to "created_at", "releases" to "created_at", "software_requests" to "created_at",
            "mcp_tokens" to "created_at", "project_settings" to "updated_at", "project_files" to "created_at", "project_icons" to "updated_at",
            "deploy_keys" to "created_at", "deploy_approvals" to "approved_at", "sandbox_approvals" to "approved_at",
            "sandbox_vm_approvals" to "approved_at", "confirmations" to "created_at", "flows" to "created_at",
        )
        private val WORKING = RunStatus.ACTIVE - RunStatus.NEEDS_HUMAN - RunStatus.WAITING_FOR_CHECKS
    }
}
