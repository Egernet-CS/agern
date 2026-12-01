import { useRef, useState, type FormEvent } from 'react';
import { api, ApiError } from '../../api';
import type { GitHubReleaseMode, Project, ProjectSettings } from '../../api/types';
import { DEFAULT_TAG_PATTERN, releaseTagSummary } from '../../lib/releaseTag';
import { Dialog } from './ui';

const errorMessage = (e: unknown) => (e instanceof ApiError || e instanceof Error ? e.message : 'The settings could not be saved');

const MODES: { value: GitHubReleaseMode; label: string }[] = [
  { value: 'off', label: 'Off' },
  { value: 'agern', label: 'Agern creates it, with notes listing the release’s issues' },
  { value: 'workflow', label: 'Left to the repository’s workflow (a workflow that runs on the tag creates it)' },
];

/**
 * The project's tag and GitHub release settings (ARCHITECTURE §6 "Tag and GitHub release"): what Agern does after a
 * release is merged. A read-only row for everyone, with a "Change" button that opens the dialog for admins.
 * [onChanged] gets the project as the server answers it.
 */
export function ReleaseTagControl({ repo, settings, isAdmin, onChanged }: {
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
  const summary = releaseTagSummary(settings);
  return (
    <div className="ph-release-tag">
      <span>
        <span className="ph-release-tag-label">Release tag:</span>{' '}
        {summary ? (
          <>
            <code>{summary.pattern}</code> · <span className="ph-release-tag-label">GitHub release:</span> {summary.githubRelease}
          </>
        ) : (
          'off'
        )}
      </span>
      {isAdmin && (
        <button
          ref={button}
          type="button"
          className="btn btn--ghost btn--sm"
          onClick={() => setOpen(true)}
          aria-haspopup="dialog"
          aria-label="Change release tag settings"
        >
          Change
        </button>
      )}
      <Dialog open={open} onClose={close} title="Tag and GitHub release">
        <ReleaseTagForm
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

function ReleaseTagForm({ repo, settings, onCancel, onSaved }: {
  repo: string;
  settings: ProjectSettings;
  onCancel: () => void;
  onSaved: (p: Project) => void;
}) {
  const [tag, setTag] = useState(settings.releaseTag);
  const [pattern, setPattern] = useState(settings.releaseTagPattern || DEFAULT_TAG_PATTERN);
  const [mode, setMode] = useState<GitHubReleaseMode>(settings.githubRelease);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const submit = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    try {
      // The endpoint replaces the whole settings object: the merge policy, reviewers and base branch go along unchanged.
      onSaved(await api.setProjectSettings(repo, { ...settings, releaseTag: tag, releaseTagPattern: pattern, githubRelease: tag ? mode : 'off' }));
    } catch (e2) {
      setErr(errorMessage(e2));
      setBusy(false);
    }
  };
  return (
    <form className="form" onSubmit={submit}>
      <div className="field">
        <label className="check">
          <input
            type="checkbox"
            checked={tag}
            onChange={(e) => {
              setTag(e.target.checked);
              if (!e.target.checked) setMode('off');
            }}
            data-autofocus
          />
          Tag the merge commit when a release is released
        </label>
      </div>
      <div className="field">
        <label htmlFor="release-tag-pattern">Tag pattern</label>
        <input
          id="release-tag-pattern"
          className="mono"
          value={pattern}
          onChange={(e) => setPattern(e.target.value)}
          placeholder={DEFAULT_TAG_PATTERN}
          spellCheck={false}
          autoComplete="off"
          disabled={!tag}
          aria-describedby="release-tag-pattern-hint"
        />
        <p id="release-tag-pattern-hint" className="muted small">
          <code>{'{name}'}</code> is replaced by the release’s name. A tag pushed by Agern triggers the repository’s workflows
          that run on tags.
        </p>
      </div>
      <fieldset className="field mode-choice retry-choice" disabled={!tag}>
        <legend>GitHub release</legend>
        {MODES.map((m) => (
          <label key={m.value}>
            <input type="radio" name="github-release" value={m.value} checked={mode === m.value} onChange={() => setMode(m.value)} />
            <span className="retry-label">{m.label}</span>
          </label>
        ))}
      </fieldset>
      <p className="muted small">Applies to releases released from now on.</p>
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
