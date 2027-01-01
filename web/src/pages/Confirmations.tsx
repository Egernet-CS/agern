import { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { api, type Confirmation, type ConfirmationDiff } from '../api';
import { Empty, ErrorBox, Loading, Notice } from '../components/ui/ui';
import { HiddenTextNotice, VisibleCode, VisibleText } from '../components/ui/VisibleText';
import { useAsync } from '../lib/async';
import { confirmable, confirmationSource, confirmationStatusText } from '../lib/confirmations';
import { timeAgo } from '../lib/format';
import { workflowChangeText } from '../lib/workflowReview';

/** What agents and MCP tokens asked for and only the person can do (docs/ARCHITECTURE.md §7 "Confirmations"). */
export function ConfirmationsPage() {
  const q = useAsync(() => api.confirmations(), [], { pollMs: 5_000 });
  useEffect(() => {
    document.title = 'Confirmations · Agern';
  }, []);
  const pending = (q.data ?? []).filter((c) => c.status === 'pending');
  const decided = (q.data ?? []).filter((c) => c.status !== 'pending');
  return (
    <div className="page page--narrow">
      <h1 className="page-title">Confirmations</h1>
      <p className="muted">
        Agents and MCP tokens can ask to merge, release or deploy, but only you can say yes. Check exactly what is asked for: confirming does that, once,
        and nothing else.
      </p>
      {q.error && <p className="form-error" role="alert">{q.error.message}</p>}
      {!q.data && q.loading && <Loading label="Loading requests" />}
      {q.data && pending.length === 0 && <Empty title="Nothing waits for you">Requests from your chats and tokens appear here.</Empty>}
      <ul className="confirmations">
        {pending.map((c) => (
          <Request key={c.id} c={c} onDecided={q.reload} />
        ))}
      </ul>
      {decided.length > 0 && (
        <section aria-labelledby="decided-h">
          <h2 id="decided-h">Earlier</h2>
          <ul className="confirmations">
            {decided.map((c) => (
              <li key={c.id} className="confirmation confirmation--decided">
                <p>
                  <strong><VisibleText text={c.title} /></strong> <span className="muted">· {c.repo} · {confirmationStatusText(c.status)}</span>
                </p>
                {c.result && (
                  <details>
                    <summary className="small">Outcome</summary>
                    <pre className="confirmation-code confirmation-code--result"><VisibleText text={c.result} multiline /></pre>
                  </details>
                )}
              </li>
            ))}
          </ul>
        </section>
      )}
    </div>
  );
}

function Request({ c, onDecided }: { c: Confirmation; onDecided: () => void }) {
  const [busy, setBusy] = useState<'confirm' | 'decline' | null>(null);
  const [err, setErr] = useState<string | null>(null);
  const decide = async (kind: 'confirm' | 'decline') => {
    setBusy(kind);
    setErr(null);
    try {
      await (kind === 'confirm' ? api.confirm(c.id) : api.decline(c.id));
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(null);
      onDecided();
    }
  };
  const diffQ = useAsync(async () => (c.diffKey ? api.confirmationDiff(c.id) : undefined), [c.id, c.diffKey]);
  const can = confirmable(c, diffQ.data);
  const h = `confirmation-${c.id}`;
  return (
    <li className="confirmation" aria-labelledby={h}>
      <h2 id={h}><VisibleText text={c.title} /></h2>
      <p className="muted small">
        <VisibleText text={confirmationSource(c)} /> for <Link to={`/p/${c.repo}`}>{c.repo}</Link> · {timeAgo(c.createdAt)} · expires{' '}
        {new Date(c.expiresAt).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
        {c.link && (
          <>
            {' '}· <Link to={c.link}>Open</Link>
          </>
        )}
      </p>
      <HiddenTextNotice
        texts={[{ text: c.title }, { text: c.tokenName }, ...(c.warnings ?? []).map((text) => ({ text })), ...c.details.map((d) => ({ text: d.value, multiline: d.code }))]}
      />
      {(c.warnings ?? []).map((w) => (
        <Notice key={w} tone="warn" title="Look closely">
          <p><VisibleText text={w} /></p>
        </Notice>
      ))}
      <dl className="confirmation-details">
        {c.details.map((d, i) => (
          <div key={i}>
            <dt>{d.label}</dt>
            <dd>
              {d.code ? (
                <VisibleCode text={d.value} />
              ) : d.url?.startsWith('https://') ? (
                <a href={d.url} target="_blank" rel="noreferrer"><VisibleText text={d.value} /></a>
              ) : (
                <VisibleText text={d.value} />
              )}
            </dd>
          </div>
        ))}
      </dl>
      {c.diffKey && (diffQ.data ? <Difference d={diffQ.data} /> : diffQ.error ? <ErrorBox error={diffQ.error} retry={diffQ.reload} /> : <Loading label="Loading the changes" />)}
      {can === 'never' && (
        <Notice tone="warn" title="This cannot be confirmed">
          <p>A part of what would be pushed cannot be shown here, so it cannot be confirmed either. Ask the agent to leave that out or make it smaller.</p>
        </Notice>
      )}
      {err && <p className="form-error" role="alert"><VisibleText text={err} multiline /></p>}
      <div className="confirmation-actions">
        {can !== 'never' && (
          <button type="button" className="btn btn--approve" onClick={() => void decide('confirm')} disabled={busy !== null || can === 'wait'}>
            {busy === 'confirm' ? 'Confirming…' : 'Confirm'}
          </button>
        )}
        <button type="button" className="btn btn--ghost" onClick={() => void decide('decline')} disabled={busy !== null}>
          {busy === 'decline' ? 'Declining…' : 'Decline'}
        </button>
      </div>
    </li>
  );
}

/** Every protected file with its whole change. Paths and differences are untrusted text. */
function Difference({ d }: { d: ConfirmationDiff }) {
  return (
    <section className="confirmation-diff" aria-label="Changes to protected files">
      <h3>Changes to protected files</h3>
      <p className="muted small">
        Lines with − are the current version of <code><VisibleText text={d.base} /></code> on GitHub, lines with + are what would be pushed.
      </p>
      <HiddenTextNotice texts={d.files.flatMap((f) => [{ text: f.path }, { text: f.diff, multiline: true }])} />
      {d.files.map((f) => (
        <section key={f.path}>
          <h4><code><VisibleText text={f.path} /></code></h4>
          <p className="small"><VisibleText text={[workflowChangeText(f.change, d.base), ...(f.notes ?? [])].join('. ')} /></p>
          {f.notShown ? (
            <Notice tone="warn" title="Not shown">
              <p>The change of this file is not shown: {f.notShown}.</p>
            </Notice>
          ) : (
            f.diff != null && <VisibleCode text={f.diff} />
          )}
        </section>
      ))}
    </section>
  );
}
