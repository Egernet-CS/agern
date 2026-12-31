import { ApiError, type Api, type Channel, type ChannelHandlers } from './api';
import { recentlyActive } from '../lib/activity';
import { deviceKeyId, forgetDeviceSession, prove, proven, publicKey } from '../lib/device';
import { untilKnown } from '../lib/stepUp';
import type { FactoryEvent, FeedFrame } from './types';

/** Real backend client. Cookie auth; every request carries a proof of this computer, a mutating one the CSRF header too. */

function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const text = body === undefined ? undefined : JSON.stringify(body);
  return proven(method, path, text, (proof) => send<T>(method, path, text, proof));
}

async function send<T>(method: string, path: string, body: string | undefined, proof: Record<string, string>, as: 'json' | 'blob' = 'json'): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json', ...proof };
  if (method !== 'GET') headers['X-Factory-Request'] = '1';
  // Polling of a page nobody uses must not keep the session alive.
  if (!recentlyActive()) headers['X-Agern-Background'] = '1';
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  let res: Response;
  try {
    res = await fetch(path, {
      method,
      headers,
      credentials: 'include',
      body,
    });
  } catch {
    throw new ApiError(0, 'network', 'The factory server could not be reached.');
  }
  if (res.status === 204 || res.status === 202) return undefined as T;
  if (as === 'blob' && res.ok) return (await res.blob()) as T;
  const text = await res.text();
  let data: unknown = undefined;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = undefined;
    }
  }
  if (!res.ok) {
    const err = (data as { error?: { code?: string; message?: string; lockedUntil?: string } } | undefined)?.error;
    throw new ApiError(res.status, err?.code ?? `http_${res.status}`, err?.message ?? res.statusText ?? 'Request failed', err?.lockedUntil ?? null);
  }
  return data as T;
}

const enc = encodeURIComponent;

/** Raw-body upload with progress (fetch cannot report upload progress). [body]: a file or a slice of one. */
type UploadOptions = { onProgress?: (loaded: number, total: number) => void; signal?: AbortSignal; method?: 'POST' | 'PUT' };
const upload = <T>(path: string, body: Blob, opts?: UploadOptions): Promise<T> =>
  proven(opts?.method ?? 'POST', path, body, (proof) => sendUpload<T>(path, body, proof, opts));

function sendUpload<T>(path: string, body: Blob, proof: Record<string, string>, opts?: UploadOptions): Promise<T> {
  return new Promise<T>((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open(opts?.method ?? 'POST', path);
    xhr.withCredentials = true;
    xhr.setRequestHeader('X-Factory-Request', '1');
    for (const [name, value] of Object.entries(proof)) xhr.setRequestHeader(name, value);
    xhr.setRequestHeader('Accept', 'application/json');
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.upload.onprogress = (e) => opts?.onProgress?.(e.loaded, e.lengthComputable ? e.total : body.size);
    xhr.onload = () => {
      let data: unknown;
      try {
        data = xhr.responseText ? JSON.parse(xhr.responseText) : undefined;
      } catch {
        data = undefined;
      }
      if (xhr.status >= 200 && xhr.status < 300) resolve(data as T);
      else {
        const err = (data as { error?: { code?: string; message?: string } } | undefined)?.error;
        reject(new ApiError(xhr.status, err?.code ?? `http_${xhr.status}`, err?.message ?? (xhr.status === 413 ? 'The file is too large.' : 'Upload failed')));
      }
    };
    xhr.onerror = () => reject(new ApiError(0, 'network', 'The upload did not reach the factory server.'));
    xhr.onabort = () => reject(new ApiError(0, 'aborted', 'Upload cancelled'));
    if (opts?.signal?.aborted) {
      reject(new ApiError(0, 'aborted', 'Upload cancelled'));
      return;
    }
    opts?.signal?.addEventListener('abort', () => xhr.abort());
    xhr.send(body);
  });
}
const get = <T>(p: string) => request<T>('GET', p);
const post = <T>(p: string, b?: unknown) => request<T>('POST', p, b ?? {});
const put = <T>(p: string, b: unknown) => request<T>('PUT', p, b);
const del = <T>(p: string) => request<T>('DELETE', p);

function wsUrl(path: string): string {
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  return `${proto}//${location.host}${path}`;
}

/** Opens a socket. No header of ours goes with it, so the proof is offered as its second protocol; never in the address. */
function openSocket<T>(path: string, handlers: ChannelHandlers<T>): Channel {
  let ws: WebSocket | null = null;
  let closedByUs = false;
  const open = async () => {
    const proof = await untilKnown(() => prove('GET', path));
    if (closedByUs) return;
    ws = new WebSocket(wsUrl(path), ['agern', proof]);
    ws.onopen = () => handlers.onOpen?.();
    ws.onmessage = (m) => {
      try {
        handlers.onFrame(JSON.parse(typeof m.data === 'string' ? m.data : '') as T);
      } catch {
        // ignore malformed frames
      }
    };
    ws.onclose = (e) => {
      // A browser does not say why: the next attempt asks the server which session this is and whether it knows us.
      forgetDeviceSession();
      if (!closedByUs) handlers.onClose?.({ code: e.code, reason: e.reason });
    };
  };
  open().catch((e: unknown) => {
    if (!closedByUs) handlers.onClose?.({ code: e instanceof ApiError && e.status === 401 ? 4401 : 1006, reason: (e as Error).message });
  });
  return {
    close() {
      closedByUs = true;
      ws?.close();
    },
  };
}

/** A download the browser saves itself, as it arrives. The answer is an attachment, so the page stays. */
function submitForm(path: string, proof: string) {
  const form = document.createElement('form');
  form.method = 'post';
  form.action = path;
  const field = document.createElement('input');
  field.type = 'hidden';
  field.name = 'proof';
  field.value = proof;
  form.append(field);
  document.body.append(form);
  form.submit();
  form.remove();
}

export const httpApi: Api = {
  health: () => get('/api/health'),
  githubStatus: (opts) => get('/api/github/status' + (opts?.brief ? '?brief=1' : '')),
  providers: () => get('/api/auth/providers'),
  login: (username, password) => post('/api/auth/login', { username, password }),
  totp: async (code) => post('/api/auth/totp', { code, deviceKey: await publicKey() }),
  totpEnroll: async (code) => post('/api/auth/totp/enroll', { code, deviceKey: await publicKey() }),
  regenerateRecoveryCodes: (code) => post('/api/me/recovery-codes', { code }),
  resetTwoFactor: (id) => post(`/api/admin/users/${enc(id)}/reset-2fa`),
  mcpTokens: () => get('/api/me/mcp-tokens'),
  createMcpToken: (body) => post('/api/me/mcp-tokens', body),
  revokeMcpToken: (id) => del(`/api/me/mcp-tokens/${enc(id)}`),
  adminMcpTokens: () => get('/api/admin/mcp-tokens'),
  adminRevokeMcpToken: (id) => del(`/api/admin/mcp-tokens/${enc(id)}`),
  logout: () => post('/api/auth/logout'),
  stepUp: (code) => post('/api/auth/step-up', { code }),
  registerDevice: async (code) => {
    const deviceKey = await publicKey();
    if (!deviceKey) throw new ApiError(0, 'no_device_key', 'This browser cannot make a key for this computer. Use another browser.');
    await post('/api/auth/device', { code, deviceKey });
  },
  knownDevices: async () => get(`/api/me/devices?key=${await deviceKeyId()}`),
  removeDevice: (id) => del(`/api/me/devices/${enc(id)}`),
  webSessions: () => get('/api/me/sessions'),
  endWebSession: (id) => del(`/api/me/sessions/${enc(id)}`),
  endAllWebSessions: () => del('/api/me/sessions'),
  replaceTwoFactor: () => post('/api/me/two-factor'),
  confirmTwoFactor: (code) => post('/api/me/two-factor/confirm', { code }),
  setUserDisabled: (id, disabled) => post(`/api/admin/users/${enc(id)}/${disabled ? 'disable' : 'enable'}`),
  auditLog: (q) => {
    const p = new URLSearchParams();
    if (q.before !== undefined) p.set('before', String(q.before));
    if (q.user) p.set('user', q.user);
    if (q.event) p.set('event', q.event);
    return get(`/api/admin/audit?${p}`);
  },
  blockedRepositories: () => get('/api/admin/repositories'),
  decideRepository: (name, githubId, decision) => post(`/api/admin/repositories/${enc(name)}`, { githubId, decision }),
  me: () => get('/api/me'),
  putClaudeCredential: (kind, value) => put('/api/me/claude-credential', { kind, value }),
  deleteClaudeCredential: () => del('/api/me/claude-credential'),
  putGithubToken: (token) => put('/api/me/github-token', { token }),
  deleteGithubToken: () => del('/api/me/github-token'),
  putImageProvider: (provider, model, apiKey) => put('/api/me/image-provider', { provider, model, apiKey }),
  deleteImageProvider: () => del('/api/me/image-provider'),
  startCodexLogin: () => post('/api/me/image-provider/codex/login'),
  codexLogin: () => get('/api/me/image-provider/codex/login'),
  cancelCodexLogin: () => del('/api/me/image-provider/codex/login'),
  preferences: () => get('/api/me/preferences'),
  putPreferences: (p) => put('/api/me/preferences', p),
  usage: () => get('/api/me/usage'),

  projects: () => get('/api/projects'),
  project: (repo) => get(`/api/projects/${enc(repo)}`),
  newProjectOptions: () => get('/api/project-options'),
  createProject: (body) => post('/api/projects', body),
  setProjectIcon: (repo, file) => upload(`/api/projects/${enc(repo)}/icon`, file, { method: 'PUT' }),
  setProjectIconFromRepository: (repo, path) => post(`/api/projects/${enc(repo)}/icon/from-repository`, { path }),
  deleteProjectIcon: (repo) => del(`/api/projects/${enc(repo)}/icon`),
  setProjectSettings: (repo, settings) => put(`/api/projects/${enc(repo)}/settings`, settings),
  issues: (repo, state = 'open') => get(`/api/projects/${enc(repo)}/issues?state=${state}`),
  issue: (repo, n) => get(`/api/projects/${enc(repo)}/issues/${n}`),
  createIssue: (repo, body) => post(`/api/projects/${enc(repo)}/issues`, body),

  releases: (repo) => get(`/api/projects/${enc(repo)}/releases`),
  release: (id) => get(`/api/releases/${enc(id)}`),
  releaseTotals: (id) => get(`/api/releases/${enc(id)}/totals`),
  releaseBuilding: (id) => get(`/api/releases/${enc(id)}/building`),
  createRelease: (repo, body) => post(`/api/projects/${enc(repo)}/releases`, body),
  updateRelease: (id, body) => put(`/api/releases/${enc(id)}`, body),
  deleteRelease: (id) => del(`/api/releases/${enc(id)}`),
  assignIssues: (repo, issueNumbers, releaseId, pullNumbers) =>
    post(`/api/projects/${enc(repo)}/releases/assign`, pullNumbers?.length ? { issueNumbers, releaseId, pullNumbers } : { issueNumbers, releaseId }),
  reorderRelease: (id, issueNumbers) => put(`/api/releases/${enc(id)}/issues/order`, { issueNumbers }),
  startRelease: (id) => post(`/api/releases/${enc(id)}/start`),
  pauseRelease: (id) => post(`/api/releases/${enc(id)}/pause`),
  resumeRelease: (id) => post(`/api/releases/${enc(id)}/resume`),
  giveUpReleaseNetwork: (id) => post(`/api/releases/${enc(id)}/network/give-up`),
  cancelRelease: (id) => post(`/api/releases/${enc(id)}/cancel`),
  retryReleaseIssue: (id, issueNumber, mode) => post(`/api/releases/${enc(id)}/issues/${issueNumber}/retry`, mode ? { mode } : {}),
  releaseIssueRetryOptions: (id, issueNumber) => get(`/api/releases/${enc(id)}/issues/${issueNumber}/retry`),
  approveRelease: (id, despiteChecks, approvalKey) =>
    post(`/api/releases/${enc(id)}/approve`, { ...(despiteChecks ? { despiteChecks: true } : {}), ...(approvalKey ? { approvalKey } : {}) }),
  withdrawReleaseApproval: (id) => del(`/api/releases/${enc(id)}/approval`),
  checkRelease: (id) => post(`/api/releases/${enc(id)}/check`),
  retryReleaseTag: (id) => post(`/api/releases/${enc(id)}/tag`),
  syncRelease: (id) => post(`/api/releases/${enc(id)}/sync`),
  setReleaseMode: (id, mode) => put(`/api/releases/${enc(id)}/mode`, { mode }),
  scheduleRelease: (id, startAt) => put(`/api/releases/${enc(id)}/schedule`, { startAt }),
  cancelReleaseSchedule: (id) => del(`/api/releases/${enc(id)}/schedule`),

  sandboxStatus: (repo) => get(`/api/projects/${enc(repo)}/sandbox`),
  approveSandbox: (repo, sha256) => post(`/api/projects/${enc(repo)}/sandbox/approval`, { sha256 }),
  revokeSandboxApproval: (repo) => del(`/api/projects/${enc(repo)}/sandbox/approval`),
  sandboxes: () => get('/api/admin/sandboxes'),
  upgradeStatus: () => get('/api/admin/upgrade'),
  pendingSandboxes: () => get('/api/admin/sandboxes/pending'),
  stopSandbox: (runId) => del(`/api/admin/sandboxes/${enc(runId)}`),
  removePreparedImages: () => del('/api/admin/sandboxes/prepared'),

  deployStatus: (repo) => get(`/api/projects/${enc(repo)}/deploy`),
  approveDeploy: (repo, sha256) => post(`/api/projects/${enc(repo)}/deploy/approval`, { sha256 }),
  revokeDeployApproval: (repo) => del(`/api/projects/${enc(repo)}/deploy/approval`),
  generateDeployKey: (repo) => post(`/api/projects/${enc(repo)}/deploy/key`),
  rotateDeployKey: (repo) => post(`/api/projects/${enc(repo)}/deploy/key/rotate`),
  checkDeployTarget: (repo, target) => post(`/api/projects/${enc(repo)}/deploy/targets/${enc(target)}/check`),

  getSandboxVm: (repo) => get(`/api/projects/${enc(repo)}/sandbox-vm`),
  approveSandboxVm: (repo, sha256) => post(`/api/projects/${enc(repo)}/sandbox-vm/approval`, { sha256 }),
  revokeSandboxVm: (repo) => del(`/api/projects/${enc(repo)}/sandbox-vm/approval`),
  checkSandboxVm: (repo) => post(`/api/projects/${enc(repo)}/sandbox-vm/check`),
  releaseSandboxVmLease: (repo) => del(`/api/projects/${enc(repo)}/sandbox-vm/lease`),
  startSandboxVmPreview: (runId) => post(`/api/runs/${enc(runId)}/sandbox-vm/preview`),
  releaseSandboxVmPreview: (runId) => del(`/api/runs/${enc(runId)}/sandbox-vm/preview`),

  projectFiles: (repo) => get(`/api/projects/${enc(repo)}/files`),
  createProjectFileUpload: (repo, body) => post(`/api/projects/${enc(repo)}/file-uploads`, body),
  projectFileUpload: (repo, id) => get(`/api/projects/${enc(repo)}/file-uploads/${enc(id)}`),
  putProjectFileChunk: (repo, id, offset, chunk, opts) =>
    upload(`/api/projects/${enc(repo)}/file-uploads/${enc(id)}?offset=${offset}`, chunk, { ...opts, method: 'PUT' }),
  completeProjectFileUpload: (repo, id) => post(`/api/projects/${enc(repo)}/file-uploads/${enc(id)}/complete`),
  cancelProjectFileUpload: (repo, id) => del(`/api/projects/${enc(repo)}/file-uploads/${enc(id)}`),
  updateProjectFile: (repo, id, body) => put(`/api/projects/${enc(repo)}/files/${enc(id)}`, body),
  deleteProjectFile: (repo, id) => del(`/api/projects/${enc(repo)}/files/${enc(id)}`),
  file: (url) => proven('GET', url, undefined, (proof) => send<Blob>('GET', url, undefined, proof, 'blob')),
  downloadProjectFile: (repo, id) => {
    const path = `/api/projects/${enc(repo)}/files/${enc(id)}/content`;
    return proven('POST', path, undefined, async (proof) => submitForm(path, proof['X-Agern-Proof']));
  },
  projectFileUrl: (repo, id) => `/api/projects/${enc(repo)}/files/${enc(id)}/content`,
  setProjectFileManagers: (repo, usernames) => put(`/api/projects/${enc(repo)}/file-managers`, { usernames }),
  adminProjectFiles: () => get('/api/admin/project-files'),
  adminDeleteProjectFiles: (repo) => del(`/api/admin/project-files/${enc(repo)}`),

  projectRuns: (repo) => get(`/api/projects/${enc(repo)}/runs`),
  startRun: (repo, issueNumber) => post(`/api/projects/${enc(repo)}/runs`, { issueNumber }),
  startReviewRun: (repo, prNumber) => post(`/api/projects/${enc(repo)}/review-runs`, { prNumber }),
  createMemberLabels: (repo) => post(`/api/projects/${enc(repo)}/workspace/labels`, {}),
  runs: (filter = {}) => {
    const q = new URLSearchParams();
    if (filter.active) q.set('active', 'true');
    if (filter.status?.length) q.set('status', filter.status.join(','));
    const qs = q.toString();
    return get(`/api/runs${qs ? `?${qs}` : ''}`);
  },
  run: (id) => get(`/api/runs/${enc(id)}`),
  runTotals: (id) => get(`/api/runs/${enc(id)}/totals`),
  approveRun: (id, closeIssue, target) =>
    post(`/api/runs/${enc(id)}/approve`, closeIssue === undefined && !target ? undefined : { ...(closeIssue === undefined ? {} : { closeIssue }), ...target }),
  confirmations: () => get('/api/confirmations'),
  confirmationDiff: (id) => get(`/api/confirmations/${enc(id)}/diff`),
  confirm: (id) => post(`/api/confirmations/${enc(id)}/confirm`),
  decline: (id) => post(`/api/confirmations/${enc(id)}/decline`),
  setRunPartial: (id, partial) => put(`/api/runs/${enc(id)}/partial`, { partial }),
  setBlocker: (id, n, state, note) => put(`/api/runs/${enc(id)}/blockers/${n}`, note === undefined ? { state } : { state, note }),
  // 202 Accepted: request() drops that body, so the run is read again (it shows the check running).
  startBlockerCheck: async (id, n) => {
    await post(`/api/runs/${enc(id)}/blockers/${n}/check`);
    return get(`/api/runs/${enc(id)}`);
  },
  stopBlockerCheck: (id, n) => del(`/api/runs/${enc(id)}/blockers/${n}/check`),
  updateRun: (id) => post(`/api/runs/${enc(id)}/update`),
  mergeAnywayRun: (id, headSha) => post(`/api/runs/${enc(id)}/merge-anyway`, { headSha }),
  runWorkflowDiff: (id) => get(`/api/runs/${enc(id)}/workflow-review`),
  decideRunWorkflows: (id, key, allow) => post(`/api/runs/${enc(id)}/workflow-review/${allow ? 'approve' : 'reject'}`, { key }),
  cancelRun: (id) => post(`/api/runs/${enc(id)}/cancel`),
  retryRunNow: (id) => post(`/api/runs/${enc(id)}/network/retry`),
  giveUpRun: (id) => post(`/api/runs/${enc(id)}/network/give-up`),
  talkToRun: (id, text) => post(`/api/runs/${enc(id)}/conversation`, { text }),
  reviewRun: (id) => post(`/api/runs/${enc(id)}/review`),
  runRetryOptions: (id) => get(`/api/runs/${enc(id)}/retry`),
  retryRun: (id, mode) => post(`/api/runs/${enc(id)}/retry`, mode ? { mode } : {}),

  projectSessions: (repo, kind) => get(`/api/projects/${enc(repo)}/sessions${kind ? `?kind=${kind}` : ''}`),
  createChat: (repo, model) => post(`/api/projects/${enc(repo)}/sessions`, model ? { model } : {}),
  agents: (activeOnly = false) => get(`/api/agents${activeOnly ? '?active=true' : ''}`),
  session: (id) => get(`/api/sessions/${enc(id)}`),
  events: (id, after = 0, limit) =>
    get(`/api/sessions/${enc(id)}/events?after=${after}${limit ? `&limit=${limit}` : ''}`),
  sendInput: async (id, text, attachmentIds) => {
    await post(`/api/sessions/${enc(id)}/input`, attachmentIds?.length ? { text, attachmentIds } : { text });
  },
  sendToAgent: (id, text) => post(`/api/sessions/${enc(id)}/input`, { text }),
  uploadAttachment: (sessionId, file, opts) => upload(`/api/sessions/${enc(sessionId)}/attachments?name=${enc(file.name)}`, file, opts),
  deleteAttachment: (sessionId, id) => del(`/api/sessions/${enc(sessionId)}/attachments/${enc(id)}`),
  sessionImages: (id) => get(`/api/sessions/${enc(id)}/images`),
  issueImages: (repo, n) => get(`/api/projects/${enc(repo)}/issues/${n}/images`),
  selectImage: (id, issueNumber, name) => put(`/api/images/${enc(id)}/selection`, { issueNumber, name }),
  unselectImage: (id) => del(`/api/images/${enc(id)}/selection`),
  discardImage: (id) => del(`/api/images/${enc(id)}`),
  imageUrl: (id) => `/api/images/${enc(id)}`,
  screenshotUrl: (runId, id) => `/api/runs/${enc(runId)}/screenshots/${enc(id)}`,
  attachmentUrl: (sessionId, id, opts) => `/api/sessions/${enc(sessionId)}/attachments/${enc(id)}${opts?.preview ? '?preview=1' : ''}`,
  config: () => get('/api/config'),
  interrupt: (id) => post(`/api/sessions/${enc(id)}/interrupt`),
  stopSession: (id) => post(`/api/sessions/${enc(id)}/stop`),
  closeChat: (id) => del(`/api/sessions/${enc(id)}`),

  settings: () => get('/api/admin/settings'),
  putSettings: (s) => put('/api/admin/settings', s),
  users: () => get('/api/admin/users'),
  softwareRequests: () => get('/api/admin/software-requests'),
  resolveSoftwareRequest: (id, status, note) =>
    post(`/api/admin/software-requests/${enc(id)}`, note ? { status, note } : { status }),

  openSessionSocket: (id, after, handlers) =>
    openSocket<FactoryEvent>(`/api/ws/sessions/${enc(id)}?after=${after}`, handlers),
  openFeed: (handlers) => openSocket<FeedFrame>('/api/ws/feed', handlers),
};
