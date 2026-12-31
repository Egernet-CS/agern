import { useEffect, useRef, useState } from 'react';
import { api, ApiError } from '../../api';
import { lastName, useAuth } from '../../lib/auth';
import { announceKnown, onAnnounced, onStepUp, putAside, reportSignedOut, type AskReason } from '../../lib/stepUp';
import { CodeInput } from './CodeInput';
import { Dialog } from './ui';

/** Makes the pages behind the dialog unusable, as a modal one would. */
const inert = (on: boolean) => document.getElementById('pages')?.toggleAttribute('inert', on);

/** Asks for the second factor when a request needs a fresh one, or comes from an unknown computer (lib/stepUp.ts). Rendered once, above every page. */
export function StepUpDialog() {
  const { me, logout } = useAuth();
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState<AskReason>('step_up_required');
  /** An unknown computer whose user does not want to type now. */
  const [aside, setAside] = useState(false);
  const [recovery, setRecovery] = useState(false);
  const [code, setCode] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const answer = useRef<((ok: boolean) => void) | null>(null);

  useEffect(() => {
    onStepUp(
      (why) =>
        new Promise<boolean>((resolve) => {
          // One at a time; what an unknown computer needs goes first.
          if (answer.current && why !== 'unknown_device') return resolve(false);
          answer.current?.(false);
          answer.current = resolve;
          inert(true);
          setReason(why);
          setAside(false);
          setCode('');
          setErr(null);
          setRecovery(false);
          setOpen(true);
        }),
    );
    return () => onStepUp(null);
  }, []);

  const unknown = reason === 'unknown_device';
  const done = (ok: boolean) => {
    // First, so that the focus can go back to where it was.
    inert(false);
    setOpen(false);
    answer.current?.(ok);
    answer.current = null;
  };
  // Another tab typed the code: the key is the same.
  useEffect(() => (open && unknown ? onAnnounced(() => done(true)) : undefined), [open, unknown]);
  const cancel = () => {
    if (!unknown) return done(false);
    putAside();
    setAside(true);
  };
  const submit = async (c: string) => {
    if (busy) return;
    setBusy(true);
    setErr(null);
    try {
      await (unknown ? api.registerDevice(c.trim()) : api.stepUp(c.trim()));
      if (unknown) announceKnown();
      done(true);
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) {
        done(false);
        reportSignedOut();
        return;
      }
      setCode('');
      setErr(e instanceof ApiError && e.code === 'invalid_code' ? 'That code is not valid, or it was used already. Wait for the next one.' : (e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  if (open && aside)
    return (
      <Dialog key="aside" open beside onClose={() => {}} locked title="Agern does not know this computer">
        <p className="muted">Nothing is shown or changed until you type a code. What you had typed is kept.</p>
        <div className="dialog-actions">
          <button type="button" className="btn btn--ghost" onClick={() => void logout().finally(() => done(false))}>Sign out</button>
          <button type="button" className="btn btn--primary" onClick={() => setAside(false)} data-autofocus>Type the code</button>
        </div>
      </Dialog>
    );
  const username = me?.username ?? lastName();
  const ready = recovery ? code.trim().length >= 8 : code.length === 6;
  return (
    <Dialog open={open} beside onClose={cancel} title={unknown ? 'Agern does not know this computer' : 'Confirm it is you'} locked={busy}>
      <form className="form" onSubmit={(e) => (e.preventDefault(), ready && void submit(code))} aria-label="Confirm with your second factor">
        {/* For password managers: whose code this is. */}
        {username && <input className="sr-only" type="text" name="username" autoComplete="username" value={username} readOnly tabIndex={-1} aria-hidden />}
        {unknown ? (
          <p className="muted">
            Type {recovery ? 'a recovery code' : 'the 6-digit code from your authenticator app'} to go on. This browser is then remembered until you have not used it for 30 days, 90 at most.
          </p>
        ) : (
          <p className="muted">This needs a {recovery ? 'recovery code' : 'code from your authenticator app'}. You will not be asked again for ten minutes.</p>
        )}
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
          <button type="button" className="btn btn--ghost" onClick={cancel} disabled={busy}>Cancel</button>
          <button className="btn btn--primary" disabled={busy || !ready}>{busy ? 'Checking…' : 'Confirm'}</button>
        </div>
      </form>
    </Dialog>
  );
}
