import { useRef, useState, type FormEvent } from 'react';
import { api, ApiError } from '../../api';
import { MAX_BUILDING_RELEASES, MIN_BUILDING_RELEASES, type Project, type ProjectSettings } from '../../api/types';
import { buildingReleasesSummary } from '../../lib/releaseBuilding';
import { Dialog } from './ui';

const errorMessage = (e: unknown) => (e instanceof ApiError || e instanceof Error ? e.message : 'The settings could not be saved');

/**
 * How many releases of the project may build at once (ARCHITECTURE §6 "Building slots"). A read-only row for everyone,
 * with a "Change" button that opens the dialog for admins. [onChanged] gets the project as the server answers it.
 */
export function ReleaseLimitControl({ repo, settings, isAdmin, onChanged }: {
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
  const [label, ...rest] = buildingReleasesSummary(settings).split(':');
  return (
    <div className="ph-release-limit">
      <span>
        <span className="ph-release-limit-label">{label}:</span>
        {rest.join(':')}
      </span>
      {isAdmin && (
        <button
          ref={button}
          type="button"
          className="btn btn--ghost btn--sm"
          onClick={() => setOpen(true)}
          aria-haspopup="dialog"
          aria-label="Change releases building at once"
        >
          Change
        </button>
      )}
      <Dialog open={open} onClose={close} title="Releases building at once">
        <ReleaseLimitForm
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

function ReleaseLimitForm({ repo, settings, onCancel, onSaved }: {
  repo: string;
  settings: ProjectSettings;
  onCancel: () => void;
  onSaved: (p: Project) => void;
}) {
  const [value, setValue] = useState(String(settings.maxBuildingReleases));
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    try {
      // The endpoint replaces the whole settings object: the other settings go along unchanged. The server validates.
      onSaved(await api.setProjectSettings(repo, { ...settings, maxBuildingReleases: Number(value) }));
    } catch (e2) {
      setErr(errorMessage(e2));
      setBusy(false);
    }
  };
  return (
    <form className="form" onSubmit={submit}>
      <div className="field">
        <label htmlFor="release-limit-input">Maximum releases building at once</label>
        <input
          id="release-limit-input"
          type="number"
          min={MIN_BUILDING_RELEASES}
          max={MAX_BUILDING_RELEASES}
          step={1}
          required
          value={value}
          onChange={(e) => setValue(e.target.value)}
          aria-describedby="release-limit-help"
          data-autofocus
        />
      </div>
      <p id="release-limit-help" className="muted small">
        Each building release runs one issue at a time. A release paused by a person, or for a missing credential, does not
        count. Sandbox capacity and agent limits still apply.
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
