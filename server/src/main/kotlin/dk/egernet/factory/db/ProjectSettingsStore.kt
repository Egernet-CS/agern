package dk.egernet.factory.db

import dk.egernet.factory.ProjectSettingsDto
import dk.egernet.factory.conflict
import dk.egernet.factory.flow.CatalogStatus
import dk.egernet.factory.notFound
import java.sql.ResultSet
import java.util.UUID

/**
 * Per-project settings set by an admin (docs/ARCHITECTURE.md §6 "Merge policy", "Base branch", "Tag and GitHub release"),
 * one row per repository, keyed by its name without regard to letter case, as on GitHub. A repository without a row has the defaults ([ProjectSettingsDto] with
 * policy `automatic`, no reviewers, the default branch as base, tagging `v{name}` on, no GitHub release and failed
 * checks re-run once, one release building at a time).
 */
class ProjectSettingsStore(private val db: Db) {
    private val columns = "merge_policy, reviewers, team_reviewers, base_branch, release_tag, release_tag_pattern, github_release, rerun_checks, " +
        "max_building_releases"

    private fun map(rs: ResultSet) = ProjectSettingsDto(
        rs.getString("merge_policy"), splitRepos(rs.getString("reviewers")), splitRepos(rs.getString("team_reviewers")),
        rs.getString("base_branch"), rs.getBoolean("release_tag"), rs.getString("release_tag_pattern"), rs.getString("github_release"),
        rs.getBoolean("rerun_checks"), rs.getInt("max_building_releases"),
    )

    /** The settings of [repo]: the stored row, or the defaults. */
    fun get(repo: String): ProjectSettingsDto =
        db.queryOne("SELECT $columns FROM project_settings WHERE lower(repo) = lower(?)", repo, map = ::map) ?: ProjectSettingsDto()

    /** Every stored row by repository in lower case, in one query (for the project list). */
    fun all(): Map<String, ProjectSettingsDto> =
        db.query("SELECT repo, $columns FROM project_settings") { it.getString("repo").lowercase() to map(it) }.toMap()

    /** Stores [settings] for [repo] (already validated), replacing earlier ones in the same statement. */
    fun put(repo: String, settings: ProjectSettingsDto, by: UUID) = db.update(
        """INSERT INTO project_settings(repo, $columns, updated_by, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
           ON CONFLICT (lower(repo)) DO UPDATE SET repo = EXCLUDED.repo, merge_policy = EXCLUDED.merge_policy, reviewers = EXCLUDED.reviewers,
             team_reviewers = EXCLUDED.team_reviewers, base_branch = EXCLUDED.base_branch, release_tag = EXCLUDED.release_tag,
             release_tag_pattern = EXCLUDED.release_tag_pattern, github_release = EXCLUDED.github_release, rerun_checks = EXCLUDED.rerun_checks,
             max_building_releases = EXCLUDED.max_building_releases,
             updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at""",
        repo, settings.mergePolicy, joinRepos(settings.reviewers), joinRepos(settings.teamReviewers), settings.baseBranch,
        settings.releaseTag, settings.releaseTagPattern, settings.githubRelease, settings.rerunChecks, settings.maxBuildingReleases, by,
    )

    /** The flow new runs of [repo] use; null: `standard`. Apart from [ProjectSettingsDto], which replaces everything it holds. */
    fun defaultFlowId(repo: String): UUID? =
        db.query("SELECT default_flow_id FROM project_settings WHERE lower(repo) = lower(?)", repo) { it.uuidOrNull("default_flow_id") }.firstOrNull()

    /** Makes [flowId], an active flow of [repo], its default; null: `standard`. The other settings stay as they are. */
    fun setDefaultFlow(repo: String, flowId: UUID?, by: UUID) = db.tx { c ->
        if (flowId != null) {
            // Locked, so that the flow is not archived before this commits.
            val flow = c.prepare("SELECT status, archived FROM flows WHERE id = ? AND lower(repo) = lower(?) FOR SHARE", arrayOf(flowId, repo)).use { ps ->
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString("status") to rs.getBoolean("archived") else null }
            } ?: throw notFound("This project has no such flow")
            if (flow.first != CatalogStatus.ACTIVE.wire) throw conflict("The flow is not active", "not_active")
            if (flow.second) throw conflict("The flow is archived", "flow_archived")
        }
        c.prepare(
            """INSERT INTO project_settings(repo, default_flow_id, updated_by, updated_at) VALUES (?, ?, ?, now())
               ON CONFLICT (lower(repo)) DO UPDATE SET default_flow_id = EXCLUDED.default_flow_id,
                 updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at""",
            arrayOf(repo, flowId, by),
        ).use { it.executeUpdate() }
    }
}
