import { useEffect, useRef, useState } from 'react';
import { Link, Navigate } from 'react-router-dom';
import { api, ApiError, runRef, type AdminProjectFilesRepo, type AuditEntry, type BlockedRepository, type McpToken, type RunningSandbox, type Settings, type SoftwareRequest, type StageRole, type User } from '../api';
import { shortHash, shortImage } from '../components/sandbox/SandboxBits';
import { diskSize } from '../components/sandbox/prepared';
import { McpTokenTable, RevokeMcpTokenDialog } from '../components/ui/McpTokens';
import { Dialog, ErrorBox, Loading, Notice } from '../components/ui/ui';
import { VisibleText } from '../components/ui/VisibleText';
import { useAsync } from '../lib/async';
import { useMe } from '../lib/auth';
import { between, bytes, dateTime, timeAgo } from '../lib/format';
import { filesCount } from '../lib/projectFiles';
import { useFeedReconnects, useSandboxesFeed } from '../lib/realtime';
import { useNow } from '../lib/useNow';

const MODELS = ['opus', 'sonnet', 'haiku', 'fable'];
const ROLES: StageRole[] = ['spec-writer', 'builder', 'security', 'ux', 'ui-design', 'code', 'approver'];

export function AdminPage() {
  const me = useMe();
  useEffect(() => {
    document.title = 'Admin · Agern';
  }, []);
  if (!me.isAdmin) return <Navigate to="/" replace />;
  return (
    <div className="page">
      <h1 className="page-title">Admin</h1>
      <UpgradesCard />
      <div className="admin-grid">
        <SettingsCard />
        <RequestsCard />
      </div>
      <SandboxesCard />
      <ProjectFilesCard />
      <RepositoriesCard />
      <UsersCard />
      <McpTokensCard />
      <AuditCard />
    </div>
  );
}

function ModelSelect({ id, value, onChange }: { id: string; value: string; onChange: (v: string) => void }) {
  const opts = MODELS.includes(value) ? MODELS : [...MODELS, value];
  return (
    <select id={id} value={value} onChange={(e) => onChange(e.target.value)}>
      {opts.map((m) => <option key={m} value={m}>{m}</option>)}
    </select>
  );
}

function SettingsCard() {
  const q = useAsync(() => api.settings(), []);
  const [draft, setDraft] = useState<Settings | null>(null);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const [err, setErr] = useState<string | null>(null);
  useEffect(() => {
    if (q.data) setDraft(q.data);
  }, [q.data]);
  if (q.error) return <ErrorBox error={q.error} retry={q.reload} />;
  if (!draft) return <section className="card"><Loading /></section>;
  const dirty = JSON.stringify(draft) !== JSON.stringify(q.data);
  const save = async () => {
    setBusy(true);
    setErr(null);
    try {
      q.setData(() => draft);
      setDraft(await api.putSettings(draft));
      setMsg('Saved. Applies to agents started from now on.');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  return (
    <section className="card settings-card" aria-labelledby="as-h">
      <header className="sc-head"><h2 id="as-h">Factory settings</h2></header>
      <label className="toggle">
        <input type="checkbox" checked={draft.agentsMayInstallSoftware} onChange={(e) => setDraft({ ...draft, agentsMayInstallSoftware: e.target.checked })} />
        <span className="toggle-ui" aria-hidden />
        <span>
          <strong>Agents may install software</strong>
          <span className="muted small block">
            {draft.agentsMayInstallSoftware ? 'Agents can install system-wide packages themselves.' : 'Agents are told not to; they file a request below instead (factory_request_software).'}
          </span>
        </span>
      </label>
      <h3 className="sd-h">Default models <span className="muted">(used when a user has not chosen their own)</span></h3>
      <p className="muted small">Each user can choose their own models and fix rounds under Settings → Models &amp; cost; agents run on their own Claude account.</p>
      <div className="form-grid">
        <label htmlFor="m-chat">chat</label>
        <ModelSelect id="m-chat" value={draft.chatModel} onChange={(v) => setDraft({ ...draft, chatModel: v })} />
        {ROLES.map((r) => (
          <FragmentRow key={r} role={r} value={draft.pipelineModels[r]} onChange={(v) => setDraft({ ...draft, pipelineModels: { ...draft.pipelineModels, [r]: v } })} />
        ))}
        <label htmlFor="m-rounds">default and maximum fix rounds</label>
        <input id="m-rounds" type="number" min={0} max={10} value={draft.maxFixRounds} onChange={(e) => setDraft({ ...draft, maxFixRounds: Math.min(10, Math.max(0, Number(e.target.value))) })} />
      </div>
      {err && <p className="form-error" role="alert">{err}</p>}
      {msg && !dirty && <p className="form-ok" role="status">{msg}</p>}
      <div className="row">
        <button className="btn btn--primary" disabled={!dirty || busy} onClick={() => void save()}>Save settings</button>
        {dirty && <button className="btn btn--ghost" onClick={() => setDraft(q.data!)}>Revert</button>}
      </div>
    </section>
  );
}

function FragmentRow({ role, value, onChange }: { role: StageRole; value: string; onChange: (v: string) => void }) {
  return (
    <>
      <label htmlFor={`m-${role}`}>{role}</label>
      <ModelSelect id={`m-${role}`} value={value} onChange={onChange} />
    </>
  );
}

function RequestsCard() {
  const q = useAsync(() => api.softwareRequests(), []);
  const [notes, setNotes] = useState<Record<string, string>>({});
  const resolve = async (r: SoftwareRequest, status: SoftwareRequest['status']) => {
    const updated = await api.resolveSoftwareRequest(r.id, status, notes[r.id] || undefined);
    q.setData((d) => d?.map((x) => (x.id === r.id ? updated : x)));
  };
  const pending = (q.data ?? []).filter((r) => r.status === 'pending');
  const done = (q.data ?? []).filter((r) => r.status !== 'pending');
  return (
    <section className="card settings-card" aria-labelledby="sr-h">
      <header className="sc-head">
        <h2 id="sr-h">Software requests</h2>
        <span className="muted small">{pending.length} pending</span>
      </header>
      {q.loading && !q.data && <Loading />}
      {q.error && <ErrorBox error={q.error} retry={q.reload} />}
      <p className="muted small req-hint">
        Tools a project needs only to build or test (SDKs, browsers, a development database) can go in the project’s <code>.agern/sandbox.yml</code> instead — an image and a setup script, approved per project — rather than being installed on the host for everyone.
      </p>
      {q.data && pending.length === 0 && <p className="muted">No open requests. Install them by hand on the factory machine, then mark them here.</p>}
      <ul className="req-list">
        {pending.map((r) => (
          <li key={r.id} className="req">
            <div className="req-top">
              <code className="req-name">{r.name}</code>
              <span className="muted small">{r.repo} · {r.requestedBy} · {timeAgo(r.createdAt)}</span>
            </div>
            <p className="req-reason">{r.reason}</p>
            <div className="req-actions">
              <input placeholder="note (optional)" aria-label={`Note for ${r.name}`} value={notes[r.id] ?? ''} onChange={(e) => setNotes({ ...notes, [r.id]: e.target.value })} />
              <button className="btn btn--sm btn--primary" onClick={() => void resolve(r, 'installed')}>Mark installed</button>
              <button className="btn btn--sm btn--ghost" onClick={() => void resolve(r, 'denied')}>Deny</button>
            </div>
          </li>
        ))}
      </ul>
      {done.length > 0 && (
        <details className="req-done">
          <summary>{done.length} resolved</summary>
          <ul>
            {done.map((r) => (
              <li key={r.id}><code>{r.name}</code> <span className={`st st--${r.status === 'installed' ? 'done' : 'failed'}`}>{r.status}</span> <span className="muted small">{r.note}</span></li>
            ))}
          </ul>
        </details>
      )}
    </section>
  );
}

/** Running sandboxes (with Stop), the runtime's limits and the projects whose definitions wait for an approval. */
/** The automatic upgrade the server knows about and what it waits for (docs/ARCHITECTURE.md §9 "Automatic upgrades"). */
function UpgradesCard() {
  const q = useAsync(() => api.upgradeStatus(), [], { pollMs: 30_000 });
  const now = useNow(30_000);
  const u = q.data;
  const channel = u?.channel ? ` (${u.channel} channel)` : '';
  return (
    <section className="card settings-card" aria-labelledby="upg-h">
      <header className="sc-head">
        <h2 id="upg-h">Upgrades</h2>
      </header>
      {q.loading && !u && <Loading />}
      {q.error && !u && <ErrorBox error={q.error} retry={q.reload} />}
      {u && (
        <div className="upg-body">
          <p className="muted small">Running version {u.runningVersion}</p>
          {u.state === 'available' && (
            <>
              <p>Version {u.availableVersion} is available{channel}.</p>
              {u.waitingFor && <p className="muted">Waiting for {u.waitingFor}.</p>}
            </>
          )}
          {u.state === 'installing' && <p>Installing version {u.installingVersion}. Agern restarts in a moment.</p>}
          {u.state === 'none' && <p>Up to date. Last checked {timeAgo(u.checkedAt, now)}.</p>}
          {u.state === 'unknown' && (
            <p>
              No upgrade check has reported in the last 45 minutes. Automatic upgrades may be off: turn them on with{' '}
              <code>sudo agern auto-upgrade on</code>.
            </p>
          )}
          {u.failure && (
            <Notice tone="error" title={`The upgrade to version ${u.failure.version} failed ${timeAgo(u.failure.at, now)}: ${u.failure.message}`}>
              {u.pausedReleases.length > 0 && (
                <>
                  Paused:{' '}
                  {u.pausedReleases.map((r, i) => (
                    <span key={r.id}>
                      {i > 0 && ', '}
                      <Link to={`/p/${encodeURIComponent(r.repo)}/releases/${encodeURIComponent(r.id)}`}>
                        release {r.name} of {r.repo}
                      </Link>
                    </span>
                  ))}
                </>
              )}
            </Notice>
          )}
        </div>
      )}
    </section>
  );
}

function SandboxesCard() {
  const reconnects = useFeedReconnects();
  // Live: the server announces every sandbox container that comes or goes (admins only); the slow poll is a fallback.
  const q = useAsync(() => api.sandboxes(), [reconnects], { pollMs: 60_000 });
  const debounce = useRef<number | null>(null);
  useSandboxesFeed(() => {
    if (debounce.current !== null) window.clearTimeout(debounce.current);
    debounce.current = window.setTimeout(() => {
      debounce.current = null;
      q.reload();
    }, 250);
  });
  useEffect(() => () => {
    if (debounce.current !== null) window.clearTimeout(debounce.current);
  }, []);
  const pending = useAsync(() => api.pendingSandboxes(), [reconnects]);
  const now = useNow(5000);
  const [target, setTarget] = useState<RunningSandbox | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const stop = async () => {
    if (!target) return;
    setBusy(true);
    setErr(null);
    try {
      const o = await api.stopSandbox(target.runId);
      q.setData(() => o);
      setTarget(null);
    } catch (e) {
      if (e instanceof ApiError && e.status === 404) {
        // Gone meanwhile (the run's build/review loop ended): nothing left to stop.
        q.reload();
        setTarget(null);
      } else setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const [removeOpen, setRemoveOpen] = useState(false);
  const [removing, setRemoving] = useState(false);
  const [removeErr, setRemoveErr] = useState<string | null>(null);
  /** Images still listed after a removal: in use by a running sandbox. */
  const [kept, setKept] = useState<number | null>(null);
  const removePrepared = async () => {
    setRemoving(true);
    setRemoveErr(null);
    try {
      const next = await api.removePreparedImages();
      q.setData(() => next);
      setKept(next.prepared.length);
      setRemoveOpen(false);
    } catch (e) {
      setRemoveErr((e as Error).message);
    } finally {
      setRemoving(false);
    }
  };
  const o = q.data;
  const used = o ? `${o.inUse} of ${o.limits.maxConcurrent} container${o.limits.maxConcurrent === 1 ? '' : 's'}` : '';
  return (
    <section className="card settings-card" aria-labelledby="sb-h">
      <header className="sc-head">
        <h2 id="sb-h">Sandboxes</h2>
        {o && <span className="muted small">{o.enabled ? `${used} in use` : 'switched off'}</span>}
      </header>
      {q.loading && !o && <Loading />}
      {q.error && !o && <ErrorBox error={q.error} retry={q.reload} />}
      {o && (
        <>
          {!o.enabled && (
            <Notice title="Sandboxes are switched off on this server">
              <code>FACTORY_SANDBOX=off</code>: runs build and test on the host. Definitions can still be approved.
            </Notice>
          )}
          {o.runtime === 'fake' && (
            <Notice tone="warn" title="Development runtime">
              <code>FACTORY_SANDBOX=fake</code>: sandbox commands only pretend to run.
            </Notice>
          )}
          <dl className="sbx-limits">
            <div>
              <dt>runtime</dt>
              <dd>{o.runtime === 'podman' ? 'rootless Podman' : o.runtime}</dd>
            </div>
            <div>
              <dt>in use</dt>
              <dd>
                <span className="sbx-meter" aria-hidden>
                  <span style={{ width: `${Math.min(100, (o.inUse / Math.max(1, o.limits.maxConcurrent)) * 100)}%` }} />
                </span>
                {used}
              </dd>
            </div>
            <div>
              <dt>per container</dt>
              <dd>
                up to {o.limits.maxCpus} CPUs · {o.limits.maxMemory}
              </dd>
            </div>
            <div>
              <dt>platforms</dt>
              <dd>up to {o.limits.maxPlatforms} per project</dd>
            </div>
            <div>
              <dt>command limit</dt>
              <dd>{o.limits.execTimeoutMinutes} min</dd>
            </div>
            {o.enabled && (
              <div>
                <dt>prepared images</dt>
                <dd>{o.limits.preparedMaxAgeDays > 0 ? `kept up to ${o.limits.preparedMaxAgeDays} day${o.limits.preparedMaxAgeDays === 1 ? '' : 's'}` : 'off'}</dd>
              </div>
            )}
            <div>
              <dt>registries</dt>
              <dd className="mono small">{o.limits.registries.join(', ')}</dd>
            </div>
          </dl>
          <p className="muted small sbx-slots-note">
            Every container that runs commands takes one slot: a run’s default image, each platform it tests on, and its review sandbox. Services do not take a slot, but use memory.
          </p>
          <h3 className="sd-h">
            Running <span className="muted">{o.sandboxes.length}</span>
          </h3>
          {o.sandboxes.length === 0 ? (
            <p className="muted">No sandbox exists right now. A run’s sandbox is created by its builder’s first sandbox command and removed when its build and review are over.</p>
          ) : (
            <ul className="req-list">
              {o.sandboxes.map((s) => (
                <li key={s.runId} className="req sbx-run">
                  <div className="req-top">
                    <span className="sbx-run-title">
                      {s.visible ? (
                        <Link to={`/p/${s.repo}/runs/${s.runId}`}>
                          <span className="mono muted">{s.kind === 'review' ? `Review of ${runRef(s)}` : runRef(s)}</span> {s.issueTitle}
                        </Link>
                      ) : (
                        <span className="mono">run {s.runId.slice(0, 8)} · {runRef(s)}</span>
                      )}
                    </span>
                    <button type="button" className="btn btn--sm btn--ghost btn--danger" onClick={() => (setErr(null), setTarget(s))} aria-label={`Stop the sandbox of run ${runRef(s)} in ${s.repo}`}>
                      Stop
                    </button>
                  </div>
                  <div className="sbx-run-meta muted small">
                    <span>{s.repo}</span>
                    <span>· {s.owner.username}</span>
                    <span>· {s.runStatus.replace('_', ' ')}</span>
                    <span>· up {between(s.createdAt, null, now)}</span>
                  </div>
                  <ul className="sbx-run-containers" aria-label="Containers">
                    {s.containers.map((c) => (
                      <li key={`${c.kind}-${c.platform}`}>
                        <span className="sbx-plat">{c.kind === 'review' ? 'review' : c.platform}</span> <code title={c.image}>{shortImage(c.image)}</code>
                      </li>
                    ))}
                    {s.containers.length === 0 && <li className="muted small">no command container right now</li>}
                  </ul>
                  <div className="sbx-run-spec">
                    {s.services.length > 0 && <span className="muted small">services {s.services.join(', ')}</span>}
                    {s.platforms.length > s.containers.filter((c) => c.kind !== 'review' && c.platform !== 'default').length && (
                      <span className="muted small">
                        platforms not started: {s.platforms.filter((p) => !s.containers.some((c) => c.platform === p)).join(', ')}
                      </span>
                    )}
                    <span className="muted small">
                      {s.slots} slot{s.slots === 1 ? '' : 's'} · {s.cpus} CPU{s.cpus === 1 ? '' : 's'} · {s.memory} per container · up to {s.memoryTotal} in all
                    </span>
                    <span className="muted small">definition {shortHash(s.sha256)}</span>
                  </div>
                </li>
              ))}
            </ul>
          )}
          {o.enabled && (
            <>
              <div className="sbx-prep-head">
                <h3 className="sd-h">
                  Prepared images <span className="muted">{o.prepared.length}</span>
                  {o.prepared.length > 0 && <span className="muted small sbx-prep-total"> · {diskSize(o.preparedBytes)}</span>}
                </h3>
                {o.prepared.length > 0 && (
                  <button type="button" className="btn btn--sm btn--ghost btn--danger" onClick={() => (setRemoveErr(null), setKept(null), setRemoveOpen(true))}>
                    Remove prepared images
                  </button>
                )}
              </div>
              {kept !== null && kept > 0 && (
                <p className="muted small" role="status">
                  {kept} prepared image{kept === 1 ? ' is' : 's are'} in use and {kept === 1 ? 'was' : 'were'} kept.
                </p>
              )}
              {o.prepared.length === 0 ? (
                <p className="muted">No prepared image yet. The first sandbox of a project runs its setup script and stores the result; later sandboxes start from it.</p>
              ) : (
                <ul className="sbx-prep-list" aria-label="Prepared images">
                  {o.prepared.map((p) => (
                    <li key={`${p.repo}-${p.platform}-${p.key}`} className={`sbx-prep${p.expired ? ' sbx-prep--expired' : ''}`}>
                      <div className="sbx-prep-top">
                        <span className="sbx-prep-repo">{p.repo}</span>
                        {p.platform !== 'default' && <span className="sbx-plat">{p.platform}</span>}
                        <code className="sbx-prep-key">{p.key}</code>
                        {p.expired && <span className="pill pill--idle sbx-prep-expired">expired</span>}
                      </div>
                      <div className="sbx-prep-meta muted small">
                        <span>
                          from <code title={p.baseImage}>{shortImage(p.baseImage)}</code>
                        </span>
                        <span>
                          · prepared <time dateTime={p.createdAt} title={dateTime(p.createdAt)}>{timeAgo(p.createdAt)}</time>
                        </span>
                        <span>· {diskSize(p.sizeBytes)}</span>
                      </div>
                    </li>
                  ))}
                </ul>
              )}
            </>
          )}
        </>
      )}
      <h3 className="sd-h">
        Waiting for approval {pending.data && <span className="muted">{pending.data.length}</span>}
      </h3>
      {pending.loading && !pending.data && <Loading label="Reading the projects’ sandbox definitions" />}
      {pending.error && !pending.data && <ErrorBox error={pending.error} retry={pending.reload} />}
      {pending.data && pending.data.length === 0 && <p className="muted">Every valid sandbox definition you can see is approved.</p>}
      {pending.data && pending.data.length > 0 && (
        <ul className="sbx-pending">
          {pending.data.map((p) => (
            <li key={p.repo}>
              <Link to={`/p/${p.repo}/sandbox`} className="run-row sbx-row sbx-row--escalate">
                <div className="rr-top">
                  <span className="rr-title">{p.repo}</span>
                </div>
                <div className="rr-bot">
                  <span className="pill pill--escalate">
                    <span className="pill-dot" aria-hidden />
                    {p.approvedSha256 ? 'changed' : 'needs approval'}
                  </span>
                  <span className="rr-line">
                    {shortImage(p.image)} · {p.approvedSha256 ? `approved ${shortHash(p.approvedSha256)}, now ${shortHash(p.sha256)}` : `version ${shortHash(p.sha256)}`}
                  </span>
                </div>
              </Link>
            </li>
          ))}
        </ul>
      )}
      <Dialog open={!!target} onClose={() => setTarget(null)} title={`Stop the sandbox of run ${target ? runRef(target) : ''}?`}>
        <div className="form">
          <p>
            Its containers and network are removed now, and so is the run’s review sandbox if it has one (cache volumes are kept); a command running in either is killed. The run
            itself continues: the next sandbox command of the builder or a UI reviewer creates a new sandbox.
          </p>
          {target && (
            <p className="muted small">
              {target.repo} · {target.owner.username} · <code>{target.image}</code>
            </p>
          )}
          {err && <p className="form-error" role="alert">{err}</p>}
          <div className="dialog-actions">
            <button type="button" className="btn btn--ghost" onClick={() => setTarget(null)} disabled={busy} autoFocus>
              Cancel
            </button>
            <button type="button" className="btn btn--danger" onClick={() => void stop()} disabled={busy}>
              {busy ? 'Stopping…' : 'Stop sandbox'}
            </button>
          </div>
        </div>
      </Dialog>
      <Dialog open={removeOpen} onClose={() => !removing && setRemoveOpen(false)} title="Remove the prepared images?">
        <div className="form">
          <p>
            Unused prepared images are removed now; the next sandbox of each project runs its setup script again and stores a new one. Images a running sandbox uses are kept.
          </p>
          {removeErr && <p className="form-error" role="alert">{removeErr}</p>}
          <div className="dialog-actions">
            <button type="button" className="btn btn--ghost" onClick={() => setRemoveOpen(false)} disabled={removing} autoFocus>
              Cancel
            </button>
            <button type="button" className="btn btn--danger" onClick={() => void removePrepared()} disabled={removing}>
              {removing ? 'Removing…' : 'Remove images'}
            </button>
          </div>
        </div>
      </Dialog>
    </section>
  );
}

/** The project files store: usage against the server's limit, per repository, with "Delete all files". */
function ProjectFilesCard() {
  const q = useAsync(() => api.adminProjectFiles(), []);
  const [target, setTarget] = useState<AdminProjectFilesRepo | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [done, setDone] = useState<string | null>(null);
  const remove = async () => {
    if (!target) return;
    setBusy(true);
    setErr(null);
    try {
      await api.adminDeleteProjectFiles(target.repo);
      setDone(`Deleted all files of ${target.repo}.`);
      setTarget(null);
      q.reload();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const o = q.data;
  return (
    <section className="card settings-card" aria-labelledby="pf-h">
      <header className="sc-head">
        <h2 id="pf-h">Project files</h2>
        {o && <span className="muted small">{bytes(o.totalBytes)} of {bytes(o.limits.maxTotalBytes)} used</span>}
      </header>
      <p className="muted small">
        Files projects need to build but must not commit (vendor SDKs, licences). Up to {o ? bytes(o.limits.maxFileBytes) : '…'} per file and {o ? bytes(o.limits.maxProjectBytes) : '…'} per project.
      </p>
      {q.loading && !o && <Loading />}
      {q.error && !o && <ErrorBox error={q.error} retry={q.reload} />}
      {done && <p className="form-ok" role="status">{done}</p>}
      {o && o.repos.length === 0 && <p className="muted">No project has files.</p>}
      {o && o.repos.length > 0 && (
        <div className="table-wrap">
          <table className="table pf-admin-table">
            <thead>
              <tr><th scope="col">repository</th><th scope="col" className="num">files</th><th scope="col" className="num">size</th><th scope="col"><span className="sr-only">actions</span></th></tr>
            </thead>
            <tbody>
              {o.repos.map((r) => (
                <tr key={r.repo}>
                  <td data-label="repository"><Link to={`/p/${r.repo}/files`} className="mono">{r.repo}</Link></td>
                  <td data-label="files" className="num">{r.files}</td>
                  <td data-label="size" className="num">{bytes(r.bytes)}</td>
                  <td>
                    <button type="button" className="btn btn--sm btn--ghost btn--danger" onClick={() => (setErr(null), setDone(null), setTarget(r))} aria-label={`Delete all files of ${r.repo}`}>
                      Delete all files
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <Dialog open={!!target} onClose={() => setTarget(null)} title={`Delete all files of ${target?.repo ?? ''}?`}>
        <p>
          All {filesCount(target?.files ?? 0)} of <strong>{target?.repo}</strong> ({bytes(target?.bytes ?? 0)}) and its open uploads are deleted. Runs that already started keep their copy;
          new runs and chats get none.
        </p>
        {err && <p className="form-error" role="alert">{err}</p>}
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setTarget(null)} data-autofocus>Cancel</button>
          <button className="btn btn--danger" onClick={() => void remove()} disabled={busy}>{busy ? 'Deleting…' : 'Delete all files'}</button>
        </div>
      </Dialog>
    </section>
  );
}

function UsersCard() {
  const me = useMe();
  const q = useAsync(() => api.users(), []);
  const [target, setTarget] = useState<User | null>(null);
  const [closing, setClosing] = useState<User | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const setClosed = async (u: User, closed: boolean) => {
    setErr(null);
    try {
      const saved = await api.setUserDisabled(u.id, closed);
      q.setData((d) => d?.map((x) => (x.id === saved.id ? saved : x)));
      setClosing(null);
    } catch (e) {
      setErr((e as Error).message);
    }
  };
  const reset = async () => {
    if (!target) return;
    setBusy(true);
    setErr(null);
    try {
      const u = await api.resetTwoFactor(target.id);
      q.setData((d) => d?.map((x) => (x.id === u.id ? u : x)));
      setTarget(null);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const yes = (b: boolean, label: string) => <span className={`flag ${b ? 'flag--on' : 'flag--off'}`}><span className="flag-dot" aria-hidden>{b ? '●' : '○'}</span> {label}</span>;
  return (
    <section className="card settings-card" aria-labelledby="u-h">
      <header className="sc-head"><h2 id="u-h">Users</h2><span className="muted small">{q.data?.length ?? ''} known</span></header>
      {q.loading && !q.data && <Loading />}
      {q.error && <ErrorBox error={q.error} retry={q.reload} />}
      {q.data && (
        <div className="table-wrap">
          <table className="table users-table">
            <thead>
              <tr><th scope="col">user</th><th scope="col">GitHub</th><th scope="col">Claude</th><th scope="col">2FA</th><th scope="col"><span className="sr-only">actions</span></th></tr>
            </thead>
            <tbody>
              {q.data.map((u) => (
                <tr key={u.id}>
                  <td data-label="user"><strong>{u.displayName}</strong> <span className="muted">{u.username}</span>{u.isAdmin && <span className="tag">admin</span>}{u.disabled ? <span className="tag">closed</span> : u.missing && <span className="tag" title="The login provider no longer knows this account">not in directory</span>}</td>
                  <td data-label="GitHub">{yes(u.hasGithubToken, u.githubLogin ? `@${u.githubLogin}` : 'none')}</td>
                  <td data-label="Claude">{yes(u.hasClaudeCredential, u.claudeCredentialKind === 'api_key' ? 'API key' : u.claudeCredentialKind === 'oauth_token' ? 'OAuth' : 'none')}</td>
                  <td data-label="2FA">
                    {u.twoFactorLockedUntil ? (
                      <span className="flag flag--locked" title={`Locked after too many wrong codes until ${new Date(u.twoFactorLockedUntil).toLocaleString()}`}>
                        <span className="flag-dot" aria-hidden>●</span> locked until {new Date(u.twoFactorLockedUntil).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                      </span>
                    ) : (
                      yes(u.twoFactorEnabled, u.twoFactorEnabled ? 'on' : 'enrols at next login')
                    )}
                  </td>
                  <td>
                    <button className="btn btn--sm btn--ghost btn--danger" disabled={!u.twoFactorEnabled && !u.twoFactorLockedUntil} onClick={() => setTarget(u)}>
                      Reset 2FA
                    </button>
                    {u.id !== me.id && (
                      <button className="btn btn--sm btn--ghost btn--danger" onClick={() => (u.disabled ? void setClosed(u, false) : setClosing(u))} aria-label={`${u.disabled ? 'Open' : 'Close'} the account of ${u.username}`}>
                        {u.disabled ? 'Open account' : 'Close account'}
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {err && !target && !closing && <p className="form-error" role="alert">{err}</p>}
      <Dialog open={!!closing} onClose={() => setClosing(null)} title={`Close the account of ${closing?.username ?? ''}?`}>
        <p>{closing?.displayName} is signed out everywhere, their agents stop, and their MCP tokens and stored credentials are not used any more. Nothing is deleted; you can open the account again.</p>
        <p className="muted small">Remove the person in the login provider too: that is what keeps them out for good.</p>
        {err && <p className="form-error" role="alert">{err}</p>}
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setClosing(null)}>Cancel</button>
          <button className="btn btn--danger" onClick={() => closing && void setClosed(closing, true)}>Close account</button>
        </div>
      </Dialog>
      <Dialog open={!!target} onClose={() => setTarget(null)} title={`Reset two-factor for ${target?.username ?? ''}?`}>
        <p>
          {target?.displayName} will have to set up an authenticator again at their next sign-in. Their recovery codes stop working and any lock is cleared.
          {target?.id === me.id && <strong> This is your own account.</strong>}
        </p>
        <p className="muted small">Only do this after confirming the person’s identity outside Agern. The reset is written to the audit log.</p>
        {err && <p className="form-error" role="alert">{err}</p>}
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setTarget(null)}>Cancel</button>
          <button className="btn btn--danger" onClick={() => void reset()} disabled={busy}>{busy ? 'Resetting…' : 'Reset 2FA'}</button>
        </div>
      </Dialog>
    </section>
  );
}

/**
 * Names on GitHub that now belong to another repository than the one Agern has data for (docs/ARCHITECTURE.md §4
 * "Repository identity"): nothing works there until an admin says which it is. Not shown while there are none.
 */
function RepositoriesCard() {
  const q = useAsync(() => api.blockedRepositories(), []);
  const [target, setTarget] = useState<{ repo: BlockedRepository; decision: 'same' | 'different' } | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  if (!q.data?.length && !q.error) return null;
  const decide = async () => {
    if (!target) return;
    setBusy(true);
    setErr(null);
    try {
      const left = await api.decideRepository(target.repo.name, target.repo.newId, target.decision);
      q.setData(() => left);
      setTarget(null);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusy(false);
    }
  };
  const held = (d: BlockedRepository['data']) =>
    [
      d.runs && `${d.runs} run${d.runs === 1 ? '' : 's'}`,
      d.releases && `${d.releases} release${d.releases === 1 ? '' : 's'}`,
      d.files && `${d.files} file${d.files === 1 ? '' : 's'}`,
      d.tokens && `${d.tokens} MCP token${d.tokens === 1 ? '' : 's'}`,
      d.settings && 'settings',
      d.deployKey && 'a deploy key',
      d.deployApproval && 'an approved deploy definition',
    ]
      .filter(Boolean)
      .join(', ') || 'old chats';
  return (
    <section className="card settings-card" aria-labelledby="ri-h">
      <header className="sc-head"><h2 id="ri-h">Replaced repositories</h2></header>
      <p>These names belong to another repository on GitHub than the one Agern has data for. Nobody can use them here until you decide.</p>
      {q.error && <ErrorBox error={q.error} retry={q.reload} />}
      <ul className="req-list">
        {q.data?.map((r) => (
          <li key={r.name} className="req">
            <div className="req-top">
              <code className="req-name">{r.name}</code>
              <span className="muted small">seen {timeAgo(r.since)} · GitHub id {r.knownId ?? 'not recorded'} → {r.newId}</span>
            </div>
            <p className="req-reason">Agern holds {held(r.data)} for the old one.</p>
            <div className="req-actions">
              <button className="btn btn--sm btn--ghost" onClick={() => setTarget({ repo: r, decision: 'same' })}>It is the same project</button>
              <button className="btn btn--sm btn--primary" onClick={() => setTarget({ repo: r, decision: 'different' })}>It is another project</button>
            </div>
          </li>
        ))}
      </ul>
      <Dialog open={!!target} onClose={() => setTarget(null)} title={target?.decision === 'same' ? `Give ${target.repo.name} everything of the old repository?` : `Start ${target?.repo.name ?? ''} from nothing?`}>
        {target?.decision === 'same' ? (
          <p>Everyone who can read the new repository sees the old data, and its approved deploy targets, deploy key and MCP tokens work for it. Do this only when you replaced the repository yourselves.</p>
        ) : (
          <p>The old runs, releases, files and settings are put aside under another name. Its deploy key, approvals and MCP tokens stop working. This cannot be undone here.</p>
        )}
        {err && <p className="form-error" role="alert">{err}</p>}
        <div className="dialog-actions">
          <button className="btn btn--ghost" onClick={() => setTarget(null)} disabled={busy}>Cancel</button>
          <button className="btn btn--danger" onClick={() => void decide()} disabled={busy}>{busy ? 'Working…' : target?.decision === 'same' ? 'Same project' : 'Another project'}</button>
        </div>
      </Dialog>
    </section>
  );
}

/** The audit log (docs/ARCHITECTURE.md §4 "Audit log"): who did what that matters, newest first. */
function AuditCard() {
  const [user, setUser] = useState('');
  const [event, setEvent] = useState('');
  const [filter, setFilter] = useState({ user: '', event: '' });
  const [rows, setRows] = useState<AuditEntry[]>([]);
  const [more, setMore] = useState(false);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<Error | null>(null);
  const load = async (f: { user: string; event: string }, before?: number) => {
    setBusy(true);
    setErr(null);
    try {
      const page = await api.auditLog({ ...f, before });
      setRows((r) => (before === undefined ? page : [...r, ...page]));
      setMore(page.length === 100);
    } catch (e) {
      setErr(e as Error);
    } finally {
      setBusy(false);
    }
  };
  useEffect(() => {
    void load(filter);
  }, [filter]);
  return (
    <section className="card settings-card" aria-labelledby="al-h">
      <header className="sc-head"><h2 id="al-h">Audit log</h2><span className="muted small">also in the server log</span></header>
      <form className="req-actions" onSubmit={(e) => (e.preventDefault(), setFilter({ user: user.trim(), event: event.trim() }))} aria-label="Filter the audit log">
        <input placeholder="user" aria-label="User" value={user} onChange={(e) => setUser(e.target.value)} />
        <input placeholder="event, e.g. login_failed" aria-label="Event" value={event} onChange={(e) => setEvent(e.target.value)} />
        <button className="btn btn--sm">Show</button>
      </form>
      {err && <ErrorBox error={err} retry={() => void load(filter)} />}
      {!err && !busy && rows.length === 0 && <p className="muted">Nothing found.</p>}
      {rows.length > 0 && (
        <div className="table-wrap">
          <table className="table" aria-label="Audit log">
            <thead>
              <tr><th scope="col">when</th><th scope="col">user</th><th scope="col">event</th><th scope="col">detail</th><th scope="col">from</th></tr>
            </thead>
            <tbody>
              {rows.map((r) => (
                <tr key={r.id}>
                  <td data-label="when">{dateTime(r.at)}</td>
                  <td data-label="user">{r.username ? <VisibleText text={r.username} /> : '–'}</td>
                  <td data-label="event"><code>{r.event}</code></td>
                  <td data-label="detail">{r.detail && <VisibleText text={r.detail} />}</td>
                  <td data-label="from" title={r.sessionId ? `session ${r.sessionId}` : undefined}><code>{r.remote ?? '–'}</code></td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {more && <button className="btn btn--sm btn--ghost" disabled={busy} onClick={() => void load(filter, rows[rows.length - 1].id)}>Older</button>}
    </section>
  );
}

/** Every user's personal MCP tokens (docs/ARCHITECTURE.md §7 "Personal tokens"), with revoke. */
function McpTokensCard() {
  const q = useAsync(() => api.adminMcpTokens(), []);
  const [target, setTarget] = useState<McpToken | null>(null);
  return (
    <section className="card settings-card" aria-labelledby="mt-h">
      <header className="sc-head"><h2 id="mt-h">Personal MCP tokens</h2><span className="muted small">{q.data?.length ?? ''} active</span></header>
      <p className="muted small">Tokens users created to reach this Agern from Claude on their own computers. Each acts as its user in one project.</p>
      {q.loading && !q.data && <Loading />}
      {q.error && <ErrorBox error={q.error} retry={q.reload} />}
      {q.data && q.data.length === 0 && <p className="muted">No personal tokens.</p>}
      {q.data && q.data.length > 0 && <McpTokenTable tokens={q.data} showUser onRevoke={setTarget} />}
      <RevokeMcpTokenDialog
        target={target}
        admin
        onClose={() => setTarget(null)}
        revoke={async (t) => {
          const left = await api.adminRevokeMcpToken(t.id);
          q.setData(() => left);
        }}
      />
    </section>
  );
}
