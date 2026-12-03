import { useRef, useState, type FormEvent } from 'react';
import { api, ApiError } from '../../api';
import type { Project, ProjectSettings } from '../../api/types';
import { rerunChecksSummary } from '../../lib/checksRerun';
import { Dialog } from './ui';

const errorMessage = (e: unknown) => (e instanceof ApiError || e instanceof Error ? e.message : 'The settings could not be saved');

/**
 * Whether Agern re-runs failed checks at the merge gate (ARCHITECTURE §6 "Checks before a merge"): cancelled, timed-out
 * and infrastructure failures are re-run once per commit before a human is asked. A read-only row for everyone, with a
 * "Change" button that opens the dialog for admins. [onChanged] gets the project as the server answers it.
 */
export function ChecksRerunControl({ repo, settings, isAdmin, onChanged }: {
  repo: string;
  settings: ProjectSettings;
  isAdmin: boolean;
  onChanged: (p: Project) => void;
}) {
  const [open, setOpen] = useState(false);
  const button = useRef<HTMLButtonElement>(null);
  const close = () => {
    setOpen(false);
    // Focus goes back to the button that opened the dialog, whichever way it closed.
    requestAnimationFrame(() => button.current?.focus());
  };
  const [label, ...rest] = rerunChecksSummary(settings).split(':');
  return (
    <div className="ph-rerun-checks">
      <span>
        <span className="ph-rerun-checks-label">{label}:</span>
        {rest.join(':')}
      </span>
      {isAdmin && (
        <button
          ref={button}
          type="button"
          className="btn btn--ghost btn--sm"
          onClick={() => setOpen(true)}
          aria-haspopup="dialog"
          aria-label="Change failed checks settings"
        >
          Change
        </button>
      )}
      <Dialog open={open} onClose={close} title="Failed checks">
        <ChecksRerunForm
          repo={repo}
          settings={settings}
          onCancel={close}
          onSaved={(p) => {
            onChanged(p);
            close();
          }}
        />
      </Dialog>
    </div>
  );
}

function ChecksRerunForm({ repo, settings, onCancel, onSaved }: {
  repo: string;
  settings: ProjectSettings;
  onCancel: () => void;
  onSaved: (p: Project) => void;
}) {
  const [rerun, setRerun] = useState(settings.rerunChecks);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    try {
      // The endpoint replaces the whole settings object: the other settings go along unchanged.
      onSaved(await api.setProjectSettings(repo, { ...settings, rerunChecks: rerun }));
    } catch (e2) {
      setErr(errorMessage(e2));
      setBusy(false);
    }
  };
  return (
    <form className="form" onSubmit={submit}>
      <div className="field">
        <label className="check">
          <input type="checkbox" checked={rerun} onChange={(e) => setRerun(e.target.checked)} data-autofocus />
          Re-run cancelled, timed-out and infrastructure failures once per commit before asking a human
        </label>
      </div>
      <p className="muted small">
        Agern re-runs the failed GitHub Actions jobs and keeps waiting for the checks. Other failures always go to a human.
      </p>
      {err && (
        <p className="form-error" role="alert">
          {err}
        </p>
      )}
      <div className="dialog-actions">
        <button type="button" className="btn btn--ghost" onClick={onCancel}>
          Cancel
        </button>
        <button className="btn btn--primary" disabled={busy}>
          {busy ? 'Saving…' : 'Save'}
        </button>
      </div>
    </form>
  );
}
