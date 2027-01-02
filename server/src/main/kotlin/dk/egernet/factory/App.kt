package dk.egernet.factory

import dk.egernet.factory.agent.AgentLauncher
import dk.egernet.factory.agent.AgentManager
import dk.egernet.factory.agent.EventBus
import dk.egernet.factory.agent.LocalProcessLauncher
import dk.egernet.factory.agent.Prompts
import dk.egernet.factory.agent.Workspaces
import dk.egernet.factory.api.installApi
import dk.egernet.factory.auth.AuthService
import dk.egernet.factory.auth.TwoFactorService
import dk.egernet.factory.db.Db
import dk.egernet.factory.db.EventStore
import dk.egernet.factory.db.RunStore
import dk.egernet.factory.db.SessionStore
import dk.egernet.factory.db.SettingsStore
import dk.egernet.factory.db.SoftwareRequestStore
import dk.egernet.factory.db.TwoFactorStore
import dk.egernet.factory.db.UserStore
import dk.egernet.factory.db.WebSessionStore
import dk.egernet.factory.git.CliGitOps
import dk.egernet.factory.git.GitOps
import dk.egernet.factory.github.Access
import dk.egernet.factory.github.FakeGitHub
import dk.egernet.factory.github.GitHub
import dk.egernet.factory.github.HttpGitHub
import dk.egernet.factory.mcp.McpRegistry
import dk.egernet.factory.mcp.McpServer
import dk.egernet.factory.pipeline.Orchestrator
import dk.egernet.factory.security.SecretBox
import io.ktor.server.application.Application
import dk.egernet.factory.db.SandboxApprovalStore
import dk.egernet.factory.sandbox.PodmanRuntime
import dk.egernet.factory.sandbox.SandboxManager
import dk.egernet.factory.sandbox.SandboxRuntime
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.slf4j.LoggerFactory

object BuildInfo {
    val version: String by lazy {
        BuildInfo::class.java.getResourceAsStream("/agern-version.txt")?.bufferedReader()?.readText()?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains("\${") } ?: "0.0.0-dev"
    }
}

/** Everything the server is made of. Tests construct it with a fake launcher, fake GitHub and fake git. */
class Services(
    val cfg: Config,
    val db: Db,
    val github: GitHub,
    val git: GitOps,
    val launcher: AgentLauncher,
    /** Set when agents run at the runner; null: on this host (development and tests). */
    val runner: dk.egernet.factory.runner.RunnerClient? = null,
    val auth: AuthService = AuthService.fromConfig(cfg),
    val loginThrottle: dk.egernet.factory.auth.LoginThrottle = dk.egernet.factory.auth.LoginThrottle(),
    /** The container runtime for sandboxes; null (sandboxes off) unless FACTORY_SANDBOX names one. */
    val sandboxRuntime: SandboxRuntime? = when (cfg.sandbox.mode) {
        "podman" -> runner?.let { dk.egernet.factory.runner.RunnerSandboxRuntime(it, dk.egernet.factory.runner.RunnerFiles(it, cfg.dataDir)) } ?: PodmanRuntime(cfg.sandbox)
        "fake" -> dk.egernet.factory.sandbox.DevFakeSandboxRuntime()
        else -> null
    },
    /** How deploy operations connect (docs/DEPLOY.md): MINA SSHD, the dev fake, or null when FACTORY_DEPLOY=off. */
    val deployTransport: dk.egernet.factory.deploy.DeployTransport? = when (cfg.deploy.mode) {
        "ssh" -> dk.egernet.factory.deploy.MinaDeployTransport()
        "fake" -> dk.egernet.factory.deploy.DevFakeDeployTransport()
        else -> null
    },
    /** How sandbox VM operations connect (docs/SANDBOX-VMS.md): its own transport, or null when FACTORY_SANDBOX_VM=off. */
    val sandboxVmTransport: dk.egernet.factory.deploy.DeployTransport? = when (cfg.sandboxVm.mode) {
        "ssh" -> dk.egernet.factory.deploy.MinaDeployTransport()
        "fake" -> dk.egernet.factory.deploy.DevFakeDeployTransport()
        else -> null
    },
    /** Time source of the release scheduler (tests use a controllable clock). */
    val clock: java.time.Clock = java.time.Clock.systemUTC(),
    /** What a scheduled start calls; null = the real start ([ReleaseService.startScheduled]). Tests may replace it. */
    releaseStarter: ReleaseStarter? = null,
    /**
     * Whether a project allows automatic releases; null = from the project's merge policy (only `automatic` allows them;
     * docs/ARCHITECTURE.md §6 "Merge policy"). Tests may pass their own.
     */
    releaseModePolicy: dk.egernet.factory.pipeline.ReleaseModePolicy? = null,
    /** The image providers offered in Settings; null = OpenAI and Gemini (plus the fake one in fake-GitHub mode). Tests inject fakes. */
    imageProviders: List<dk.egernet.factory.images.ImageProvider>? = null,
    /** Called with every exception that escapes a background coroutine of [scope], after it is logged. Tests record them. */
    onBackgroundFailure: ((Throwable) -> Unit)? = null,
    /** What Agern sees of GitHub: the same instance [github] and [git] record into (docs/ARCHITECTURE.md §6 "GitHub status"). */
    val githubHealth: dk.egernet.factory.github.GitHubHealth = dk.egernet.factory.github.GitHubHealth(cfg.githubOrg, clock),
    /** The usable bytes of the project file store's file system; null = the real one. Tests inject their own. */
    projectFilesFreeSpace: ((java.nio.file.Path) -> Long)? = null,
    /** The version this server reports as running to the upgrade gate; tests pass their own. */
    runningVersion: String = BuildInfo.version,
) {
    /**
     * Background work of the server. A failure that escapes one of its coroutines is logged (instead of going to the
     * thread's default handler) and does not cancel the others.
     */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e ->
        LoggerFactory.getLogger("dk.egernet.factory").error("A background task failed", e)
        runCatching { onBackgroundFailure?.invoke(e) }
    })
    /** Knows the secrets in use: those of the configuration from the start, every other one once it is decrypted. */
    val redactor = dk.egernet.factory.security.Redactor().apply {
        register(cfg.masterKey)
        register(cfg.dbPassword)
        register(cfg.ldap.bindPassword)
    }
    // Second-factor secrets are never in use outside this process.
    val box = SecretBox(cfg.masterKey) { about, secret -> if (!about.startsWith("totp:")) redactor.register(secret) }
    val users = UserStore(db)
    private val webSessionStore = WebSessionStore(db)
    val webSessions = dk.egernet.factory.auth.WebSessions(cfg, webSessionStore, clock)
    val deviceCookies = dk.egernet.factory.auth.DeviceCookies(cfg.masterKey) { clock.instant() }
    /** The browsers that may change something (docs/ARCHITECTURE.md §4 "Known computers"). */
    val knownDevices = dk.egernet.factory.auth.KnownDevices(dk.egernet.factory.db.KnownDeviceStore(db), clock)
    val sessions = SessionStore(db)
    val events = EventStore(db)
    val runs = RunStore(db, clock) { redactor.redact(it) }
    val settings = SettingsStore(db)
    val softwareRequests = SoftwareRequestStore(db)
    val auditLog = dk.egernet.factory.auth.AuditLog(db, redactor::redact)
    val twoFactorStore = TwoFactorStore(db, auditLog)
    val twoFactor = TwoFactorService(users, twoFactorStore, box, loginThrottle)
    val repositoryStore = dk.egernet.factory.db.RepositoryStore(db)
    val repositories = dk.egernet.factory.github.Repositories(repositoryStore, clock) { r ->
        auditLog.record(null, null, "repository_blocked", "${r.name}: GitHub id ${r.githubId ?: "not recorded"} -> ${r.blockedId}")
    }
    val access = Access(cfg, users, box, github, repositories)
    /** `GET /api/github/status`: official status, recorded outcomes, verdict and rate limits. */
    val githubStatus = dk.egernet.factory.github.GitHubStatusService(
        githubHealth, dk.egernet.factory.github.OfficialGitHubStatus(cfg.githubStatusUrl, clock), access, clock,
    )
    val workspaceDefs = dk.egernet.factory.workspace.WorkspaceService(access, gitHost = cfg.gitHost)
    /** Project files (docs/ARCHITECTURE.md §5 "Project files"): metadata in PostgreSQL, bytes under the data directory. */
    val projectFiles = dk.egernet.factory.files.ProjectFiles(
        cfg, dk.egernet.factory.db.ProjectFileStore(db), users, access, twoFactorStore, clock,
        projectFilesFreeSpace ?: { dir -> java.nio.file.Files.getFileStore(dir).usableSpace },
    )
    val bus = EventBus()
    val mcpRegistry = McpRegistry()
    val prompts = Prompts(cfg.githubOrg)
    private val runnerFiles = runner?.let { dk.egernet.factory.runner.RunnerFiles(it, cfg.dataDir) }?.also { f ->
        fun later(what: String, block: () -> Unit) {
            scope.launch(Dispatchers.IO) {
                runCatching(block).onFailure { LoggerFactory.getLogger(Services::class.java).warn("{} at the runner failed: {}", what, it.message) }
            }
        }
        projectFiles.onCurrent = { repo -> later("Updating the project files of $repo") { f.publish(projectFiles.root.resolve(repo).resolve("current")) } }
        projectFiles.onSnapshotRemoved = { repo, id -> later("Removing project files of run $id") { f.removeSet(repo, id.toString()) } }
    }
    val trees: dk.egernet.factory.git.WorkTrees = runner?.let { dk.egernet.factory.runner.RunnerWorkTrees(it) } ?: dk.egernet.factory.git.HostWorkTrees(cfg.agentPath)
    val workspaces = Workspaces(cfg, git, github, trees).also { w ->
        runner?.let { r -> w.removeHome = { work, home -> r.call(dk.egernet.factory.runner.HomeRemove(dk.egernet.factory.runner.WorkPaths.work(work), home.toString())) } }
    }
    val attachments = dk.egernet.factory.agent.Attachments(cfg, dk.egernet.factory.db.AttachmentStore(db)).also { it.runnerFiles = runnerFiles }
    val preferences = dk.egernet.factory.db.PreferenceStore(db, settings)
    val usage = dk.egernet.factory.db.ClaudeUsageStore(db, clock)
    /** Time and cost of runs and releases (docs/ARCHITECTURE.md §6 "Time and cost"). */
    val totals = dk.egernet.factory.db.TotalsStore(db)
    /**
     * Per-project settings set by admins: the merge policy and its reviewers, and the base branch (docs/ARCHITECTURE.md
     * §6 "Merge policy", "Base branch").
     */
    val projectSettings = dk.egernet.factory.db.ProjectSettingsStore(db)
    /** Roles and flows, built-in and custom (docs/ARCHITECTURE.md §6 "Flow definitions"). */
    val roles = dk.egernet.factory.db.RoleStore(db)
    val flows = dk.egernet.factory.db.FlowStore(db)
    val projectBranches = ProjectBranches(projectSettings)
    val agents = AgentManager(cfg, sessions, events, access, launcher, bus, mcpRegistry, settings, prompts, workspaces, scope, attachments, preferences, usage,
        workspaceDefs, projectBranches,
        // Deploy tools only for chats, and only when switched on (never in McpRegistry.CHAT_TOOLS, so personal tokens cannot inherit them).
        chatExtraTools = if (cfg.deploy.enabled && deployTransport != null) dk.egernet.factory.deploy.DeployManager.TOOLS else emptySet(),
        chatProjectFiles = { repo -> projectFiles.currentDir(repo) },
        redactor = redactor)
    val sandboxes = SandboxManager(
        cfg, sandboxRuntime, SandboxApprovalStore(db), runs, access, git, scope,
        publishSystem = { sessionId, payload -> agents.publish(sessionId, "system", payload) },
        emitFeed = { bus.emitFeed(it) },
        emitRun = { id -> runs.get(id)?.let { bus.emitFeed(dk.egernet.factory.agent.FeedItem.Run(runs.toDto(it), it.contextRepos)) } },
        approvers = { adminApprovers() },
        // The fake GitHub's workspaces are local `git init` repositories without the file: runs read the fake's copy.
        devDefinitionSource = (github as? FakeGitHub)?.takeIf { cfg.fakeGithub }?.let { fake ->
            { repo -> fake.fileOf(repo, dk.egernet.factory.sandbox.SANDBOX_FILE) }
        },
        projectFileNames = { repo -> projectFiles.files(repo).map { it.name.lowercase() }.toSet() },
        trees = trees,
    )
    val deploys = dk.egernet.factory.deploy.DeployManager(
        cfg, deployTransport, dk.egernet.factory.db.DeployKeyStore(db), dk.egernet.factory.db.DeployApprovalStore(db), access, box, scope,
        publishSystem = { sessionId, payload -> agents.publish(sessionId, "system", payload) },
        chatDir = { owner, repo -> workspaces.mainDir(owner.username, repo) },
        approvers = { adminApprovers() },
        trees = trees,
    )
    val sandboxVms = dk.egernet.factory.sandboxvm.SandboxVmManager(
        cfg, sandboxVmTransport, dk.egernet.factory.db.DeployKeyStore(db), box, dk.egernet.factory.db.SandboxVmApprovalStore(db),
        dk.egernet.factory.db.SandboxVmLeaseStore(db), runs, access, git, scope,
        publishSystem = { sessionId, payload -> agents.publish(sessionId, "system", payload) },
        emitRun = { id -> runs.get(id)?.let { bus.emitFeed(dk.egernet.factory.agent.FeedItem.Run(runs.toDto(it), it.contextRepos)) } },
        checkoutOf = { run ->
            val root = workspaces.runDir(run.ownerUsername, run.repo, run.id)
            (run.targetDir?.let { workspaces.memberPath(root, it) } ?: root) to workspaces.home(run.ownerUsername)
        },
        approvers = { adminApprovers() },
        devDefinitionSource = (github as? FakeGitHub)?.takeIf { cfg.fakeGithub }?.let { fake ->
            { repo -> fake.fileOf(repo, dk.egernet.factory.sandboxvm.SANDBOX_VM_FILE) }
        },
        clock = clock,
    )
    val screenshotStore = dk.egernet.factory.db.ScreenshotStore(db)
    val images = dk.egernet.factory.images.ImageService(
        cfg,
        imageProviders ?: (
            listOf(
                dk.egernet.factory.images.OpenAiImageProvider(), dk.egernet.factory.images.GeminiImageProvider(),
                dk.egernet.factory.images.CodexImageProvider(cfg.codexBin, cfg.agentPath, cfg.dataDir.resolve("codex"),
                    host = runner?.let { r -> { dk.egernet.factory.runner.RunnerCodexCall(r) } }),
            ) + if (cfg.fakeGithub) listOf(dk.egernet.factory.images.DevFakeImageProvider()) else emptyList()
            ),
        dk.egernet.factory.db.ImageStore(db), users, sessions, runs, access, box, workspaces,
        publishEvent = { sessionId, type, payload -> agents.publish(sessionId, type, payload) },
        clock = clock,
    ).also { it.runnerFiles = runnerFiles }
    /** Codex device logins; null when the catalogue has no Codex provider (the login routes then answer 409). */
    val codexLogins: dk.egernet.factory.images.CodexLogins? =
        (images.provider("codex") as? dk.egernet.factory.images.CodexImageProvider)?.let {
            dk.egernet.factory.images.CodexLogins(it, images, scope, clock)
        }
    val releaseStore = dk.egernet.factory.db.ReleaseStore(db)
    val modePolicy: dk.egernet.factory.pipeline.ReleaseModePolicy = releaseModePolicy
        ?: dk.egernet.factory.pipeline.ReleaseModePolicy { repo -> projectSettings.get(repo).mergePolicy == MergePolicy.AUTOMATIC }
    val orchestrator = Orchestrator(cfg, runs, users, access, agents, workspaces, settings, prompts, bus, scope, preferences, sandboxes, screenshotStore,
        sessions, events, images, workspaceDefs, releaseStore, projectSettings, clock, sandboxVms, projectFiles, projectBranches)
    val screenshots = dk.egernet.factory.agent.Screenshots(cfg, screenshotStore, runs, workspaces, publishRun = { orchestrator.publish(it) },
        refs = { orchestrator.reviewRefs(it) })
    val releaseLocks = dk.egernet.factory.pipeline.ReleaseLocks()
    val releaseMerger = dk.egernet.factory.pipeline.ReleaseMerger(
        cfg, releaseStore, users, access, workspaces, bus, releaseLocks, scope, modePolicy, clock,
        mergePolicyOf = { repo -> projectSettings.get(repo).mergePolicy },
        releaseTagOf = { repo -> projectSettings.get(repo) },
        leftoverPullsOf = { id -> runs.unmergedReleasePulls(id) },
    )
    /** Automatic upgrades between pieces of work (docs/ARCHITECTURE.md §9 "Automatic upgrades"). */
    val upgradeGate = UpgradeGate(
        dk.egernet.factory.db.UpgradeStateStore(db), runs, sessions, releaseStore, clock, cfg.dataDir, runningVersion,
    )
    val releaseBuilder = dk.egernet.factory.pipeline.ReleaseBuilder(
        cfg, releaseStore, runs, users, access, orchestrator, bus, scope, releaseLocks, releaseMerger, workspaceDefs, upgradeGate,
    )
    /** External pull requests against release branches (docs/ARCHITECTURE.md §6 "External pull requests"). */
    val releasePulls = dk.egernet.factory.pipeline.ReleasePulls(cfg, releaseStore, runs, users, access, releaseBuilder, scope, clock = clock)
    // A scheduled start goes through the same start as "start now" (ReleaseService.startScheduled), as the owner.
    val releaseScheduler: ReleaseScheduler = ReleaseScheduler(
        cfg, clock, releaseStore, users, access, bus,
        releaseStarter ?: ReleaseStarter { release, owner -> releases.startScheduled(owner, release.id) },
    )
    val releases: ReleaseService = ReleaseService(
        cfg, access, releaseStore, bus, releaseBuilder, releaseScheduler, releaseMerger, modePolicy, workspaceDefs, projectSettings, runs,
    )
    val projectIcons = dk.egernet.factory.db.ProjectIconStore(db)
    val memberLabels = dk.egernet.factory.workspace.MemberLabels(access)
    val factory = FactoryService(
        cfg, access, runs, orchestrator, agents, softwareRequests, sessions, bus, releases, images.store, projectIcons, workspaceDefs,
        memberLabels, projectSettings,
    )
    /** Personal MCP tokens (docs/ARCHITECTURE.md §7 "Personal tokens"). */
    val mcpTokens = dk.egernet.factory.db.McpTokenStore(db)
    /** Checks the bearer of `POST /mcp`; its `limiter` throttles unknown bearers per client address. */
    val mcpAuth = dk.egernet.factory.mcp.McpAuthenticator(mcpRegistry, mcpTokens, users, access, twoFactorStore, cfg.githubOrg, cfg.twoFactorRequired, clock)
    /** What agents need of GitHub that takes a credential (docs/ARCHITECTURE.md §7 "Branches of a chat"). */
    val agentGit = dk.egernet.factory.agent.AgentGit(
        cfg, access, workspaces, dk.egernet.factory.db.ChatBranchStore(db), projectBranches, workspaceDefs, agents::stageTree, orchestrator::chatFileGuard,
    )
    /** What MCP credentials may only ask for (docs/ARCHITECTURE.md §7 "Confirmations"). */
    val confirmations = Confirmations(
        dk.egernet.factory.db.ConfirmationStore(db), users, factory, releases, orchestrator, deploys, scope, cfg.publicUrl, clock, redactor::redact, agentGit,
    )
    val mcp = McpServer(
        confirmations, mcpRegistry, users, sessions, factory, releases, BuildInfo.version, sandboxes, screenshots, images, mcpAuth, cfg, deploys, sandboxVms,
        projectFiles = { grant -> kotlinx.coroutines.withContext(Dispatchers.IO) { orchestrator.projectFilesTool(grant.runId, grant.repo) } },
        agentGit = agentGit,
    )

    val accounts = dk.egernet.factory.auth.Accounts(cfg, auth, users, webSessions, webSessionStore, knownDevices, mcpTokens, auditLog, clock) { accountEnded(it) }

    /** What ends with a closed account: its web sessions, its known computers and every agent running in its name. */
    fun accountEnded(userId: java.util.UUID) {
        webSessions.endAll(userId)
        val computers = knownDevices.removeAll(userId)
        if (computers > 0) auditLog.record(userId, users.byId(userId)?.username, "device_removed", "$computers: account closed")
        agents.stopAllOf(userId)
        codexLogins?.cancel(userId)
    }

    /**
     * An admin's decision about a name that now belongs to another repository (docs/ARCHITECTURE.md §4 "Repository
     * identity"): [same] keeps everything for it; otherwise the old data is put aside and the repository starts empty.
     * [githubId]: the repository the admin decided about.
     */
    fun decideRepository(name: String, githubId: Long, same: Boolean) {
        val r = repositories.get(name)?.takeIf { it.blockedId != null } ?: throw notFound("Nothing to decide about '$name'")
        if (r.blockedId != githubId) throw conflict("'${r.name}' belongs to yet another repository by now; reload the page")
        if (same) {
            repositories.adopt(r.name, githubId)
        } else {
            agents.stopAllIn(r.name)
            if (agents.liveCountByRepo().any { it.key.equals(r.name, ignoreCase = true) } || repositoryStore.busy(r.name)) {
                throw conflict("Work on '${r.name}' is still ending. Try again in a moment, or cancel its runs first.", "repository_busy")
            }
            val archived = "${r.name.take(70)}.replaced-${clock.instant().epochSecond}"
            // Directories first: a failure leaves the name blocked, never the new repository with an old clone.
            val moved = ArrayList<Pair<java.nio.file.Path, java.nio.file.Path>>()
            val renamed = ArrayList<Pair<java.nio.file.Path, java.nio.file.Path>>()
            try {
                for (dir in workspaces.dirsOf(r.name) + projectFiles.root.resolve(r.name)) {
                    if (!java.nio.file.Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue
                    val to = dir.resolveSibling(archived)
                    java.nio.file.Files.move(dir, to)
                    moved += dir to to
                }
                for (t in workspaces.treesOf(r.name, archived)) { trees.rename(t.first, t.second); renamed += t }
                repositories.separate(r.name, archived, githubId)
            } catch (e: Exception) {
                for ((from, to) in renamed.asReversed()) runCatching { trees.rename(to, from) }
                for ((from, to) in moved.asReversed()) runCatching { java.nio.file.Files.move(to, from) }
                throw e
            }
        }
        access.forgetRepo(r.name)
    }

    /** The admins, who approve sandbox and deploy definitions: known admins plus FACTORY_ADMINS who never logged in. */
    private fun adminApprovers(): List<OwnerDto> {
        val known = users.all().filter { it.isAdmin }
        return (known.map { OwnerDto(it.username, it.displayName) } + (cfg.admins - known.map { it.username }.toSet()).map { OwnerDto(it, it) })
            .sortedBy { it.username }
    }

    init {
        agents.commandHandler = { session, owner, text -> factory.handleCommand(session, owner, text) }
        agents.advisorLaunch = { session, owner -> orchestrator.advisorLaunch(session, owner) }
        agents.afterAdvisorTurn = { session -> session.runId?.let { orchestrator.reconcile(it) } }
        orchestrator.onReleaseRunSettled = releaseBuilder::onRunSettled
        orchestrator.onReleaseRunWaitChanged = { id -> scope.launch { releaseBuilder.publish(id) } }
        orchestrator.onReleaseBranchPushed = { id -> releaseMerger.evaluateLater(id) }
        orchestrator.onReviewRunChanged = releasePulls::onReviewRunChanged
        orchestrator.startGuard = upgradeGate::checkStart
        upgradeGate.publishRelease = { id -> scope.launch { releaseBuilder.publish(id) } }
        images.publishRun = { orchestrator.publish(it) }
        agents.onChatInput = { sessionId -> images.newTurn(sessionId) }
        agents.onChatClosed = { sessionId -> images.removeSession(sessionId) }
        codexLogins?.let { logins -> images.onSettingChanged = { userId -> logins.cancel(userId) } }
    }

    /**
     * v1 restart semantics: no process survives; unfinished runs fail with a clear reason. Building releases continue
     * with the interrupted issue (docs/ARCHITECTURE.md §6 "Releases").
     */
    fun recoverAfterRestart() {
        val failed = runs.failUnfinishedAfterRestart()
        // Runs at needs_human (and waiting_for_checks) survive: an interrupted follow-up review must be started again, and
        // no stage stays open.
        runs.recoverConversationsAfterRestart()
        if (failed.isNotEmpty()) LoggerFactory.getLogger("dk.egernet.factory").warn("Marked {} unfinished run(s) as failed after restart", failed.size)
        // Order matters: first the sandboxes of runs that are no longer active (their containers bind-mount the worktrees),
        // then those worktrees, then the releases (which may start new runs). Bounded, so a hanging Podman cannot keep
        // the server from starting; what is left is removed by the next start or `agern sandbox prune`.
        if (sandboxes.enabled) {
            // Then the prepared images of an older key format (made before definitions were pinned to a commit): never forced.
            runCatching { runBlocking { withTimeoutOrNull(120_000) { sandboxes.reapOrphans(); sandboxes.discardOutdatedPrepared() } } }
                .onFailure { LoggerFactory.getLogger("dk.egernet.factory").warn("Reaping sandboxes failed: {}", it.message) }
        }
        // Worktrees of runs that have ended (including the ones just failed); needs_human runs keep theirs.
        val reaped = runCatching { orchestrator.reapWorktrees() }
            .onFailure { LoggerFactory.getLogger("dk.egernet.factory").warn("Reaping run worktrees failed: {}", it.message) }
            .getOrDefault(emptyList())
        if (reaped.isNotEmpty()) LoggerFactory.getLogger("dk.egernet.factory").info("Removed {} worktree(s) of ended runs", reaped.size)
        // Project files: snapshots of runs that are not live, and uploads that expired (docs/ARCHITECTURE.md §5 "Project files").
        runCatching { orchestrator.reapProjectFileSnapshots() }
            .onFailure { LoggerFactory.getLogger("dk.egernet.factory").warn("Removing project file snapshots failed: {}", it.message) }
        runCatching { projectFiles.expireUploads() }
            .onFailure { LoggerFactory.getLogger("dk.egernet.factory").warn("Removing expired project file uploads failed: {}", it.message) }
        // Sandbox VM leases: previews of runs still waiting for a human are kept, the others end (their resets run in the
        // background, so the start never waits for a VM).
        runCatching { sandboxVms.recover() }
            .onFailure { LoggerFactory.getLogger("dk.egernet.factory").warn("Recovering sandbox VM leases failed: {}", it.message) }
        // Before the releases continue: a finished upgrade resumes the releases that paused for it, a failed one keeps
        // them paused (docs/ARCHITECTURE.md §9 "Automatic upgrades").
        runCatching { upgradeGate.recoverAfterRestart() }
            .onFailure { LoggerFactory.getLogger("dk.egernet.factory").warn("Recovering the upgrade state failed: {}", it.message) }
        releaseBuilder.recoverAfterRestart()
        // Runs that were waiting for the checks on their pull request go on waiting, with their original deadline.
        orchestrator.resumeChecksWaits()
        sessions.recoverAfterRestart()
        // An admin right lasts as long as the name is in FACTORY_ADMINS, not until the next login.
        for (name in users.demoteAdminsExcept(cfg.admins)) auditLog.record(null, name, "admin_removed", "no longer in FACTORY_ADMINS")
        accounts.endExpiredSessions()
        confirmations.recoverAfterRestart()
        mcpTokens.purgeRevokedBefore(clock.instant().minus(java.time.Duration.ofDays(30)))
    }

    fun start() {
        recoverAfterRestart()
        releaseScheduler.start(scope)
        agents.startIdleReaper()
        accounts.start(scope)
        releaseBuilder.startTicker()
        releaseMerger.startTicker()
        releasePulls.startTicker()
        orchestrator.startFollower()
        // Runs that need a human for failed checks: merged when the watched commit's checks pass (docs/ARCHITECTURE.md §6).
        orchestrator.startChecksWatcher()
        attachments.startReaper(scope)
    }

    fun stop() {
        codexLogins?.close()
        agents.shutdown()
        runCatching { runBlocking { withTimeoutOrNull(30_000) { sandboxes.shutdown() } } }
        deploys.shutdown()
        sandboxVms.shutdown()
        scope.cancel()
    }

    companion object {
        fun production(cfg: Config): Services {
            val db = Db.connect(cfg.dbUrl, cfg.dbUser, cfg.dbPassword)
            val gitHost = cfg.gitHost
            val health = dk.egernet.factory.github.GitHubHealth(cfg.githubOrg)
            val github: GitHub = if (cfg.fakeGithub) {
                LoggerFactory.getLogger("dk.egernet.factory").warn("!!!!!!!! FACTORY_DEV_FAKE_GITHUB: using an in-memory fake GitHub. Tokens 'fake-<login>' are accepted. !!!!!!!!")
                FakeGitHub.seeded(cfg.githubOrg).apply {
                    filesDir = cfg.dataDir.resolve("fake-github")
                    checksDir = cfg.dataDir.resolve("fake-github-checks")
                    pullsDir = cfg.dataDir.resolve("fake-github-pulls")
                }
            } else {
                HttpGitHub(cfg.githubApiUrl, gitHost.trimEnd('/'), health)
            }
            if (cfg.devHostAgents) {
                LoggerFactory.getLogger("dk.egernet.factory").warn("!!!!!!!! FACTORY_DEV_HOST_AGENTS: agents run on this host with the server's rights. Development only. !!!!!!!!")
                val git = CliGitOps(cfg.agentPath, gitHost, localOnly = cfg.fakeGithub, health = health)
                return Services(cfg, db, github, git, LocalProcessLauncher(cfg.claudeBin, cfg.agentPath), githubHealth = health)
            }
            // No fallback: without the runner nothing an agent could touch is started or opened.
            val runner = dk.egernet.factory.runner.RunnerClient(dk.egernet.factory.runner.UnixRunnerTransport(cfg.runnerSocket))
            runner.problem()?.let { LoggerFactory.getLogger("dk.egernet.factory").error("Agents cannot start: {}", it) }
            val git = CliGitOps(cfg.agentPath, gitHost, localOnly = cfg.fakeGithub, health = health, trees = dk.egernet.factory.runner.RunnerWorkTrees(runner), org = cfg.githubOrg,
                originsFile = cfg.dataDir.resolve("git-origins.json"))
            val launcher = dk.egernet.factory.runner.RunnerLauncher(runner, dk.egernet.factory.runner.RunnerFiles(runner, cfg.dataDir))
            return Services(cfg, db, github, git, launcher, runner, githubHealth = health)
        }
    }
}

fun Application.agernModule(services: Services) {
    installApi(services)
}
