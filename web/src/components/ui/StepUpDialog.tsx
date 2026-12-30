import { useEffect, useRef, useState } from 'react';
import { api, ApiError } from '../../api';
import { onStepUp } from '../../lib/stepUp';
import { CodeInput } from './CodeInput';
import { Dialog } from './ui';

/** Asks for the second factor when a request needs a fresh one (lib/stepUp.ts). Rendered once, above every page. */
export function StepUpDialog() {
  const [open, setOpen] = useState(false);
  const [recovery, setRecovery] = useState(false);
  const [code, setCode] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const answer = useRef<((ok: boolean) => void) | null>(null);

  useEffect(() => {
    onStepUp(
      () =>
        new Promise<boolean>((resolve) => {
          answer.current = resolve;
          setCode('');
          setErr(null);
          setRecovery(false);
          setOpen(true);
        }),
    );
    return () => onStepUp(null);
  }, []);

  const done = (ok: boolean) => {
    setOpen(false);
    answer.current?.(ok);
    answer.current = null;
  };
  const submit = async (c: string) => {
    if (busy) return;
    setBusy(true);
    setErr(null);
    try {
      await api.stepUp(c.trim());
      done(true);
    } catch (e) {
      setCode('');
      setErr(e instanceof ApiError && e.code === 'invalid_code' ? 'That code is not valid, or it was used already. Wait for the next one.' : (e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const ready = recovery ? code.trim().length >= 8 : code.length === 6;
  return (
    <Dialog open={open} onClose={() => done(false)} title="Confirm it is you" locked={busy}>
      <form className="form" onSubmit={(e) => (e.preventDefault(), ready && void submit(code))} aria-label="Confirm with your second factor">
        <p className="muted">This needs a {recovery ? 'recovery code' : 'code from your authenticator app'}. You will not be asked again for ten minutes.</p>
        {recovery ? (
          <div className="field">
            <label htmlFor="step-up-recovery">Recovery code</label>
            <input id="step-up-recovery" className="mono" autoComplete="one-time-code" placeholder="xxxx-xxxx" spellCheck={false} value={code} onChange={(e) => setCode(e.target.value)} autoFocus />
          </div>
        ) : (
          <CodeInput value={code} onChange={setCode} onComplete={(v) => void submit(v)} disabled={busy} />
        )}
        {err && <p className="form-error" role="alert">{err}</p>}
        <button type="button" className="link" onClick={() => (setCode(''), setErr(null), setRecovery(!recovery))}>
          {recovery ? 'Use authenticator code' : 'Use a recovery code'}
        </button>
        <div className="dialog-actions">
          <button type="button" className="btn btn--ghost" onClick={() => done(false)} disabled={busy}>Cancel</button>
          <button className="btn btn--primary" disabled={busy || !ready}>{busy ? 'Checking…' : 'Confirm'}</button>
        </div>
      </form>
    </Dialog>
  );
}
