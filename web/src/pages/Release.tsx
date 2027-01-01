import { useEffect, useMemo, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { api, ApiError, isReleaseActive, isReleaseFinished, releaseReadiness, type Release, type ReleaseBuilding, type ReleaseChecks, type ReleaseIssue, type ReleaseMode, type ReleasePull, type ReleaseRepo } from '../api';
import { Inline } from '../components/chat/Markdown';
import { RetryDialog } from '../components/ui/RetryDialog';
import { GIVE_UP_RUN_TEXT, GiveUpDialog } from '../components/ui/NetworkWait';
import { ProtectedFiles } from '../components/ui/MergeTargetInfo';
import { headReviewLine } from '../lib/confirmations';
import { Breadcrumbs } from '../components/ui/Breadcrumbs';
import { CheckList, Dialog, Empty, ErrorBox, IssueStateBadge, KindBadge, Loading, Notice, ReleaseStatusPill, RunStatusPill, TokenHelpLink } from '../components/ui/ui';
import { pullChecksLabel, pullHead, pullRef, showChecksDetail, unorderedWarning } from '../lib/releasePulls';
import { tokenHelpAnchor } from '../lib/githubTokenHelp';
import { useAsync } from '../lib/async';
import { releaseCrumbs } from '../lib/breadcrumbs';
import { useMe } from '../lib/auth';
import { dateTime, timeAgo, toDateTimeLocal } from '../lib/format';
import { gateStatusLine, pendingNames, type StatusTone } from '../lib/releaseGate';
import { issueWaitNote, networkBlockedIssue, releaseNetworkLine, runningWaitLine } from '../lib/networkWait';
import { useFeed, useFeedReconnects, useLiveRelease, useProjectReleases } from '../lib/realtime';
import { maxUsd } from '../lib/totals';
import { useReleaseBuilding, useReleaseTotals } from '../lib/useTotals';
import { HELD_NOTE, OVERLAP_HINT, overlapFiles, overlapTitle, slotsLine } from '../lib/releaseBuilding';
import { useNow } from '../lib/useNow';
import { IssueTotalsFigure, ReleaseTotalsCard } from '../components/ui/Totals';

/** Codes after which the page's copy of the release is stale: reload it and show the server's message. */
const STALE_SCHEDULE = new Set(['release_not_scheduled', 'release_not_schedulable', 'release_scheduled']);

/** A time in the browser's time zone, machine-readable in `dateTime`. */
function LocalTime({ iso }: { iso: string }) {
  return <time dateTime={iso}>{dateTime(iso)}</time>;
}

/**
 * One release: its issues in build order, editable while planned (in preparation or scheduled), built one at a time
 * once started (docs/ARCHITECTURE.md §10).
 */
export function ReleasePage() {
  const { repo = '', releaseId = '' } = useParams();
  const nav = useNavigate();
  const me = useMe();
  const { noteReleases, markReleaseDeleted } = useFeed();
  const reconnects = useFeedReconnects();
  const releaseQ = useAsync(() => api.release(releaseId), [releaseId, reconnects]);
  const project = useAsync(() => api.project(repo), [repo]);
  const openIssues = useAsync(() => api.issues(repo, 'open'), [repo, reconnects]);
  const all = useProjectReleases(repo);
  const { release, deleted } = useLiveRelease(releaseQ.data);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [toAdd, setToAdd] = useState('');
  const [editing, setEditing] = useState(false);
  const [confirmDelete, setConfirmDelete] = useState(false);
  const [scheduling, setScheduling] = useState(false);
  const [confirmStart, setConfirmStart] = useState(false);
  /** The give-up confirmation: for the issue a network pause blocks, or for the running issue's waiting run. */
  const [confirmGiveUp, setConfirmGiveUp] = useState<'release' | 'run' | null>(null);
  const [retryingRun, setRetryingRun] = useState(false);
  const now = useNow(1000, !!release && (release.pause?.reason === 'network' || release.issues.some((i) => i.waiting)));
  const [confirmCancel, setConfirmCancel] = useState(false);
  const [confirmRelease, setConfirmRelease] = useState(false);
  const [confirmSync, setConfirmSync] = useState(false);
  const [checking, setChecking] = useState(false);
  const [retryIssue, setRetryIssue] = useState<number | null>(null);
  // Set by this user's own successful "Withdraw approval": the pull request section moves focus once it has rendered
  // the withdrawn state (an approval withdrawn by the server or by someone else never moves focus).
  const [refocusApprove, setRefocusApprove] = useState(false);
  // Set before this user's own delete request, so they are not told "This release was deleted".
  const deletedByMe = useRef(false);

  // The section is gone (released, cancelled, ... meanwhile): drop the focus request so no later render acts on it.
  const releaseStatus = release?.status;
  useEffect(() => {
    if (refocusApprove && releaseStatus !== 'ready') setRefocusApprove(false);
  }, [refocusApprove, releaseStatus]);

  useEffect(() => {
    if (release) document.title = `${release.name} · ${repo} · Agern`;
  }, [release, repo]);

  // The release a planned issue is in, for the "(in <other>)" hint when adding.
  const releaseOf = useMemo(() => {
    const m = new Map<number, Release>();
    for (const r of all.releases) for (const i of r.issues) m.set(i.number, r);
    return m;
  }, [all.releases]);

  // Time and cost (docs/ARCHITECTURE.md §6 "Time and cost"): only for a started release.
  const totals = useReleaseTotals(release && release.status !== 'planning' && release.status !== 'scheduled' ? release : null);
  const issueTotals = useMemo(() => new Map((totals.data?.issues ?? []).map((i) => [i.number, i])), [totals.data]);
  const costiest = useMemo(() => maxUsd(totals.data?.issues ?? []), [totals.data]);
  // The other releases building in the project (docs/ARCHITECTURE.md §6 "Building slots"): not for a finished release.
  const alsoBuilding = useReleaseBuilding(release && !isReleaseFinished(release) ? release : null, all.releases);

  if (deleted && !deletedByMe.current)
    return (
      <div className="page page--narrow">
        <Breadcrumbs items={releaseCrumbs(repo)} />
        <Empty title="This release was deleted." art={false}>
          Its issues stay open on GitHub. <Link to={`/p/${repo}`}>Back to {repo}</Link>
        </Empty>
      </div>
    );
  if (releaseQ.error || (release && release.repo !== repo))
    return (
      <div className="page">
        <Breadcrumbs items={releaseCrumbs(repo)} />
        {!releaseQ.error || (releaseQ.error instanceof ApiError && releaseQ.error.status === 404) ? (
          <Empty title="Release not found">
            It may have been deleted, or belong to a repository you can’t read. <Link to={`/p/${repo}`}>Back to {repo}</Link>
          </Empty>
        ) : (
          <ErrorBox error={releaseQ.error} retry={releaseQ.reload} />
        )}
      </div>
    );
  if (!release)
    return (
      <div className="page">
        <Breadcrumbs items={releaseCrumbs(repo)} />
        <Loading label="Loading release" />
      </div>
    );

  const numbers = release.issues.map((i) => i.number);
  const issueUrl = (n: number) => (project.data ? `${project.data.htmlUrl}/issues/${n}` : undefined);
  const candidates = (openIssues.data ?? []).filter((i) => !numbers.includes(i.number));

  /** Runs one change; the answer goes into the shared live store so every view shows it at once. */
  const change = async (fn: () => Promise<Release | Release[]>) => {
    setBusy(true);
    setErr(null);
    try {
      const res = await fn();
      noteReleases(Array.isArray(res) ? res : [res]);
      return true;
    } catch (e) {
      if (e instanceof ApiError && e.code === 'release_issues_changed') {
        releaseQ.reload();
        setErr('The release changed in the meantime; try again.');
      } else {
        if (e instanceof ApiError && STALE_SCHEDULE.has(e.code)) releaseQ.reload();
        setErr((e as Error).message);
      }
      return false;
    } finally {
      setBusy(false);
    }
  };

  const status = release.status;
  const planned = status === 'planning' || status === 'scheduled';
  const started = !planned;
  const released = status === 'released';
  const ready = status === 'ready';
  // Building, paused or ready: the owner drives it (a ready release builds again for added or retried issues).
  const open = isReleaseActive(release) || ready;
  const ownerName = release.owner?.username ?? 'its owner';
  const isOwner = !!release.owner && release.owner.username === me.username;
  const ownerOrAdmin = isOwner || me.isAdmin;
  // What this user may do (the server checks the same rules; see docs/ARCHITECTURE.md §6 "Releases"). A released
  // release is read-only for everyone.
  const may = {
    start: status === 'planning',
    edit: !released && (planned || ownerOrAdmin),
    delete: status === 'planning' || (status === 'cancelled' && ownerOrAdmin),
    pause: status === 'building' && ownerOrAdmin,
    resume: status === 'paused' && isOwner,
    cancel: open && ownerOrAdmin,
    reorder: planned || (open && isOwner),
    add: planned || (open && isOwner),
    remove: (i: ReleaseIssue) =>
      !released && (planned || (ownerOrAdmin && (status === 'cancelled' || i.state === 'waiting' || i.state === 'held' || i.state === 'skipped'))),
    retry: (i: ReleaseIssue) => open && isOwner && (i.state === 'held' || i.state === 'skipped'),
  };
  const mayNothing = started && !released && !ownerOrAdmin;

  const move = (index: number, delta: -1 | 1) => {
    const next = [...numbers];
    [next[index], next[index + delta]] = [next[index + delta], next[index]];
    void change(() => api.reorderRelease(release.id, next));
  };
  /** In a started release only waiting issues move, and only past another waiting one. */
  const canMove = (index: number, delta: -1 | 1) => {
    const other = release.issues[index + delta];
    if (!other) return false;
    return planned || (release.issues[index].state === 'waiting' && other.state === 'waiting');
  };
  const remove = (n: number) => void change(() => api.assignIssues(repo, [n], null));
  /** The stored external pull request of a pull item (docs/ARCHITECTURE.md §6 "External pull requests"). */
  const pullOf = (n: number) => release.pulls?.find((p) => p.repo === release.repo && p.number === n);
  const pullUrl = (n: number) => pullOf(n)?.url ?? (project.data ? `${project.data.htmlUrl}/pull/${n}` : undefined);
  const hasPullItems = release.issues.some((i) => i.pull);
  /** "Review" on an external pull request: an ordinary review run with the caller's credentials (#197). */
  const startReview = async (p: ReleasePull) => {
    setBusy(true);
    setErr(null);
    try {
      await api.startReviewRun(repo, p.number);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const addPull = (n: number) => void change(() => api.assignIssues(repo, [], release.id, [n]));
  const add = async (e: FormEvent) => {
    e.preventDefault();
    const n = Number(toAdd);
    if (!n) return;
    if (await change(() => api.assignIssues(repo, [n], release.id))) setToAdd('');
  };
  const doDelete = async () => {
    setBusy(true);
    setErr(null);
    deletedByMe.current = true;
    try {
      await api.deleteRelease(release.id);
    } catch (e) {
      if (!(e instanceof ApiError && e.status === 404)) {
        deletedByMe.current = false;
        if (e instanceof ApiError && STALE_SCHEDULE.has(e.code)) releaseQ.reload();
        setErr((e as Error).message);
        setBusy(false);
        setConfirmDelete(false);
        return;
      }
    }
    markReleaseDeleted(release.id);
    nav(`/p/${repo}`);
  };
  const doCancel = async () => {
    await change(() => api.cancelRelease(release.id));
    setConfirmCancel(false);
  };
  const doCheck = async () => {
    setChecking(true);
    await change(() => api.checkRelease(release.id));
    setChecking(false);
  };
  const doRelease = async (despiteChecks: boolean) => {
    await change(() => api.approveRelease(release.id, despiteChecks, release.approvalKey));
    setConfirmRelease(false);
  };
  /**
   * Withdraws a pending approval; the status line announces it. Focus stays in the section: the section moves it to
   * "Approve and release" (or "Check again" when that is disabled) after React has rendered the withdrawn state.
   */
  const doWithdraw = async () => {
    if (await change(() => api.withdrawReleaseApproval(release.id))) setRefocusApprove(true);
  };
  const doSync = async () => {
    await change(() => api.syncRelease(release.id));
    setConfirmSync(false);
  };
  const setMode = (mode: ReleaseMode) => void change(() => api.setReleaseMode(release.id, mode));

  const n = release.issues.length;
  const scheduled = status === 'scheduled';
  const mayChangeSchedule = scheduled && ownerOrAdmin;
  const cancelSchedule = () => void change(() => api.cancelReleaseSchedule(release.id));
  const failure = status === 'planning' ? release.startFailure : null;
  const count = (state: ReleaseIssue['state']) => release.issues.filter((i) => i.state === state).length;
  const merged = count('merged');
  const held = count('held');
  const skipped = count('skipped');
  const running = release.issues.find((i) => i.state === 'running');
  // A released release's branch is deleted on GitHub: shown as text, not linked.
  // A multi-repository release's branches are also deleted when it is cancelled.
  const multi = release.repositories.length > 0;
  const branchGone = status === 'released' || (multi && status === 'cancelled');
  const branchUrl = project.data && release.branch && !branchGone ? `${project.data.htmlUrl}/tree/${release.branch}` : undefined;
  const statusLine = releaseStatusLine(release, running, held, now);
  // Waiting for the network (docs/ARCHITECTURE.md §6 "Transient failures"): the issue that could not start, or the
  // running issue whose run waits.
  const blocked = networkBlockedIssue(release);
  const waitingRun = status === 'building' && running?.waiting && running.runId ? running.runId : null;
  /** "Retry now" / "Give up" on the running issue's waiting run, through the run's endpoints. */
  const runAction = async (kind: 'retry' | 'give-up') => {
    if (!waitingRun) return;
    setBusy(true);
    if (kind === 'retry') setRetryingRun(true);
    setErr(null);
    try {
      await (kind === 'retry' ? api.retryRunNow(waitingRun) : api.giveUpRun(waitingRun));
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
      setRetryingRun(false);
      setConfirmGiveUp(null);
    }
  };
  const giveUpRelease = async () => {
    await change(() => api.giveUpReleaseNetwork(release.id));
    setConfirmGiveUp(null);
  };

  return (
    <div className="page releasepage">
      <header className="run-head release-head">
        <Breadcrumbs items={releaseCrumbs(repo, release.name)} />
        <div className="rh-title">
          <h1>{release.name}</h1>
          <ReleaseStatusPill status={status} />
        </div>
        <div className="rh-actions">
          {may.start && (
            <button
              type="button"
              className="btn btn--primary"
              onClick={() => setConfirmStart(true)}
              disabled={busy || n === 0}
              aria-describedby={n === 0 ? 'release-start-hint' : undefined}
            >
              ▶ Start release
            </button>
          )}
          {may.start && n === 0 && (
            <span id="release-start-hint" className="muted small">Add an issue first</span>
          )}
          {may.pause && (
            <button type="button" className="btn" onClick={() => void change(() => api.pauseRelease(release.id))} disabled={busy}>
              Pause
            </button>
          )}
          {may.resume && (
            <button type="button" className="btn btn--primary" onClick={() => void change(() => api.resumeRelease(release.id))} disabled={busy}>
              {blocked ? 'Retry now' : 'Resume'}
            </button>
          )}
          {blocked && ownerOrAdmin && (
            <button type="button" className="btn btn--ghost btn--danger" onClick={() => setConfirmGiveUp('release')} disabled={busy} aria-haspopup="dialog">
              Give up on #{blocked.number}…
            </button>
          )}
          {waitingRun && ownerOrAdmin && (
            <>
              <button type="button" className="btn btn--primary" onClick={() => void runAction('retry')} disabled={busy}>
                {retryingRun ? 'Retrying…' : 'Retry now'}
              </button>
              <button type="button" className="btn btn--ghost btn--danger" onClick={() => setConfirmGiveUp('run')} disabled={busy} aria-haspopup="dialog">
                Give up…
              </button>
            </>
          )}
          {may.cancel && (
            <button type="button" className="btn btn--ghost btn--danger" onClick={() => setConfirmCancel(true)} disabled={busy}>
              Cancel release
            </button>
          )}
          {release.status === 'planning' && (
            <button type="button" className="btn btn--ghost" onClick={() => setScheduling(true)} disabled={busy}>
              Schedule start…
            </button>
          )}
          {mayChangeSchedule && (
            <>
              <button type="button" className="btn btn--ghost" onClick={() => setScheduling(true)} disabled={busy}>
                Change time
              </button>
              <button type="button" className="btn btn--ghost" onClick={cancelSchedule} disabled={busy}>
                Cancel schedule
              </button>
            </>
          )}
          {may.edit && status !== 'cancelled' && (
            <button type="button" className="btn btn--ghost" onClick={() => setEditing(true)} disabled={busy}>
              Edit
            </button>
          )}
          {(may.delete || scheduled) && (
            <button
              type="button"
              className="btn btn--ghost btn--danger"
              onClick={() => setConfirmDelete(true)}
              disabled={busy || scheduled}
              aria-describedby={scheduled ? 'release-delete-hint' : undefined}
            >
              Delete
            </button>
          )}
        </div>
        <div className="release-about">
          {release.description && <p className="release-desc">{release.description}</p>}
          <p className="muted small">
            created by {release.createdBy.username} · {timeAgo(release.createdAt)}
          </p>
          {started && (
            <>
              <p className="muted small">
                started by {ownerName} · {timeAgo(release.startedAt)}
              </p>
              <p className="release-facts small">
                {release.branch && (
                  <span className="mono">
                    {branchUrl ? (
                      <a href={branchUrl} target="_blank" rel="noreferrer">{release.branch}</a>
                    ) : (
                      release.branch
                    )}
                  </span>
                )}
                <span className="release-progress">
                  {merged} of {n} merged
                  {held > 0 && ` · ${held} held`}
                  {skipped > 0 && ` · ${skipped} skipped`}
                </span>
              </p>
            </>
          )}
          {scheduled && release.scheduledAt ? (
            <>
              <p className="release-schedule">
                Scheduled to start <LocalTime iso={release.scheduledAt} /> by {ownerName}.
              </p>
              {release.waitingFor && (
                <p className="release-waiting" role="status">
                  Its time has come. Waiting for release{' '}
                  <Link to={`/p/${repo}/releases/${release.waitingFor.id}`}>{release.waitingFor.name}</Link> to finish building.
                </p>
              )}
              {!mayChangeSchedule && <p className="muted small">Only {ownerName} or an admin can change the schedule.</p>}
              <p id="release-delete-hint" className="muted small">Cancel the scheduled start to delete this release.</p>
            </>
          ) : (
            status === 'planning' && <p className="muted small">This release is a plan. Nothing is built until it is started.</p>
          )}
          {!released && status !== 'cancelled' && alsoBuilding.data && <AlsoBuilding repo={repo} building={alsoBuilding.data} />}
          {!released && status !== 'cancelled' && (
            <ReleaseModeField release={release} isOwner={isOwner} isAdmin={me.isAdmin} busy={busy} onChange={setMode} />
          )}
          {released && <ReleasedFacts release={release} repo={repo} />}
          {mayNothing && <p className="muted small">Only {ownerName}, who started this release, and admins can change it.</p>}
        </div>
      </header>

      {started && <ReleaseTotalsCard loaded={totals} />}

      {statusLine && (
        <p className={`release-status release-status--${status}`} role="status">
          {statusLine}
        </p>
      )}
      {/* The notice is shown once: the page's own error is left out when it says the same. */}
      {err && !((ready || released) && err === release.notice) && (
        <>
          <p className="form-error" role="alert">{err}</p>
          <ReleaseTokenHelp text={err} />
        </>
      )}
      {(ready || released) && release.notice && (
        <>
          <p className="form-error release-notice" role="alert">
            {release.notice}
          </p>
          <ReleaseTokenHelp text={release.notice} />
        </>
      )}

      {released && <ReleaseTagProblem release={release} isOwner={isOwner} onUpdated={(r) => noteReleases([r])} />}

      {multi && started && !ready && <ReleaseReposSection release={release} />}

      {ready && !release.approval && headReviewLine(release.headReview) && (
        <ProtectedFiles line={`${headReviewLine(release.headReview)} Look at the release pull request before you approve it.`} paths={release.headReview?.protectedPaths ?? []} count={release.headReview?.protectedCount} />
      )}
      {ready && (
        <ReleasePullSection
          release={release}
          isOwner={isOwner}
          maySync={ownerOrAdmin}
          ownerName={ownerName}
          busy={busy}
          checking={checking}
          onCheck={() => void doCheck()}
          onApprove={() => setConfirmRelease(true)}
          onWithdraw={() => void doWithdraw()}
          refocusApprove={refocusApprove}
          onRefocused={() => setRefocusApprove(false)}
          onSync={() => setConfirmSync(true)}
        />
      )}

      {started && (release.history?.length ?? 0) > 0 && <ApprovalHistory release={release} />}

      {failure && (
        <Notice tone="error" title="The scheduled start did not happen">
          <p>{failure.reason}</p>
          <p className="muted small">
            Scheduled by {failure.owner.username} · tried <LocalTime iso={failure.at} />
          </p>
        </Notice>
      )}

      <section className="release-issues" aria-labelledby="release-issues-h">
        <div className="section-head">
          <h2 id="release-issues-h">
            {hasPullItems ? 'Issues and pull requests' : 'Issues'} <span className="muted">· {n} in build order</span>
          </h2>
        </div>
        {n === 0 ? (
          <p className="muted">
            No issues in this release yet.{may.add ? ' Add open issues here or from the issues panel.' : ''}
          </p>
        ) : (
          <ol className="release-order">
            {release.issues.map((i, idx) => {
              const movable = may.reorder && (planned || i.state === 'waiting');
              if (i.pull) {
                const p = pullOf(i.number);
                const draftWait = started && i.state === 'waiting' && !!p?.draft;
                return (
                  <li key={i.number} className={`ro-item ro-item--pull ro-item--${started ? i.state : 'planned'}`}>
                    <span className="ro-pos mono" aria-hidden>{idx + 1}</span>
                    <span className="tag tag--plain ro-pr-tag">PR</span>
                    <span className="ro-main">
                      <a href={pullUrl(i.number)} target="_blank" rel="noreferrer" className="ro-title">
                        <span className="issue-num">#{i.number}</span> {i.title}
                      </a>
                      {p && <span className="small muted">by @{p.author}</span>}
                      {started && (i.state === 'held' || i.state === 'skipped' || i.state === 'waiting' || i.state === 'merged') && i.note && (
                        <span className="ro-note small"><Inline text={i.note} /></span>
                      )}
                    </span>
                    {started &&
                      (draftWait ? (
                        <span className="pill pill--idle issue-state issue-state--waiting">
                          <span className="pill-dot" aria-hidden />
                          waiting: draft
                        </span>
                      ) : (
                        <IssueStateBadge state={i.state} />
                      ))}
                    {i.runId && (
                      <Link to={`/p/${repo}/runs/${i.runId}`} className="ro-run small" aria-label={`review run of PR #${i.number}`}>
                        review run
                      </Link>
                    )}
                    <span className="ro-actions">
                      {may.retry(i) && (
                        <button
                          type="button"
                          className="btn btn--ghost btn--sm"
                          aria-label={`Review PR #${i.number} again`}
                          title="Start a new review run of the pull request's current commit in its turn"
                          disabled={busy}
                          onClick={() => void change(() => api.retryReleaseIssue(release.id, i.number))}
                        >
                          Review again
                        </button>
                      )}
                      {movable && (
                        <>
                          <button type="button" className="btn btn--ghost btn--sm" aria-label={`Move PR #${i.number} up`} title="Move up" disabled={busy || !canMove(idx, -1)} onClick={() => move(idx, -1)}>
                            ↑
                          </button>
                          <button type="button" className="btn btn--ghost btn--sm" aria-label={`Move PR #${i.number} down`} title="Move down" disabled={busy || !canMove(idx, 1)} onClick={() => move(idx, 1)}>
                            ↓
                          </button>
                        </>
                      )}
                      {may.remove(i) && (
                        <button type="button" className="btn btn--ghost btn--sm btn--danger" aria-label={`Remove PR #${i.number} from release order`} title="Remove from release order" disabled={busy} onClick={() => remove(i.number)}>
                          Remove
                        </button>
                      )}
                    </span>
                  </li>
                );
              }
              return (
                <li key={i.number} className={`ro-item ro-item--${started ? i.state : 'planned'}`}>
                  <span className="ro-pos mono" aria-hidden>{idx + 1}</span>
                  <KindBadge kind={i.kind} />
                  <span className="ro-main">
                    <a href={issueUrl(i.number)} target="_blank" rel="noreferrer" className="ro-title">
                      <span className="issue-num">#{i.number}</span> {i.title}
                    </a>
                    {started && (i.state === 'held' || i.state === 'skipped' || i.state === 'waiting') && i.note && (
                      <span className="ro-note small"><Inline text={i.note} /></span>
                    )}
                    {started && i.state === 'held' && i.openBlockers != null && (
                      <span className={`ro-note ro-blockers small ${i.openBlockers > 0 ? 'ro-blockers--open' : ''}`}>
                        {i.openBlockers === 0 ? 'all blockers resolved' : `${i.openBlockers} open blocker${i.openBlockers === 1 ? '' : 's'}`}
                      </span>
                    )}
                    {started && i.state === 'waiting' && i.retryMode && (
                      <span className="ro-note small">
                        {i.retryMode === 'update'
                          ? 'Updates its run with the release branch and merges it'
                          : i.retryMode === 'step'
                            ? 'Retries the failed step of its run'
                            : 'Continues from the commits of its run'}{' '}
                        when its turn comes.
                      </span>
                    )}
                    {started && i.updateSummary && <span className="ro-note ro-update small muted">{i.updateSummary}</span>}
                    {started && <IssueTotalsFigure totals={issueTotals.get(i.number)} maxUsd={costiest} />}
                  </span>
                  {i.targetDir && (
                    <span className="tag tag--plain issue-member" title={`Member ${i.targetDir}${i.targetRepo ? ` · ${i.targetRepo}` : ''}`}>
                      {i.targetDir}
                    </span>
                  )}
                  {started && <IssueStateBadge state={i.state} />}
                  {i.runId && (
                    <Link to={`/p/${repo}/runs/${i.runId}`} className="ro-run small" aria-label={`run of #${i.number}`}>
                      run
                    </Link>
                  )}
                  {i.runId && (i.screenshots ?? 0) > 0 && (
                    <Link to={`/p/${repo}/runs/${i.runId}#screenshots`} className="ro-run small" aria-label={`screenshots of #${i.number}`}>
                      screenshots
                    </Link>
                  )}
                  {started && issueWaitNote(i, now) && <span className="ro-note ro-wait small">{issueWaitNote(i, now)}</span>}
                  {i.prUrl && (
                    <a href={i.prUrl} target="_blank" rel="noreferrer" className="ro-run small" aria-label={i.targetRepo ? `pull request ${i.targetRepo} #${i.prNumber} of #${i.number}` : `pull request #${i.prNumber} of #${i.number}`}>
                      {i.targetRepo ? `${i.targetRepo} #${i.prNumber}` : `PR #${i.prNumber}`}
                    </a>
                  )}
                  <span className="ro-actions">
                    {may.retry(i) && i.state === 'held' && i.updateAvailable && (
                      <button
                        type="button"
                        className="btn btn--primary btn--sm"
                        aria-label={`Update and merge #${i.number}`}
                        title={`Merge ${release.branch ?? 'the release branch'} into its branch, let the builder resolve the conflict, review again and merge`}
                        disabled={busy}
                        onClick={() => void change(() => api.retryReleaseIssue(release.id, i.number, 'update'))}
                      >
                        Update and merge
                      </button>
                    )}
                    {may.retry(i) && (
                      <button type="button" className="btn btn--ghost btn--sm" aria-label={`Retry #${i.number}`} title="Build it again: retry the failed step, continue from the commits, or start over" disabled={busy} onClick={() => setRetryIssue(i.number)}>
                        Retry
                      </button>
                    )}
                    {movable && (
                      <>
                        <button type="button" className="btn btn--ghost btn--sm" aria-label={`Move #${i.number} up`} title="Move up" disabled={busy || !canMove(idx, -1)} onClick={() => move(idx, -1)}>
                          ↑
                        </button>
                        <button type="button" className="btn btn--ghost btn--sm" aria-label={`Move #${i.number} down`} title="Move down" disabled={busy || !canMove(idx, 1)} onClick={() => move(idx, 1)}>
                          ↓
                        </button>
                      </>
                    )}
                    {may.remove(i) && (
                      <button type="button" className="btn btn--ghost btn--sm btn--danger" aria-label={`Remove #${i.number} from release`} title="Remove from release" disabled={busy} onClick={() => remove(i.number)}>
                        Remove
                      </button>
                    )}
                  </span>
                </li>
              );
            })}
          </ol>
        )}

        {may.add && (
          <form className="release-add" onSubmit={(e) => void add(e)}>
            <label htmlFor="release-add-pick" className="field-label">Add an open issue</label>
            <div className="release-add-row">
              <select id="release-add-pick" value={toAdd} onChange={(e) => setToAdd(e.target.value)} disabled={busy || candidates.length === 0}>
                {candidates.length === 0 ? (
                  <option value="">{openIssues.loading && !openIssues.data ? 'Loading issues…' : 'No open issues to add'}</option>
                ) : (
                  <>
                    <option value="" disabled>Choose an issue…</option>
                    {candidates.map((i) => {
                      const other = releaseOf.get(i.number);
                      return (
                        <option key={i.number} value={i.number}>
                          #{i.number} {i.title}{other && other.id !== release.id ? ` (in ${other.name})` : ''}
                        </option>
                      );
                    })}
                  </>
                )}
              </select>
              <button className="btn" disabled={busy || !toAdd}>Add</button>
            </div>
            {openIssues.error && <p className="form-error">{openIssues.error.message}</p>}
          </form>
        )}
      </section>

      {started && (!(released || status === 'cancelled') || (release.pulls?.length ?? 0) > 0) && (
        <ExternalPullsSection
          release={release}
          busy={busy}
          mayAdd={may.add && open}
          onReview={(p) => void startReview(p)}
          onAdd={addPull}
        />
      )}

      <EditReleaseDialog release={release} open={editing} onClose={() => setEditing(false)} onSaved={(r) => noteReleases([r])} />
      <ScheduleDialog
        release={release}
        open={scheduling}
        onClose={() => setScheduling(false)}
        onSaved={(r) => noteReleases([r])}
        onStale={() => releaseQ.reload()}
      />
      <StartReleaseDialog
        release={release}
        defaultBranch={project.data?.defaultBranch}
        open={confirmStart}
        onClose={() => setConfirmStart(false)}
        onStarted={(r) => noteReleases([r])}
      />
      <ApproveReleaseDialog
        release={release}
        open={confirmRelease}
        busy={busy}
        onClose={() => setConfirmRelease(false)}
        onConfirm={(despiteChecks) => void doRelease(despiteChecks)}
      />
      <SyncReleaseDialog release={release} open={confirmSync} busy={busy} onClose={() => setConfirmSync(false)} onConfirm={() => void doSync()} />
      <RetryDialog
        open={retryIssue !== null}
        title={`Retry #${retryIssue ?? ''}?`}
        load={() => api.releaseIssueRetryOptions(release.id, retryIssue ?? 0)}
        onClose={() => setRetryIssue(null)}
        onRetry={async (mode) => {
          if (retryIssue === null) return;
          noteReleases([await api.retryReleaseIssue(release.id, retryIssue, mode)]);
        }}
      />

      <GiveUpDialog
        open={confirmGiveUp === 'release' && blocked !== null}
        text={`Issue #${blocked?.number ?? ''} is held and the release goes on with the next issue. You can retry it later.`}
        busy={busy}
        onClose={() => setConfirmGiveUp(null)}
        onConfirm={() => void giveUpRelease()}
      />
      <GiveUpDialog
        open={confirmGiveUp === 'run' && waitingRun !== null}
        text={GIVE_UP_RUN_TEXT}
        busy={busy}
        onClose={() => setConfirmGiveUp(null)}
        onConfirm={() => void runAction('give-up')}
      />

      <Dialog open={confirmCancel} onClose={() => setConfirmCancel(false)} title="Cancel release?">
        <div className="form">
          <p>
            {multi ? (
              <>
                Cancel release “{release.name}”? {ready ? 'Agern will not merge it.' : 'The running issue is stopped and no more are built.'} The branch{' '}
                <code>{release.branch ?? `release/${release.name}`}</code> is deleted in every repository of the release.
              </>
            ) : ready ? (
              <>
                Cancel release “{release.name}”? Agern will not merge it.{release.prNumber ? ` Pull request #${release.prNumber} and the` : ' The'} branch{' '}
                <code>{release.branch ?? `release/${release.name}`}</code> stay on GitHub as they are.
              </>
            ) : (
              <>
                Cancel release “{release.name}”? The running issue is stopped and no more are built. What is already merged stays on{' '}
                <code>{release.branch ?? `release/${release.name}`}</code>.
              </>
            )}
          </p>
          <div className="dialog-actions">
            <button type="button" className="btn btn--ghost" onClick={() => setConfirmCancel(false)} data-autofocus>
              {ready ? 'Keep it' : 'Keep building'}
            </button>
            <button type="button" className="btn btn--danger" onClick={() => void doCancel()} disabled={busy}>
              {busy ? 'Cancelling…' : 'Cancel release'}
            </button>
          </div>
        </div>
      </Dialog>
      <Dialog open={confirmDelete} onClose={() => setConfirmDelete(false)} title="Delete release?">
        <div className="form">
          <p>
            {status === 'planning' ? (
              <>Delete release “{release.name}”? This only removes the plan. Its {n} issue{n === 1 ? '' : 's'} stay open and unassigned.</>
            ) : multi ? (
              <>
                Delete release “{release.name}”? Its {n} issue{n === 1 ? '' : 's'} stay open and unassigned; the branch{' '}
                <code>{release.branch ?? `release/${release.name}`}</code> is deleted in every repository of the release.
              </>
            ) : (
              <>
                Delete release “{release.name}”? Its {n} issue{n === 1 ? '' : 's'} stay open and unassigned; the branch{' '}
                <code>{release.branch ?? `release/${release.name}`}</code> stays on GitHub.
              </>
            )}
          </p>
          <div className="dialog-actions">
            <button type="button" className="btn btn--ghost" onClick={() => setConfirmDelete(false)} autoFocus>
              Cancel
            </button>
            <button type="button" className="btn btn--danger" onClick={() => void doDelete()} disabled={busy}>
              {busy ? 'Deleting…' : 'Delete release'}
            </button>
          </div>
        </div>
      </Dialog>
    </div>
  );
}

/** "at 14:05" today, else with the date. */
/**
 * "Also building in this project": the other building or paused releases of the project with the slots in use, and a
 * warning for each that names the same files (docs/ARCHITECTURE.md §6 "Building slots"). Nothing when there are none.
 * Names and paths are untrusted text and are rendered as text only.
 */
function AlsoBuilding({ repo, building }: { repo: string; building: ReleaseBuilding }) {
  if (building.others.length === 0) return null;
  return (
    <section className="release-also" aria-labelledby="release-also-head">
      <h2 id="release-also-head" className="release-also-head">
        Also building in this project <span className="release-also-slots">{slotsLine(building)}</span>
      </h2>
      <ul className="release-also-list">
        {building.others.map((o) => (
          <li key={o.id}>
            <Link to={`/p/${repo}/releases/${o.id}`}>{o.name}</Link>
            <ReleaseStatusPill status={o.status} />
            <span className="muted small">
              {[o.owner && `started by ${o.owner}`, o.held && HELD_NOTE].filter(Boolean).join(' · ')}
            </span>
          </li>
        ))}
      </ul>
      {building.others
        .filter((o) => o.files.length > 0)
        .map((o) => {
          const f = overlapFiles(o.files);
          return (
            <Notice key={o.id} tone="warn" title={overlapTitle(o.name)}>
              <p>
                {f.lead}
                {f.shown.map((path, i) => (
                  <span key={path}>
                    {i > 0 && ', '}
                    <code>{path}</code>
                  </span>
                ))}
                {f.more && ` ${f.more}`}
              </p>
              <p>{OVERLAP_HINT}</p>
            </Notice>
          );
        })}
    </section>
  );
}

function clockTime(isoTs: string): string {
  const d = new Date(isoTs);
  const time = d.toLocaleTimeString('en-GB', { hour: '2-digit', minute: '2-digit' });
  if (d.toDateString() === new Date().toDateString()) return `at ${time}`;
  return `on ${d.toLocaleDateString('en-GB', { day: 'numeric', month: 'short' })} at ${time}`;
}

/** Ends a note with a full stop unless it already ends a sentence. */
const sentence = (text: string) => (/[.!?]$/.test(text.trim()) ? text.trim() : `${text.trim()}.`);

/** What a started release is doing, as one plain sentence (null while planning). */
function releaseStatusLine(release: Release, running: ReleaseIssue | undefined, held: number, now: number): string | null {
  const branch = release.branch ?? `release/${release.name}`;
  switch (release.status) {
    case 'planning':
    case 'scheduled':
      return null;
    case 'building': {
      const waiting = running ? runningWaitLine(running, now) : null;
      if (waiting) return waiting;
      if (running) return running.pull ? `Reviewing PR #${running.number} ${running.title}.` : `Building #${running.number} ${running.title}.`;
      const next = release.issues.find((i) => i.state === 'waiting');
      // A pull item that waits at its turn (a draft, or a review run outside the release) says why.
      if (next?.pull && next.note) return `PR #${next.number}: ${next.note}`;
      if (next) return next.pull ? `Starting PR #${next.number} ${next.title}.` : `Starting #${next.number} ${next.title}.`;
      return `Nothing left to build.${held > 0 ? ` ${held} held issue${held === 1 ? ' needs' : 's need'} attention.` : ''}`;
    }
    case 'paused': {
      const p = release.pause;
      const note = sentence(p?.note ?? 'Paused');
      if (p?.reason === 'usage_limit') return `${note}${p.resumeAt ? ` Resumes automatically ${clockTime(p.resumeAt)}.` : ''}`;
      if (p?.reason === 'credentials') return note;
      if (p?.reason === 'upgrade') {
        return `${note}${p.resumeAt ? ` It continues without the upgrade ${clockTime(p.resumeAt)} if the upgrade has not started by then.` : ''}`;
      }
      if (p?.reason === 'network') return releaseNetworkLine(release, now);
      return `${note}${running ? ` #${running.number} is finishing; no further issue starts.` : ''}`;
    }
    case 'cancelled':
      if (release.repositories.length > 0) return `Cancelled ${timeAgo(release.endedAt)}. ${branch} was deleted in every repository of the release.`;
      return `Cancelled ${timeAgo(release.endedAt)}. What was merged stays on ${branch}.`;
    default:
      // `ready` and `released` have their own sections.
      return null;
  }
}

const shortSha = (sha: string) => sha.slice(0, 7);

/** How a release is (or was) merged into the default branch, in words. */
function methodWords(release: Release, target: string, past: boolean): string {
  switch (release.mergeMethod) {
    case 'rebase':
      return past
        ? `Rebased onto ${target}, one commit per issue`
        : `Approval merges it by rebasing: one commit per issue on ${target}. If GitHub cannot rebase it, a merge commit is used where the repository allows one.`;
    case 'merge':
      return past
        ? `Merged into ${target} with a merge commit, one commit per issue`
        : `Approval merges it with a merge commit: one commit per issue on ${target}, plus the merge commit.`;
    default:
      return past ? `Merged into ${target}` : '';
  }
}

/** The status line of a `ready` release: why it can or cannot be released now. */
function readyLine(release: Release, target: string) {
  const readiness = releaseReadiness(release);
  const branch = release.branch ?? `release/${release.name}`;
  if (readiness === 'incomplete') {
    const held = release.issues.filter((i) => i.state === 'held');
    return `Incomplete: ${held.length} issue${held.length === 1 ? ' is' : 's are'} held (${held.map((i) => `#${i.number}`).join(', ')}). Approve or retry their runs, or move them out, before releasing.`;
  }
  if (readiness === 'empty') return 'Nothing was merged into the release branch, so there is nothing to release.';
  if (release.repositories.length > 0) return reposReadyLine(release);
  if (release.mergeState === 'conflict')
    return (
      <>
        <code>{branch}</code> no longer merges cleanly into {target}. Agern will not merge it. Bring it up to date, or resolve the conflicts on the
        release branch and check again.
      </>
    );
  if (release.mergeMethod === 'unavailable')
    return 'This repository only allows squash merges. Allow rebase merging or merge commits in its GitHub settings to release.';
  if (release.mergeState === 'clean') return `Merges cleanly into ${target}.`;
  return 'Mergeability has not been confirmed yet.';
}

/** Whether a repository of a multi-repository release has (or gets) a release pull request. */
function touched(r: ReleaseRepo, all: ReleaseRepo[]): boolean {
  if (r.issues.length > 0 || r.state !== 'none') return true;
  // The workspace repository moves the pointers of touched submodule members.
  return r.directory === null && all.some((m) => m.submodule && m.issues.length > 0);
}

/** The pull requests approval still has to merge, in merge order. */
function pendingRepos(release: Release): ReleaseRepo[] {
  return release.repositories.filter((r) => r.state !== 'merged' && touched(r, release.repositories));
}

const repoBlocked = (r: ReleaseRepo) => r.mergeState === 'conflict' || r.mergeMethod === 'unavailable';

/** The readiness of a complete multi-repository release: all clean, or the first repository that is not. */
function reposReadyLine(release: Release) {
  const pending = pendingRepos(release);
  if (pending.length === 0) return 'All pull requests of this release are merged.';
  const first = pending.find((r) => r.state === 'none' || r.mergeState !== 'clean' || r.mergeMethod === 'unavailable');
  if (!first) return `All ${pending.length} pull request${pending.length === 1 ? '' : 's'} merge${pending.length === 1 ? 's' : ''} cleanly.`;
  const base = first.baseBranch ?? 'its default branch';
  if (first.mergeState === 'conflict')
    return (
      <>
        <code>{first.branch}</code> of {first.repo} no longer merges cleanly into {base}. Agern will not merge the release. Resolve the conflicts on
        the release branch, then check again.
      </>
    );
  if (first.mergeMethod === 'unavailable')
    return `${first.repo} only allows squash merges. Allow rebase merging or merge commits in its GitHub settings to release.`;
  if (first.state === 'none') return `The pull request of ${first.repo} has not been opened yet.`;
  return `Mergeability of the pull request of ${first.repo} has not been confirmed yet.`;
}

/** The checks of several pull requests as one: the worst state among them. */
function worstChecks(repos: ReleaseRepo[]): { checks: ReleaseChecks; repo: string } | null {
  const order: ReleaseChecks['state'][] = ['failed', 'unknown', 'pending', 'awaiting', 'passed', 'none'];
  for (const state of order) {
    const r = repos.find((x) => x.checks?.state === state);
    if (r?.checks) return { checks: r.checks, repo: r.repo };
  }
  return null;
}

const REPO_STATE_LABEL: Record<ReleaseRepo['state'], string> = { none: 'not opened yet', open: 'open', merged: 'merged' };
const REPO_STATE_TONE: Record<ReleaseRepo['state'], string> = { none: 'idle', open: 'active', merged: 'pass' };

/** How an open release pull request stands against its base branch, in words. */
function repoMergeWords(r: ReleaseRepo): string | null {
  if (r.state !== 'open') return null;
  if (r.mergeMethod === 'unavailable') return 'only squash merges allowed';
  if (r.mergeState === 'conflict') return `conflicts with ${r.baseBranch ?? 'its default branch'}`;
  if (r.mergeState === 'clean') return 'merges cleanly';
  return 'mergeability not confirmed yet';
}

/** The release pull requests of a multi-repository release, one per repository, in merge order. */
function ReleaseRepoList({ release }: { release: Release }) {
  return (
    <ul className="release-repos">
      {release.repositories.map((r) => {
        const words = repoMergeWords(r);
        const isTouched = touched(r, release.repositories);
        return (
          <li key={r.repo} className={`release-repo release-repo--${r.state}`}>
            <p className="release-repo-line">
              <strong className="mono release-repo-name">{r.repo}</strong>
              <span className="tag tag--plain issue-member" title={r.directory ? `Member directory ${r.directory}` : 'The workspace repository'}>
                {r.directory ?? 'workspace repository'}
              </span>
              <span className={`pill pill--${REPO_STATE_TONE[r.state]}`}>
                <span className="pill-dot" aria-hidden />
                {REPO_STATE_LABEL[r.state]}
              </span>
            </p>
            <p className="release-repo-line small">
              {r.prNumber !== null && r.prUrl && (
                <a href={r.prUrl} target="_blank" rel="noreferrer" className="mono" aria-label={`release pull request #${r.prNumber} of ${r.repo}`}>
                  #{r.prNumber}
                </a>
              )}
              <span className="mono muted">
                {r.branch} → {r.baseBranch ?? 'the default branch'}
              </span>
              {words && <span>{words}</span>}
              {r.state === 'merged' && r.mergeCommit && (
                <span>
                  merged at <code title={r.mergeCommit}>{r.mergeCommit.slice(0, 12)}</code>
                </span>
              )}
              {r.issues.length > 0 && <span className="muted">{r.issues.map((n) => `#${n}`).join(', ')}</span>}
              {!isTouched && <span className="muted">Nothing to release in this repository.</span>}
            </p>
            {!r.accessible && <p className="release-repo-line small muted">You cannot read this repository</p>}
            {r.checks && <ChecksLine checks={r.checks} base={r.baseBranch} />}
          </li>
        );
      })}
    </ul>
  );
}

/** A started multi-repository release outside `ready`: the release pull requests of its repositories. */
/**
 * The pull requests against the release branch that Agern did not open (docs/ARCHITECTURE.md §6 "External pull
 * requests"): open ones with "Review" and "Add to release order", then the merged and closed ones, collapsed. Titles,
 * authors, heads and check details come from GitHub and are rendered as text only.
 */
function ExternalPullsSection({
  release,
  busy,
  mayAdd,
  onReview,
  onAdd,
}: {
  release: Release;
  busy: boolean;
  /** The viewer may put items into this release's order now (its owner, while it is building, paused or ready). */
  mayAdd: boolean;
  onReview: (p: ReleasePull) => void;
  onAdd: (n: number) => void;
}) {
  const pulls = release.pulls ?? [];
  const open = pulls.filter((p) => p.state === 'open');
  const done = pulls.filter((p) => p.state !== 'open');
  const branch = release.branch ?? `release/${release.name}`;
  const finished = release.status === 'released' || release.status === 'cancelled';
  const warning = release.status === 'ready' ? unorderedWarning(release) : null;
  const title = (p: ReleasePull) => (
    <>
      <span className="issue-num">{pullRef(release, p)}</span> {p.title}
    </>
  );
  return (
    <section className="release-pulls" aria-labelledby="release-pulls-h">
      <div className="section-head">
        <h2 id="release-pulls-h">Pull requests from outside Agern</h2>
      </div>
      {warning && <p className="release-warning">{warning}</p>}
      {open.length === 0 && !finished && (
        <p className="muted">
          No open pull requests from outside Agern target <span className="mono">{branch}</span>.
        </p>
      )}
      {open.length > 0 && (
        <ul className="release-order release-pull-list">
          {open.map((p) => {
            const key = `${p.repo}#${p.number}`;
            const reasonId = `pull-blocked-${p.repo}-${p.number}`;
            const head = pullHead(p);
            const mayAddThis = mayAdd && !p.ordered && p.repo === release.repo && !p.fork;
            return (
              <li key={key} className="ro-item ro-item--pull">
                <span className="ro-main">
                  {p.url ? (
                    <a href={p.url} target="_blank" rel="noreferrer" className="ro-title">
                      {title(p)}
                    </a>
                  ) : (
                    <span className="ro-title">{title(p)}</span>
                  )}
                  <span className="rp-facts small">
                    <span className="muted">by @{p.author}</span>
                    {head && <span className="mono rp-head">{head}</span>}
                    {p.fork && <span className="tag">fork</span>}
                    {p.repo !== release.repo && <span className="tag tag--plain">{p.repo}</span>}
                    {p.draft && <span className="tag">draft</span>}
                    {p.ordered && <span className="tag tag--plain">in release order</span>}
                    <span className={`rp-checks rp-checks--${p.checks?.state ?? 'unknown'}`}>{pullChecksLabel(p.checks)}</span>
                  </span>
                  {showChecksDetail(p.checks) && <span className="ro-note small">{p.checks?.detail}</span>}
                  {p.reviewBlocked && (
                    <span id={reasonId} className="ro-note small">
                      {p.reviewBlocked}
                    </span>
                  )}
                </span>
                {p.review && (
                  <Link to={`/p/${release.repo}/runs/${p.review.runId}`} className="ro-run small rp-review" aria-label={`latest review run of PR ${pullRef(release, p)}`}>
                    <RunStatusPill status={p.review.status} />
                  </Link>
                )}
                <span className="ro-actions">
                  <button
                    type="button"
                    className="btn btn--sm"
                    aria-label={`Review PR ${pullRef(release, p)}`}
                    aria-describedby={p.reviewBlocked ? reasonId : undefined}
                    disabled={busy || !!p.reviewBlocked}
                    onClick={() => onReview(p)}
                  >
                    Review
                  </button>
                  {mayAddThis && (
                    <button type="button" className="btn btn--ghost btn--sm" aria-label={`Add PR #${p.number} to release order`} disabled={busy} onClick={() => onAdd(p.number)}>
                      Add to release order
                    </button>
                  )}
                </span>
              </li>
            );
          })}
        </ul>
      )}
      {done.length > 0 && (
        <details className="release-pulls-done">
          <summary>Merged and closed · {done.length}</summary>
          <ul className="release-order release-pull-list">
            {done.map((p) => (
              <li key={`${p.repo}#${p.number}`} className={`ro-item ro-item--pull ro-item--${p.state === 'merged' ? 'merged' : 'skipped'}`}>
                <span className="ro-main">
                  {p.url ? (
                    <a href={p.url} target="_blank" rel="noreferrer" className="ro-title">
                      {title(p)}
                    </a>
                  ) : (
                    <span className="ro-title">{title(p)}</span>
                  )}
                  <span className="small muted">by @{p.author}</span>
                </span>
                <span className={`pill pill--${p.state === 'merged' ? 'pass' : 'idle'}`}>
                  <span className="pill-dot" aria-hidden />
                  {p.state}
                </span>
                {p.review && (
                  <Link to={`/p/${release.repo}/runs/${p.review.runId}`} className="ro-run small" aria-label={`latest review run of PR ${pullRef(release, p)}`}>
                    review run
                  </Link>
                )}
              </li>
            ))}
          </ul>
        </details>
      )}
    </section>
  );
}

function ReleaseReposSection({ release }: { release: Release }) {
  return (
    <section className="release-pr" aria-labelledby="release-repos-h">
      <div className="section-head">
        <h2 id="release-repos-h">Pull requests</h2>
      </div>
      <ReleaseRepoList release={release} />
    </section>
  );
}

/** `ready`: the release pull request, whether it can be merged, and (owner only) "Check again" / "Approve and release". */
function ReleasePullSection({
  release,
  isOwner,
  maySync,
  ownerName,
  busy,
  checking,
  onCheck,
  onApprove,
  onWithdraw,
  onSync,
  refocusApprove,
  onRefocused,
}: {
  release: Release;
  isOwner: boolean;
  /** The viewer is the release owner or an admin: may bring it up to date. */
  maySync: boolean;
  ownerName: string;
  busy: boolean;
  checking: boolean;
  onCheck: () => void;
  onApprove: () => void;
  onWithdraw: () => void;
  onSync: () => void;
  /** The user's own withdrawal succeeded: move focus once the withdrawn state has rendered and the buttons are settled. */
  refocusApprove: boolean;
  /** Called once focus has been moved (or there was nothing in the section to move it to). */
  onRefocused: () => void;
}) {
  const approveRef = useRef<HTMLButtonElement>(null);
  const checkRef = useRef<HTMLButtonElement>(null);
  const target = release.targetBranch ?? 'the default branch';
  const readiness = releaseReadiness(release);
  const multi = release.repositories.length > 0;
  const pending = multi ? pendingRepos(release) : [];
  const blocked = multi
    ? readiness !== 'complete' || pending.some(repoBlocked)
    : readiness !== 'complete' || release.mergeState === 'conflict' || release.mergeMethod === 'unavailable';
  const syncRunning = release.sync?.state === 'running';
  const approvable =
    (multi ? !blocked && pending.length > 0 && pending.every((r) => r.state === 'open') : !blocked && release.prNumber !== null) && !syncRunning;
  // Each repository merges with its own method; the list says how each one stands.
  const method = approvable && !multi ? methodWords(release, target, false) : '';
  const checks = multi ? (worstChecks(pending)?.checks ?? null) : release.checks;
  const auto = release.mode === 'automatic' && approvable && !release.approval ? automaticLine(checks) : null;
  // The status line (docs/ARCHITECTURE.md §10 "Releases"): the lines that come first (incomplete, empty, conflict, no
  // usable merge method), then the gate. Green only when nothing would block a merge.
  const gate = release.gate ?? null;
  const clean = multi ? pending.length > 0 && pending.every((r) => r.state === 'open' && r.mergeState === 'clean') : release.mergeState === 'clean';
  const gateLine = blocked ? null : gateStatusLine(gate, release.approval, { checksState: checks?.state ?? null, clean, target, pulls: multi ? pending.length : 1 });
  const tone: StatusTone = blocked ? 'blocked' : (gateLine?.tone ?? 'waiting');
  const line = gateLine?.text ?? readyLine(release, target);
  // GitHub's rules on the target enforce the blocker: no approval can go over it.
  const rulesBlock = gate?.state === 'blocked' && gate.byRules;
  const approved = !!release.approval;
  const approveDisabled = busy || !approvable || rulesBlock;
  // Runs after React's commit, so the buttons exist with their final `disabled` state whatever order the answer, the
  // live feed and frame callbacks arrive in (issue #164). Without the owner's buttons the request is just dropped.
  useEffect(() => {
    if (!refocusApprove || busy || approved) return;
    const approve = approveRef.current;
    (approve && !approve.disabled ? approve : checkRef.current)?.focus();
    onRefocused();
  }, [refocusApprove, busy, approved, approveDisabled, onRefocused]);
  return (
    <section className="release-pr" aria-labelledby="release-pr-h">
      <div className="section-head">
        <h2 id="release-pr-h">{multi ? 'Pull requests' : 'Release pull request'}</h2>
      </div>
      {multi ? (
        <ReleaseRepoList release={release} />
      ) : (
        <p className="release-pr-link">
          {release.prNumber !== null && release.prUrl ? (
            <>
              <a href={release.prUrl} target="_blank" rel="noreferrer" className="mono">
                #{release.prNumber}
              </a>
              <span className="mono small muted">
                {release.branch ?? `release/${release.name}`} → {target}
              </span>
            </>
          ) : (
            <span className="muted">No pull request yet.</span>
          )}
        </p>
      )}
      <p id="release-ready-status" className={`release-status release-status--${tone}`} role="status">
        {line}
      </p>
      {!multi && <SyncPart release={release} target={target} mayStart={maySync} ownerName={ownerName} busy={busy} onSync={onSync} />}
      {!multi && release.checks && <ChecksLine checks={release.checks} base={target} />}
      {method && <p className="muted small">{method}</p>}
      {auto && <p className="muted small release-auto">{auto}</p>}
      {isOwner ? (
        <div className="release-pr-actions">
          <button ref={checkRef} type="button" className="btn" onClick={onCheck} disabled={busy}>
            {checking ? 'Checking…' : 'Check again'}
          </button>
          {/* Merge policy `github` (ARCHITECTURE §6 "Merge policy"): Agern never merges; the server refuses too. */}
          {release.mergePolicy === 'github' ? (
            <span className="muted small">This project merges on GitHub: review and merge the release pull request there.</span>
          ) : approved ? (
            <>
              <button type="button" className="btn" onClick={onWithdraw} disabled={busy} aria-describedby="release-ready-status">
                Withdraw approval
              </button>
              {!gate?.byRules && (
                <button type="button" className="btn btn--ghost" onClick={onApprove} disabled={busy || !approvable} aria-haspopup="dialog">
                  Release now…
                </button>
              )}
            </>
          ) : (
            <button
              ref={approveRef}
              id="release-approve"
              type="button"
              className="btn btn--primary"
              onClick={onApprove}
              disabled={approveDisabled}
              aria-describedby="release-ready-status"
            >
              Approve and release
            </button>
          )}
        </div>
      ) : release.mergePolicy === 'github' ? (
        <p className="muted small">This project merges on GitHub: review and merge the release pull request there.</p>
      ) : (
        <p className="muted small">Only {ownerName} can approve this release.</p>
      )}
    </section>
  );
}

/**
 * Bringing a single-repository `ready` release up to date (docs/ARCHITECTURE.md §10 "Releases"): how far its branch
 * is behind, the state of its latest sync run and, for the owner or an admin, the "Bring up to date" button.
 */
function SyncPart({
  release,
  target,
  mayStart,
  ownerName,
  busy,
  onSync,
}: {
  release: Release;
  target: string;
  mayStart: boolean;
  ownerName: string;
  busy: boolean;
  onSync: () => void;
}) {
  const branch = release.branch ?? `release/${release.name}`;
  const sync = release.sync ?? null;
  const behind = release.behindBy ?? 0;
  const runLink = sync && (
    <Link to={`/p/${release.repo}/runs/${sync.runId}`} className="release-sync-link">
      Open the run
    </Link>
  );
  const offer = !!release.syncNeeded && sync?.state !== 'running';
  return (
    <>
      {release.mergeState !== 'conflict' && behind > 0 && (
        <p className="muted small">
          <code>{branch}</code> is {behind} commit{behind === 1 ? '' : 's'} behind {target}.
        </p>
      )}
      {sync?.state === 'running' && (
        <p className="release-sync release-sync--running small" role="status">
          Bringing {branch} up to date with {target} (started by {sync.by.username}). {runLink}
        </p>
      )}
      {sync?.state === 'failed' && (
        <div className="release-sync release-sync--failed form-error small" role="alert">
          Could not bring it up to date. {sync.error && <Inline text={sync.error} />} {runLink}
        </div>
      )}
      {sync?.state === 'unreviewed' && (
        <div className="release-sync release-sync--unreviewed form-error small" role="alert">
          {target} was merged into {branch} (commit <code>{(sync.pushedSha ?? '').slice(0, 7)}</code>), but the review of the merge did not pass or
          did not finish. {sync.error && <Inline text={sync.error} />} Look at the run before releasing. {runLink}
        </div>
      )}
      {sync?.state === 'done' && (
        <p className="muted small release-sync release-sync--done">
          Brought up to date with {target} {timeAgo(sync.endedAt ?? sync.startedAt)} by {sync.by.username}. {runLink}
        </p>
      )}
      {offer &&
        (mayStart ? (
          <div className="release-sync-actions">
            <button type="button" className="btn" onClick={onSync} disabled={busy} aria-haspopup="dialog">
              Bring up to date
            </button>
          </div>
        ) : (
          <p className="muted small">Only {ownerName} or an admin can bring it up to date.</p>
        ))}
    </>
  );
}

/** Confirms "Bring up to date": what the agent run does, and with whose credentials. */
function SyncReleaseDialog({
  release,
  open,
  busy,
  onClose,
  onConfirm,
}: {
  release: Release;
  open: boolean;
  busy: boolean;
  onClose: () => void;
  onConfirm: () => void;
}) {
  const target = release.targetBranch ?? 'the default branch';
  const branch = release.branch ?? `release/${release.name}`;
  return (
    <Dialog open={open} onClose={onClose} title={`Bring ${branch} up to date?`}>
      <div className="form">
        <p>
          An agent run merges {target} into {branch} with a merge commit (no rebase, no force-push), resolves the conflicts, renumbers this release’s
          own database migrations above {target}’s, runs the project’s checks and pushes {branch}. Reviewers then look at the conflict resolution.
          Nothing is merged into {target}. It runs with your Claude credential and GitHub token.
        </p>
        {release.mergeMethod === 'rebase' && <p>Afterwards the release is merged with a merge commit instead of by rebasing.</p>}
        <div className="dialog-actions">
          <button type="button" className="btn btn--ghost" onClick={onClose} disabled={busy} data-autofocus>
            Cancel
          </button>
          <button type="button" className="btn btn--primary" onClick={onConfirm} disabled={busy}>
            {busy ? 'Starting…' : 'Bring up to date'}
          </button>
        </div>
      </div>
    </Dialog>
  );
}

const MODE_LABEL: Record<ReleaseMode, string> = { manual: 'Manual approval', automatic: 'Automatic' };

/**
 * The release mode, and (for whoever may change it) a select. Planned: anyone; scheduled or started: automatic is the
 * owner's alone (it merges with the owner's token), manual also an admin's (it only stops something).
 */
function ReleaseModeField({
  release,
  isOwner,
  isAdmin,
  busy,
  onChange,
}: {
  release: Release;
  isOwner: boolean;
  isAdmin: boolean;
  busy: boolean;
  onChange: (mode: ReleaseMode) => void;
}) {
  const planning = release.status === 'planning';
  // A project whose merge policy requires a human refuses automatic releases (the server does too).
  const humanRequired = (release.mergePolicy ?? 'automatic') !== 'automatic';
  const mayAutomatic = (planning || isOwner) && !humanRequired;
  const mayManual = planning || isOwner || isAdmin;
  const mayChange = release.mode === 'automatic' ? mayManual : mayAutomatic;
  const who = release.owner ? release.owner.username : 'whoever starts it';
  const hint =
    release.mode === 'automatic'
      ? `Once everything is built, merges cleanly and all checks on the release pull request have passed, Agern merges it with ${who}'s GitHub token. Held issues, conflicts and failed checks stop it.`
      : `It waits as “ready to release” until ${who} approves it.`;
  return (
    <div className="release-mode">
      {mayChange ? (
        <label className="release-mode-pick small">
          Release mode
          <select value={release.mode} onChange={(e) => onChange(e.target.value as ReleaseMode)} disabled={busy} aria-describedby="release-mode-hint">
            <option value="manual">{MODE_LABEL.manual}</option>
            <option value="automatic" disabled={!mayAutomatic}>
              {MODE_LABEL.automatic}
            </option>
          </select>
        </label>
      ) : (
        <span className="small">
          Release mode: <strong>{MODE_LABEL[release.mode]}</strong>
        </span>
      )}
      <span id="release-mode-hint" className="muted small">
        {hint}
        {humanRequired && release.mode !== 'automatic' && ' This project requires a human approval.'}
      </span>
    </div>
  );
}

const CHECKS_LABEL: Record<ReleaseChecks['state'], string> = {
  unknown: 'checks unknown',
  awaiting: 'waiting for checks to appear',
  none: 'no checks',
  pending: 'checks pending',
  passed: 'checks passed',
  failed: 'checks failed',
};
const CHECKS_TONE: Record<ReleaseChecks['state'], string> = {
  unknown: 'idle',
  awaiting: 'active',
  none: 'idle',
  pending: 'active',
  passed: 'pass',
  failed: 'fail',
};

/**
 * The checks on the release pull request's head commit (GitHub Actions and other status checks), with the ones that
 * have not passed listed below (a check the rules on [base] require is marked so).
 */
function ChecksLine({ checks, base }: { checks: ReleaseChecks; base: string | null }) {
  const detail = checks.state === 'none' ? 'This pull request has no checks; that counts as green.' : checks.detail;
  const items = checks.items ?? [];
  return (
    <div className="release-checks-block">
      <p className={`release-checks release-checks--${checks.state}`}>
        <span className={`pill pill--${CHECKS_TONE[checks.state]}`}>
          <span className="pill-dot" aria-hidden />
          {CHECKS_LABEL[checks.state]}
        </span>
        {(checks.total ?? 0) > 0 && (
          <span className="muted small">
            {checks.passed ?? 0} of {checks.total} passed
          </span>
        )}
        {items.length === 0 && detail && <span className="muted small">{detail}</span>}
      </p>
      <CheckList items={items} base={base} />
      {(checks.ruleBlockers ?? []).length > 0 && (
        <ul className="checks-list">
          {(checks.ruleBlockers ?? []).map((b, i) => (
            <li key={i}>{b}</li>
          ))}
        </ul>
      )}
    </div>
  );
}

const HISTORY_KIND: Record<NonNullable<Release['history']>[number]['kind'], string> = {
  approved: 'Approved',
  approval_withdrawn: 'Approval withdrawn',
  checks_failed: 'Checks failed',
  merge_refused: 'Merge refused',
  released: 'Released',
  tagged: 'Tagged',
  tag_problem: 'Tag problem',
  github_release: 'GitHub release',
};

/** The approval history of a release (approvals, withdrawals, failed checks, refused merges), newest first. */
function ApprovalHistory({ release }: { release: Release }) {
  return (
    <section className="release-pr" aria-labelledby="release-history-h">
      <div className="section-head">
        <h2 id="release-history-h">Approval history</h2>
      </div>
      <ul className="release-history">
        {(release.history ?? []).map((e, i) => (
          <li key={i}>
            <LocalTime iso={e.at} />
            <span>
              <strong>{HISTORY_KIND[e.kind] ?? e.kind}:</strong> {e.text}
            </span>
            <span className="release-history-actor">{e.actor ?? 'Agern'}</span>
          </li>
        ))}
      </ul>
    </section>
  );
}

/** What an automatic, approvable release is waiting for (failed or unreadable checks also show as the notice). */
function automaticLine(checks: ReleaseChecks | null): string {
  switch (checks?.state) {
    case 'failed':
      return 'Set to release automatically, but a check failed: Agern will not merge it until the checks pass.';
    case 'none':
    case 'passed':
      return 'Set to release automatically: Agern is merging it.';
    case 'awaiting':
      return 'Set to release automatically: Agern waits for checks to appear before merging it.';
    default:
      return 'Set to release automatically: Agern merges it once all checks have passed.';
  }
}

/** `released`: who released it and when, the pull request and the commit. */
function ReleasedFacts({ release, repo }: { release: Release; repo: string }) {
  const target = release.targetBranch ?? 'the default branch';
  return (
    <div className="release-released">
      <p>
        {!release.releasedBy
          ? `Merged on GitHub ${timeAgo(release.releasedAt)}`
          : release.releasedAutomatically
            ? `Released automatically ${timeAgo(release.releasedAt)} for ${release.releasedBy.username}`
            : `Released ${timeAgo(release.releasedAt)} by ${release.releasedBy.username}`}
        {release.prNumber !== null && (
          <>
            {' '}· pull request{' '}
            {release.prUrl ? (
              <a href={release.prUrl} target="_blank" rel="noreferrer" className="mono">
                #{release.prNumber}
              </a>
            ) : (
              <span className="mono">#{release.prNumber}</span>
            )}
          </>
        )}
      </p>
      <p className="muted small">
        {methodWords(release, target, true)}
        {release.mergeCommit && (
          <>
            {' '}· {target} at <code title={release.mergeCommit}>{shortSha(release.mergeCommit)}</code>
          </>
        )}
        . Its issues were closed and the branch {release.branch ?? `release/${release.name}`} was deleted
        {release.repositories.length > 0 ? ' in every repository of the release' : ''}. <Link to={`/p/${repo}`}>Back to {repo}</Link>
      </p>
      <ReleaseTagLine release={release} />
    </div>
  );
}

/** `released`: the tag of the merge commit and the GitHub release (ARCHITECTURE §6 "Tag and GitHub release"); problems show apart. */
function ReleaseTagLine({ release }: { release: Release }) {
  const tag = release.tag;
  if (!tag) return null;
  if (tag.state === 'pending') return <p className="muted small">Tagging <code>{tag.name}</code>…</p>;
  if (tag.state !== 'created' && tag.state !== 'existed') return null;
  const gr = release.githubRelease;
  return (
    <p className="small release-tag-line">
      Tagged{' '}
      {tag.url ? (
        <a href={tag.url} target="_blank" rel="noreferrer" className="mono">
          {tag.name}
        </a>
      ) : (
        <span className="mono">{tag.name}</span>
      )}
      {gr?.mode === 'agern' && (gr.state === 'created' || gr.state === 'existed') && gr.url && (
        <>
          {' '}·{' '}
          <a href={gr.url} target="_blank" rel="noreferrer">
            GitHub release
          </a>
        </>
      )}
      {gr?.mode === 'workflow' && <> · the GitHub release is left to the repository’s workflow</>}
    </p>
  );
}

/**
 * A released release's tag that is at another commit or could not be created, or a GitHub release that failed: an
 * alert, with "Try again" for the owner (`POST /api/releases/{id}/tag`). Agern never moves or deletes a tag.
 */
function ReleaseTagProblem({ release, isOwner, onUpdated }: { release: Release; isOwner: boolean; onUpdated: (r: Release) => void }) {
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const tag = release.tag;
  if (!tag) return null;
  const gr = release.githubRelease;
  let text: ReactNode = null;
  if (tag.state === 'conflict') {
    text = (
      <>
        The tag <code>{tag.name}</code> already exists on another commit (<code>{tag.sha ? tag.sha.slice(0, 12) : 'unknown'}</code>), not on the merge
        commit (<code>{release.mergeCommit ? release.mergeCommit.slice(0, 12) : 'unknown'}</code>). Agern did not move it. Delete or move the tag on
        GitHub, then try again; or leave it as it is.
      </>
    );
  } else if (tag.state === 'failed') {
    text = (
      <>
        The tag <code>{tag.name}</code> could not be created: {tag.detail ?? 'unknown error'}
      </>
    );
  } else if ((tag.state === 'created' || tag.state === 'existed') && gr?.mode === 'agern' && gr.state === 'failed') {
    text = (
      <>
        The GitHub release for <code>{tag.name}</code> could not be created: {gr.detail ?? 'unknown error'}
      </>
    );
  }
  if (!text) return null;
  const retry = async () => {
    setBusy(true);
    setErr(null);
    try {
      onUpdated(await api.retryReleaseTag(release.id));
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <div className="form-error release-notice release-tag-problem" role="alert">
        <p>{text}</p>
        {isOwner && (
          <button type="button" className="btn btn--ghost btn--sm" onClick={() => void retry()} disabled={busy}>
            {busy ? 'Trying…' : 'Try again'}
          </button>
        )}
      </div>
      {err && (
        <p className="form-error" role="alert">
          {err}
        </p>
      )}
    </>
  );
}

/**
 * Confirms the release (docs/ARCHITECTURE.md §10 "Releases"); refusals show on the page (the dialog closes either way).
 * While checks are still running, "Approve" records the approval and Agern releases it once they pass; "Release now
 * without waiting" (only where no GitHub rule requires them) sends `despiteChecks`. Failed or unreadable checks no rule
 * requires can be released anyway the same way.
 */
function ApproveReleaseDialog({
  release,
  open,
  busy,
  onClose,
  onConfirm,
}: {
  release: Release;
  open: boolean;
  busy: boolean;
  onClose: () => void;
  onConfirm: (despiteChecks: boolean) => void;
}) {
  const target = release.targetBranch ?? 'the default branch';
  const branch = release.branch ?? `release/${release.name}`;
  const n = release.issues.filter((i) => i.state === 'merged').length;
  const issues = `${n} issue${n === 1 ? '' : 's'}`;
  const how =
    release.mergeMethod === 'merge'
      ? `with a merge commit: ${issues}, one commit each, plus the merge commit`
      : `by rebasing (or with a merge commit if GitHub cannot rebase it): ${issues}, one commit each`;
  const multi = release.repositories.length > 0;
  const pending = multi ? pendingRepos(release) : [];
  const gate = release.gate ?? null;
  const worst = multi ? worstChecks(pending) : release.checks ? { checks: release.checks, repo: '' } : null;
  const checks = worst?.checks;
  const which = multi && worst ? `the pull request of ${worst.repo}` : 'this pull request';
  const waiting = gate?.state === 'waiting';
  // Blocked by checks no rule requires: the owner may release anyway (blocked by the rules, the button is disabled).
  const overriding = gate?.state === 'blocked' && !gate.byRules;
  const approved = !!release.approval;
  const names = pendingNames(multi ? pending.map((r) => r.checks) : [release.checks]);
  const warning = overriding
    ? checks?.state === 'unknown'
      ? `The checks on ${which} could not be read. Approving merges it without them.`
      : `Checks failed on ${which} (${checks?.detail ?? 'a check failed'}). Approving merges it anyway.`
    : null;
  return (
    <Dialog open={open} onClose={onClose} title={`Release ${release.name}?`}>
      <div className="form">
        {multi ? (
          <>
            <p>This merges these pull requests, in this order:</p>
            <ol className="release-approve-order">
              {pending.map((r) => (
                <li key={r.repo}>
                  <span className="mono">
                    {r.repo}
                    {r.prNumber !== null ? ` #${r.prNumber}` : ''}
                  </span>{' '}
                  <span className="muted small">
                    ({r.branch} → {r.baseBranch ?? 'the default branch'})
                  </span>
                </li>
              ))}
            </ol>
            <p>
              Member pull requests are merged first; then the submodule pointers are moved and the workspace pull request is merged. The issues are
              closed and the branch release/{release.name} is deleted in every repository of the release. This cannot be undone.
            </p>
          </>
        ) : (
          <p>
            This merges pull request #{release.prNumber} into {target} {how}. The issues are closed and the branch release/{release.name} is deleted. This
            cannot be undone.
          </p>
        )}
        {release.plannedTag && (
          <p>
            The merge commit is tagged <code>{release.plannedTag}</code>.
          </p>
        )}
        {waiting && (
          <p className="release-warning">
            {approved
              ? `You approved it already; Agern releases it as soon as the checks pass (${gate.passed} of ${gate.total} passed${names ? `: ${names} still running` : ''}).`
              : `Some checks have not finished yet (${gate.passed} of ${gate.total} passed)${names ? `: ${names}` : ''}. Agern releases it as soon as they pass; you do not need to come back. A new commit on ${branch} withdraws the approval.`}
            {gate.byRules && ` They are required by the repository's rules on ${target}, so it cannot be merged before they pass.`}
          </p>
        )}
        {warning && <p className="release-warning">{warning}</p>}
        {unorderedWarning(release) && <p className="release-warning">{unorderedWarning(release)}</p>}
        <div className="dialog-actions">
          <button type="button" className="btn btn--ghost" onClick={onClose} disabled={busy} data-autofocus>
            Cancel
          </button>
          {waiting && !gate.byRules && (
            <button type="button" className={approved ? 'btn btn--primary' : 'btn'} onClick={() => onConfirm(true)} disabled={busy}>
              Release now without waiting
            </button>
          )}
          {waiting && !approved && (
            <button type="button" className="btn btn--primary" onClick={() => onConfirm(false)} disabled={busy}>
              {busy ? 'Approving…' : 'Approve'}
            </button>
          )}
          {!waiting && (
            <button type="button" className="btn btn--primary" onClick={() => onConfirm(overriding)} disabled={busy}>
              {busy ? 'Releasing…' : overriding ? 'Release anyway' : 'Approve and release'}
            </button>
          )}
        </div>
      </div>
    </Dialog>
  );
}

/** Confirms starting a release; server refusals show inside the dialog. */
function StartReleaseDialog({
  release,
  defaultBranch,
  open,
  onClose,
  onStarted,
}: {
  release: Release;
  defaultBranch: string | undefined;
  open: boolean;
  onClose: () => void;
  onStarted: (r: Release) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  useEffect(() => {
    if (open) setErr(null);
  }, [open]);
  const start = async () => {
    setBusy(true);
    setErr(null);
    try {
      onStarted(await api.startRelease(release.id));
      onClose();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const n = release.issues.length;
  return (
    <Dialog open={open} onClose={onClose} title="Start release?">
      <div className="form">
        <p>
          Agern creates the branch <code>release/{release.name}</code> from <code>{defaultBranch ?? 'the default branch'}</code> and builds its {n} issue
          {n === 1 ? '' : 's'} one at a time with your Claude and GitHub credentials. Approved issues are merged into the release branch and stay open.
        </p>
        <p>
          {release.mode === 'automatic'
            ? 'It is set to release automatically: once everything is built, merges cleanly and all checks have passed, Agern merges it into the default branch with your GitHub token, without asking you.'
            : 'When everything is built, it waits for your approval before anything reaches the default branch.'}
        </p>
        {err && (
          <p className="form-error" role="alert">
            {err}
          </p>
        )}
        <div className="dialog-actions">
          <button type="button" className="btn btn--ghost" onClick={onClose} data-autofocus>
            Cancel
          </button>
          <button type="button" className="btn btn--primary" onClick={() => void start()} disabled={busy}>
            {busy ? 'Starting…' : 'Start release'}
          </button>
        </div>
      </div>
    </Dialog>
  );
}

function EditReleaseDialog({ release, open, onClose, onSaved }: { release: Release; open: boolean; onClose: () => void; onSaved: (r: Release) => void }) {
  const [name, setName] = useState(release.name);
  const [description, setDescription] = useState(release.description);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  // Start from the current values each time the dialog opens.
  useEffect(() => {
    if (!open) return;
    setName(release.name);
    setDescription(release.description);
    setErr(null);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);
  const locked = release.status !== 'planning' && release.status !== 'scheduled';
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    try {
      onSaved(await api.updateRelease(release.id, { name: locked ? release.name : name.trim(), description }));
      onClose();
    } catch (e2) {
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog open={open} onClose={onClose} title="Edit release">
      <form className="form" onSubmit={submit}>
        <div className="field">
          <label htmlFor="ern">Name</label>
          <input id="ern" className="mono" value={locked ? release.name : name} onChange={(e) => setName(e.target.value)} required maxLength={50} autoFocus={!locked} disabled={locked} aria-describedby="ern-hint" />
          <p id="ern-hint" className="muted small">
            {locked ? (
              'The name is fixed once the release is started'
            ) : (
              <>
                Letters, digits, <code>.</code>, <code>_</code>, <code>-</code>; becomes the branch <code>release/&lt;name&gt;</code>
              </>
            )}
          </p>
        </div>
        <div className="field">
          <label htmlFor="erd">
            Description <span className="muted">(optional)</span>
          </label>
          <textarea id="erd" rows={4} autoFocus={locked} value={description} onChange={(e) => setDescription(e.target.value)} maxLength={2000} />
        </div>
        {err && (
          <p className="form-error" role="alert">
            {err}
          </p>
        )}
        <div className="dialog-actions">
          <button type="button" className="btn btn--ghost" onClick={onClose}>
            Cancel
          </button>
          <button className="btn btn--primary" disabled={busy || (!locked && !name.trim())}>
            {busy ? 'Saving…' : 'Save'}
          </button>
        </div>
      </form>
    </Dialog>
  );
}

/** Today 22:00 local time if that is still ahead, otherwise tomorrow 22:00. */
function defaultStart(now = new Date()): Date {
  const d = new Date(now);
  d.setHours(22, 0, 0, 0);
  if (d.getTime() <= now.getTime()) d.setDate(d.getDate() + 1);
  return d;
}

/** Sets the start of a release in preparation, or changes the time of a scheduled one. */
function ScheduleDialog({
  release,
  open,
  onClose,
  onSaved,
  onStale,
}: {
  release: Release;
  open: boolean;
  onClose: () => void;
  onSaved: (r: Release) => void;
  onStale: () => void;
}) {
  const changing = release.status === 'scheduled';
  const [value, setValue] = useState('');
  const [min, setMin] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  // Start from the current schedule (or the default) each time the dialog opens.
  useEffect(() => {
    if (!open) return;
    const now = new Date();
    setMin(toDateTimeLocal(now));
    setValue(toDateTimeLocal(changing && release.scheduledAt ? new Date(release.scheduledAt) : defaultStart(now)));
    setErr(null);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    const at = new Date(value);
    if (Number.isNaN(at.getTime())) {
      setErr('Enter a date and time.');
      return;
    }
    setBusy(true);
    setErr(null);
    try {
      onSaved(await api.scheduleRelease(release.id, at.toISOString()));
      onClose();
    } catch (e2) {
      if (e2 instanceof ApiError && STALE_SCHEDULE.has(e2.code)) onStale();
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog open={open} onClose={onClose} title={changing ? 'Change scheduled start' : `Schedule release ${release.name}`}>
      <form className="form" onSubmit={submit}>
        <div className="field">
          <label htmlFor="rs-at">Start at</label>
          <input
            id="rs-at"
            type="datetime-local"
            required
            min={min}
            value={value}
            onChange={(e) => setValue(e.target.value)}
            autoFocus
            aria-describedby="rs-at-hint"
          />
          <p id="rs-at-hint" className="muted small">
            Your local time ({zone}). The release is built with your Claude and GitHub credentials. If another release of this
            project is still building at that time, this one waits for it.
            {release.mode === 'automatic' && ' It is set to release automatically: once built, clean and green, Agern merges it with your GitHub token.'}
          </p>
        </div>
        {err && (
          <p className="form-error" role="alert">
            {err}
          </p>
        )}
        <div className="dialog-actions">
          <button type="button" className="btn btn--ghost" onClick={onClose} disabled={busy}>
            Cancel
          </button>
          <button className="btn btn--primary" disabled={busy || !value}>
            {busy ? 'Saving…' : changing ? 'Save' : 'Schedule'}
          </button>
        </div>
      </form>
    </Dialog>
  );
}

/** After a notice or error that says the checks could not be read: a link to what the token needs for them. */
function ReleaseTokenHelp({ text }: { text: string }) {
  const anchor = tokenHelpAnchor({ message: text });
  if (anchor !== 'checks') return null;
  return (
    <p className="small token-help-link">
      <TokenHelpLink anchor={anchor}>Token permissions for this</TokenHelpLink>
    </p>
  );
}
