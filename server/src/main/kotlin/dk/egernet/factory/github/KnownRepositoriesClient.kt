package dk.egernet.factory.github

/**
 * [inner] without the repositories nobody may use here ([Repositories.isBlocked]): they are missing from lists, and every
 * call that names one answers like one that does not exist. RepositoryIdentityTest fails for a call that is not covered.
 */
internal class KnownRepositoriesClient(private val inner: GitHubClient, private val repositories: Repositories) : GitHubClient by inner {
    private fun known(repo: String): GitHubClient =
        if (repositories.isBlocked(repo)) throw GitHubException(404, "Not Found") else inner

    override fun listOrgRepos(org: String) = inner.listOrgRepos(org).filter { repositories.admit(it.name, it) }

    /** Looks also when the name is blocked: the old repository may have it back. */
    override fun getRepo(org: String, repo: String): GhRepo? =
        if (repositories.get(repo)?.archived == true) null else inner.getRepo(org, repo)?.takeIf { repositories.admit(repo, it) }

    override fun listIssues(org: String, repo: String, state: String) = known(repo).listIssues(org, repo, state)
    override fun getIssue(org: String, repo: String, number: Int) = known(repo).getIssue(org, repo, number)
    override fun listComments(org: String, repo: String, number: Int) = known(repo).listComments(org, repo, number)
    override fun createIssue(org: String, repo: String, title: String, body: String, labels: List<String>) =
        known(repo).createIssue(org, repo, title, body, labels)
    override fun comment(org: String, repo: String, number: Int, body: String) = known(repo).comment(org, repo, number, body)
    override fun createComment(org: String, repo: String, number: Int, body: String) = known(repo).createComment(org, repo, number, body)
    override fun updateComment(org: String, repo: String, commentId: Long, body: String) = known(repo).updateComment(org, repo, commentId, body)
    override fun uploadFiles(org: String, repo: String, branch: String, files: Map<String, ByteArray>, message: String) =
        known(repo).uploadFiles(org, repo, branch, files, message)
    override fun addLabels(org: String, repo: String, number: Int, labels: List<String>) = known(repo).addLabels(org, repo, number, labels)
    override fun removeLabel(org: String, repo: String, number: Int, label: String) = known(repo).removeLabel(org, repo, number, label)
    override fun closeIssue(org: String, repo: String, number: Int) = known(repo).closeIssue(org, repo, number)
    override fun findOpenPull(org: String, repo: String, branch: String) = known(repo).findOpenPull(org, repo, branch)
    override fun createPull(org: String, repo: String, head: String, base: String, title: String, body: String) =
        known(repo).createPull(org, repo, head, base, title, body)
    override fun squashMerge(org: String, repo: String, number: Int, title: String, expectedHeadSha: String?, message: String?) =
        known(repo).squashMerge(org, repo, number, title, expectedHeadSha, message)
    override fun getFile(org: String, repo: String, path: String, ref: String) = known(repo).getFile(org, repo, path, ref)
    override fun getFileBytes(org: String, repo: String, path: String, ref: String, maxBytes: Long) =
        known(repo).getFileBytes(org, repo, path, ref, maxBytes)
    override fun branchSha(org: String, repo: String, branch: String) = known(repo).branchSha(org, repo, branch)
    override fun createBranch(org: String, repo: String, branch: String, sha: String) = known(repo).createBranch(org, repo, branch, sha)
    override fun tagCommit(org: String, repo: String, tag: String) = known(repo).tagCommit(org, repo, tag)
    override fun createTag(org: String, repo: String, tag: String, sha: String) = known(repo).createTag(org, repo, tag, sha)
    override fun releaseByTag(org: String, repo: String, tag: String) = known(repo).releaseByTag(org, repo, tag)
    override fun createRelease(org: String, repo: String, tag: String, name: String, body: String) =
        known(repo).createRelease(org, repo, tag, name, body)
    override fun getPull(org: String, repo: String, number: Int) = known(repo).getPull(org, repo, number)
    override fun listPulls(org: String, repo: String, base: String, state: String) = known(repo).listPulls(org, repo, base, state)
    override fun requestReviewers(org: String, repo: String, number: Int, reviewers: List<String>, teamReviewers: List<String>) =
        known(repo).requestReviewers(org, repo, number, reviewers, teamReviewers)
    override fun updatePull(org: String, repo: String, number: Int, title: String, body: String) =
        known(repo).updatePull(org, repo, number, title, body)
    override fun closePull(org: String, repo: String, number: Int) = known(repo).closePull(org, repo, number)
    override fun mergePull(org: String, repo: String, number: Int, method: String, commitTitle: String?, expectedHeadSha: String?) =
        known(repo).mergePull(org, repo, number, method, commitTitle, expectedHeadSha)
    override fun deleteBranch(org: String, repo: String, branch: String) = known(repo).deleteBranch(org, repo, branch)
    override fun combinedStatus(org: String, repo: String, sha: String) = known(repo).combinedStatus(org, repo, sha)
    override fun checkRuns(org: String, repo: String, sha: String) = known(repo).checkRuns(org, repo, sha)
    override fun workflowRuns(org: String, repo: String, sha: String) = known(repo).workflowRuns(org, repo, sha)
    override fun workflowRunJobs(org: String, repo: String, runId: Long) = known(repo).workflowRunJobs(org, repo, runId)
    override fun branchRules(org: String, repo: String, branch: String) = known(repo).branchRules(org, repo, branch)
    override fun jobLogTail(org: String, repo: String, jobId: Long, maxBytes: Int) = known(repo).jobLogTail(org, repo, jobId, maxBytes)
    override fun rerunWorkflowRun(org: String, repo: String, runId: Long, failedOnly: Boolean) =
        known(repo).rerunWorkflowRun(org, repo, runId, failedOnly)
    override fun approvingReviews(org: String, repo: String, number: Int) = known(repo).approvingReviews(org, repo, number)
    override fun compare(org: String, repo: String, base: String, head: String) = known(repo).compare(org, repo, base, head)
    override fun commitExists(org: String, repo: String, sha: String) = known(repo).commitExists(org, repo, sha)
    override fun gitlinkAt(org: String, repo: String, path: String, ref: String) = known(repo).gitlinkAt(org, repo, path, ref)
    override fun createGitlinkCommit(org: String, repo: String, parentSha: String, path: String, sha: String, message: String) =
        known(repo).createGitlinkCommit(org, repo, parentSha, path, sha, message)
    override fun createGitlinksCommit(org: String, repo: String, parentSha: String, links: Map<String, String>, message: String) =
        known(repo).createGitlinksCommit(org, repo, parentSha, links, message)
    override fun forceUpdateBranch(org: String, repo: String, branch: String, sha: String, force: Boolean) =
        known(repo).forceUpdateBranch(org, repo, branch, sha, force)
    override fun listLabels(org: String, repo: String) = known(repo).listLabels(org, repo)
    override fun createLabel(org: String, repo: String, name: String, color: String, description: String) =
        known(repo).createLabel(org, repo, name, color, description)
}
