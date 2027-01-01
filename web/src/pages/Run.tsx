import { useCallback, useEffect, useMemo, useState } from 'react';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { api, ApiError, BLOCKING_CHECK_STATES, type RunTotals, isReviewRun, isRunActive, isRunWorking, isSyncRun, runLabel, runRef, type AgentSession, type GeneratedImage, type Run, type RunUpdate, type StageRole } from '../api';
import { ChatView } from '../components/chat/ChatView';
import { RunProjectFilesLine } from '../components/files/FilesBits';
import { RunSandboxLine } from '../components/sandbox/SandboxBits';
import { RunSandboxVmLine } from '../components/sandboxvm/SandboxVmBits';
import { SandboxVmPreviewPanel } from '../components/sandboxvm/SandboxVmPreview';
import { Inline, Markdown } from '../components/chat/Markdown';
import { approverEscalation, buildNodes, humanSelectable, isFollowUp, latestStage, REVIEWERS, ROLE_BLURB, roundName, rounds, stagesFor, updateOf, type NodeId } from '../components/pipeline/model';
import { EscalationPanel } from '../components/verdict/EscalationPanel';
import { VerdictOutline } from '../components/verdict/VerdictOutline';
import { VerdictPanel } from '../components/verdict/VerdictPanel';
import { blockerQuote, openLine } from '../components/verdict/model';
import { Prompt } from '../components/chat/Prompt';
import { PipelineDiagram } from '../components/pipeline/PipelineDiagram';
import { RunScreenshots, StageScreenshots } from '../components/screenshots/Screenshots';
import { MergeTargetInfo } from '../components/ui/MergeTargetInfo';
import { WorkflowReviewPanel } from '../components/ui/WorkflowReviewPanel';
import { Breadcrumbs } from '../components/ui/Breadcrumbs';
import { RetryDialog } from '../components/ui/RetryDialog';
import { MERGE_POLICY_LABEL } from '../components/ui/mergePolicy';
import { GIVE_UP_RUN_TEXT, GiveUpDialog, NetworkWaitBanner } from '../components/ui/NetworkWait';
import { ApiImage, ApiImageLink } from '../components/ui/ApiFile';
import { CheckList, CheckName, Dialog, Empty, ErrorBox, KindBadge, Loading, RunStatusPill, TokenHelpLink, Verdict } from '../components/ui/ui';
import { tokenHelpAnchor } from '../lib/githubTokenHelp';
import { checkStateWords } from '../lib/releaseGate';
import { detailText, needsHumanChecks, rerunSentence, sha7 } from '../lib/checksRerun';
import { useAsync } from '../lib/async';
import { runCrumbs, runPendingCrumbs } from '../lib/breadcrumbs';
import { useMe } from '../lib/auth';
import { between, bytes, cost, dateTime, duration, modelLabel, shortId, timeAgo } from '../lib/format';
import { useLiveRelease, useLiveRun, useLiveSessions } from '../lib/realtime';
import { useNow } from '../lib/useNow';
import { amountText, credentialNote, credentialShort, tick } from '../lib/totals';
import { useRunTotals, type Loaded } from '../lib/useTotals';

const ROLE_ORDER: StageRole[] = ['spec-writer', 'builder', 'security', 'ux', 'ui-design', 'code', 'approver'];

function defaultNode(run: Run): NodeId {
  const running = run.stages.find((s) => s.status === 'running');
  if (running) return running.role;
  if (run.status === 'needs_human') return run.conversation.sessionId ? 'human' : 'approver';
  const last = [...run.stages].sort((a, b) => (a.startedAt ?? '').localeCompare(b.startedAt ?? '')).pop();
  return last?.role ?? 'issue';
}

export function RunPage() {
  const { repo = '', runId = '' } = useParams();
  const me = useMe();
  const [params, setParams] = useSearchParams();
  const runQ = useAsync(() => api.run(runId), [runId]);
  const sessQ = useAsync(() => api.projectSessions(repo), [repo]);
  const run = useLiveRun(runQ.data);
  // The release the run belongs to, for its breadcrumb's name; a failed fetch just leaves the generic label.
  const relQ = useAsync(() => (run?.releaseId ? api.release(run.releaseId) : Promise.resolve(null)), [run?.releaseId]);
  const releaseName = useLiveRelease(relQ.data ?? undefined).release?.name;
  const sessions = useLiveSessions(sessQ.data, (s) => s.runId === runId);
  const sessionMap = useMemo(() => new Map(sessions.map((s) => [s.id, s])), [sessions]);
  const [busy, setBusy] = useState<'approve' | 'partial' | 'update' | 'update-base' | 'cancel' | 'retry-now' | 'give-up' | 'merge-anyway' | null>(null);
  const [confirmGiveUp, setConfirmGiveUp] = useState(false);
  const [confirmCancel, setConfirmCancel] = useState(false);
  const [confirmApprove, setConfirmApprove] = useState(false);
  // The issue's fate chosen with the approval: undefined merges as the run is marked (docs/ARCHITECTURE.md §6 "Partial delivery").
  const [approveChoice, setApproveChoice] = useState<boolean | undefined>(undefined);
  const [confirmMergeAnyway, setConfirmMergeAnyway] = useState(false);
  const [retrying, setRetrying] = useState(false);
  // "Ask the agent" about a blocker: a quote put into the conversation's composer, not sent.
  const [draft, setDraft] = useState<{ text: string; key: number } | undefined>(undefined);
  const navigate = useNavigate();
  const [err, setErr] = useState<string | null>(null);
  const active = run ? isRunActive(run) : false;
  const totals = useRunTotals(run, sessions);
  const now = useNow(1000, run ? isRunWorking(run) : false);

  useEffect(() => {
    if (run) document.title = `${runLabel(run)} · ${repo} · Agern`;
  }, [run, repo]);

  // Opened as `…#screenshots` (e.g. from a release row): scroll the Screenshots section into view once the run has
  // loaded. Once per run; nothing when the run has no such section.
  const loaded = run !== undefined;
  useEffect(() => {
    if (!loaded || window.location.hash !== '#screenshots') return;
    const t = window.setTimeout(() => document.getElementById('screenshots')?.scrollIntoView({ block: 'start' }), 0);
    return () => window.clearTimeout(t);
  }, [loaded, runId]);

  // Sessions created after first load: refetch when the run references one we don't know.
  useEffect(() => {
    if (run?.stages.some((s) => s.sessionId && !sessionMap.has(s.sessionId)) && !sessQ.loading) sessQ.reload();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [run?.stages.length]);

  // The advisor session appears once the owner has sent a first message: fetch it when the run names one we don't know.
  useEffect(() => {
    const sid = run?.conversation.sessionId;
    if (sid && !sessionMap.has(sid) && !sessQ.loading) sessQ.reload();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [run?.conversation.sessionId]);

  const focusComposer = useCallback(() => {
    // The composer mounts focused; when it is already there, focus it again.
    setTimeout(() => document.querySelector<HTMLTextAreaElement>('.conv-panel textarea')?.focus(), 0);
  }, []);

  if (runQ.error)
    return (
      <div className="page">
        <Breadcrumbs items={runPendingCrumbs(repo, runId)} />
        {runQ.error instanceof ApiError && runQ.error.status === 404 ? <Empty title="Run not found">It may belong to a repository you can’t read. <Link to={`/p/${repo}`}>Back to {repo}</Link></Empty> : <ErrorBox error={runQ.error} retry={runQ.reload} />}
      </div>
    );
  if (!run)
    return (
      <div className="page">
        <Breadcrumbs items={runPendingCrumbs(repo, runId)} />
        <Loading label="Loading run" />
      </div>
    );

  const nodes = buildNodes(run, sessionMap);
  const selParam = params.get('stage') as NodeId | null;
  const selected: NodeId =
    selParam && (selParam === 'issue' || ROLE_ORDER.includes(selParam as StageRole) || (selParam === 'human' && humanSelectable(run))) ? selParam : defaultNode(run);
  const select = (id: NodeId) => {
    params.set('stage', id);
    params.delete('round');
    setParams(params, { replace: true });
    setDraft(undefined);
  };
  const isOwner = run.owner.username === me.username;
  // A review run (docs/ARCHITECTURE.md §6 "Review runs") belongs to no issue and never changes its pull request: no
  // partial delivery, retry, conversation or update rounds.
  const review = isReviewRun(run) ? run : null;
  // The merge policy stored on the run when it started (ARCHITECTURE §6 "Merge policy"); `github` runs are never merged by Agern.
  const policy = run.mergePolicy ?? 'automatic';
  const onGitHub = policy === 'github';
  const prLink = run.prUrl ? (
    <a href={run.prUrl} target="_blank" rel="noreferrer">{run.targetRepo ? `${run.targetRepo}#${run.prNumber}` : `pull request #${run.prNumber}`} ↗</a>
  ) : (
    'the pull request'
  );
  // The approver escalated: merging overrides it, so the owner confirms with its reason in front of them.
  const escalation = approverEscalation(run);
  // A structured escalation (docs/ARCHITECTURE.md §6 "Escalation blockers"): shown as a checklist while the latest
  // approver verdict is ESCALATE, and kept as the record after the run ends.
  const approverStage = latestStage(run, 'approver');
  const structured = run.escalation && approverStage?.verdict === 'ESCALATE' ? run.escalation : null;
  const blockers = structured?.blockers ?? [];
  const openBlockerList = blockers.filter((b) => b.state === 'open');
  // Its reason line duplicates the panel's headline; any other text (follow-up reviews, a failed merge) stays visible.
  // A needs-human text about the token's permissions links to the help page (the same text is posted on GitHub).
  const tokenAnchor = run.status === 'needs_human' ? tokenHelpAnchor({ message: run.error }) : null;
  const errorIsHeadline = structured !== null && run.error === `The approver escalated: ${structured.headline}`;
  const advisor = run.conversation.sessionId ? sessionMap.get(run.conversation.sessionId) : undefined;
  const advisorWorking = advisor?.status === 'starting' || advisor?.status === 'running';
  const approveHint =
    run.conversation.review === 'running'
      ? 'Changes from the conversation are being reviewed.'
      : run.conversation.review === 'required'
        ? 'Changes from the conversation have not been reviewed yet. Review them again first.'
        : advisorWorking
          ? 'The agent is still working.'
          : null;

  // "Update and merge": not while the advisor works or a follow-up review runs (unreviewed changes do not block it).
  const updateBlocked =
    run.conversation.review === 'running' ? 'Changes from the conversation are being reviewed.' : advisorWorking ? 'The agent is still working.' : null;
  const startUpdate = async () => {
    setBusy('update');
    setErr(null);
    try {
      if (run.releaseId) {
        await api.retryReleaseIssue(run.releaseId, run.issueNumber, 'update');
        runQ.reload();
      } else {
        const r = await api.retryRun(run.id, 'update');
        runQ.setData(() => r);
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(null);
    }
  };
  const currentUpdate = updateOf(run.round, run);
  // Workflow files that wait for the owner before the push come first: nothing else about the change can be decided meanwhile.
  const workflows = run.status === 'needs_human' ? run.workflowReview ?? null : null;

  // "Update from base branch": the owner brings the branch up to date on demand (also a `ready` run under policy github).
  const canUpdateFromBase =
    isOwner && !review && !workflows && !!run.updateOnDemand && !run.updateAvailable && (run.status === 'needs_human' || (run.status === 'ready' && onGitHub));
  const updateFromBase = async () => {
    setBusy('update-base');
    setErr(null);
    try {
      const r = await api.updateRun(run.id);
      runQ.setData(() => r);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(null);
    }
  };
  const updateFromBaseButton = canUpdateFromBase && (
    <button
      className="btn"
      onClick={() => void updateFromBase()}
      disabled={busy !== null || updateBlocked !== null}
      aria-describedby={updateBlocked ? 'update-base-hint update-base-blocked' : 'update-base-hint'}
    >
      {busy === 'update-base' ? 'Updating…' : 'Update from base branch'}
    </button>
  );
  const targetName = run.baseBranch ? <code>{run.baseBranch}</code> : 'the default branch';

  // Checks before the merge (docs/ARCHITECTURE.md §6 "Checks before a merge"): the owner may merge anyway while they block it.
  const checks = run.checks ?? null;
  const checksBlock = checks !== null && BLOCKING_CHECK_STATES.includes(checks.state);
  // Never over GitHub's rules: checks the repository's rules require must pass (the server refuses too).
  const byRules = !!checks?.byRules;
  const canMergeAnyway =
    isOwner && !workflows && run.prNumber !== null && checksBlock && !byRules && (run.status === 'waiting_for_checks' || run.status === 'needs_human');
  const rulesBase = checks?.base ?? run.baseBranch ?? 'the default branch';
  const rulesNote = checksBlock && byRules && (run.status === 'waiting_for_checks' || run.status === 'needs_human') && (
    <span className="muted small">
      Required by the repository&apos;s rules on <code>{rulesBase}</code>;{' '}
      {run.status === 'waiting_for_checks' ? 'it merges by itself when they pass.' : 'fix them, then approve again.'}
    </span>
  );

  // What approving merges (docs/ARCHITECTURE.md §6 "What an approval covers"): sent with the approval, so nothing newer is merged.
  const target = run.status === 'needs_human' && !onGitHub && !workflows ? run.mergeTarget ?? null : null;

  const act = async (kind: 'approve' | 'cancel' | 'retry-now' | 'give-up' | 'merge-anyway', closeIssue?: boolean) => {
    setBusy(kind);
    setErr(null);
    try {
      const r =
        kind === 'merge-anyway'
          ? await api.mergeAnywayRun(run.id, checks?.sha ?? '')
          : kind === 'approve'
            ? await api.approveRun(run.id, closeIssue, target ? { headSha: target.headSha, base: target.base } : undefined)
            : await { cancel: api.cancelRun, 'retry-now': api.retryRunNow, 'give-up': api.giveUpRun }[kind](run.id);
      runQ.setData(() => r);
    } catch (e) {
      setErr((e as Error).message);
      // The pull request or the run moved: show what it is now.
      if (e instanceof ApiError && e.status === 409) runQ.reload();
    } finally {
      setBusy(null);
      setConfirmCancel(false);
      setConfirmApprove(false);
      setConfirmMergeAnyway(false);
      setConfirmGiveUp(false);
    }
  };
  // Partial delivery (docs/ARCHITECTURE.md §6 "Partial delivery"): merging leaves the issue open.
  const partial = !!run.partial;
  const singleRun = !run.releaseId && !isSyncRun(run) && !review;
  const canSwitchPartial = isOwner && run.status === 'needs_human' && singleRun;
  const setPartial = async (value: boolean) => {
    setBusy('partial');
    setErr(null);
    try {
      const r = await api.setRunPartial(run.id, value);
      runQ.setData(() => r);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(null);
    }
  };
  // An approval: with the approver's escalation the owner confirms first, seeing what happens to the issue.
  // With blockers, all resolved, the owner's work on them is the confirmation: no dialog.
  const allResolved = escalation !== null && structured !== null && blockers.length > 0 && openBlockerList.length === 0;
  const approve = (closeIssue?: boolean) => {
    setApproveChoice(closeIssue);
    if (escalation !== null && !allResolved) setConfirmApprove(true);
    else void act('approve', closeIssue);
  };
  const askBlocked = run.conversation.review === 'running' ? 'The changes are being reviewed; you can continue when the reviews are in.' : null;
  const ask = (n: number) => {
    const b = blockers[n - 1];
    if (!b) return;
    select('human');
    setDraft({ text: blockerQuote(n, b), key: Date.now() });
  };
  const issueClosed = (closeIssue?: boolean) => (closeIssue ?? !partial) && singleRun;
  const canApprove = run.failureKind !== 'project_file_committed' && !workflows;
  const describedBy = [approveHint ? 'approve-hint' : null, blockers.length > 0 && escalation !== null ? 'blockers-open' : null].filter(Boolean).join(' ');
  const approveButtonProps = {
    disabled: busy !== null || approveHint !== null,
    'aria-describedby': describedBy || undefined,
    'aria-haspopup': escalation !== null && !allResolved ? ('dialog' as const) : undefined,
  };
  const mergeAnywayButton = canMergeAnyway && (
    <button className="btn btn--ghost" onClick={() => setConfirmMergeAnyway(true)} disabled={busy !== null} aria-haspopup="dialog">
      Merge anyway…
    </button>
  );
  const waiting = active && run.status !== 'needs_human' ? run.waiting ?? null : null;

  return (
    <div className="page page--wide runpage">
      <header className="run-head">
        <Breadcrumbs items={runCrumbs(repo, run, releaseName)} />
        <div className="rh-title">
          <h1>
            <span className="rh-num">{runRef(run)}</span> {run.issueTitle}
          </h1>
          {review ? <span className="kind kind--review">review</span> : !isSyncRun(run) && <KindBadge kind={run.issueKind} />}
          <RunStatusPill status={run.status} kind={run.kind} />
          {waiting && <span className="rh-waiting small">waiting for network</span>}
        </div>
        <dl className="rh-meta">
          <div><dt>owner</dt><dd>{run.owner.displayName || run.owner.username}{isOwner ? ' (you)' : ''}</dd></div>
          {review?.review && (
            <>
              <div><dt>author</dt><dd>@{review.review.author}</dd></div>
              <div>
                <dt>head</dt>
                <dd className="mono" title="reviewed commit">
                  {review.review.headRef} @ {sha7(review.review.headSha)}
                </dd>
              </div>
            </>
          )}
          {!review && <div><dt>round</dt><dd>{currentUpdate ? <>update round {currentUpdate.number} <span className="muted">of {currentUpdate.maxRounds}</span></> : run.round === 0 ? 'build' : isFollowUp(run.round, run) ? roundName(run.round, run) : <>fix round {run.round} <span className="muted">of {run.maxRounds}</span></>}{run.round === 0 && <span className="muted"> · up to {run.maxRounds} fix rounds</span>}</dd></div>}
          {run.targetRepo && (
            <>
              <div><dt>repository</dt><dd><Link to={`/p/${run.targetRepo}`}>{run.targetRepo}</Link></dd></div>
              {run.targetDirectory && <div><dt>directory</dt><dd className="mono">{run.targetDirectory}</dd></div>}
            </>
          )}
          {/* A review run's branch is local only: its head above is what GitHub shows. */}
          {!review && <div><dt>branch</dt><dd className="mono">{run.branch ?? '—'}</dd></div>}
          {!run.releaseId && (policy !== 'automatic' || review) && (
            <div><dt>merge policy</dt><dd>{MERGE_POLICY_LABEL[policy]}</dd></div>
          )}
          {run.baseBranch && (
            <div>
              <dt>base</dt>
              <dd className="mono">
                {run.releaseId ? <Link to={`/p/${repo}/releases/${run.releaseId}`}>{run.baseBranch}</Link> : run.baseBranch}
              </dd>
            </div>
          )}
          {run.continuesRunId && (
            <div><dt>continues</dt><dd><Link to={`/p/${repo}/runs/${run.continuesRunId}`}>run {shortId(run.continuesRunId)}</Link></dd></div>
          )}
          {run.continuedByRunId && (
            <div><dt>continued by</dt><dd><Link to={`/p/${repo}/runs/${run.continuedByRunId}`}>run {shortId(run.continuedByRunId)}</Link></dd></div>
          )}
          {partial && singleRun && <div><dt>delivery</dt><dd>partial — issue stays open</dd></div>}
          <div><dt>pull request</dt><dd>{run.prUrl ? <a href={run.prUrl} target="_blank" rel="noreferrer">{run.targetRepo ? `${run.targetRepo}#${run.prNumber}` : `#${run.prNumber}`} ↗</a> : <span className="muted">{review ? '—' : 'after first build'}</span>}</dd></div>
          <div><dt>{run.endedAt ? 'took' : 'running for'}</dt><dd>{between(run.createdAt, run.endedAt, now)}</dd></div>
          <RunTotalsMeta loaded={totals} />
          <div><dt>started</dt><dd>{timeAgo(run.createdAt, now)}</dd></div>
        </dl>
        <RunSandboxLine run={run} />
        <RunSandboxVmLine run={run} />
        <RunProjectFilesLine run={run} />
        {run.status === 'merged' && checks?.overriddenBy && (
          <p className="muted small run-override">Merged by {checks.overriddenBy} despite checks: {checks.detail}</p>
        )}
        <div className="rh-actions">
          {run.status === 'needs_human' && isOwner && (
            <>
              {run.updateAvailable && !review && !workflows && (
                <>
                  <button
                    className="btn btn--primary"
                    onClick={() => void startUpdate()}
                    disabled={busy !== null || updateBlocked !== null}
                    aria-describedby={updateBlocked ? 'update-hint update-blocked' : 'update-hint'}
                  >
                    {busy === 'update' ? 'Updating…' : 'Update and merge'}
                  </button>
                </>
              )}
              {/* Nothing was pushed when a project file was committed or workflow files wait: there is nothing to approve. */}
              {!onGitHub && canApprove && (
                <button className="btn btn--approve" onClick={() => approve()} {...approveButtonProps}>
                  {busy === 'approve' && approveChoice === undefined ? 'Approving…' : '✓ Approve & merge'}
                </button>
              )}
              {!onGitHub && canApprove && escalation !== null && structured && blockers.length > 0 && (
                <span id="blockers-open" className={`rh-blockers small ${openBlockerList.length > 0 ? 'rh-blockers--open' : ''}`}>
                  {openBlockerList.length === 0 ? 'All blockers resolved' : openLine(structured)}
                </span>
              )}
              {!onGitHub && canApprove && singleRun && (
                <button className="btn btn--ghost" onClick={() => approve(partial)} {...approveButtonProps}>
                  {busy === 'approve' && approveChoice !== undefined ? 'Approving…' : partial ? 'Merge & close issue' : 'Merge & keep issue open'}
                </button>
              )}
              {updateFromBaseButton}
              {!review && (
                <button
                  className="btn btn--ghost"
                  onClick={() => {
                    select('human');
                    focusComposer();
                  }}
                >
                  Talk to the agent
                </button>
              )}
              {!onGitHub && mergeAnywayButton}
              {!onGitHub && rulesNote}
              {approveHint && !onGitHub && <span id="approve-hint" className="muted small">{approveHint}</span>}
            </>
          )}
          {run.status === 'needs_human' && !isOwner && !onGitHub && !workflows && <span className="muted small">Waiting for {run.owner.username} to approve.</span>}
          {run.status === 'ready' && updateFromBaseButton}
          {run.status === 'waiting_for_checks' &&
            (byRules ? rulesNote : isOwner ? mergeAnywayButton : <span className="muted small">Waiting for checks; it merges by itself.</span>)}
          {(run.status === 'failed' || run.status === 'cancelled' || (run.status === 'needs_human' && (run.failureKind === 'project_file_committed' || run.failureKind === 'workflows_unapproved'))) &&
            isOwner && !isSyncRun(run) && !review && (
            <button className="btn btn--primary" onClick={() => setRetrying(true)} disabled={busy !== null}>Retry…</button>
          )}
          {active && (isOwner || me.isAdmin) && (
            <button className="btn btn--ghost btn--danger" onClick={() => setConfirmCancel(true)} disabled={busy !== null}>Cancel run</button>
          )}
        </div>
        {target && <MergeTargetInfo target={target} />}
        {run.status === 'needs_human' && isOwner && run.updateAvailable && !review && !workflows && (
          <p className="rh-update-hint muted small">
            <span id="update-hint">
              Recommended: merges {run.baseBranch ? <code>{run.baseBranch}</code> : 'the default branch'} into the branch, the builder resolves the
              conflict, then review and merge (update round {(run.updateRounds ?? 0) + 1} of {run.maxUpdateRounds}).
            </span>
            {updateBlocked && <span id="update-blocked"> {updateBlocked}</span>}
          </p>
        )}
        {canUpdateFromBase && (
          <p className="rh-update-hint muted small">
            <span id="update-base-hint">
              Update from base branch: Agern merges {targetName} into the branch, the builder resolves conflicts and re-runs the
              tests, and the reviewers and the approver run again (update round {(run.updateRounds ?? 0) + 1} of {run.maxUpdateRounds}).{' '}
              {onGitHub
                ? 'The pull request stays open for GitHub.'
                : policy === 'owner_approves'
                  ? 'Then it waits for your approval.'
                  : 'If they approve, the pull request is merged.'}
            </span>
            {updateBlocked && <span id="update-base-blocked"> {updateBlocked}</span>}
          </p>
        )}
      </header>
      {waiting && (
        <NetworkWaitBanner
          wait={waiting}
          now={now}
          retrying={busy === 'retry-now'}
          disabled={busy !== null}
          onRetry={isOwner || me.isAdmin ? () => void act('retry-now') : undefined}
          onGiveUp={isOwner || me.isAdmin ? () => setConfirmGiveUp(true) : undefined}
        />
      )}
      {run.error && !errorIsHeadline && (
        <div className="run-error" role="alert">
          <Markdown text={`**${run.status === 'needs_human' ? 'Needs a human:' : run.status === 'changes_requested' ? 'Changes requested:' : 'Error:'}** ${run.error}`} />
        </div>
      )}
      {run.error && !errorIsHeadline && tokenAnchor && (
        <p className="small token-help-link">
          <TokenHelpLink anchor={tokenAnchor}>Token permissions for this</TokenHelpLink>
        </p>
      )}
      {workflows && (
        <WorkflowReviewPanel
          key={workflows.key}
          run={run}
          review={workflows}
          isOwner={isOwner}
          blocked={updateBlocked}
          onRun={(r) => runQ.setData(() => r)}
          onStale={runQ.reload}
        />
      )}
      {structured && (
        <EscalationPanel
          run={run}
          escalation={structured}
          summary={approverStage?.summary ?? null}
          canAct={isOwner && run.status === 'needs_human'}
          now={now}
          onRun={(r) => runQ.setData(() => r)}
          onAsk={isOwner && run.status === 'needs_human' ? ask : null}
          askBlocked={askBlocked}
        />
      )}
      {active && (run.overlaps ?? []).length > 0 && <OverlapsNotice run={run} repo={repo} />}
      {run.status === 'needs_human' && policy === 'owner_approves' && (
        <div className="notice run-policy" role="note">
          <div className="notice-text">This project requires the run owner’s approval before every merge.</div>
        </div>
      )}
      {run.status === 'needs_human' && onGitHub && (
        <div className="notice run-policy" role="note">
          <div className="notice-text">
            This project merges on GitHub: Agern does not merge this run. The pull request can be reviewed and merged there.
          </div>
        </div>
      )}
      {run.status === 'ready' && (
        <div className="notice run-policy" role="status">
          <div className="notice-text">
            <strong>Ready for review on GitHub.</strong>
            This project merges on GitHub: Agern does not merge. Review and merge {prLink}; this page updates when it is merged or closed.
          </div>
        </div>
      )}
      {run.status === 'merged' && run.mergedOnGitHub && (
        <div className="notice run-policy" role="note">
          <div className="notice-text">{run.mergedBy ? `Merged on GitHub by @${run.mergedBy}` : 'Merged on GitHub'}</div>
        </div>
      )}
      {partial && singleRun && (active || run.status === 'ready' || run.status === 'merged') ? (
        <DeliveryNotice run={run}>
          {canSwitchPartial && (
            <button type="button" className="btn btn--sm btn--ghost notice-action" onClick={() => void setPartial(false)} disabled={busy !== null}>
              {busy === 'partial' ? 'Saving…' : 'Mark as complete'}
            </button>
          )}
        </DeliveryNotice>
      ) : (
        canSwitchPartial && (
          <div className="notice run-delivery run-delivery--complete" role="note">
            <div className="notice-text">Merging closes issue #{run.issueNumber}.</div>
            <button type="button" className="btn btn--sm btn--ghost notice-action" onClick={() => void setPartial(true)} disabled={busy !== null}>
              {busy === 'partial' ? 'Saving…' : 'Mark as partial delivery'}
            </button>
          </div>
        )
      )}
      {err && <p className="form-error" role="alert">{err}</p>}
      <SandboxVmPreviewPanel run={run} canAct={isOwner || me.isAdmin} onRun={(r) => runQ.setData(() => r)} />
      {run.status === 'waiting_for_checks' && checks && <WaitingForChecks checks={checks} />}
      {run.status === 'needs_human' && run.failureKind === 'checks' && checks && <NeedsHumanChecksNotice checks={checks} />}
      {(run.checkReruns ?? []).length > 0 && <CheckReruns reruns={run.checkReruns} />}
      {(run.warnings ?? []).map((w) => {
        // "<title>: <detail>" — the title in bold, the detail as a sentence.
        const cut = w.text.indexOf(':');
        const title = cut > 0 ? w.text.slice(0, cut) : w.text;
        const detail = cut > 0 ? w.text.slice(cut + 1).trim() : '';
        return (
          <div key={w.round} className="notice notice--warn run-warning" role="note" aria-label={`Warning, ${roundName(w.round, run)}`}>
            <div className="notice-text">
              <strong>⚠ {title} <span className="muted">· {roundName(w.round, run)}</span></strong>
              {detail && detail[0].toUpperCase() + detail.slice(1)}
            </div>
            {w.roles[0] && (
              <button
                type="button"
                className="btn btn--sm btn--ghost notice-action"
                onClick={() => { params.set('stage', w.roles[0]); params.set('round', String(w.round)); setParams(params, { replace: true }); }}
              >
                See the {w.roles[0]} review
              </button>
            )}
          </div>
        );
      })}

      <RunScreenshots run={run} />

      <PipelineDiagram run={run} nodes={nodes} selected={selected} onSelect={select} />

      <UpdatesSection run={run} onShowBuilder={(round) => { params.set('stage', 'builder'); params.set('round', String(round)); setParams(params, { replace: true }); }} />

      <RoundsStrip run={run} onPick={(role, round) => { params.set('stage', role); params.set('round', String(round)); setParams(params, { replace: true }); }} />

      <VerdictOutline run={run} onOpen={(role, round) => { params.set('stage', role); params.set('round', String(round)); setParams(params, { replace: true }); }} />

      {selected === 'human' ? (
        <HumanDetail run={run} session={advisor} isOwner={isOwner} onRun={(r) => runQ.setData(() => r)} draft={draft} />
      ) : (
      <StageDetail run={run} node={selected} round={params.get('round')} sessions={sessionMap} onRound={(r) => { params.set('round', String(r)); setParams(params, { replace: true }); }} />
      )}

      <RetryDialog
        open={retrying}
        title={`Retry run ${shortId(run.id)}?`}
        load={() => (run.releaseId ? api.releaseIssueRetryOptions(run.releaseId, run.issueNumber) : api.runRetryOptions(run.id))}
        onClose={() => setRetrying(false)}
        onRetry={async (mode) => {
          if (run.releaseId) {
            await api.retryReleaseIssue(run.releaseId, run.issueNumber, mode);
            navigate(`/p/${repo}/releases/${run.releaseId}`);
            return;
          }
          const next = await api.retryRun(run.id, mode);
          if (next.id === run.id) runQ.setData(() => next);
          else navigate(`/p/${repo}/runs/${next.id}`);
        }}
      />

      <GiveUpDialog
        open={confirmGiveUp && waiting !== null}
        text={GIVE_UP_RUN_TEXT}
        busy={busy === 'give-up'}
        onClose={() => setConfirmGiveUp(false)}
        onConfirm={() => void act('give-up')}
      />

      <Dialog open={confirmApprove && escalation !== null} onClose={() => setConfirmApprove(false)} title="Merge against the approver's advice?">
        <p>The approver did not approve this change and asked for a human:</p>
        {structured && openBlockerList.length > 0 ? (
          <div className="notice notice--warn escalation-reason" role="note" aria-label="Open blockers">
            <div className="notice-text">
              <p>These blockers are still open:</p>
              <ol className="dialog-blockers">
                {blockers.map((b, i) => (b.state === 'open' ? <li key={i} value={i + 1}>{b.title}</li> : null))}
              </ol>
            </div>
          </div>
        ) : (
          <div className="notice notice--warn escalation-reason" role="note" aria-label="The approver's reason">
            <div className="notice-text">
              {approverStage?.headline && <p><strong>{approverStage.headline}</strong></p>}
              <Markdown text={escalation ?? ''} />
            </div>
          </div>
        )}
        <p>
          Merging squash-merges {run.prNumber ? <>pull request #{run.prNumber}</> : 'the pull request'} into{' '}
          <code>{run.baseBranch ?? 'the default branch'}</code> now. Merge only if you have checked the approver’s concern.
        </p>
        <p className="approve-outcome">
          {review
            ? `Pull request #${run.prNumber} will be squash-merged into ${run.baseBranch ?? 'the default branch'}.`
            : !singleRun
            ? `Issue #${run.issueNumber} stays open until the release is merged.`
            : issueClosed(approveChoice)
              ? `Issue #${run.issueNumber} will be closed.`
              : `Issue #${run.issueNumber} stays open (partial delivery).`}
        </p>
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setConfirmApprove(false)} data-autofocus>Don’t merge</button>
          <button className="btn btn--approve" onClick={() => void act('approve', approveChoice)} disabled={busy !== null}>{busy === 'approve' ? 'Merging…' : 'Merge anyway'}</button>
        </div>
      </Dialog>

      <Dialog open={confirmMergeAnyway && canMergeAnyway} onClose={() => setConfirmMergeAnyway(false)} title="Merge without passing checks?">
        <div className="notice notice--warn escalation-reason" role="note" aria-label="Checks that have not passed">
          <div className="notice-text">
            {checks && checks.items.length > 0 ? (
              <ul className="checks-list">
                {checks.items.map((c, i) => (
                  <li key={i}>
                    <CheckName item={c} /> — {checkStateWords(c)}
                  </li>
                ))}
              </ul>
            ) : (
              checks?.detail
            )}
          </div>
        </div>
        {escalation !== null && (
          <>
            <p>The approver did not approve this change and asked for a human:</p>
            <div className="notice notice--warn escalation-reason" role="note" aria-label="The approver's reason">
              <div className="notice-text"><Markdown text={escalation} /></div>
            </div>
          </>
        )}
        <p>
          Merging squash-merges {run.prNumber ? <>pull request #{run.prNumber}</> : 'the pull request'} into{' '}
          <code>{run.baseBranch ?? 'the default branch'}</code> now, without waiting for these checks. Your decision is recorded on the run and on the
          pull request.
        </p>
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setConfirmMergeAnyway(false)} data-autofocus>Don’t merge</button>
          <button className="btn btn--approve" onClick={() => void act('merge-anyway')} disabled={busy !== null}>{busy === 'merge-anyway' ? 'Merging…' : 'Merge anyway'}</button>
        </div>
      </Dialog>

      <Dialog open={confirmCancel} onClose={() => setConfirmCancel(false)} title="Cancel this run?">
        {review ? (
          <p>Running agents are stopped. The pull request stays open on GitHub; Agern does not change it.</p>
        ) : (
          <p>Running agents are stopped. The branch {run.branch && <code>{run.branch}</code>} and any pull request stay on GitHub.</p>
        )}
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setConfirmCancel(false)}>Keep running</button>
          <button className="btn btn--danger" onClick={() => void act('cancel')} disabled={busy !== null}>{busy === 'cancel' ? 'Cancelling…' : 'Cancel run'}</button>
        </div>
      </Dialog>
    </div>
  );
}

const UPDATE_STATUS: Record<RunUpdate['status'], string> = { running: 'running', resolved: 'resolved', failed: 'failed', cancelled: 'cancelled' };

/**
 * The run's update rounds ("Update and merge"): what was merged in, what conflicted, what the builder changed. Every text
 * here comes from the repository and is rendered as plain text.
 */
function UpdatesSection({ run, onShowBuilder }: { run: Run; onShowBuilder: (round: number) => void }) {
  const updates = run.updates ?? [];
  if (updates.length === 0) return null;
  const commits = (k: number) => `${k} commit${k === 1 ? '' : 's'}`;
  return (
    <section className="run-updates" aria-label="Updates">
      {updates.map((u) => (
        <article key={u.number} className={`run-update run-update--${u.status}`} aria-labelledby={`update-${u.number}`}>
          <h2 id={`update-${u.number}`} className="run-update-h">
            Update round {u.number} of {u.maxRounds}
            {(u.trigger === 'release' || u.trigger === 'base_moved') && <span className="muted"> · automatic</span>}
            <span className={`run-update-status run-update-status--${u.status}`}> · {UPDATE_STATUS[u.status]}</span>
          </h2>
          {u.reason && <p className="small run-update-reason"><Inline text={u.reason} /></p>}
          <p className="small">
            {u.mergeStatus === 'up_to_date' ? (
              <>Already up to date with <code>{u.target}</code></>
            ) : u.mergeStatus === 'conflict' ? (
              <>Merge of <code>{u.target}</code> stopped with conflicts ({commits(u.incomingCount)})</>
            ) : u.mergeStatus === 'merged' ? (
              <>Merged <code>{u.target}</code> ({commits(u.incomingCount)})</>
            ) : (
              <>Merging <code>{u.target}</code>…</>
            )}
          </p>
          {u.incoming.length > 0 && (
            <details className="small">
              <summary>{commits(u.incomingCount)} merged in</summary>
              <ul className="run-update-list">{u.incoming.map((c, i) => <li key={i}>{c}</li>)}</ul>
            </details>
          )}
          {(u.pulls ?? []).length > 0 && (
            <div className="small">
              Pull requests merged into <code>{u.target}</code>:
              <ul className="run-update-list">
                {(u.pulls ?? []).map((p) => (
                  <li key={p.number}>
                    {p.url?.startsWith('https://') ? (
                      <a href={p.url} target="_blank" rel="noopener noreferrer">#{p.number} {p.title}</a>
                    ) : (
                      <>#{p.number} {p.title}</>
                    )}
                  </li>
                ))}
              </ul>
            </div>
          )}
          {u.conflicts.length > 0 && (
            <div className="small">
              Conflicted files:
              <ul className="run-update-list mono">{u.conflicts.map((c, i) => <li key={i}>{c}</li>)}</ul>
            </div>
          )}
          {u.conflicts.length > 0 && u.status === 'resolved' && (
            <p className="small run-update-resolved">
              The builder resolved the conflicts in {u.conflicts.length} file{u.conflicts.length === 1 ? '' : 's'}.
            </p>
          )}
          {u.conflicts.length > 0 && u.status === 'failed' && <p className="small">The conflicts were not resolved.</p>}
          {u.migrations.length > 0 && (
            <div className="small">
              Migration problems:
              <ul className="run-update-list">{u.migrations.map((c, i) => <li key={i}>{c}</li>)}</ul>
            </div>
          )}
          {u.commits.length > 0 && (
            <div className="small">
              The builder added:
              <ul className="run-update-list mono">{u.commits.map((c, i) => <li key={i}>{c}</li>)}</ul>
            </div>
          )}
          {u.status === 'failed' && u.error && (
            <div className="notice notice--warn" role="note"><div className="notice-text">{u.error}</div></div>
          )}
          {run.stages.some((st) => st.role === 'builder' && st.round === u.round) && (
            <button type="button" className="btn btn--sm btn--ghost" onClick={() => onShowBuilder(u.round)}>Show the builder's work</button>
          )}
        </article>
      ))}
    </section>
  );
}

/**
 * The run's total agent time and cost in the header (docs/ARCHITECTURE.md §6 "Time and cost"): all stages, rounds and the
 * advisor. `—` until the totals have loaded.
 */
function RunTotalsMeta({ loaded }: { loaded: Loaded<RunTotals> }) {
  const { data, receivedAt } = loaded;
  const now = useNow(1000, !!data?.time.working);
  const time = data ? tick(data.time, receivedAt, data.time.working ? Math.max(now, receivedAt) : receivedAt) : null;
  return (
    <>
      <div><dt>agents working</dt><dd>{time ? duration(time.workingMs) : '—'}</dd></div>
      <div>
        <dt>cost</dt>
        <dd>
          {data ? (
            <>
              {amountText(data.cost)}{' '}
              <span className="muted small" title={credentialNote(data.cost)}>{credentialShort(data.cost)}</span>
            </>
          ) : (
            '—'
          )}
        </dd>
      </div>
    </>
  );
}

/**
 * Other runs that were active in the project when this run started (a warning, never a block). Issue titles and paths
 * are untrusted and rendered as text.
 */
/**
 * A partial delivery (docs/ARCHITECTURE.md §6 "Partial delivery"): the issue stays open, with the spec's plan. The plan
 * comes from the agent: plain text only. [children]: the owner's "Mark as complete".
 */
function DeliveryNotice({ run, children }: { run: Run; children?: React.ReactNode }) {
  const plan = run.delivery ?? null;
  const remaining = plan?.remaining ?? [];
  return (
    <div className="notice run-delivery" role="note" aria-label="Partial delivery">
      <div className="notice-text">
        <p>
          <strong>Partial delivery.</strong>{' '}
          {run.status === 'merged' ? `Issue #${run.issueNumber} was left open.` : `Issue #${run.issueNumber} stays open when this is merged.`}
        </p>
        {plan?.delivers && <p className="run-delivery-delivers">Delivered: {plan.delivers}</p>}
        {remaining.length > 0 ? (
          <>
            <p className="run-delivery-label">Remaining</p>
            <ul className="run-delivery-list">
              {remaining.map((item, i) => (
                <li key={i}>{item}</li>
              ))}
            </ul>
          </>
        ) : (
          <p className="muted small">Marked by {run.partialSetBy ?? run.owner.username}; the spec names no remaining steps.</p>
        )}
      </div>
      {children}
    </div>
  );
}

function OverlapsNotice({ run, repo }: { run: Run; repo: string }) {
  const overlaps = run.overlaps ?? [];
  return (
    <div className="notice run-overlaps" role="note" aria-label="Other active runs">
      <div className="notice-text">
        <p>Other runs were active in this project when this run started:</p>
        <ul className="run-overlaps-list">
          {overlaps.map((o) => (
            <li key={o.runId}>
              {/* A review run among them has no issue number (0): its title is the pull request's. */}
              <Link to={`/p/${repo}/runs/${o.runId}`}>{o.issueNumber ? `#${o.issueNumber} ` : ''}{o.issueTitle}</Link>
              <span className="muted">
                {' '}· {o.status.replace(/_/g, ' ')} at start · {o.owner}
                {o.references && ' · referenced by this issue'}
              </span>
              {o.files.length > 0 && (
                <div className="small">
                  same files:{' '}
                  {o.files.map((f, i) => (
                    <span key={f}>
                      {i > 0 && ', '}
                      <code>{f}</code>
                    </span>
                  ))}
                </div>
              )}
            </li>
          ))}
        </ul>
        <p className="muted small">A warning only — Agern brings the branch up to date before merging.</p>
      </div>
    </div>
  );
}

/** While the run waits for the checks on its pull request's head commit: what it waits for and until when. */
function WaitingForChecks({ checks }: { checks: NonNullable<Run['checks']> }) {
  const pending = checks.items.filter((c) => c.state === 'pending');
  const detail = checks.detail.replace(/[.\s]+$/, '');
  return (
    <div className="notice run-checks" role="status">
      <div className="notice-text">
        Waiting for checks on <code>{checks.sha.slice(0, 7)}</code>. {detail}. The pull request is merged automatically when they pass
        {checks.deadline ? <>; Agern stops waiting at {dateTime(checks.deadline)}.</> : '.'}
        <CheckList items={pending} base={checks.base} />
      </div>
    </div>
  );
}

/**
 * A run that needs a human because its checks failed: the checks on the head commit as Agern last read them, and whether
 * it still watches them (then it merges without a new approval when they pass).
 */
function NeedsHumanChecksNotice({ checks }: { checks: NonNullable<Run['checks']> }) {
  const sha = <code>{sha7(checks.sha)}</code>;
  const detail = detailText(checks.detail);
  const until = checks.watchUntil ? dateTime(checks.watchUntil) : '';
  const pending = checks.items.filter((c) => c.state === 'pending');
  const kind = needsHumanChecks(checks);
  return (
    <div className="notice run-checks" role="status">
      <div className="notice-text">
        {kind === 'watch-failed' && (
          <>
            Agern keeps watching the checks on {sha} until {until}. If they are re-run on GitHub and pass, the pull request is merged
            without a new approval.
          </>
        )}
        {kind === 'watch-pending' && (
          <>
            Waiting: checks were re-run on GitHub. {detail}. The pull request is merged when they pass on {sha}; Agern stops watching
            at {until}.
            <CheckList items={pending} base={checks.base} />
          </>
        )}
        {kind === 'watch-passed' && <>The checks on {sha} have passed; merging…</>}
        {kind === 'now-passed' && <>The checks on {sha} pass now. Approve to merge.</>}
        {kind === 'now-pending' && <>Checks are running on {sha} ({detail}). Approve to wait for them and merge.</>}
        {kind === 'now-failed' && <>Current checks on {sha}: {detail}.</>}
      </div>
    </div>
  );
}

/** The checks Agern re-ran once (cancelled, timed out, infrastructure), kept after the run ends. GitHub text is plain text. */
function CheckReruns({ reruns }: { reruns: Run['checkReruns'] }) {
  return (
    <div className="notice run-check-reruns" role="note" aria-label="Checks re-run by Agern">
      <ul className="notice-text run-check-reruns-list">
        {reruns.flatMap((r, i) =>
          r.items.map((item, j) => (
            <li key={`${i}-${j}`}>
              {rerunSentence(item)} · <code title={r.sha}>{sha7(r.sha)}</code> · <time dateTime={r.at}>{dateTime(r.at)}</time>
            </li>
          )),
        )}
      </ul>
    </div>
  );
}

function RoundsStrip({ run, onPick }: { run: Run; onPick: (role: StageRole, round: number) => void }) {
  const rs = rounds(run);
  if (rs.length === 0) return null;
  return (
    <section className="rounds" aria-label="Rounds">
      {rs.map(({ round, stages }) => (
        <div key={round} className="round">
          <span className="round-k">{roundName(round, run)}</span>
          {[...stages].sort((a, b) => ROLE_ORDER.indexOf(a.role) - ROLE_ORDER.indexOf(b.role)).map((s) => (
            <button key={s.id} type="button" className={`round-chip round-chip--${s.status} ${s.verdict ? `round-chip--${s.verdict.toLowerCase()}` : ''}`} onClick={() => onPick(s.role, s.round)}>
              {s.role}
              <span className="round-chip-v">{s.verdict ?? (s.status === 'running' ? '…' : s.status === 'done' ? '✓' : s.status)}</span>
            </button>
          ))}
        </div>
      ))}
    </section>
  );
}

/** The conversation with the run's advisor, under the needs-human node (docs/ARCHITECTURE.md §6 "Conversation"). */
function HumanDetail({ run, session, isOwner, onRun, draft }: { run: Run; session: AgentSession | undefined; isOwner: boolean; onRun: (r: Run) => void; draft?: { text: string; key: number } }) {
  const [starting, setStarting] = useState(false);
  const [reviewErr, setReviewErr] = useState<string | null>(null);
  const conv = run.conversation;
  const waiting = run.status === 'needs_human';
  const followUp = conv.followUpFrom != null ? run.round - conv.followUpFrom + 1 : 1;
  const reviewLine =
    conv.review === 'running'
      ? `Reviewing the changes (follow-up ${followUp})…`
      : conv.review === 'required'
        ? 'Changes have not been reviewed.'
        : 'No changes since the last review.';
  const reviewAgain = async () => {
    setStarting(true);
    setReviewErr(null);
    try {
      onRun(await api.reviewRun(run.id));
    } catch (e) {
      setReviewErr((e as Error).message);
    } finally {
      setStarting(false);
    }
  };
  return (
    <div className="stage-detail conv-panel">
      <div className="sd-info">
        <p className="eyebrow">needs human</p>
        <h2>Conversation</h2>
        <p className="muted">
          Ask the agent about this run, or ask it for a change. A change is committed, pushed and reviewed again before the run can be
          approved. Talking never approves anything. Messages are not posted on GitHub.
        </p>
        <dl className="sd-facts">
          <div><dt>model</dt><dd>{modelLabel(session?.model)}</dd></div>
          <div><dt>cost</dt><dd>{cost(session?.costUsd)}</dd></div>
          <div><dt>turns</dt><dd>{session?.numTurns ?? '—'}</dd></div>
        </dl>
        {(waiting || conv.sessionId) && <p className="muted small" role="status">{reviewLine}</p>}
        {isOwner && waiting && conv.review === 'required' && (
          <button type="button" className="btn btn--sm" onClick={() => void reviewAgain()} disabled={starting}>
            {starting ? 'Starting…' : 'Review again'}
          </button>
        )}
        {reviewErr && <p className="form-error" role="alert">{reviewErr}</p>}
      </div>
      <div className="sd-transcript">
        {conv.sessionId ? (
          <ChatView key={conv.sessionId} sessionId={conv.sessionId} session={session} embedded advisorRun={run} draft={draft} />
        ) : !waiting ? (
          <div className="sd-empty"><p className="muted">No conversation took place.</p></div>
        ) : isOwner ? (
          <FirstMessage run={run} draft={draft} />
        ) : (
          <div className="sd-empty"><p className="muted">No conversation yet. Only {run.owner.username} can talk to the agent.</p></div>
        )}
      </div>
    </div>
  );
}

/** The owner's composer before the conversation exists; the transcript replaces it once the server has the session. */
function FirstMessage({ run, draft }: { run: Run; draft?: { text: string; key: number } }) {
  const [error, setError] = useState<string | null>(null);
  const [sent, setSent] = useState<string | null>(null);
  const send = async (text: string) => {
    setError(null);
    try {
      await api.talkToRun(run.id, text);
      setSent(text);
      return true;
    } catch (e) {
      setError(e instanceof ApiError ? e.message : 'Could not send.');
      return false;
    }
  };
  return (
    <section className="chat chat--embedded" aria-label="Agent transcript">
      <div className="chat-scroll-wrap">
        <div className="chat-scroll">
          <div className="chat-log">
            {sent ? (
              <div className="t-user t-user--pending">
                <span className="t-prompt" aria-hidden>&gt;</span>
                <div className="t-user-body"><div className="t-user-text">{sent}</div></div>
              </div>
            ) : (
              <div className="t-meta">No conversation yet. Ask why the run needs a human, or ask for a change.</div>
            )}
          </div>
        </div>
      </div>
      {error && (
        <div className="chat-error" role="alert">
          {error}
          <button type="button" className="link" onClick={() => setError(null)}>dismiss</button>
        </div>
      )}
      {run.conversation.review === 'running' ? (
        <div className="chat-disabled" role="status">The changes are being reviewed; you can continue when the reviews are in.</div>
      ) : (
        <Prompt
          onSubmit={send}
          working={sent !== null}
          commands={false}
          label="Message the agent"
          placeholder="Ask about this run, or ask for a change"
          history={[]}
          draft={draft}
        />
      )}
    </section>
  );
}

/** A sync run has no issue: its first node shows the release it brings up to date. */
function SyncReleaseDetail({ run }: { run: Run }) {
  const release = useAsync(() => (run.releaseId ? api.release(run.releaseId) : Promise.resolve(null)), [run.releaseId]);
  const r = release.data;
  return (
    <div className="stage-detail stage-detail--issue">
      <div className="sd-info">
        <p className="eyebrow">release</p>
        <h2>{run.issueTitle}</h2>
        <p className="muted small">
          {r ? <>Release {r.name} · </> : null}
          <span className="mono">
            {run.baseBranch ?? 'the release branch'} → {r?.targetBranch ?? 'the default branch'}
          </span>
          {run.releaseId && (
            <>
              {' '}· <Link to={`/p/${run.repo}/releases/${run.releaseId}`}>Open the release</Link>
            </>
          )}
        </p>
        {run.syncPushedSha && (
          <p className="muted small">
            pushed <code title={run.syncPushedSha}>{run.syncPushedSha.slice(0, 7)}</code> to {run.baseBranch}
          </p>
        )}
      </div>
      <div className="sd-body card">
        <p>
          The default branch is merged into the release branch with a merge commit; nothing is merged into the default branch. The builder resolves
          the conflicts and renumbers the release’s own migrations; the reviewers then look at the conflict resolution.
        </p>
      </div>
    </div>
  );
}

/**
 * A review run's first node: the pull request a person opened on GitHub. Title, author and refs come from GitHub: plain
 * text only.
 */
function PullRequestDetail({ run }: { run: Run }) {
  const pr = run.review ?? null;
  return (
    <div className="stage-detail stage-detail--issue">
      <div className="sd-info">
        <p className="eyebrow">pull request</p>
        <h2>PR #{run.prNumber} {run.issueTitle}</h2>
        <p className="muted small">
          {pr && <>opened by @{pr.author} · </>}
          {run.prUrl && <a href={run.prUrl} target="_blank" rel="noreferrer">GitHub ↗</a>}
        </p>
        {pr && (
          <dl className="sd-facts">
            <div>
              <dt>branches</dt>
              <dd className="mono">{pr.headRef} → {pr.baseRef}</dd>
            </div>
            <div>
              <dt>reviewed commit</dt>
              <dd className="mono" title={pr.headSha}>{sha7(pr.headSha)}</dd>
            </div>
            {pr.linkedIssue !== null && (
              <div>
                <dt>linked issue</dt>
                <dd>#{pr.linkedIssue}</dd>
              </div>
            )}
          </dl>
        )}
      </div>
      <div className="sd-body card">
        <p>
          A person opened this pull request on GitHub. Agern reviews it as it is, without a spec and without changing it: the four
          reviewers and the approver judge it against its description{pr?.linkedIssue != null ? ' and the linked issue' : ''}, and every
          comment goes to the pull request.
        </p>
      </div>
    </div>
  );
}

function IssueDetail({ run }: { run: Run }) {
  const issue = useAsync(() => api.issue(run.repo, run.issueNumber), [run.repo, run.issueNumber]);
  return (
    <div className="stage-detail stage-detail--issue">
      <div className="sd-info">
        <p className="eyebrow">issue</p>
        <h2>#{run.issueNumber} {run.issueTitle}</h2>
        {issue.data && (
          <p className="muted small">
            opened by {issue.data.author} · {timeAgo(issue.data.createdAt)} · <a href={issue.data.htmlUrl} target="_blank" rel="noreferrer">GitHub ↗</a>
          </p>
        )}
      </div>
      <div className="sd-body card">
        {issue.loading && <Loading />}
        {issue.data?.body ? <Markdown text={issue.data.body} /> : issue.data && <p className="muted">No description.</p>}
      </div>
    </div>
  );
}

function StageDetail({ run, node, round, sessions, onRound }: { run: Run; node: NodeId; round: string | null; sessions: Map<string, AgentSession>; onRound: (r: number) => void }) {
  const now = useNow(1000);
  if (node === 'issue') return isSyncRun(run) ? <SyncReleaseDetail run={run} /> : isReviewRun(run) ? <PullRequestDetail run={run} /> : <IssueDetail run={run} />;
  if (!ROLE_ORDER.includes(node as StageRole)) return null;
  const role = node as StageRole;
  const all = stagesFor(run, role);
  const stage = (round && all.find((s) => s.round === Number(round))) || latestStage(run, role);
  const session = stage?.sessionId ? sessions.get(stage.sessionId) : undefined;
  return (
    <div className="stage-detail stage-detail--stage">
      <div className="sd-info">
        <p className="eyebrow">{REVIEWERS.includes(role) ? 'reviewer' : 'stage'}</p>
        <h2 className="sd-role">{role}</h2>
        <p className="muted">
          {isReviewRun(run) && (role === 'spec-writer' || role === 'builder')
            ? 'Skipped (external pull request): a person opened the pull request, so there is no spec to write and nothing to build.'
            : ROLE_BLURB[role]}
        </p>
        {all.length > 1 && (
          <div className="seg seg--small" role="tablist" aria-label="Round">
            {all.map((s) => (
              <button key={s.id} role="tab" aria-selected={s.id === stage?.id} className={s.id === stage?.id ? 'is-on' : ''} onClick={() => onRound(s.round)}>
                {roundName(s.round, run)}
              </button>
            ))}
          </div>
        )}
        {!stage ? (
          <p className="muted pad-top">Not started yet.</p>
        ) : (
          <>
            <dl className="sd-facts">
              <div><dt>status</dt><dd className={`st st--${stage.status}`}>{stage.status}</dd></div>
              <div><dt>verdict</dt><dd>{stage.verdict ? <Verdict v={stage.verdict} /> : '—'}</dd></div>
              <div><dt>model</dt><dd>{modelLabel(stage.model || session?.model)}</dd></div>
              <div><dt>time</dt><dd>{between(stage.startedAt, stage.endedAt, now)}</dd></div>
              <div><dt>cost</dt><dd>{cost(session?.costUsd)}</dd></div>
              <div><dt>turns</dt><dd>{session?.numTurns ?? '—'}</dd></div>
            </dl>
            {role === 'builder' && stage.round > 0 && (updateOf(stage.round, run) ? (
              <p className="muted small">Continues the builder conversation (a new agent session resumed with <code>--resume</code>), given the merge of <code>{updateOf(stage.round, run)!.target}</code> and what conflicted.</p>
            ) : (
              <p className="muted small">Continues the builder conversation of {roundName(stage.round - 1, run)} (a new agent session resumed with <code>--resume</code>), given all reviewer findings.</p>
            ))}
            {stage.warning && <p className="sd-warning" role="note">⚠ {stage.warning}</p>}
            <VerdictPanel run={run} stage={stage} />
            <StageScreenshots run={run} stage={stage} />
            <StageImages images={stage.images ?? []} />
          </>
        )}
      </div>
      <div className="sd-transcript">
        {stage?.sessionId ? (
          <ChatView key={stage.sessionId} sessionId={stage.sessionId} session={session} embedded />
        ) : (
          <div className="sd-empty">
            <pre aria-hidden>{'  ○  waiting for upstream stages'}</pre>
          </div>
        )}
      </div>
    </div>
  );
}

/**
 * The images the selected stage's agent generated (spec-writer, builder), with the prompt used, so they can be seen
 * before the run is approved. Renders nothing when there are none. Purpose and prompt are untrusted text.
 */
function StageImages({ images }: { images: GeneratedImage[] }) {
  const [openId, setOpenId] = useState<string | null>(null);
  if (images.length === 0) return null;
  const open = images.find((s) => s.id === openId) ?? null;
  return (
    <>
      <h3 className="sd-h">Generated images <span className="muted">{images.length}</span></h3>
      <ul className="shots">
        {images.map((s) => (
          <li key={s.id}>
            <figure className="shot">
              <button type="button" className="shot-thumb" onClick={() => setOpenId(s.id)} aria-label={`Open image: ${s.purpose}`}>
                <ApiImage src={api.imageUrl(s.id)} alt={s.purpose} loading="lazy" width={s.width} height={s.height} />
              </button>
              <figcaption>{s.purpose}</figcaption>
              <details className="shot-prompt">
                <summary>Prompt</summary>
                <p>{s.prompt}</p>
              </details>
            </figure>
          </li>
        ))}
      </ul>
      <Dialog open={open !== null} onClose={() => setOpenId(null)} title="Generated image" wide>
        {open && (
          <div className="att-lightbox shot-lightbox">
            <ApiImage src={api.imageUrl(open.id)} alt={open.purpose} />
            <p className="shot-caption">{open.purpose}</p>
            <p className="muted small">
              {open.mediaType} · {bytes(open.size)} · {open.width}×{open.height} · {open.model} ·{' '}
              <ApiImageLink href={api.imageUrl(open.id)}>Open full size ↗</ApiImageLink>
            </p>
          </div>
        )}
      </Dialog>
    </>
  );
}
