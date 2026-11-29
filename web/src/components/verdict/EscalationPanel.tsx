import { useId, useRef, useState } from 'react';
import { api } from '../../api';
import type { BlockerCheck, Run, RunBlocker, RunEscalation } from '../../api/types';
import { duration, timeAgo } from '../../lib/format';
import { Markdown } from '../chat/Markdown';
import { CopyButton } from '../ui/ui';
import { ListDetails } from './VerdictPanel';
import { checkSummary, failingIndex, openLine } from './model';

/** The default note of "Mark resolved" after a passing check. */
export const PASSED_NOTE = 'Commands passed in the sandbox.';
const NOTE_MAX = 2000;

type Props = {
  run: Run;
  escalation: RunEscalation;
  /** The approver's full text, behind "Show full text". */
  summary: string | null;
  /** The owner while the run needs a human: the buttons. Everyone else sees the same content read-only. */
  canAct: boolean;
  now: number;
  onRun: (r: Run) => void;
  /** "Ask the agent" about blocker [n] (1-based); null hides the button. */
  onAsk: ((n: number) => void) | null;
  /** Why "Ask the agent" cannot be used now (a follow-up review runs); null: it can. */
  askBlocked: string | null;
};

/**
 * Why a run needs a human, as a checklist (docs/ARCHITECTURE.md §6 "Escalation blockers"): the approver's headline, the
 * numbered blockers with what to do and their commands, then evidence, minor notes and the full text, collapsed. The
 * owner works through it: run a blocker's commands in the run's sandbox, mark it resolved or confirm a decision, reopen
 * it, or ask the agent about it. Agent text is Markdown or plain text, never HTML.
 */
export function EscalationPanel({ run, escalation, summary, canAct, now, onRun, onAsk, askBlocked }: Props) {
  const anyRunning = escalation.blockers.some((b) => b.check?.state === 'running');
  const sandboxBlocked =
    run.sandbox?.state === 'approved' ? null : `This run has no sandbox: ${run.sandbox?.reason ?? 'sandboxes are switched off on this server.'}`;
  return (
    <section id="escalation" className="escalation" aria-label="Why this run needs a human">
      <p className="eyebrow">Why this run needs a human</p>
      <h2 className="escalation-headline">{escalation.headline}</h2>
      {escalation.blockers.length > 0 && (
        <p className="escalation-count" role="status">{openLine(escalation)}</p>
      )}
      {escalation.blockers.length > 0 && (
        <ol className="blockers">
          {escalation.blockers.map((b, i) => (
            <BlockerItem
              key={i}
              run={run}
              n={i + 1}
              blocker={b}
              canAct={canAct}
              now={now}
              onRun={onRun}
              onAsk={onAsk}
              askBlocked={askBlocked}
              checkBlocked={sandboxBlocked ?? (anyRunning && b.check?.state !== 'running' ? 'Another blocker’s commands are running in the sandbox.' : null)}
            />
          ))}
        </ol>
      )}
      <div className="escalation-more">
        <ListDetails title="Evidence" items={escalation.evidence} />
        <ListDetails title="Minor notes" items={escalation.notes} />
        {summary && (
          <details className="verdict-more">
            <summary>Show full text</summary>
            <div className="sd-summary"><Markdown text={summary} /></div>
          </details>
        )}
      </div>
    </section>
  );
}

const STATE_LABEL: Record<RunBlocker['state'], string> = { open: 'open', resolved: 'resolved', confirmed: 'confirmed' };

function BlockerItem({
  run, n, blocker: b, canAct, now, onRun, onAsk, askBlocked, checkBlocked,
}: {
  run: Run; n: number; blocker: RunBlocker; canAct: boolean; now: number; onRun: (r: Run) => void;
  onAsk: ((n: number) => void) | null; askBlocked: string | null; checkBlocked: string | null;
}) {
  const [form, setForm] = useState(false);
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState<'set' | 'check' | 'stop' | null>(null);
  const [error, setError] = useState<string | null>(null);
  const titleRef = useRef<HTMLHeadingElement>(null);
  const uid = useId();
  const hintId = `${uid}-hint`;
  const askHintId = `${uid}-ask`;
  const noteId = `${uid}-note`;
  const running = b.check?.state === 'running';
  const open = b.state === 'open';
  // A passing check offers "Mark resolved" at once, with a default note.
  const passed = !b.decision && b.check?.state === 'passed';

  const call = async (kind: 'set' | 'check' | 'stop', fn: () => Promise<Run>, focusTitle = false) => {
    setBusy(kind);
    setError(null);
    try {
      onRun(await fn());
      if (kind === 'set') {
        setForm(false);
        setNote('');
      }
      if (focusTitle) setTimeout(() => titleRef.current?.focus(), 0);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(null);
    }
  };
  const resolve = (text: string) => call('set', () => api.setBlocker(run.id, n, 'resolved', text.trim() || undefined), true);
  const reopen = () => call('set', () => api.setBlocker(run.id, n, 'open'), true);

  return (
    <li className={`blocker blocker--${b.state}`}>
      <div className="blocker-head">
        <h3 className="blocker-title" ref={titleRef} tabIndex={-1}>{b.title}</h3>
        <span className="blocker-tags">
          {b.decision && <span className="tag tag--decision">decision</span>}
          <span className={`tag tag--${b.state}`}>{STATE_LABEL[b.state]}</span>
        </span>
      </div>
      <dl className="fparts">
        {b.why && (
          <div className="fpart"><dt>Why</dt><dd><Markdown text={b.why} /></dd></div>
        )}
        {b.resolve && (
          <div className="fpart"><dt>To resolve</dt><dd><Markdown text={b.resolve} /></dd></div>
        )}
      </dl>
      {b.commands.length > 0 && (
        <ul className="blocker-cmds" aria-label="Commands">
          {b.commands.map((c, i) => (
            <li key={i} className="blocker-cmd">
              <pre className="cmd-code"><code>{c}</code></pre>
              <CopyButton text={c} ariaLabel={`Copy command: ${c}`} />
            </li>
          ))}
        </ul>
      )}
      {b.state !== 'open' && b.by && (
        <p className="blocker-note small">
          {b.state === 'confirmed' ? 'Decision confirmed' : 'Resolved'} by {b.by}
          {b.at ? ` · ${timeAgo(b.at, now)}` : ''}
          {b.note ? ': ' : ''}
          {b.note && <span className="blocker-note-text">{b.note}</span>}
        </p>
      )}
      {b.check && <CheckResult check={b.check} />}
      {canAct && (
        <div className="blocker-actions">
          {b.commands.length > 0 && !running && (
            <button
              type="button"
              className="btn btn--sm"
              onClick={() => void call('check', () => api.startBlockerCheck(run.id, n))}
              disabled={busy !== null || checkBlocked !== null}
              title={checkBlocked ?? undefined}
              aria-describedby={checkBlocked ? hintId : undefined}
            >
              {busy === 'check' ? 'Starting…' : 'Run in sandbox'}
            </button>
          )}
          {running && (
            <button type="button" className="btn btn--sm btn--ghost btn--danger" onClick={() => void call('stop', () => api.stopBlockerCheck(run.id, n))} disabled={busy !== null}>
              {busy === 'stop' ? 'Stopping…' : 'Stop'}
            </button>
          )}
          {open && passed && !form && (
            <button type="button" className="btn btn--sm btn--approve" onClick={() => void resolve(PASSED_NOTE)} disabled={busy !== null}>
              Mark resolved
            </button>
          )}
          {open && !form && (
            <button type="button" className="btn btn--sm btn--ghost" onClick={() => setForm(true)} disabled={busy !== null}>
              {b.decision ? 'Confirm…' : passed ? 'Resolve with a note…' : 'Mark resolved…'}
            </button>
          )}
          {!open && (
            <button type="button" className="btn btn--sm btn--ghost" onClick={() => void reopen()} disabled={busy !== null}>
              {busy === 'set' ? 'Saving…' : 'Reopen'}
            </button>
          )}
          {onAsk && (
            <button
              type="button"
              className="btn btn--sm btn--ghost"
              onClick={() => onAsk(n)}
              disabled={askBlocked !== null}
              title={askBlocked ?? undefined}
              aria-describedby={askBlocked ? askHintId : undefined}
            >
              Ask the agent
            </button>
          )}
          {checkBlocked && b.commands.length > 0 && !running && <span id={hintId} className="muted small">{checkBlocked}</span>}
          {askBlocked && onAsk && <span id={askHintId} className="muted small">{askBlocked}</span>}
        </div>
      )}
      {canAct && open && form && (
        <form
          className="blocker-form"
          onSubmit={(e) => {
            e.preventDefault();
            if (b.decision && !note.trim()) return;
            void resolve(note.trim() || (passed ? PASSED_NOTE : ''));
          }}
        >
          <label htmlFor={noteId}>{b.decision ? 'Decision' : 'Note'}{b.decision ? '' : <span className="muted"> (optional)</span>}</label>
          <textarea
            id={noteId}
            value={note}
            maxLength={NOTE_MAX}
            rows={3}
            required={b.decision}
            onChange={(e) => setNote(e.target.value)}
            placeholder={b.decision ? 'What did you decide?' : 'What did you check?'}
            autoFocus
          />
          <div className="blocker-form-actions">
            <button type="submit" className="btn btn--sm btn--primary" disabled={busy !== null || (b.decision && !note.trim())}>
              {busy === 'set' ? 'Saving…' : b.decision ? 'Confirm decision' : 'Mark resolved'}
            </button>
            <button type="button" className="btn btn--sm btn--ghost" onClick={() => { setForm(false); setNote(''); }} disabled={busy !== null}>
              Cancel
            </button>
          </div>
        </form>
      )}
      {error && <p className="form-error small" role="alert">{error}</p>}
    </li>
  );
}

/** The latest "Run in sandbox" of a blocker: the overall line, then each command with its exit code and output tail. */
function CheckResult({ check }: { check: BlockerCheck }) {
  const failing = failingIndex(check);
  const tone = check.state === 'passed' ? 'pass' : check.state === 'running' ? 'running' : 'fail';
  return (
    <div className={`bcheck bcheck--${tone}`}>
      {check.state === 'running' ? (
        <p className="bcheck-line" role="status">Running in the sandbox…</p>
      ) : (
        <p className="bcheck-line">
          <strong>{checkSummary(check)}</strong>
          {check.state === 'stopped' && check.message ? <span className="muted"> · {check.message}</span> : null}
          <span className="muted"> · run by {check.by}</span>
        </p>
      )}
      {check.results.length > 0 && (
        <ul className="bcheck-results">
          {check.results.map((r, i) => (
            <li key={i}>
              <div className="bcheck-cmd">
                <code>{r.command}</code>
                <span className={r.timedOut || (r.exitCode ?? 0) !== 0 ? 'bcheck-exit bcheck-exit--bad' : 'bcheck-exit'}>
                  {r.timedOut ? 'timed out' : `exit ${r.exitCode ?? '?'}`}
                </span>
                <span className="muted small">{r.durationMs < 1000 ? `${r.durationMs} ms` : duration(r.durationMs)}</span>
              </div>
              <details className="bcheck-out" open={i === failing}>
                <summary>Output</summary>
                <pre tabIndex={0}>{(r.truncated ? '…\n' : '') + (r.output || '(no output)')}</pre>
              </details>
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
