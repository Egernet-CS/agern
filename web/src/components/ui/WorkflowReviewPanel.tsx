import { useState } from 'react';
import { api, ApiError, type Run, type RunWorkflowReview } from '../../api';
import { useAsync } from '../../lib/async';
import { workflowChangeText } from '../../lib/workflowReview';
import { Dialog, ErrorBox, Loading } from './ui';
import { HiddenTextNotice, VisibleCode, VisibleText } from './VisibleText';

/**
 * The workflow files that wait before Agern pushes the run's branch (docs/ARCHITECTURE.md §6 "Workflow files"). Only the
 * owner decides, about exactly the difference shown here. Paths and the difference are untrusted text.
 */
export function WorkflowReviewPanel({ run, review, isOwner, blocked, onRun, onStale }: {
  run: Run; review: RunWorkflowReview; isOwner: boolean; blocked: string | null; onRun: (r: Run) => void; onStale: () => void;
}) {
  const diffQ = useAsync(() => api.runWorkflowDiff(run.id), [run.id, review.key]);
  const [busy, setBusy] = useState<'allow' | 'reject' | null>(null);
  const [confirmReject, setConfirmReject] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  // Only what is on the screen can be allowed.
  const diff = diffQ.data?.key === review.key ? diffQ.data.diff : null;
  const decide = async (allow: boolean) => {
    setBusy(allow ? 'allow' : 'reject');
    setErr(null);
    try {
      onRun(await api.decideRunWorkflows(run.id, review.key, allow));
    } catch (e) {
      setErr((e as Error).message);
      if (e instanceof ApiError && e.status === 409) onStale();
    } finally {
      setBusy(null);
      setConfirmReject(false);
    }
  };
  return (
    <section className="notice notice--warn workflow-review" aria-labelledby="workflow-review-h">
      <div className="notice-text">
        <h2 id="workflow-review-h">Allow these workflow files?</h2>
        <p>
          GitHub runs a commit’s workflows as soon as it is pushed, so commit <code>{review.headSha.slice(0, 12)}</code> has not been pushed. Compared
          with <code><VisibleText text={review.base} /></code>:
        </p>
        <ul className="protected-files small">
          {review.files.map((f) => (
            <li key={f.path}>
              <code><VisibleText text={f.path} /></code> — <VisibleText text={workflowChangeText(f.change, review.base)} />
            </li>
          ))}
        </ul>
        <HiddenTextNotice texts={[{ text: review.base }, ...review.files.map((f) => ({ text: f.path })), { text: diff, multiline: true }]} />
        {!review.showable ? (
          <p>The difference is too large to be shown, so it cannot be allowed here. Ask the agent for a smaller change, or reject it.</p>
        ) : diffQ.error ? (
          <ErrorBox error={diffQ.error} retry={diffQ.reload} />
        ) : diff === null ? (
          <Loading label="Loading the difference" />
        ) : (
          <VisibleCode text={diff} />
        )}
        <p className="small muted">
          Allowing covers exactly these versions of these files. It does not cover scripts and other code of the branch that the workflows run.
        </p>
        {isOwner ? (
          <div className="workflow-review-actions">
            <button className="btn btn--approve" onClick={() => void decide(true)} disabled={busy !== null || blocked !== null || diff === null}>
              {busy === 'allow' ? 'Allowing…' : 'Allow and push'}
            </button>
            <button className="btn btn--ghost btn--danger" onClick={() => setConfirmReject(true)} disabled={busy !== null || blocked !== null}>
              Reject…
            </button>
            {blocked && <span className="muted small">{blocked}</span>}
          </div>
        ) : (
          <p className="muted small">Waiting for {run.owner.username} to decide.</p>
        )}
        {err && <p className="form-error" role="alert">{err}</p>}
      </div>
      <Dialog open={confirmReject} onClose={() => setConfirmReject(false)} title="Reject these workflow files?">
        <p>The run ends as failed and nothing is pushed. You can then retry it: “Continue from the commits” tells a new builder what you rejected.</p>
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setConfirmReject(false)} data-autofocus>Keep waiting</button>
          <button className="btn btn--danger" onClick={() => void decide(false)} disabled={busy !== null}>{busy === 'reject' ? 'Rejecting…' : 'Reject'}</button>
        </div>
      </Dialog>
    </section>
  );
}
