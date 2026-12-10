import { useEffect, useRef, useState, type FormEvent } from 'react';
import { Link } from 'react-router-dom';
import { api, ApiError, type NewProjectOptions, type Project, type RepoVisibility } from '../../api';
import { useMe } from '../../lib/auth';
import { repoNameError } from '../../lib/repoName';
import { tokenHelpAnchor } from '../../lib/githubTokenHelp';
import { Dialog, ErrorBox, Loading, Notice, TokenHelpLink } from './ui';

const VISIBILITY_HINT: Record<RepoVisibility, (org: string) => string> = {
  private: (org) => `Only people with access in ${org} can see it.`,
  internal: () => 'Everyone in the enterprise can see it.',
  public: () => 'Anyone on the internet can see it.',
};

/**
 * Whether the user's GitHub token could create a repository: fine-grained or unknown tokens (no scopes known) may,
 * classic tokens need `repo` or `public_repo`. GitHub still decides on submit.
 */
export function tokenCanCreate(scopes: string[] | null): boolean {
  return scopes == null || scopes.includes('repo') || scopes.includes('public_repo');
}

/**
 * "New project" (docs/ARCHITECTURE.md §10): creates a repository in the organization with the user's own GitHub token,
 * optionally from a template repository. The options are loaded on every open; the form is reset when it opens again.
 */
export function NewProjectDialog({ open, onClose, onCreated }: { open: boolean; onClose: () => void; onCreated: (p: Project) => void }) {
  const me = useMe();
  const [options, setOptions] = useState<NewProjectOptions | null>(null);
  const [optionsError, setOptionsError] = useState<Error | null>(null);
  const [loadKey, setLoadKey] = useState(0);
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [visibility, setVisibility] = useState<RepoVisibility>('private');
  const [template, setTemplate] = useState('');
  const [readme, setReadme] = useState(true);
  const [gitignore, setGitignore] = useState('');
  const [license, setLicense] = useState('');
  const [takenLocally, setTakenLocally] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<{ message: string; code: string | null } | null>(null);
  const nameRef = useRef<HTMLInputElement>(null);

  // Every open starts afresh: a new form and freshly loaded options.
  useEffect(() => {
    if (!open) return;
    setName('');
    setDescription('');
    setVisibility('private');
    setTemplate('');
    setReadme(true);
    setGitignore('');
    setLicense('');
    setTakenLocally([]);
    setErr(null);
    setOptions(null);
  }, [open]);

  useEffect(() => {
    if (!open) return;
    let cancelled = false;
    setOptionsError(null);
    api.newProjectOptions().then(
      (o) => !cancelled && setOptions(o),
      (e) => !cancelled && setOptionsError(e as Error),
    );
    return () => {
      cancelled = true;
    };
  }, [open, loadKey]);

  // The form appears once the options are loaded: focus its first field then (the dialog focused ✕ meanwhile).
  const ready = options !== null;
  useEffect(() => {
    if (open && ready) nameRef.current?.focus();
  }, [open, ready]);

  const org = options?.org ?? 'the organization';
  const cannotCreate = !tokenCanCreate(me.githubTokenScopes);
  const errAnchor = err ? tokenHelpAnchor({ code: err.code }) : null;
  const nameError = repoNameError(name, [...(options?.existingNames ?? []), ...takenLocally], org);
  const visibilities = (options?.visibilities ?? ['private', 'public']).filter((v) => v !== 'internal' || !template);
  const emptyRepo = !template && !readme && !gitignore && !license;
  const canSubmit = !busy && options !== null && name !== '' && nameError === null && !cannotCreate;

  const close = () => {
    if (!busy) onClose();
  };

  const chooseTemplate = (t: string) => {
    setTemplate(t);
    if (t && visibility === 'internal') setVisibility('private');
  };

  const submit = async (e: FormEvent) => {
    e.preventDefault();
    if (!canSubmit) return;
    setBusy(true);
    setErr(null);
    try {
      const p = await api.createProject({
        name,
        description: description.trim() || null,
        visibility,
        ...(template ? { template } : { readme, gitignore: gitignore || null, license: license || null }),
      });
      setBusy(false);
      onCreated(p);
    } catch (e2) {
      setBusy(false);
      const code = e2 instanceof ApiError ? e2.code : null;
      setErr({ message: (e2 as Error).message, code });
      if (code === 'repo_name_taken') setTakenLocally((l) => [...l, name]);
      if (code === 'repo_name_taken' || code === 'invalid_repo_name') nameRef.current?.focus();
    }
  };

  return (
    <Dialog open={open} onClose={close} title={options ? `New project in ${options.org}` : 'New project'} locked={busy}>
      {optionsError && <ErrorBox error={optionsError} retry={() => setLoadKey((k) => k + 1)} />}
      {!options && !optionsError && <Loading label="Loading options" />}
      {options && (
        <form className="form" onSubmit={submit} noValidate>
          {cannotCreate && (
            <Notice tone="warn" title="Your GitHub token lacks the repo scope">
              Creating a repository needs a token with the <code>repo</code> scope. <Link to="/settings#github">Replace it in Settings</Link>.{' '}
              <TokenHelpLink anchor="new-project" newTab>
                Which token permissions does this need?
              </TokenHelpLink>
            </Notice>
          )}
          <div className="field">
            <label htmlFor="np-name">Name</label>
            <input
              id="np-name"
              ref={nameRef}
              data-autofocus
              className="mono"
              value={name}
              onChange={(e) => setName(e.target.value)}
              required
              maxLength={100}
              autoCapitalize="off"
              autoCorrect="off"
              autoComplete="off"
              spellCheck={false}
              aria-invalid={nameError ? true : undefined}
              aria-describedby={nameError ? 'np-name-error np-name-hint' : 'np-name-hint'}
            />
            {nameError && (
              <p id="np-name-error" className="form-error small">
                {nameError}
              </p>
            )}
            <p id="np-name-hint" className="muted small np-hint">
              Becomes github.com/{options.org}/{name || '<name>'}
            </p>
          </div>
          <div className="field">
            <label htmlFor="np-desc">
              Description <span className="muted">(optional)</span>
            </label>
            <input id="np-desc" value={description} onChange={(e) => setDescription(e.target.value)} maxLength={350} />
          </div>
          <div className="field">
            <span className="field-label" aria-hidden>Visibility</span>
            <fieldset className="seg seg--wide" aria-label="Visibility" aria-describedby="np-vis-hint">
              {visibilities.map((v) => (
                <label key={v} className={visibility === v ? 'is-on' : ''}>
                  <input type="radio" name="np-visibility" value={v} checked={visibility === v} onChange={() => setVisibility(v)} className="sr-only" />
                  {v}
                </label>
              ))}
            </fieldset>
            <p id="np-vis-hint" className="muted small np-hint">
              {VISIBILITY_HINT[visibility](options.org)}
            </p>
          </div>
          {options.templates.length > 0 && (
            <div className="field">
              <label htmlFor="np-template">
                Template <span className="muted">(optional)</span>
              </label>
              <select id="np-template" value={template} onChange={(e) => chooseTemplate(e.target.value)}>
                <option value="">No template</option>
                {options.templates.map((t) => (
                  <option key={t.name} value={t.name}>
                    {t.name}
                  </option>
                ))}
              </select>
            </div>
          )}
          {template ? (
            <p className="muted small np-hint">The new repository starts with the template’s files.</p>
          ) : (
            <>
              <label className="check check--inline np-check">
                <input type="checkbox" checked={readme} onChange={(e) => setReadme(e.target.checked)} />
                Add a README
              </label>
              {options.gitignoreTemplates.length > 0 && (
                <div className="field">
                  <label htmlFor="np-gitignore">.gitignore</label>
                  <select id="np-gitignore" value={gitignore} onChange={(e) => setGitignore(e.target.value)}>
                    <option value="">None</option>
                    {options.gitignoreTemplates.map((g) => (
                      <option key={g} value={g}>
                        {g}
                      </option>
                    ))}
                  </select>
                </div>
              )}
              {options.licenses.length > 0 && (
                <div className="field">
                  <label htmlFor="np-license">License</label>
                  <select id="np-license" value={license} onChange={(e) => setLicense(e.target.value)}>
                    <option value="">None</option>
                    {options.licenses.map((l) => (
                      <option key={l.key} value={l.key}>
                        {l.name}
                      </option>
                    ))}
                  </select>
                </div>
              )}
              {emptyRepo && (
                <p className="muted small np-hint np-warn">
                  An empty repository has no branch yet. Agern cannot start agents or runs in it until it has a first commit.
                </p>
              )}
            </>
          )}
          {err && (
            <div role="alert">
              <p className="form-error">{err.message}</p>
              {errAnchor && (
                <p className="small token-help-link">
                  <TokenHelpLink anchor={errAnchor} newTab>
                    Which token permissions does this need?
                  </TokenHelpLink>
                </p>
              )}
            </div>
          )}
          <div className="dialog-actions">
            <button type="button" className="btn btn--ghost" onClick={close} disabled={busy}>
              Cancel
            </button>
            <button className="btn btn--primary" disabled={!canSubmit}>
              {busy ? 'Creating…' : 'Create project'}
            </button>
          </div>
        </form>
      )}
    </Dialog>
  );
}
