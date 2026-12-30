import { useEffect, useState, type FormEvent } from 'react';
import { useLocation } from 'react-router-dom';
import { api, type CodexLogin, type CreatedMcpToken, type CredentialKind, type McpToken, type PreferenceOverrides, type Preferences, type StageRole } from '../api';
import { CodeInput } from '../components/ui/CodeInput';
import { QrCode } from '../components/ui/QrCode';
import { RecoveryCodes } from '../components/ui/RecoveryCodes';
import { UsageBlock } from '../components/ui/UsageBlock';
import { McpTokenTable, RevokeMcpTokenDialog } from '../components/ui/McpTokens';
import { CopyButton, Dialog, ErrorBox, Loading, Notice, TokenHelpLink } from '../components/ui/ui';
import { useAsync } from '../lib/async';
import { useAuth, useMe } from '../lib/auth';
import { browserName } from '../lib/browserName';
import { dateTime, timeAgo } from '../lib/format';

export function SettingsPage() {
  const me = useMe();
  const loc = useLocation();
  useEffect(() => {
    document.title = 'Settings · Agern';
  }, []);
  useEffect(() => {
    if (loc.hash) document.getElementById(loc.hash.slice(1))?.scrollIntoView({ block: 'start' });
  }, [loc.hash]);

  return (
    <div className="page page--narrow">
      <h1 className="page-title">Your credentials</h1>
      <div className="privacy">
        <svg viewBox="0 0 24 24" width="22" height="22" aria-hidden><path d="M12 3l7 3v5c0 4.5-3 8.4-7 10-4-1.6-7-5.5-7-10V6l7-3z" /></svg>
        <p>
          <strong>These are yours alone.</strong> Agern encrypts them at rest and never shows them again — not to you, not to admins. Agents you start run on your credentials; nobody else can ever start, drive or resume an agent with them. Other people can only <em>observe</em> your agents.
        </p>
      </div>
      <ClaudeSection />
      <GithubSection />
      <ImageSection />
      <McpTokensSection />
      <ModelsSection />
      <SecuritySection />
      <p className="muted small pad-top">Signed in as <strong>{me.username}</strong>{me.isAdmin ? ' · admin' : ''}.</p>
    </div>
  );
}

function Status({ on, children }: { on: boolean; children: React.ReactNode }) {
  return <span className={`status ${on ? 'status--on' : 'status--off'}`}><span aria-hidden>{on ? '●' : '○'}</span> {children}</span>;
}

function ClaudeSection() {
  const { me, setMe } = useAuth();
  const [kind, setKind] = useState<CredentialKind>('oauth_token');
  const [value, setValue] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  if (!me) return null;
  const save = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    setMsg(null);
    try {
      setMe(await api.putClaudeCredential(kind, value.trim()));
      setValue('');
      setMsg('Saved. New agents will use it.');
    } catch (e2) {
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const remove = async () => {
    setBusy(true);
    try {
      setMe(await api.deleteClaudeCredential());
      setMsg('Removed.');
    } catch (e2) {
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <section className="card settings-card" id="claude" aria-labelledby="claude-h">
      <header className="sc-head">
        <h2 id="claude-h">Claude</h2>
        <Status on={me.hasClaudeCredential}>
          {me.hasClaudeCredential ? (me.claudeCredentialKind === 'api_key' ? 'API key registered' : 'OAuth token registered') : 'not set — chat and runs are disabled'}
        </Status>
      </header>
      <p>Agents are the <code>claude</code> CLI running headless. They need a credential that bills to <em>you</em>.</p>
      <ol className="steps">
        <li>On your own machine, with Claude Code installed and logged in, run:
          <div className="cmd"><code>claude setup-token</code><CopyButton text="claude setup-token" /></div>
        </li>
        <li>It opens a browser, then prints a long-lived token starting with <code>sk-ant-oat01-</code>.</li>
        <li>Paste it below. Prefer this for a Claude subscription; use an Anthropic API key for pay-as-you-go.</li>
      </ol>
      <form className="form" onSubmit={save}>
        <fieldset className="seg seg--wide">
          <legend className="sr-only">Credential kind</legend>
          {([['oauth_token', 'OAuth token (setup-token)'], ['api_key', 'Anthropic API key']] as const).map(([k, l]) => (
            <label key={k} className={kind === k ? 'is-on' : ''}>
              <input type="radio" name="ck" className="sr-only" checked={kind === k} onChange={() => setKind(k)} />
              {l}
            </label>
          ))}
        </fieldset>
        <div className="field">
          <label htmlFor="cv">{kind === 'oauth_token' ? 'Token' : 'API key'}</label>
          <input id="cv" type="password" className="mono" autoComplete="off" spellCheck={false} placeholder={kind === 'oauth_token' ? 'sk-ant-oat01-…' : 'sk-ant-api03-…'} value={value} onChange={(e) => setValue(e.target.value)} />
        </div>
        {err && <p className="form-error" role="alert">{err}</p>}
        {msg && <p className="form-ok" role="status">{msg}</p>}
        <div className="row">
          <button className="btn btn--primary" disabled={busy || !value.trim()}>{me.hasClaudeCredential ? 'Replace' : 'Save'}</button>
          {me.hasClaudeCredential && <button type="button" className="btn btn--ghost btn--danger" onClick={() => void remove()} disabled={busy}>Remove</button>}
        </div>
      </form>
    </section>
  );
}

function GithubSection() {
  const { me, setMe } = useAuth();
  const [token, setToken] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  if (!me) return null;
  const save = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    try {
      setMe(await api.putGithubToken(token.trim()));
      setToken('');
    } catch (e2) {
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <section className="card settings-card" id="github" aria-labelledby="gh-h">
      <header className="sc-head">
        <h2 id="gh-h">GitHub</h2>
        <Status on={me.hasGithubToken}>{me.hasGithubToken ? `connected as @${me.githubLogin}` : 'not set — you see no projects'}</Status>
      </header>
      <p>A personal access token decides which repositories you see and is what your agents push and open pull requests with. GitHub enforces the access — Agern never widens it.</p>
      {me.hasGithubToken && <TokenInfo kind={me.githubTokenKind} scopes={me.githubTokenScopes} />}
      <ul className="bullets small">
        <li>Fine-grained token for the organization with <strong>Contents</strong>, <strong>Issues</strong> and <strong>Pull requests</strong>: read &amp; write, plus <strong>Metadata</strong>: read.</li>
        <li>Or a classic token with the <code>repo</code> scope.</li>
      </ul>
      <p className="small">
        Some features need more: <TokenHelpLink>Which permissions does my token need?</TokenHelpLink>
      </p>
      <form className="form" onSubmit={save}>
        <div className="field">
          <label htmlFor="gt">Personal access token</label>
          <input id="gt" type="password" className="mono" autoComplete="off" spellCheck={false} placeholder="github_pat_…" value={token} onChange={(e) => setToken(e.target.value)} />
        </div>
        {err && <p className="form-error" role="alert">{err}</p>}
        <div className="row">
          <button className="btn btn--primary" disabled={busy || !token.trim()}>{busy ? 'Checking with GitHub…' : me.hasGithubToken ? 'Replace' : 'Save'}</button>
          {me.hasGithubToken && (
            <button type="button" className="btn btn--ghost btn--danger" disabled={busy} onClick={async () => setMe(await api.deleteGithubToken())}>Remove</button>
          )}
        </div>
      </form>
    </section>
  );
}

/**
 * The image-generation provider: one per user. API-key providers are validated by the provider before the key is
 * stored; a device-login provider (Codex) is connected by signing in with ChatGPT ([CodexConnect]).
 */
function ImageSection() {
  const { me, setMe } = useAuth();
  const cfg = useAsync(() => api.config(), []);
  const [chosen, setChosen] = useState<string | null>(null);
  const [model, setModel] = useState<string | null>(null);
  const [key, setKey] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  if (!me) return null;
  const catalogue = cfg.data?.images;
  const providers = catalogue?.providers ?? [];
  const saved = providers.find((p) => p.id === me.imageProvider);
  const current = providers.find((p) => p.id === chosen) ?? saved ?? providers.find((p) => p.available) ?? providers[0];
  // The model field follows the chosen provider: its saved model for the saved provider, else its default.
  const modelValue = model ?? (current && current.id === me.imageProvider && me.imageModel ? me.imageModel : current?.defaultModel ?? '');
  // Why a provider cannot be chosen: shown for the saved provider, or when it is the only such reason.
  const reasons = providers.filter((p) => !p.available && p.unavailableReason);
  const reason = reasons.find((p) => p.id === me.imageProvider) ?? (reasons.length === 1 ? reasons[0] : undefined);
  const choose = (id: string) => {
    setChosen(id);
    setModel(null);
    setErr(null);
    setMsg(null);
  };
  const save = async (e: FormEvent) => {
    e.preventDefault();
    if (!current || current.auth !== 'api_key') return;
    setBusy(true);
    setErr(null);
    setMsg(null);
    try {
      setMe(await api.putImageProvider(current.id, modelValue.trim(), key.trim()));
      setKey('');
      setModel(null);
      setMsg('Saved. New image requests will use it.');
    } catch (e2) {
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const remove = async () => {
    setBusy(true);
    setErr(null);
    setMsg(null);
    try {
      setMe(await api.deleteImageProvider());
      setMsg('Removed.');
    } catch (e2) {
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const isSet = !!me.imageProvider;
  const status = !isSet
    ? 'not set — agents cannot generate images'
    : saved?.auth === 'device_login'
      ? `${saved.label} · ChatGPT login`
      : `${saved?.label ?? me.imageProvider} · ${me.imageModel}`;
  return (
    <section className="card settings-card" id="images" aria-labelledby="images-h">
      <header className="sc-head">
        <h2 id="images-h">Image generation</h2>
        <Status on={isSet}>{status}</Status>
      </header>
      <p>Agents can have icons, illustrations and other graphics made by an image AI. It runs on your own account and bills to you; your credential is used only for chats and runs you own.</p>
      {cfg.loading && !catalogue && <p className="muted small">Loading…</p>}
      {cfg.error && <ErrorBox error={cfg.error} retry={cfg.reload} />}
      {current && catalogue && (
        <form className="form" onSubmit={save}>
          <fieldset className="seg seg--wide">
            <legend className="sr-only">Image provider</legend>
            {providers.map((p) => (
              <label key={p.id} className={current.id === p.id ? 'is-on' : ''}>
                <input type="radio" name="image-provider" className="sr-only" checked={current.id === p.id} disabled={!p.available} onChange={() => choose(p.id)} />
                {p.label}
              </label>
            ))}
          </fieldset>
          {reason && <p className="muted small">{reason.label}: {reason.unavailableReason}</p>}
          {current.auth === 'device_login' ? (
            <CodexConnect connected={me.imageProvider === current.id} available={current.available} removing={busy} onRemove={remove} />
          ) : (
            <>
              <div className="field">
                <label htmlFor="ik">API key</label>
                <input id="ik" type="password" className="mono" autoComplete="off" spellCheck={false} placeholder={current.keyPlaceholder} value={key} onChange={(e) => setKey(e.target.value)} />
              </div>
              <div className="field">
                <label htmlFor="im">Model</label>
                <input id="im" className="mono" autoComplete="off" spellCheck={false} list="image-models" value={modelValue} onChange={(e) => setModel(e.target.value)} />
                <datalist id="image-models">
                  {current.models.map((m) => <option key={m} value={m} />)}
                </datalist>
              </div>
            </>
          )}
          {err && <p className="form-error" role="alert">{err}</p>}
          {msg && <p className="form-ok" role="status">{msg}</p>}
          {current.auth === 'api_key' && (
            <div className="row">
              <button className="btn btn--primary" disabled={busy || !key.trim() || !modelValue.trim() || !current.available}>
                {busy ? `Checking with ${current.label}…` : isSet ? 'Replace' : 'Save'}
              </button>
              {isSet && <button type="button" className="btn btn--ghost btn--danger" onClick={() => void remove()} disabled={busy}>Remove</button>}
            </div>
          )}
          <p className="muted small">
            Limits: up to {catalogue.limits.maxPerRequest} images per request, {catalogue.limits.maxPerTurn} per chat message and {catalogue.limits.maxPerStage} per run stage.
          </p>
        </form>
      )}
    </section>
  );
}

// ---------------------------------------------------------------- personal MCP tokens

const EXPIRY_CHOICES: { label: string; days: number }[] = [
  { label: '30 days', days: 30 },
  { label: '90 days', days: 90 },
  { label: '1 year', days: 365 },
];
const SERVER_NAME_RE = /^[A-Za-z0-9][A-Za-z0-9-]{0,63}$/;

/**
 * Personal MCP tokens (docs/ARCHITECTURE.md §7 "Personal tokens"): create one per computer and project, see the
 * `claude mcp add` command once, list and revoke them.
 */
function McpTokensSection() {
  const tokens = useAsync(() => api.mcpTokens(), []);
  const projects = useAsync(() => api.projects(), []);
  const [name, setName] = useState('');
  const [repo, setRepo] = useState('');
  const [expiry, setExpiry] = useState('90');
  const [mayStartWork, setMayStartWork] = useState(false);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [created, setCreated] = useState<CreatedMcpToken | null>(null);
  const [target, setTarget] = useState<McpToken | null>(null);
  const list = projects.data ?? [];
  const chosenRepo = list.some((p) => p.name === repo) ? repo : list[0]?.name ?? '';
  const noProjects = !!projects.data && list.length === 0;
  const create = async (e: FormEvent) => {
    e.preventDefault();
    if (!name.trim() || !chosenRepo) return;
    setBusy(true);
    setErr(null);
    try {
      const c = await api.createMcpToken({ name: name.trim(), repo: chosenRepo, expiresInDays: Number(expiry), mayStartWork });
      setCreated(c);
      setName('');
      setMayStartWork(false);
      tokens.setData((d) => [c.token, ...(d ?? [])]);
    } catch (e2) {
      setErr((e2 as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const closeCreated = () => {
    // The secret leaves component state here; the list is fetched again.
    setCreated(null);
    tokens.reload();
  };
  return (
    <section className="card settings-card" id="mcp-tokens" aria-labelledby="mcp-h">
      <header className="sc-head">
        <h2 id="mcp-h">Claude on your computer</h2>
        {tokens.data && <span className="muted small">{tokens.data.length === 1 ? '1 token' : `${tokens.data.length} tokens`}</span>}
      </header>
      <p>Create a token to use this Agern’s factory tools — issues, runs, releases — from Claude Code on your own computer. A token works in one project and acts as you.</p>
      {tokens.loading && !tokens.data && <Loading />}
      {tokens.error && <ErrorBox error={tokens.error} retry={tokens.reload} />}
      {tokens.data && tokens.data.length === 0 && <p className="muted">No tokens yet.</p>}
      {tokens.data && tokens.data.length > 0 && <McpTokenTable tokens={tokens.data} onRevoke={setTarget} />}
      {projects.error && <ErrorBox error={projects.error} retry={projects.reload} />}
      <form className="form mcp-create" onSubmit={create} aria-label="Create a token">
        <fieldset className="mcp-create-fields" disabled={noProjects || !projects.data}>
          <legend className="sr-only">New token</legend>
          <div className="field">
            <label htmlFor="mcp-name">Name</label>
            <input id="mcp-name" autoComplete="off" spellCheck={false} maxLength={60} placeholder="laptop" value={name} onChange={(e) => setName(e.target.value)} />
          </div>
          <div className="field">
            <label htmlFor="mcp-repo">Project</label>
            <select id="mcp-repo" value={chosenRepo} onChange={(e) => setRepo(e.target.value)}>
              {list.map((p) => <option key={p.name} value={p.name}>{p.name}</option>)}
            </select>
          </div>
          <div className="field">
            <label htmlFor="mcp-expiry">Expires</label>
            <select id="mcp-expiry" value={expiry} onChange={(e) => setExpiry(e.target.value)}>
              {EXPIRY_CHOICES.map((c) => <option key={c.label} value={String(c.days)}>{c.label}</option>)}
            </select>
          </div>
        </fieldset>
        <label className="check">
          <input type="checkbox" checked={mayStartWork} onChange={(e) => setMayStartWork(e.target.checked)} />
          <span>May start work: runs, messages to running agents and the issues of a release, without a code from you</span>
        </label>
        {noProjects && <p className="muted small">You see no projects — add a GitHub token first.</p>}
        {err && <p className="form-error" role="alert">{err}</p>}
        <div className="row">
          <button className="btn btn--primary" disabled={busy || !name.trim() || !chosenRepo}>{busy ? 'Creating…' : 'Create token'}</button>
        </div>
      </form>
      <Dialog open={!!created} onClose={closeCreated} title="Your new token" wide>
        {created && <CreatedTokenView created={created} onDone={closeCreated} />}
      </Dialog>
      <RevokeMcpTokenDialog
        target={target}
        onClose={() => setTarget(null)}
        revoke={async (t) => {
          const left = await api.revokeMcpToken(t.id);
          tokens.setData(() => left);
        }}
      />
    </section>
  );
}

/** The once-only view of a new token: an editable server name and the `claude mcp add` command built from it. */
function CreatedTokenView({ created, onDone }: { created: CreatedMcpToken; onDone: () => void }) {
  const [serverName, setServerName] = useState(created.serverName);
  const valid = SERVER_NAME_RE.test(serverName);
  const command = `claude mcp add --transport http ${serverName} ${created.mcpUrl} --header "Authorization: Bearer ${created.secret}"`;
  return (
    <div className="form">
      <p className="muted"><strong>Shown only once.</strong> Copy the command now; Agern stores only a hash.</p>
      <p className="small">
        Token <strong>{created.token.name}</strong> for <code>{created.token.repo}</code>. Run this on your computer, where Claude Code is installed:
      </p>
      <div className="field">
        <label htmlFor="mcp-server-name">Server name in Claude</label>
        <input
          id="mcp-server-name"
          className="mono"
          autoComplete="off"
          spellCheck={false}
          maxLength={64}
          value={serverName}
          aria-invalid={!valid}
          aria-describedby={valid ? 'mcp-server-name-help' : 'mcp-server-name-error'}
          onChange={(e) => setServerName(e.target.value)}
        />
        {valid ? (
          <span id="mcp-server-name-help" className="muted small">Each Agern project you add needs its own name.</span>
        ) : (
          <span id="mcp-server-name-error" className="form-error small" role="alert">Use letters, digits and - only</span>
        )}
      </div>
      <div className="cmd mcp-cmd"><code data-testid="mcp-command">{command}</code><CopyButton text={command} disabled={!valid} /></div>
      <div className="field">
        <span className="field-label" id="mcp-secret-label">Token</span>
        <div className="cmd mcp-cmd mcp-secret"><code aria-labelledby="mcp-secret-label" data-testid="mcp-secret">{created.secret}</code><CopyButton text={created.secret} label="Copy token" /></div>
      </div>
      <p className="muted small">Then check it with <code>claude mcp list</code>.</p>
      <div className="dialog-actions">
        <button type="button" className="btn btn--primary" onClick={onDone}>I have copied it</button>
      </div>
    </div>
  );
}

/**
 * Connecting Codex with the user's own ChatGPT login: a device code the user enters at OpenAI, polled every 3 s until
 * the server reports the login connected, failed or expired.
 */
function CodexConnect({ connected, available, removing, onRemove }: {
  connected: boolean;
  available: boolean;
  removing: boolean;
  onRemove: () => Promise<void>;
}) {
  const { setMe } = useAuth();
  const [login, setLogin] = useState<CodexLogin | null>(null);
  const [working, setWorking] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  const pending = login?.status === 'pending';

  // A login started earlier (e.g. before a reload) is picked up again.
  useEffect(() => {
    let gone = false;
    api.codexLogin().then((s) => { if (!gone && s.status === 'pending') setLogin(s); }, () => {});
    return () => { gone = true; };
  }, []);

  useEffect(() => {
    if (!pending) return;
    let gone = false;
    const t = window.setInterval(async () => {
      try {
        const s = await api.codexLogin();
        if (gone) return;
        setLogin(s);
        if (s.status === 'connected') {
          setMe(await api.me());
          setMsg('Connected. New image requests will use it.');
        }
      } catch (e) {
        if (!gone) setErr((e as Error).message);
      }
    }, 3000);
    return () => {
      gone = true;
      window.clearInterval(t);
    };
  }, [pending, setMe]);

  const start = async () => {
    setWorking(true);
    setErr(null);
    setMsg(null);
    try {
      setLogin(await api.startCodexLogin());
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setWorking(false);
    }
  };
  const cancel = async () => {
    setWorking(true);
    setErr(null);
    try {
      setLogin(await api.cancelCodexLogin());
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setWorking(false);
    }
  };
  const remove = async () => {
    setLogin(null);
    setMsg(null);
    setErr(null);
    await onRemove();
  };
  const failure = login?.status === 'expired' ? 'The code expired. Start again.' : login?.status === 'failed' ? login.error ?? 'Codex sign-in failed. Try again.' : null;

  if (pending) {
    return (
      <div className="codex-login">
        <p>1. Open <a href={login.verificationUrl ?? undefined} target="_blank" rel="noreferrer">{login.verificationUrl}</a></p>
        <p className="row">2. Enter this code <code>{login.userCode}</code> {login.userCode && <CopyButton text={login.userCode} />}</p>
        <p className="muted small" role="status">Waiting for you to finish signing in…</p>
        {err && <p className="form-error" role="alert">{err}</p>}
        <div className="row">
          <button type="button" className="btn btn--ghost" onClick={() => void cancel()} disabled={working}>Cancel</button>
        </div>
      </div>
    );
  }
  return (
    <div className="codex-login">
      {!connected && (
        <p>
          Codex generates images on your own ChatGPT account. Sign in once; Agern stores the login encrypted and uses it only for chats and runs you own. Device code login must be enabled in your ChatGPT security settings.
        </p>
      )}
      {failure && <p className="form-error" role="alert">{failure}</p>}
      {err && <p className="form-error" role="alert">{err}</p>}
      {msg && <p className="form-ok" role="status">{msg}</p>}
      <div className="row">
        {connected ? (
          <>
            <button type="button" className="btn btn--primary" onClick={() => void start()} disabled={working || removing || !available}>{working ? 'Starting…' : 'Reconnect'}</button>
            <button type="button" className="btn btn--ghost btn--danger" onClick={() => void remove()} disabled={working || removing}>Remove</button>
          </>
        ) : (
          <button type="button" className="btn btn--primary" onClick={() => void start()} disabled={working || !available}>{working ? 'Starting…' : 'Connect ChatGPT'}</button>
        )}
      </div>
    </div>
  );
}

/** What the registered token can do, with a warning when it cannot see private repositories or push. */
function TokenInfo({ kind, scopes }: { kind: 'classic' | 'fine_grained' | null; scopes: string[] | null }) {
  const missingRepo = kind === 'classic' && scopes !== null && !scopes.includes('repo');
  return (
    <div className="token-info">
      <p className="small">
        {kind === 'fine_grained' ? 'Fine-grained token' : kind === 'classic' ? 'Classic token' : 'Token'}
        {scopes && (
          <>
            {' '}with scopes{' '}
            {scopes.length ? scopes.map((sc) => <code key={sc} className="scope">{sc}</code>) : <em>none</em>}
          </>
        )}
      </p>
      {missingRepo && (
        <Notice tone="warn" title="This token can only see public repositories and cannot push">
          Create a classic token with the <code>repo</code> scope and replace this one.{' '}
          <TokenHelpLink anchor="projects">What each feature needs</TokenHelpLink>
        </Notice>
      )}
      {kind === 'fine_grained' && (
        <p className="muted small">
          A fine-grained token sees only what it was granted: it must have access to the organization’s repositories with read &amp; write on <strong>Contents</strong>, <strong>Issues</strong> and <strong>Pull requests</strong> (plus Metadata: read).{' '}
          <TokenHelpLink anchor="summary">What each feature needs</TokenHelpLink>
        </p>
      )}
    </div>
  );
}

function SecuritySection() {
  const me = useMe();
  const [open, setOpen] = useState(false);
  const [code, setCode] = useState('');
  const [codes, setCodes] = useState<string[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  /** The secret of a new authenticator app that is not confirmed yet. */
  const [fresh, setFresh] = useState<{ secret: string; otpauthUri: string } | null>(null);
  const close = () => {
    setOpen(false);
    setFresh(null);
    setCode('');
    setCodes(null);
    setErr(null);
  };
  const replace = async () => {
    setBusy(true);
    setErr(null);
    try {
      setFresh(await api.replaceTwoFactor());
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const confirmNew = async (c: string) => {
    setBusy(true);
    setErr(null);
    try {
      setCodes((await api.confirmTwoFactor(c)).recoveryCodes);
    } catch (e) {
      setErr((e as Error).message);
      setCode('');
    } finally {
      setBusy(false);
    }
  };
  const regenerate = async (c: string) => {
    setBusy(true);
    setErr(null);
    try {
      setCodes((await api.regenerateRecoveryCodes(c)).recoveryCodes);
    } catch (e) {
      setErr((e as Error).message);
      setCode('');
    } finally {
      setBusy(false);
    }
  };
  return (
    <section className="card settings-card" id="security" aria-labelledby="sec-h">
      <header className="sc-head">
        <h2 id="sec-h">Sign-in security</h2>
        <Status on={me.twoFactorEnabled}>{me.twoFactorEnabled ? 'two-factor authentication on' : 'two-factor not set up'}</Status>
      </header>
      <p>Every sign-in asks for a code from your authenticator app. Two-factor authentication is required for everyone and can’t be turned off; if you lose your device, an admin can reset it so you enrol again.</p>
      <div className="row">
        <button className="btn" onClick={() => setOpen(true)}>Regenerate recovery codes</button>
        <span className="muted small">Your old codes stop working immediately.</span>
      </div>
      <div className="row">
        <button className="btn" onClick={() => void replace()} disabled={busy}>Use another authenticator app</button>
        <span className="muted small">The one you have works until the new one is confirmed. Your other browsers are signed out.</span>
      </div>
      {err && !open && !fresh && <p className="form-error" role="alert">{err}</p>}
      <WebSessions />
      <KnownComputers />
      <Dialog open={!!fresh} onClose={close} title={codes ? 'Your new recovery codes' : 'Set up your new authenticator'}>
        {fresh && !codes && (
          <form className="form" onSubmit={(e) => (e.preventDefault(), code.length === 6 && void confirmNew(code))}>
            <p className="muted">Scan this code with the new app, then enter the 6-digit code it shows.</p>
            <div className="enroll">
              <QrCode value={fresh.otpauthUri} size={176} label="QR code for your authenticator app" />
              <div className="enroll-secret">
                <span className="muted small">Can’t scan? Enter this key:</span>
                <code className="secret">{fresh.secret.replace(/(.{4})/g, '$1 ').trim()}</code>
                <CopyButton text={fresh.secret} label="Copy key" />
              </div>
            </div>
            <CodeInput value={code} onChange={setCode} onComplete={(v) => void confirmNew(v)} disabled={busy} />
            {err && <p className="form-error" role="alert">{err}</p>}
            <div className="dialog-actions">
              <button type="button" className="btn btn--ghost" onClick={close}>Cancel</button>
              <button className="btn btn--primary" disabled={busy || code.length !== 6}>{busy ? 'Confirming…' : 'Confirm'}</button>
            </div>
          </form>
        )}
        {codes && <NewRecoveryCodes codes={codes} username={me.username} onDone={close} />}
      </Dialog>
      <Dialog open={open && !fresh} onClose={close} title={codes ? 'Your new recovery codes' : 'Regenerate recovery codes'}>
        {!codes ? (
          <form className="form" onSubmit={(e) => (e.preventDefault(), code.length === 6 && void regenerate(code))}>
            <p className="muted">Enter a current code from your authenticator to confirm.</p>
            <CodeInput value={code} onChange={setCode} onComplete={(v) => void regenerate(v)} disabled={busy} />
            {err && <p className="form-error" role="alert">{err}</p>}
            <div className="dialog-actions">
              <button type="button" className="btn btn--ghost" onClick={close}>Cancel</button>
              <button className="btn btn--primary" disabled={busy || code.length !== 6}>{busy ? 'Generating…' : 'Generate new codes'}</button>
            </div>
          </form>
        ) : (
          <NewRecoveryCodes codes={codes} username={me.username} onDone={close} />
        )}
      </Dialog>
    </section>
  );
}

function NewRecoveryCodes({ codes, username, onDone }: { codes: string[]; username: string; onDone: () => void }) {
  return (
    <div className="form">
      <p className="muted"><strong>Shown only once.</strong> Save them in a password manager; each works a single time.</p>
      <RecoveryCodes codes={codes} username={username} />
      <div className="dialog-actions">
        <button className="btn btn--primary" onClick={onDone}>I have saved them</button>
      </div>
    </div>
  );
}

/** Where the caller is signed in (docs/ARCHITECTURE.md §4 "Sessions"), each with "Sign out", and all at once. */
function WebSessions() {
  const { refresh } = useAuth();
  const q = useAsync(() => api.webSessions(), []);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const end = async (fn: () => Promise<void>, here: boolean) => {
    setBusy(true);
    setErr(null);
    try {
      await fn();
      if (here) await refresh();
      else q.reload();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <h3 className="sd-h">Where you are signed in</h3>
      {q.loading && !q.data && <Loading />}
      {q.error && <ErrorBox error={q.error} retry={q.reload} />}
      {q.data && (
        <div className="table-wrap">
          <table className="table web-sessions-table" aria-label="Where you are signed in">
            <thead>
              <tr><th scope="col">browser</th><th scope="col">address</th><th scope="col">signed in</th><th scope="col">last used</th><th scope="col"><span className="sr-only">actions</span></th></tr>
            </thead>
            <tbody>
              {q.data.map((s) => (
                <tr key={s.id}>
                  <td data-label="browser" title={s.userAgent ?? undefined}>{browserName(s.userAgent)} {s.current && <span className="tag">this one</span>}</td>
                  <td data-label="address"><code>{s.remote ?? 'unknown'}</code></td>
                  <td data-label="signed in" title={dateTime(s.createdAt)}>{timeAgo(s.createdAt)}</td>
                  <td data-label="last used" title={dateTime(s.lastUsedAt)}>{timeAgo(s.lastUsedAt)}</td>
                  <td>
                    <button type="button" className="btn btn--sm btn--ghost" disabled={busy} onClick={() => void end(() => api.endWebSession(s.id), s.current)} aria-label={`Sign out ${browserName(s.userAgent)}, ${s.remote ?? 'unknown address'}`}>
                      Sign out
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {err && <p className="form-error" role="alert">{err}</p>}
      <div className="row">
        <button type="button" className="btn btn--danger" disabled={busy} onClick={() => void end(() => api.endAllWebSessions(), true)}>Sign out everywhere</button>
        <span className="muted small">This browser too, and every known computer is forgotten. Personal MCP tokens keep working; revoke them above.</span>
      </div>
    </>
  );
}

/** Which computers may change something in the caller's name (docs/ARCHITECTURE.md §4 "Known computers"). */
function KnownComputers() {
  const q = useAsync(() => api.knownDevices(), []);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const remove = async (id: string) => {
    setBusy(true);
    setErr(null);
    try {
      await api.removeDevice(id);
      q.reload();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <h3 className="sd-h">Known computers</h3>
      <p className="muted small">Only these browsers can start, write or change anything as you. Any other one is asked for a code from your authenticator app first, even when it is signed in.</p>
      {q.loading && !q.data && <Loading />}
      {q.error && <ErrorBox error={q.error} retry={q.reload} />}
      {q.data?.length === 0 && <p className="muted">None. The next change asks for a code.</p>}
      {!!q.data?.length && (
        <div className="table-wrap">
          <table className="table web-sessions-table" aria-label="Known computers">
            <thead>
              <tr><th scope="col">browser</th><th scope="col">address</th><th scope="col">first used</th><th scope="col">last used</th><th scope="col"><span className="sr-only">actions</span></th></tr>
            </thead>
            <tbody>
              {q.data.map((d) => (
                <tr key={d.id}>
                  <td data-label="browser" title={d.userAgent ?? undefined}>{browserName(d.userAgent)} {d.current && <span className="tag">this one</span>}</td>
                  <td data-label="address"><code>{d.remote ?? 'unknown'}</code></td>
                  <td data-label="first used" title={dateTime(d.createdAt)}>{timeAgo(d.createdAt)}</td>
                  <td data-label="last used" title={`${dateTime(d.lastUsedAt)}; forgotten ${dateTime(d.expiresAt)}`}>{timeAgo(d.lastUsedAt)}</td>
                  <td>
                    <button type="button" className="btn btn--sm btn--ghost" disabled={busy} onClick={() => void remove(d.id)} aria-label={`Forget ${browserName(d.userAgent)}, ${d.remote ?? 'unknown address'}`}>
                      Forget
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {err && <p className="form-error" role="alert">{err}</p>}
    </>
  );
}

// ---------------------------------------------------------------- models & cost

const ROLES: StageRole[] = ['spec-writer', 'builder', 'security', 'ux', 'ui-design', 'code', 'approver'];
const EMPTY: PreferenceOverrides = { chatModel: null, pipelineModels: {}, maxFixRounds: null };

/** One-click choices. Economy: cheaper models where depth matters least (chat, reviews), one fix round. */
function presets(max: number): { name: string; help: string; value: PreferenceOverrides }[] {
  return [
    { name: 'Default', help: 'Use the factory defaults for everything', value: EMPTY },
    {
      name: 'Economy',
      help: 'Sonnet for chat and spec, Haiku for the four reviewers, at most one fix round',
      value: {
        chatModel: 'sonnet',
        pipelineModels: { 'spec-writer': 'sonnet', security: 'haiku', ux: 'haiku', 'ui-design': 'haiku', code: 'haiku' },
        maxFixRounds: Math.min(1, max),
      },
    },
  ];
}

const same = (a: PreferenceOverrides, b: PreferenceOverrides) =>
  (a.chatModel ?? null) === (b.chatModel ?? null) &&
  (a.maxFixRounds ?? null) === (b.maxFixRounds ?? null) &&
  ROLES.every((r) => (a.pipelineModels[r] ?? null) === (b.pipelineModels[r] ?? null));

function ModelsSection() {
  const { me } = useAuth();
  const usage = me?.hasClaudeCredential ? <UsageBlock /> : null;
  const [prefs, setPrefs] = useState<Preferences | null>(null);
  const [draft, setDraft] = useState<PreferenceOverrides>(EMPTY);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [msg, setMsg] = useState<string | null>(null);
  useEffect(() => {
    api.preferences().then(
      (p) => {
        setPrefs(p);
        setDraft(p.overrides);
      },
      (e: Error) => setErr(e.message),
    );
  }, []);
  if (!prefs) {
    return (
      <section className="card settings-card" id="models" aria-labelledby="models-h">
        <header className="sc-head"><h2 id="models-h">Models &amp; cost</h2></header>
        {err ? <p className="form-error" role="alert">{err}</p> : <p className="muted">Loading…</p>}
        {usage}
      </section>
    );
  }
  const max = prefs.effective.maxFixRounds.max;
  const dirty = !same(draft, prefs.overrides);
  const save = async (value: PreferenceOverrides, label?: string) => {
    setBusy(true);
    setErr(null);
    setMsg(null);
    try {
      const p = await api.putPreferences(value);
      setPrefs(p);
      setDraft(p.overrides);
      setMsg(label ? `${label} applied. New chats and runs you start use it.` : 'Saved. New chats and runs you start use it.');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const defaultOf = (role: StageRole | 'chat') => {
    // What the factory default is, i.e. what applies once this row is reset.
    const e = role === 'chat' ? prefs.effective.chatModel : prefs.effective.pipelineModels[role];
    return e.source === 'default' ? e.value : null;
  };
  const row = (role: StageRole | 'chat') => {
    const value = role === 'chat' ? draft.chatModel : draft.pipelineModels[role] ?? null;
    const set = (v: string | null) =>
      setDraft((d) => (role === 'chat' ? { ...d, chatModel: v } : { ...d, pipelineModels: { ...d.pipelineModels, [role]: v ?? undefined } }));
    const def = defaultOf(role);
    return (
      <div key={role} className="pref-row">
        <label htmlFor={`pref-${role}`}>{role}</label>
        <input
          id={`pref-${role}`}
          className="mono"
          list="model-suggestions"
          value={value ?? ''}
          placeholder={def ? `default (${def})` : 'default'}
          spellCheck={false}
          autoComplete="off"
          onChange={(e) => set(e.target.value.trim() ? e.target.value : null)}
        />
        <span className={`pref-src ${value ? 'pref-src--user' : ''}`}>{value ? 'your choice' : 'default'}</span>
        <button type="button" className="btn btn--ghost btn--sm" disabled={!value} onClick={() => set(null)} aria-label={`Reset ${role} to the default`}>
          reset
        </button>
      </div>
    );
  };
  const rounds = prefs.effective.maxFixRounds;
  return (
    <section className="card settings-card" id="models" aria-labelledby="models-h">
      <header className="sc-head">
        <h2 id="models-h">Models &amp; cost</h2>
        <span className="muted small">for agents you start</span>
      </header>
      <p>
        Every chat and pipeline run you start runs on <strong>your</strong> Claude account and is billed to it. Choose cheaper models here — an alias
        ({prefs.suggestions.join(', ')}) or a full model id. Empty means the factory default. A run keeps the models and fix rounds it started with.
      </p>
      {usage}
      <div className="row pref-presets" role="group" aria-label="Presets">
        {presets(max).map((p) => (
          <button key={p.name} type="button" className="btn btn--sm" title={p.help} disabled={busy} onClick={() => void save(p.value, p.name)}>
            {p.name}
          </button>
        ))}
        <span className="muted small">Economy: Sonnet for chat and spec, Haiku reviewers, one fix round.</span>
      </div>
      <datalist id="model-suggestions">
        {prefs.suggestions.map((m) => <option key={m} value={m} />)}
      </datalist>
      <div className="pref-grid">
        {row('chat')}
        {ROLES.map(row)}
        <div className="pref-row">
          <label htmlFor="pref-rounds">fix rounds</label>
          <select
            id="pref-rounds"
            value={draft.maxFixRounds == null ? '' : String(draft.maxFixRounds)}
            onChange={(e) => setDraft((d) => ({ ...d, maxFixRounds: e.target.value === '' ? null : Number(e.target.value) }))}
          >
            <option value="">default ({max})</option>
            {Array.from({ length: max + 1 }, (_, n) => (
              <option key={n} value={n}>{n === 0 ? '0 — no fix rounds' : n}</option>
            ))}
            {draft.maxFixRounds != null && draft.maxFixRounds > max && <option value={draft.maxFixRounds}>{draft.maxFixRounds} (above the maximum)</option>}
          </select>
          <span className={`pref-src ${draft.maxFixRounds != null ? 'pref-src--user' : ''}`}>{draft.maxFixRounds != null ? 'your choice' : 'default'}</span>
          <button type="button" className="btn btn--ghost btn--sm" disabled={draft.maxFixRounds == null} onClick={() => setDraft((d) => ({ ...d, maxFixRounds: null }))} aria-label="Reset fix rounds to the default">
            reset
          </button>
        </div>
      </div>
      <p className="muted small">
        Fix rounds: how often the builder may answer reviewer changes before a human decides (0–{max}; the factory allows at most {max}). 0 sends any requested change straight to you.
      </p>
      {rounds.clamped && (
        <Notice tone="info" title="Fix rounds capped">
          You chose {prefs.overrides.maxFixRounds}, but the factory now allows at most {max}; your runs use {rounds.value}.
        </Notice>
      )}
      {err && <p className="form-error" role="alert">{err}</p>}
      {msg && !dirty && <p className="form-ok" role="status">{msg}</p>}
      <div className="row">
        <button className="btn btn--primary" disabled={!dirty || busy} onClick={() => void save(draft)}>Save models</button>
        {dirty && <button className="btn btn--ghost" onClick={() => setDraft(prefs.overrides)}>Revert</button>}
      </div>
    </section>
  );
}
