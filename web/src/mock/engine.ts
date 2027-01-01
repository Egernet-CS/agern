// In-memory simulation of the Agern backend. Only loaded when VITE_MOCK=1.
import { ACTIVE_RUN_STATUSES, MAX_BUILDING_RELEASES, MIN_BUILDING_RELEASES, PROJECT_ICON_MAX_BYTES, PROJECT_ICON_TYPES, STEERABLE_ROLES, isReleaseHeld } from '../api/types';
import type {
  AgentMessage,
  AgentSession,
  Attachment,
  CheckoutInfo,
  ClaudeUsage,
  FactoryEvent,
  FeedFrame,
  Issue,
  IssueKind,
  PreferenceOverrides,
  Project,
  ProjectSettings,
  GitHubReleaseMode,
  MergePolicy,
  Release,
  ReleaseBuilding,
  ReleaseChecks,
  ReleasePull,
  ReleasePullChecks,
  ReleaseEvent,
  ReleaseGate,
  ReleaseMode,
  RetryMode,
  RetryOptions,
  Run,
  RunEscalation,
  BlockerCheck,
  Finding,
  RunUpdate,
  Screenshot,
  PendingSandbox,
  PreparedImage,
  RunSandbox,
  RunningSandbox,
  SandboxApproval,
  SandboxDefinition,
  SandboxOverview,
  SandboxStatus,
  SessionKind,
  SessionStatus,
  Settings,
  SoftwareRequest,
  Stage,
  StageRole,
  User,
  UsageWindow,
  Verdict,
  Workspace,
} from '../api/types';
import { plannedTag, validTagPattern } from '../lib/releaseTag';
import { runLeftNeedsHuman, runSandboxVmFor, sandboxVmBuilderSteps } from './sandboxVm';
import { EXEC, approverScript, builderScript, chatReplies, hostBuilderScript, reviewSandboxSteps, reviewerScript, sandboxBuilderScript, seededChat, specScript, updateBuilderScript, type PreparedUse, type Step } from './scripts';

export const ORG = 'Egernet-CS';
const iso = (ms: number) => new Date(ms).toISOString();
const ago = (min: number) => iso(Date.now() - min * 60_000);
let idCounter = 0;
export const uid = () =>
  typeof crypto !== 'undefined' && 'randomUUID' in crypto ? crypto.randomUUID() : `id-${Date.now()}-${idCounter++}`;

// ---------------------------------------------------------------- users & scenario

export const scenario = (() => {
  const q = new URLSearchParams(location.search).get('mock');
  try {
    if (q) sessionStorage.setItem('agern-mock', q);
    return q ?? sessionStorage.getItem('agern-mock') ?? 'default';
  } catch {
    return q ?? 'default';
  }
})();

const alice: User = {
  id: uid(),
  username: 'alice',
  displayName: 'Alice Holm',
  isAdmin: true,
  githubLogin: 'alice-holm',
  hasGithubToken: scenario !== 'fresh',
  hasClaudeCredential: scenario !== 'fresh' && scenario !== 'noclaude',
  claudeCredentialKind: scenario === 'fresh' || scenario === 'noclaude' ? null : 'oauth_token',
  twoFactorEnabled: true,
  twoFactorLockedUntil: null,
  disabled: false,
  missing: false,
  githubTokenKind: scenario !== 'fresh' ? 'classic' : null,
  githubTokenScopes: scenario !== 'fresh' ? ['read:org', 'repo'] : null,
  imageProvider: scenario !== 'fresh' ? 'openai' : null,
  imageModel: scenario !== 'fresh' ? 'gpt-image-2.5-flare' : null,
};
const bob: User = {
  id: uid(),
  username: 'bob',
  displayName: 'Bob Kjær',
  isAdmin: false,
  githubLogin: 'bobkjaer',
  hasGithubToken: true,
  hasClaudeCredential: true,
  claudeCredentialKind: 'api_key',
  twoFactorEnabled: true,
  twoFactorLockedUntil: null,
  disabled: false,
  missing: false,
  githubTokenKind: 'fine_grained',
  githubTokenScopes: null,
  imageProvider: null,
  imageModel: null,
};
const carl: User = {
  id: uid(),
  username: 'carl',
  displayName: 'Carl Juhl',
  isAdmin: false,
  githubLogin: null,
  hasGithubToken: false,
  hasClaudeCredential: false,
  claudeCredentialKind: null,
  twoFactorEnabled: false,
  twoFactorLockedUntil: null,
  disabled: false,
  missing: false,
  githubTokenKind: null,
  githubTokenScopes: null,
  imageProvider: null,
  imageModel: null,
};
const dora: User = {
  id: uid(),
  username: 'dora',
  displayName: 'Dora Lind',
  isAdmin: false,
  githubLogin: 'doralind',
  hasGithubToken: true,
  hasClaudeCredential: true,
  claudeCredentialKind: 'oauth_token',
  twoFactorEnabled: true,
  twoFactorLockedUntil: new Date(Date.now() + 14 * 60_000).toISOString(),
  disabled: false,
  missing: false,
  githubTokenKind: 'classic',
  githubTokenScopes: ['public_repo'],
  imageProvider: null,
  imageModel: null,
};

export const db = {
  loggedIn: scenario !== 'loggedout',
  me: scenario === 'observer' ? bob : alice,
  users: [alice, bob, carl, dora],
  /** Password accepted, second factor outstanding. */
  pending: null as null | { user: User; step: 'totp' | 'enroll' },
  failures: new Map<string, number>([['dora', 5]]),
  lockedUntil: new Map<string, number>([['dora', Date.parse(dora.twoFactorLockedUntil!)]]),
  projects: [] as Project[],
  issues: {} as Record<string, Issue[]>,
  /** `.agern/workspace.yml` of workspace projects; `visibleTo`: who can read a member (default everybody). */
  workspaces: {} as Record<string, { valid: boolean; errors: string[]; members: MockMember[] }>,
  sessions: new Map<string, AgentSession>(),
  events: new Map<string, FactoryEvent[]>(),
  sessionSubs: new Map<string, Set<(e: FactoryEvent) => void>>(),
  /** Close handlers of open session sockets (the server closes them when the chat is closed). */
  sessionClosers: new Map<string, Set<(info: { code: number; reason: string }) => void>>(),
  /** Ids of closed (deleted) chats: late timers for them do nothing. */
  closedSessions: new Set<string>(),
  feedSubs: new Set<(f: FeedFrame) => void>(),
  runs: new Map<string, Run>(),
  /** Release plans (docs/ARCHITECTURE.md §6 "Releases"). */
  releases: new Map<string, Release>(),
  /** `.agern/sandbox.yml` on each project's default branch (precomputed hash and validation; the mock parses no YAML). */
  sandboxFiles: new Map<string, MockSandboxFile>(),
  /** Admin approvals by content hash, one per project. */
  sandboxApprovals: new Map<string, SandboxApproval>(),
  /** FACTORY_SANDBOX is not off (scenario `nosandbox`: switched off). */
  sandboxEnabled: scenario !== 'nosandbox',
  /** Sandboxes that exist right now, by run id (created when an approved run's builder starts, removed after review). */
  runningSandboxes: new Map<string, { createdAt: string; builderSessionId: string; containers: { platform: string; image: string; createdAt: string; kind: 'build' | 'review' }[] }>(),
  /** Prepared sandbox images (like the backend's Podman store), newest first; `expired` is computed by the overview. */
  preparedImages: [] as PreparedImage[],
  players: new Map<string, Player>(),
  settings: {
    agentsMayInstallSoftware: false,
    chatModel: 'opus',
    pipelineModels: { 'spec-writer': 'opus', builder: 'opus', security: 'opus', ux: 'sonnet', 'ui-design': 'sonnet', code: 'sonnet', approver: 'opus' },
    maxFixRounds: 2,
  } as Settings,
  softwareRequests: [] as SoftwareRequest[],
  /** Personal choices per username (like the backend's user_preferences). */
  prefs: new Map<string, PreferenceOverrides>(),
  /** Claude usage per username (like the backend's claude_usage_windows and claude_spend_daily). */
  usage: new Map<string, MockUsage>(),
};

// ---------------------------------------------------------------- Claude usage (docs/ARCHITECTURE.md §5)

type MockUsage = { windows: UsageWindow[]; spend: Map<string, number> };

const utcDay = (ms: number) => iso(ms).slice(0, 10);

function seedUsage() {
  const now = Date.now();
  const window = (type: string, utilization: number, status: string, resetsInMin: number, observedMinAgo: number): UsageWindow => ({
    type, utilization, status, resetsAt: iso(now + resetsInMin * 60_000), observedAt: iso(now - observedMinAgo * 60_000),
  });
  // Scenarios: ?mock=usage-none (no windows yet), usage-high (5-hour window at 86 %), usage-limit (5-hour limit reached).
  const fiveHour =
    scenario === 'usage-high' ? window('five_hour', 0.86, 'allowed_warning', 125, 4)
    : scenario === 'usage-limit' ? window('five_hour', 1.0, 'rejected', 80, 2)
    : window('five_hour', 0.42, 'allowed', 125, 4);
  const earlier = new Date(now);
  earlier.setUTCDate(1);
  const spend = (today: number, earlierInMonth: number) => {
    const m = new Map([[utcDay(now), today]]);
    if (utcDay(earlier.getTime()) !== utcDay(now)) m.set(utcDay(earlier.getTime()), earlierInMonth);
    return m;
  };
  db.usage.set('alice', { windows: scenario === 'usage-none' ? [] : [fiveHour, window('seven_day', 0.18, 'allowed', 3 * 24 * 60 + 200, 4)], spend: spend(1.84, 21.3) });
  db.usage.set('bob', { windows: [], spend: spend(0.62, 11.72) });
}
seedUsage();

const usageState = (u: User) => {
  let st = db.usage.get(u.username);
  if (!st) db.usage.set(u.username, (st = { windows: [], spend: new Map() }));
  return st;
};

/** `GET /api/me/usage` for [u]. */
export function usageOf(u: User): ClaudeUsage {
  const st = usageState(u);
  const kind = u.hasClaudeCredential ? u.claudeCredentialKind : null;
  const day = utcDay(Date.now());
  const month = day.slice(0, 7);
  let monthUsd = 0;
  for (const [d, v] of st.spend) if (d.startsWith(month)) monthUsd += v;
  return {
    credentialKind: kind,
    windows: kind === 'oauth_token' ? [...st.windows].sort((a, b) => a.type.localeCompare(b.type)) : [],
    spend: { todayUsd: st.spend.get(day) ?? 0, monthUsd, day, month },
  };
}

/** A result of one of [owner]'s agents cost [usd]: adds the spend and, on an OAuth token, nudges the 5-hour window. */
function recordUsage(owner: { username: string }, usd: number) {
  const u = db.users.find((x) => x.username === owner.username);
  if (!u || !u.hasClaudeCredential) return;
  const st = usageState(u);
  const now = Date.now();
  if (usd > 0) st.spend.set(utcDay(now), (st.spend.get(utcDay(now)) ?? 0) + usd);
  if (u.claudeCredentialKind === 'oauth_token') {
    const w = st.windows.find((x) => x.type === 'five_hour');
    if (w) {
      if (w.status !== 'rejected') w.utilization = Math.round(((w.utilization ?? 0) + 0.01) * 100) / 100;
      w.observedAt = iso(now);
    } else {
      st.windows.push({ type: 'five_hour', utilization: 0.03, status: 'allowed', resetsAt: iso(now + 5 * 3600_000), observedAt: iso(now) });
    }
  }
  // The frame is private to the user: in the mock the only listener is the signed-in user.
  if (u.username === db.me.username) feed({ type: 'usage' });
}

/** The credential was replaced or removed: its limit windows go, the spend stays. */
export function clearUsageWindows(u: User) {
  usageState(u).windows = [];
  if (u.username === db.me.username) feed({ type: 'usage' });
}

/** Same rule as the backend: the user's choice, else the admin default; fix rounds capped by the admin value. */
export function effective(username: string) {
  const o = db.prefs.get(username) ?? { chatModel: null, pipelineModels: {}, maxFixRounds: null };
  const s = db.settings;
  return {
    chatModel: o.chatModel ?? s.chatModel,
    model: (role: StageRole) => o.pipelineModels[role] ?? s.pipelineModels[role],
    maxFixRounds: Math.min(o.maxFixRounds ?? s.maxFixRounds, s.maxFixRounds),
  };
}

const ownerOf = (u: User) => ({ username: u.username, displayName: u.displayName });

// ---------------------------------------------------------------- broadcasting

function feed(frame: FeedFrame) {
  for (const s of db.feedSubs) s(structuredClone(frame));
}
export function touchSession(s: AgentSession, ts = iso(Date.now())) {
  if (db.closedSessions.has(s.id)) return;
  s.updatedAt = ts;
  feed({ type: 'session', session: s });
}
export function touchRun(r: Run, ts = iso(Date.now())) {
  r.updatedAt = ts;
  feed({ type: 'run', run: r });
}
/** Announces an issue created through Agern, in list shape (no body) like the server's `issue` frame. */
export function announceIssue(repo: string, issue: Issue) {
  const listed = { ...issue };
  delete listed.body;
  feed({ type: 'issue', repo, issue: listed });
}

/** Announces a project created through Agern, in list shape, like the server's `project` frame. */
export function announceProject(project: Project) {
  feed({ type: 'project', repo: project.name, project });
}

/** Appends (and broadcasts) a session event; exported for the image mock. */
export function emitEvent(sessionId: string, type: FactoryEvent['type'], payload: unknown, ts: string, live = false) {
  emit(sessionId, type, payload, ts, live);
}

function emit(sessionId: string, type: FactoryEvent['type'], payload: unknown, ts: string, live = false) {
  if (db.closedSessions.has(sessionId)) return;
  const list = db.events.get(sessionId) ?? [];
  db.events.set(sessionId, list);
  const ev: FactoryEvent = { seq: live ? -1 : list.length + 1, sessionId, ts, type, payload };
  if (!live) list.push(ev);
  for (const sub of db.sessionSubs.get(sessionId) ?? []) sub(structuredClone(ev));
}

function setStatus(s: AgentSession, status: SessionStatus, ts: string) {
  if (s.status === status) return;
  s.status = status;
  // Like the backend: a process exists from start until it ends; an idle chat keeps its process.
  if (status === 'starting' || status === 'running') s.live = true;
  else if (status !== 'idle') s.live = false;
  if (['done', 'failed', 'stopped'].includes(status)) s.endedAt = ts;
  emit(s.id, 'status', { status }, ts);
  touchSession(s, ts);
}

// ---------------------------------------------------------------- step player

const MODEL_IDS: Record<string, string> = { opus: 'claude-opus-4-5', sonnet: 'claude-sonnet-4-5', haiku: 'claude-haiku-4-5' };

/** Schedules callbacks on a cumulative timeline, either in real time or instantly with past timestamps. */
class Player {
  private t = 0;
  private timers: ReturnType<typeof setTimeout>[] = [];
  cancelled = false;
  constructor(
    readonly mode: 'live' | 'instant',
    private readonly startMs: number,
    private readonly scale = 25,
  ) {}
  after(ms: number, fn: (ts: string) => void) {
    this.t += ms;
    if (this.mode === 'instant') fn(iso(this.startMs + this.t * this.scale));
    else {
      const at = this.t;
      this.timers.push(setTimeout(() => !this.cancelled && fn(iso(Date.now())), at));
    }
  }
  get endMs() {
    return this.startMs + this.t * (this.mode === 'instant' ? this.scale : 1);
  }
  cancel() {
    this.cancelled = true;
    this.timers.forEach(clearTimeout);
  }
}

// ---------------------------------------------------------------- context usage and compaction

/** The size of each session's context in tokens, as the CLI would report it (docs/ARCHITECTURE.md §10 "context meter"). */
const contextTokens = new Map<string, number>();
const CONTEXT_WINDOW = 1_000_000;

/** The main-thread `usage` of the next assistant message: the context grows a little with every message. */
function nextUsage(sid: string, output: number) {
  const ctx = (contextTokens.get(sid) ?? 18_000) + 3_500;
  contextTokens.set(sid, ctx);
  return { input_tokens: 6, cache_read_input_tokens: ctx - 2_006, cache_creation_input_tokens: 2_000, output_tokens: output };
}

/** The `modelUsage` of a result: the model's counters and its context window. */
function modelUsageOf(sid: string, model: string, costUsd: number) {
  const ctx = contextTokens.get(sid) ?? 0;
  return { [model]: { inputTokens: 6, outputTokens: 400, cacheReadInputTokens: Math.max(0, ctx - 2_006), cacheCreationInputTokens: 2_000, webSearchRequests: 0, costUSD: costUsd, contextWindow: CONTEXT_WINDOW, maxOutputTokens: 64_000 } };
}

/** A `compact_boundary` like the CLI's: the context shrinks to [post] tokens. */
function emitCompactBoundary(sid: string, trigger: 'auto' | 'manual', ts: string, post: number, userContext?: string) {
  const pre = contextTokens.get(sid) ?? 18_000;
  emit(sid, 'claude', { type: 'system', subtype: 'compact_boundary', session_id: `c-${sid.slice(0, 8)}`, uuid: uid(), compact_metadata: { trigger, pre_tokens: pre, post_tokens: post, ...(userContext ? { user_context: userContext } : {}) } }, ts);
  contextTokens.set(sid, post);
}

/** The CLI's `/compact [what to keep]` in a chat: a short running phase that compacts, then idle (like fake-claude). */
function compactChat(s: AgentSession, text: string, by: User) {
  const focus = text.trim().slice('/compact'.length).trim();
  const sid = s.id;
  const claudeSid = `c-${sid.slice(0, 8)}`;
  const p = new Player('live', Date.now());
  db.players.set(sid, p);
  p.after(0, (ts) => emit(sid, 'user', { text, username: by.username }, ts));
  p.after(150, (ts) => setStatus(s, 'running', ts));
  p.after(200, (ts) => emit(sid, 'claude', { type: 'system', subtype: 'status', status: 'compacting', session_id: claudeSid }, ts));
  p.after(1800, (ts) => {
    emitCompactBoundary(sid, 'manual', ts, Math.round((contextTokens.get(sid) ?? 18_000) / 10), focus || undefined);
    emit(sid, 'claude', { type: 'system', subtype: 'status', status: null, compact_result: 'success', session_id: claudeSid }, ts);
  });
  const reply = focus ? `Compacted. Focus: ${focus}` : 'Compacted.';
  p.after(150, (ts) =>
    emit(sid, 'claude', {
      type: 'assistant',
      session_id: claudeSid,
      parent_tool_use_id: null,
      message: { id: `msg_${uid().slice(0, 12)}`, role: 'assistant', model: '<synthetic>', content: [{ type: 'text', text: reply }], usage: { input_tokens: 0, output_tokens: 0, cache_read_input_tokens: 0, cache_creation_input_tokens: 0 } },
    }, ts),
  );
  p.after(100, (ts) => {
    emit(sid, 'claude', { type: 'result', subtype: 'success', is_error: false, session_id: claudeSid, duration_ms: 2000, num_turns: s.numTurns ?? 0, total_cost_usd: s.costUsd ?? 0, result: reply, local_command: 'compact', modelUsage: {} }, ts);
    db.players.delete(sid);
    setStatus(s, 'idle', ts);
  });
}

function shortArgs(name: string, input: Record<string, unknown>): string {
  const v = input.command ?? input.file_path ?? input.pattern ?? input.url ?? input.number ?? Object.values(input)[0];
  return `${name.replace(/^mcp__factory__/, '')}: ${String(v ?? '').slice(0, 60)}`;
}

function play(
  s: AgentSession,
  steps: Step[],
  p: Player,
  opts: { init?: boolean; userText?: string; onDone?: (endMs: number) => void },
) {
  const sid = s.id;
  const claudeSid = `c-${sid.slice(0, 8)}`;
  const model = MODEL_IDS[s.model] ?? s.model;
  let turns = 0;
  const startT = p.endMs;
  if (opts.userText !== undefined) {
    const text = opts.userText;
    p.after(0, (ts) => emit(sid, 'user', { text, username: s.owner.username }, ts));
  }
  p.after(opts.userText ? 150 : 0, (ts) => setStatus(s, 'running', ts));
  if (opts.init) {
    p.after(250, (ts) =>
      emit(sid, 'claude', {
        type: 'system',
        subtype: 'init',
        session_id: claudeSid,
        model,
        cwd: `/srv/agern/workspaces/${s.owner.username}/${s.repo}/${s.runId ? `runs/${s.runId.slice(0, 8)}` : 'main'}`,
        permissionMode: 'bypassPermissions',
        tools: ['Bash', 'Read', 'Edit', 'Write', 'Glob', 'Grep', 'WebFetch', 'TodoWrite', 'mcp__factory__factory_get_issue'],
        mcp_servers: [{ name: 'factory', status: 'connected' }],
      }, ts),
    );
  }
  const streamBlock = (kind: 'text' | 'thinking', text: string) => {
    const msgId = `msg_${uid().slice(0, 12)}`;
    if (p.mode === 'live') {
      p.after(kind === 'thinking' ? 500 : 700, (ts) =>
        emit(sid, 'claude', { type: 'stream_event', event: { type: 'message_start', message: { id: msgId, model } } }, ts, true),
      );
      p.after(20, (ts) =>
        emit(sid, 'claude', { type: 'stream_event', event: { type: 'content_block_start', index: 0, content_block: kind === 'text' ? { type: 'text', text: '' } : { type: 'thinking', thinking: '' } } }, ts, true),
      );
      const chunks = text.match(/[\s\S]{1,14}/g) ?? [];
      chunks.forEach((c, i) => {
        p.after(28, (ts) =>
          emit(sid, 'claude', { type: 'stream_event', event: { type: 'content_block_delta', index: 0, delta: kind === 'text' ? { type: 'text_delta', text: c } : { type: 'thinking_delta', thinking: c } } }, ts, true),
        );
        // Newer CLIs report thinking progress about every 100 tokens (live only, like the partials).
        if (kind === 'thinking' && i % 2 === 1) {
          p.after(0, (ts) =>
            emit(sid, 'claude', { type: 'system', subtype: 'thinking_tokens', estimated_tokens: (i + 1) * 50, estimated_tokens_delta: 100, session_id: claudeSid }, ts, true),
          );
        }
      });
    }
    p.after(p.mode === 'live' ? 60 : 900, (ts) => {
      emit(sid, 'claude', {
        type: 'assistant',
        session_id: claudeSid,
        parent_tool_use_id: null,
        message: { id: msgId, role: 'assistant', model, content: [kind === 'text' ? { type: 'text', text } : { type: 'thinking', thinking: text }], usage: nextUsage(sid, Math.ceil(text.length / 4)) },
      }, ts);
      if (kind === 'text') s.lastActivity = text.split('\n')[0].replace(/[*`#]/g, '').slice(0, 80);
      touchSession(s, ts);
    });
  };
  const system = (st: Extract<Step, { kind: 'system' }>, gap: number) =>
    p.after(gap, (ts) => emit(sid, 'system', { level: st.level, text: st.text, ...(st.sandbox ? { sandbox: st.sandbox } : {}), ...(st.sandboxVm ? { sandboxVm: st.sandboxVm } : {}) }, ts));
  for (const step of steps) {
    if (step.kind === 'pause') p.after(step.ms, () => {});
    else if (step.kind === 'system') system(step, step.ms ?? 300);
    else if (step.kind === 'think') streamBlock('thinking', step.text);
    else if (step.kind === 'text') {
      turns++;
      streamBlock('text', step.text);
    } else {
      turns++;
      const toolId = `toolu_${uid().slice(0, 12)}`;
      p.after(600, (ts) => {
        emit(sid, 'claude', {
          type: 'assistant',
          session_id: claudeSid,
          parent_tool_use_id: null,
          message: { id: `msg_${uid().slice(0, 12)}`, role: 'assistant', model, content: [{ type: 'tool_use', id: toolId, name: step.name, input: step.input }], usage: nextUsage(sid, 60) },
        }, ts);
        s.lastActivity = shortArgs(step.name, step.input);
        touchSession(s, ts);
      });
      // While it runs the CLI sends a tool_progress heartbeat every few seconds (live only); here about every second.
      const heartbeat = (ranMs: number) =>
        p.after(0, (ts) =>
          emit(sid, 'claude', { type: 'tool_progress', tool_use_id: toolId, tool_name: step.name, parent_tool_use_id: null, elapsed_time_seconds: Math.floor(ranMs / 1000), heartbeat: true, uuid: uid(), session_id: claudeSid }, ts, true),
        );
      const total = step.ms ?? 900;
      const logs = step.logs ?? [];
      const slice = logs.length ? Math.round(total / (logs.length + 1)) : 1000;
      let ran = 0;
      logs.forEach((l) => {
        system(l, slice);
        ran += slice;
        if (ran >= 1000) heartbeat(ran);
      });
      while (!logs.length && total - ran > slice) {
        p.after(slice, () => {});
        ran += slice;
        heartbeat(ran);
      }
      p.after(logs.length ? slice : total - ran, (ts) =>
        emit(sid, 'claude', {
          type: 'user',
          session_id: claudeSid,
          message: { role: 'user', content: [{ type: 'tool_result', tool_use_id: toolId, content: step.result, is_error: !!step.isError }] },
        }, ts),
      );
    }
  }
  p.after(200, (ts) => {
    const cost = Math.round((0.02 + turns * (s.model === 'opus' ? 0.031 : 0.009)) * 10000) / 10000;
    s.costUsd = Math.round(((s.costUsd ?? 0) + cost) * 10000) / 10000;
    // Only live turns count: the seeded history is already part of the seeded usage.
    if (p.mode === 'live') recordUsage(s.owner, cost);
    s.numTurns = (s.numTurns ?? 0) + turns;
    const last = [...steps].reverse().find((x) => x.kind === 'text');
    emit(sid, 'claude', {
      type: 'result',
      subtype: 'success',
      is_error: false,
      session_id: claudeSid,
      duration_ms: Math.round(Date.parse(ts) - startT),
      num_turns: s.numTurns,
      total_cost_usd: s.costUsd,
      result: last && last.kind === 'text' ? last.text : '',
      modelUsage: modelUsageOf(sid, model, cost),
    }, ts);
    touchSession(s, ts);
    opts.onDone?.(Date.parse(ts));
  });
}

// ---------------------------------------------------------------- sessions

function newSession(
  repo: string,
  kind: SessionKind,
  owner: User,
  extra: Partial<AgentSession> = {},
  createdMs = Date.now(),
): AgentSession {
  const s: AgentSession = {
    id: uid(),
    repo,
    kind,
    // The advisor runs on the owner's builder model (it may change code that is merged).
    model: kind === 'chat' ? effective(owner.username).chatModel : effective(owner.username).model(kind === 'advisor' ? 'builder' : (kind as StageRole)),
    status: 'starting',
    owner: ownerOf(owner),
    title: null,
    runId: null,
    parentSessionId: null,
    issueNumber: null,
    createdAt: iso(createdMs),
    updatedAt: iso(createdMs),
    endedAt: null,
    costUsd: null,
    numTurns: null,
    lastActivity: null,
    live: false,
    ...extra,
  };
  db.sessions.set(s.id, s);
  db.events.set(s.id, []);
  return s;
}

/** A made-up 40-character commit sha. */
const fakeSha = () => Array.from({ length: 40 }, () => '0123456789abcdef'[Math.floor(Math.random() * 16)]).join('');

/** The server's `checkout` event after syncing the chat's checkout (docs/ARCHITECTURE.md §8). */
function emitCheckout(s: AgentSession, ts: string, state: Partial<CheckoutInfo> = {}) {
  const payload: CheckoutInfo = {
    branch: 'main', defaultBranch: 'main', commit: fakeSha(), behind: 0, ahead: 0, status: 'current', reason: null, updatedFrom: null, ...state,
  };
  emit(s.id, 'checkout', payload, ts);
}

export function createChat(repo: string, owner: User, createdMs = Date.now()): AgentSession {
  const s = newSession(repo, 'chat', owner, { title: 'Chat' }, createdMs);
  s.status = 'idle';
  emit(s.id, 'system', { level: 'info', text: `Chat started in ${ORG}/${repo} on main.` }, iso(createdMs));
  emitCheckout(s, iso(createdMs));
  touchSession(s, iso(createdMs));
  return s;
}

function systemReply(s: AgentSession, text: string, level: 'info' | 'warn' | 'error' = 'info') {
  emit(s.id, 'system', { level, text }, iso(Date.now()));
}

export function chatInput(s: AgentSession, text: string, by: User, attachments: Attachment[] = []) {
  const ts = iso(Date.now());
  if (text.trim().startsWith('/factory')) {
    emit(s.id, 'user', { text, username: by.username }, ts);
    const [, cmd, arg] = text.trim().split(/\s+/);
    setTimeout(() => {
      if (db.closedSessions.has(s.id)) return;
      try {
        if (!cmd || cmd === 'help') {
          systemReply(s, ['/factory run <issue>      start a pipeline run for an issue', '/factory review <pr>      review and merge a pull request a person opened on GitHub', '/factory status           list runs in this project', '/factory approve [runId]  approve a run waiting for a human', '/factory cancel <runId>   cancel a run', '/factory releases         list the releases of this project and their progress', '/factory release create <name> [description]', '/factory release add <name> <issue>…', '/factory release remove <issue>…', '/factory release approve <name>  merge a release that is ready to release (owner only)', '/factory help             this help'].join('\n'));
        } else if (cmd === 'releases') {
          const list = releasesOf(s.repo);
          systemReply(s, list.length ? list.map(releaseSummary).join('\n\n') : `No releases in ${s.repo} yet.`);
        } else if (cmd === 'release') {
          const [, , sub, ...rest] = text.trim().split(/\s+/);
          const nums = (tokens: string[]) => tokens.flatMap((t) => t.split(',')).filter(Boolean).map((t) => Number(t.replace('#', '')));
          const find = (name: string) => releasesOf(s.repo).find((r) => r.name.toLowerCase() === name.toLowerCase() || r.id === name);
          if (sub === 'create' && rest[0]) {
            const r = createRelease(s.repo, { name: rest[0], description: rest.slice(1).join(' ') }, by);
            systemReply(s, `Created release "${r.name}".`);
          } else if (sub === 'add' && rest.length > 1) {
            const r = find(rest[0]);
            if (!r) throw new Error(`No release "${rest[0]}" in ${s.repo}. Releases: ${releasesOf(s.repo).map((x) => x.name).join(', ') || 'none'}.`);
            const n = nums(rest.slice(1));
            assignIssues(s.repo, n, r.id, by);
            systemReply(s, `Release "${r.name}": added ${n.map((x) => `#${x}`).join(', ')} (now ${r.issues.length} issue${r.issues.length === 1 ? '' : 's'}).`);
          } else if (sub === 'remove' && rest.length) {
            const n = nums(rest);
            assignIssues(s.repo, n, null, by);
            systemReply(s, `Removed ${n.map((x) => `#${x}`).join(', ')} from their release.`);
          } else if (sub === 'approve' && rest[0]) {
            const r = find(rest[0]);
            if (!r) throw new Error(`No release "${rest[0]}" in ${s.repo}. Releases: ${releasesOf(s.repo).map((x) => x.name).join(', ') || 'none'}.`);
            approveRelease(r, by);
            const k = r.issues.filter((i) => i.state === 'merged').length;
            systemReply(s, `Release "${r.name}" is released: pull request ${r.prUrl} merged into ${r.targetBranch ?? 'main'}, ${k} issue${k === 1 ? '' : 's'} closed.`);
          } else systemReply(s, 'Usage: /factory release create <name> [description] | add <name> <issue>… | remove <issue>… | approve <name>', 'warn');
        } else if (cmd === 'status') {
          const runs = [...db.runs.values()].filter((r) => r.repo === s.repo).slice(0, 6);
          // Like the server: a review run reads `PR #<n> <title>`.
          systemReply(s, runs.length ? runs.map((r) => `${r.id.slice(0, 8)}  ${r.kind === 'review' ? `PR #${r.prNumber}` : `#${r.issueNumber}`}  ${r.status.padEnd(11)} ${r.issueTitle}`).join('\n') : 'No runs in this project.');
        } else if (cmd === 'review') {
          const r = startReviewRun(s.repo, Number(arg?.replace('#', '')), by);
          systemReply(s, `Started review run ${r.id} for pull request #${r.prNumber} "${r.issueTitle}" by @${r.review?.author} (${r.status}). Follow it at /p/${s.repo}/runs/${r.id}`);
        } else if (cmd === 'run') {
          const r = startRun(s.repo, Number(arg?.replace('#', '')), by, s.id);
          systemReply(s, `Started run ${r.id.slice(0, 8)} for #${r.issueNumber} "${r.issueTitle}". Follow it at /p/${s.repo}/runs/${r.id}`);
        } else if (cmd === 'approve') {
          const args = text.trim().split(/\s+/).slice(2);
          const has = (w: string) => args.some((a) => a.toLowerCase() === w);
          if (has('keep-open') && has('close')) throw new Error('Usage: /factory approve [runId] [update] [keep-open|close]');
          const closeIssue = has('keep-open') ? false : has('close') ? true : undefined;
          const id = args.find((a) => !['update', 'keep-open', 'close'].includes(a.toLowerCase()));
          const r = id ? findRun(id) : [...db.runs.values()].find((x) => x.repo === s.repo && x.status === 'needs_human');
          if (!r) throw new Error('No run is waiting for approval.');
          approveRun(r, by, closeIssue);
          systemReply(
            s,
            r.partial && !r.releaseId
              ? `Run ${r.id.slice(0, 8)}: merged — issue #${r.issueNumber} stays open (partial delivery)`
              : `Approved run ${r.id.slice(0, 8)} — merging #${r.prNumber}.`,
          );
        } else if (cmd === 'cancel') {
          const r = arg ? findRun(arg) : undefined;
          if (!r) throw new Error('Usage: /factory cancel <runId>');
          cancelRun(r);
          systemReply(s, `Cancelled run ${r.id.slice(0, 8)}.`);
        } else systemReply(s, `Unknown command "${cmd}". Try /factory help.`, 'warn');
      } catch (e) {
        systemReply(s, (e as Error).message, 'error');
      }
    }, 250);
    return;
  }
  if (/^\/compact(\s|$)/.test(text.trim())) {
    compactChat(s, text, by);
    return;
  }
  if (attachments.length) {
    // Like the backend: the user event carries the attachments; the reply says what the agent received.
    emit(s.id, 'user', { text, username: by.username, attachments }, ts);
    const imgs = attachments.filter((a) => a.kind === 'image' && a.inline !== 'none').length;
    const steps: Step[] = [
      { kind: 'think', text: 'The user attached files; they are saved outside the repository.' },
      { kind: 'text', text: `I received ${attachments.length} attachment${attachments.length === 1 ? '' : 's'}${imgs ? ` (${imgs} shown to me as image${imgs === 1 ? '' : 's'})` : ''}: ${attachments.map((a) => `\`${a.name}\``).join(', ')}. ${text.trim() ? 'What would you like me to do with them?' : 'Tell me what to do with them.'}` },
    ];
    const p = new Player('live', Date.now());
    db.players.set(s.id, p);
    play(s, steps, p, { init: (db.events.get(s.id) ?? []).every((e) => e.type !== 'claude'), onDone: () => (db.players.delete(s.id), setStatus(s, 'idle', iso(Date.now()))) });
    return;
  }
  if (db.players.has(s.id)) {
    // Like the backend: input during a turn is accepted and delivered when the turn ends.
    const q = queued.get(s.id) ?? [];
    q.push(text);
    queued.set(s.id, q);
    return;
  }
  const reply = chatReplies.find((r) => r.match.test(text))!;
  const p = new Player('live', Date.now());
  db.players.set(s.id, p);
  const first = (db.events.get(s.id) ?? []).every((e) => e.type !== 'claude');
  play(s, reply.steps, p, {
    userText: text,
    init: first,
    onDone: () => {
      db.players.delete(s.id);
      setStatus(s, 'idle', iso(Date.now()));
      const next = queued.get(s.id)?.shift();
      if (next !== undefined) chatInput(s, next, by);
    },
  });
}

const queued = new Map<string, string[]>();

export function interrupt(s: AgentSession) {
  const p = db.players.get(s.id);
  if (!p) return;
  p.cancel();
  db.players.delete(s.id);
  const ts = iso(Date.now());
  emit(s.id, 'claude', { type: 'result', subtype: 'error_during_execution', is_error: true, num_turns: s.numTurns ?? 0, total_cost_usd: s.costUsd ?? 0, duration_ms: 0, result: '' }, ts);
  emit(s.id, 'system', { level: 'warn', text: 'Interrupted by user' }, ts);
  setStatus(s, 'idle', ts);
}

/** Like the backend: the owner's message to a running spec-writer / builder is queued, then picked up at its next step. */
export function messageAgent(s: AgentSession, text: string, by: User): AgentMessage {
  if (s.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can send messages to its agents');
  if (!STEERABLE_ROLES.includes(s.kind as StageRole)) {
    throw new MockError(409, 'agent_does_not_accept_messages', `The ${s.kind} agent does not accept messages: reviewers and the approver answer in a fixed verdict format. Only a running spec-writer or builder can be messaged.`);
  }
  if (!text.trim()) throw new MockError(400, 'bad_request', 'text must not be empty');
  if (s.status !== 'running' || !db.players.has(s.id)) {
    throw new MockError(409, 'agent_not_running', `The ${s.kind} agent is no longer running (it is ${s.status}), so the message cannot be delivered. To change finished work, start a new run instead.`);
  }
  const messageId = uid();
  emit(s.id, 'user', { text, username: by.username, messageId, origin: 'direct' }, iso(Date.now()));
  setTimeout(() => {
    const picked = db.players.has(s.id);
    emit(s.id, 'system', picked
      ? { level: 'info', text: `Message from ${by.username} delivered to the agent.`, messageId }
      : { level: 'warn', text: `Message from ${by.username} was not delivered: the agent stopped before picking it up.`, messageId }, iso(Date.now()));
  }, 1500);
  return { status: 'queued', messageId, sessionId: s.id, runId: s.runId, role: s.kind as StageRole, note: 'Queued — delivered at the agent’s next step (after its current tool call, or as a further turn if it is finishing).' };
}

export function stopSession(s: AgentSession) {
  db.players.get(s.id)?.cancel();
  db.players.delete(s.id);
  setStatus(s, 'stopped', iso(Date.now()));
}

/**
 * Like the backend's `DELETE /api/sessions/{id}`: stops the chat's agent and deletes the chat with its events; runs it
 * started lose the link. Its sockets are closed with 4404 and the feed announces `session_closed`.
 */
export function closeChat(s: AgentSession) {
  db.players.get(s.id)?.cancel();
  db.players.delete(s.id);
  queued.delete(s.id);
  db.closedSessions.add(s.id);
  db.sessions.delete(s.id);
  db.events.delete(s.id);
  for (const r of db.runs.values()) if (r.startedBySessionId === s.id) r.startedBySessionId = null;
  const closers = [...(db.sessionClosers.get(s.id) ?? [])];
  db.sessionSubs.delete(s.id);
  db.sessionClosers.delete(s.id);
  for (const close of closers) close({ code: 4404, reason: 'session closed' });
  feed({ type: 'session_closed', repo: s.repo, sessionId: s.id });
}

// ---------------------------------------------------------------- runs

type Plan = {
  changes: Partial<Record<StageRole, string[]>>; // round-0 reviewers that ask for changes, with findings
  approver: 'APPROVE' | 'ESCALATE';
  liveFrom: (role: StageRole, round: number) => boolean;
  /** The UI reviewers attach no screenshots, so the server's warning "UI change reviewed without screenshots" shows. */
  noScreenshots?: boolean;
  /** The approved merge is refused because the target moved: a migration clash or a merge conflict ("Update and merge"). */
  refuseMerge?: 'migration' | 'conflict';
  /** `build: host` projects: the commands the first builder round runs in the sandbox (default: the service-dependent tests). */
  hostSandboxCommands?: string[];
  /** A structured `ESCALATE` (docs/ARCHITECTURE.md §6 "Escalation blockers"); without it an escalation is the old format. */
  escalation?: PlanEscalation;
  /** Structured reviewer verdicts by role, indexed by round (they replace `changes` for that role and round). */
  structured?: Partial<Record<StageRole, (StructuredReview | undefined)[]>>;
  /**
   * A UI bug with a "Reproduce in the UI" section: the ux reviewer attaches a before/after pair with this id and caption
   * (before and after in the build round, a new after in each fix round), besides its plain screenshots.
   */
  pair?: { id: string; caption: string };
};

/** What the approver of a structured escalation says besides its summary. */
export type PlanEscalation = {
  headline: string;
  blockers: { title: string; why?: string; resolve?: string; commands?: string[]; decision?: boolean }[];
  evidence: string[];
  notes: string[];
};

/** A reviewer's structured verdict in one round; its findings get their diff anchors when it is played. */
export type StructuredReview = {
  verdict: 'PASS' | 'CHANGES';
  headline: string;
  summary: string;
  checked: string[];
  findings: Finding[];
};

/**
 * The mock's stand-in for the server's `diff-<sha256(path)>` anchor: 64 hex characters from FNV-1a over the path (the
 * browser has no synchronous SHA-256). The link still opens the pull request's files.
 */
export function mockDiffAnchor(path: string): string {
  let out = '';
  for (let k = 0; k < 8; k++) {
    let h = (0x811c9dc5 ^ Math.imul(k + 1, 0x9e3779b1)) >>> 0;
    for (const ch of `${k}:${path}`) h = Math.imul(h ^ ch.charCodeAt(0), 0x01000193) >>> 0;
    out += h.toString(16).padStart(8, '0');
  }
  return `diff-${out}`;
}

/** Like the server: the `detail` of a structured finding, composed from its parts. */
function composeDetail(f: Finding): string {
  const parts: string[] = [];
  if (f.problem) parts.push(f.problem);
  if (f.impact) parts.push(`**Why it matters:** ${f.impact}`);
  if (f.reproduce?.length) parts.push(`**How to reproduce:**\n${f.reproduce.map((x, i) => `${i + 1}. ${x}`).join('\n')}`);
  if (f.fix) parts.push(`**Suggested fix:** ${f.fix}`);
  return parts.join('\n\n');
}

/** Like the backend's warning (docs/ARCHITECTURE.md §6 "Screenshots") for the mock diff of a UI change. */
const UI_WARNING =
  'UI change reviewed without screenshots: the change touches 3 UI files (src/components/Button.tsx, src/styles/tokens.css, ' +
  'src/components/Badge.tsx), but neither the ux nor the ui-design reviewer attached a screenshot. Their summaries ' +
  'should say what they tried and what failed.';

const reviewers: StageRole[] = ['security', 'ux', 'ui-design', 'code'];
const reviewerMs: Record<string, number> = { security: 1.3, ux: 0.8, 'ui-design': 0.6, code: 1.1 };
const passSummary: Record<string, string> = {
  security: 'Cart ids are checked against the session user; queries are parameterised.',
  ux: 'Anonymous carts merge on login without surprising the user.',
  'ui-design': 'Drawer states are consistent with the design system.',
  code: 'Clear naming, good test coverage, transactions are scoped correctly.',
};

/**
 * Like the backend: the ux and ui-design reviewers attach captioned screenshots to their stage while they run
 * (docs/ARCHITECTURE.md §6 "Screenshots"). The mock serves one small PNG for all of them (see `screenshotUrl`).
 */
const screenshotCaptions: Record<string, (round: number) => string[]> = {
  ux: (round) => round === 0
    ? ['Cart drawer, empty state, dark theme', 'Cart drawer with three items after signing in, dark theme']
    : ['Cart drawer after the fix: merge toast shown on sign-in, dark theme'],
  'ui-design': (round) => round === 0
    ? ['Cart drawer at 375 px width, light theme']
    : ['Cart drawer at 375 px width after the fix, light theme'],
};

function attachScreenshot(r: Run, stage: Stage, caption: string, ts: string, paired?: Pick<Screenshot, 'pair' | 'side' | 'commit' | 'ref'>) {
  stage.screenshots.push({ id: uid(), caption, mediaType: 'image/svg+xml', size: 2400, width: 320, height: 200, createdAt: ts, ...paired });
  touchRun(r, ts);
}

/** The merge base the mock labels every "before" of a run with (one per run, like the server's merge base). */
const baseShas = new Map<string, string>();

/** Like the backend: the before (round 0 only) and the after of the plan's pair, labelled with branch and commit. */
function attachPair(r: Run, stage: Stage, pair: { id: string; caption: string }, ts: string) {
  if (!baseShas.has(r.id)) baseShas.set(r.id, fakeSha());
  if (stage.round === 0) {
    attachScreenshot(r, stage, pair.caption, ts, { pair: pair.id, side: 'before', ref: r.baseBranch ?? 'main', commit: baseShas.get(r.id) });
  }
  attachScreenshot(r, stage, pair.caption, ts, { pair: pair.id, side: 'after', ref: r.branch, commit: fakeSha() });
}

function findRun(idOrPrefix: string) {
  return db.runs.get(idOrPrefix) ?? [...db.runs.values()].find((r) => r.id.startsWith(idOrPrefix));
}

function setRunStatus(r: Run, status: Run['status'], ts: string) {
  const left = r.status === 'needs_human' && status !== 'needs_human';
  r.status = status;
  if (status === 'needs_human' && r.prNumber && r.mergePolicy !== 'github') {
    r.mergeTarget ??= { headSha: `${r.id.replace(/[^0-9a-f]/g, '')}${'0'.repeat(40)}`.slice(0, 40), base: r.baseBranch ?? 'main', reviewed: true, protectedPaths: [], protectedCount: 0 };
  }
  if (left) runLeftNeedsHuman(r);
  if (['merged', 'failed', 'cancelled', 'ready', 'changes_requested'].includes(status)) {
    r.endedAt = ts;
    // A review run merged its pull request: it can no longer be reviewed.
    const pull = r.kind === 'review' && status === 'merged' ? mockPulls[r.repo]?.find((p) => p.number === r.prNumber) : undefined;
    if (pull) pull.state = 'merged';
    const issue = db.issues[r.repo]?.find((i) => i.number === r.issueNumber);
    if (issue) {
      issue.activeRunId = null;
      // A release run merges into the release branch; its issue stays open until the release is merged. A partial
      // delivery leaves it open too.
      if (status === 'merged' && !r.releaseId && !r.partial) issue.state = 'closed';
    }
  }
  r.updateOnDemand = updatableOnDemand(r);
  touchRun(r, ts);
  if (r.releaseId && ['merged', 'needs_human', 'failed', 'cancelled', 'changes_requested'].includes(status)) releaseRunEnded(r);
  else touchPullRelease(r);
}

/** A review run against a release's branch changed: the release shows its state (docs/ARCHITECTURE.md §6 "External pull requests"). */
function touchPullRelease(run: Run) {
  if (run.kind !== 'review' || !run.baseBranch?.startsWith('release/')) return;
  const r = releasesOf(run.repo).find((x) => x.branch === run.baseBranch && x.status !== 'planning' && x.status !== 'scheduled');
  if (r) touchRelease(r);
}

/** The external pull requests of a started release, as the server stores and lists them. */
function releasePulls(r: Release): ReleasePull[] {
  if (!r.branch) return [];
  const pulls = (mockPulls[r.repo] ?? []).filter((p) => p.baseRef === r.branch);
  const review = (n: number) =>
    [...db.runs.values()].filter((x) => x.repo === r.repo && x.kind === 'review' && x.prNumber === n).sort((a, b) => b.createdAt.localeCompare(a.createdAt))[0];
  const rows = pulls.map((p): ReleasePull => {
    const latest = review(p.number);
    const blocked =
      p.state !== 'open'
        ? null
        : p.headRepo
          ? 'Review runs for pull requests from forks are not supported yet.'
          : p.draft
            ? 'This pull request is a draft. Mark it ready for review on GitHub first.'
            : latest && ACTIVE_RUN_STATUSES.includes(latest.status)
              ? 'A review run of this pull request is active.'
              : null;
    return {
      repo: r.repo, number: p.number, title: p.title, url: `https://github.com/${ORG}/${r.repo}/pull/${p.number}`, author: p.author,
      headRef: p.headRef, fork: !!p.headRepo, headRepo: p.headRepo ?? null, draft: !!p.draft, state: p.state,
      checks: p.state === 'open' ? (p.checks ?? { state: 'none', detail: 'No checks' }) : (p.checks ?? null),
      review: latest ? { runId: latest.id, status: latest.status } : null,
      ordered: r.issues.some((i) => i.pull && i.number === p.number), reviewBlocked: blocked,
    };
  });
  return [...rows.filter((p) => p.state === 'open').sort((a, b) => a.number - b.number), ...rows.filter((p) => p.state !== 'open').sort((a, b) => b.number - a.number)];
}

/** The note of a pull item whose pull request is a draft at its turn (as the server's). */
const DRAFT_NOTE = 'Waiting: draft. It is reviewed when the pull request is marked ready for review on GitHub.';

/** Like the backend: stages exist as `pending` before they run (round 0 at creation, fix rounds when they start). */
function pendingStage(r: Run, role: StageRole, round: number): Stage {
  const st: Stage = { id: uid(), role, round, model: effective(r.owner.username).model(role), status: 'pending', verdict: null, summary: null, findings: [], sessionId: null, startedAt: null, endedAt: null, screenshots: [], images: [] };
  r.stages.push(st);
  return st;
}

function runStage(r: Run, role: StageRole, round: number, plan: Plan, startMs: number, owner: User, done: (endMs: number, stage: Stage) => void) {
  const live = plan.liveFrom(role, round);
  const p = new Player(live ? 'live' : 'instant', live ? Date.now() : startMs);
  const prevBuilder = [...r.stages].reverse().find((x) => x.role === 'builder' && x.sessionId);
  // A fix round is a new session that resumes the previous builder's conversation (--resume).
  // Like the backend: a review run's sessions are titled with its pull request; they belong to no issue.
  const review = r.kind === 'review';
  const s = newSession(r.repo, role, owner, {
    runId: r.id,
    issueNumber: review ? null : r.issueNumber,
    title: `${role} · ${review ? `PR #${r.prNumber}` : `#${r.issueNumber}`}${round > 0 ? ` · round ${round}` : ''}`,
    parentSessionId: role === 'builder' && round > 0 ? prevBuilder?.sessionId ?? null : null,
  }, p.endMs);
  const stage = r.stages.find((x) => x.role === role && x.round === round && x.status === 'pending') ?? pendingStage(r, role, round);
  Object.assign(stage, { status: 'running', model: s.model, sessionId: s.id, startedAt: iso(p.endMs) });
  touchRun(r, iso(p.endMs));
  if (live) db.players.set(s.id, p);

  let steps: Step[];
  let verdict: Verdict | null = null;
  let summary = '';
  let findings: Stage['findings'] = [];
  if (role === 'spec-writer') {
    steps = specScript(r.issueNumber, r.issueTitle);
    summary = 'Spec posted as an issue comment.';
  } else if (role === 'builder') {
    const prev = r.stages.filter((x) => x.round === round - 1 && x.verdict === 'CHANGES').flatMap((x) => x.findings.map((f) => f.detail));
    const sb = r.sandbox;
    const def = sb?.state === 'approved' ? db.sandboxFiles.get(r.repo)?.definition : null;
    const upd = r.updates?.find((u) => u.round === round);
    // Like the backend: the first sandbox of a project (per definition) runs setup and stores a prepared image; later ones start from it.
    const prep = def && def.build !== 'host' && round === 0 && !upd && def.setup && sb?.sha256 ? takePreparedImage(r.repo, sb.sha256, def.image, p.endMs) : null;
    steps = upd
      ? updateBuilderScript(upd.target, upd.migrations.length ? 'migration' : 'conflict')
      : def?.build === 'host'
        ? hostBuilderScript(round, def.image, def.setup, def.services.map((x) => x.name), plan.hostSandboxCommands ?? ['swift test --filter SyncIntegrationTests'])
        : def ? sandboxBuilderScript(round, def.image, def.setup, def.services.map((x) => x.name), def.platforms, prep) : builderScript(round, prev);
    // Like the backend: the run records every command the builder starts in the build sandbox (the first 50; all counted).
    const execs = steps.flatMap((x) => (x.kind === 'tool' && x.name === EXEC ? [x.input] : []));
    if (def && sb && execs.length) {
      const recorded = execs.map((input) => ({
        command: String(input.command).split('\n')[0].slice(0, 200),
        platform: def.platforms.length ? (typeof input.platform === 'string' ? input.platform : 'default') : null,
      }));
      sb.commands = [...(sb.commands ?? []), ...recorded].slice(0, 50);
      sb.commandCount = (sb.commandCount ?? 0) + recorded.length;
    }
    if (def && sb && round === 0 && !upd && execs.length) {
      // Like the backend: recorded at the builder's first sandbox command.
      const startedFrom = prep ? prep.mode : def.setup ? 'setup' : 'plain';
      Object.assign(sb, {
        startedFrom,
        preparedKey: prep?.key ?? null,
        createMs: startedFrom === 'reused' ? 3_100 : startedFrom === 'plain' ? 2_400 : 54_100,
        firstCommandMs: startedFrom === 'reused' ? 9_400 : startedFrom === 'plain' ? 8_700 : 61_200,
      });
    }
    if (upd) steps = [{ kind: 'system', level: 'info', text: `Update round ${upd.number}: merged \`${upd.target}\` (${upd.incomingCount} commits)${upd.conflicts.length ? `; conflicts in ${upd.conflicts.map((c) => `\`${c}\``).join(', ')}` : ''}`, ms: 50 }, ...steps];
    // Like the backend: after committing, a builder with an approved sandbox VM deploys there and checks it (first build only).
    if (round === 0) steps = [...steps, ...sandboxVmBuilderSteps(r)];
    // Like the backend: the builder's transcript starts with the run's sandbox decision.
    if (sb && sb.state !== 'disabled') steps = [{ kind: 'system', level: sb.state === 'approved' ? 'info' : 'warn', text: `Sandbox: ${sb.reason}`, ms: 50 }, ...steps];
    // Like the backend: created by the builder's first sandbox command; a host-mode builder that runs none creates none.
    if (def && (def.build !== 'host' || execs.length > 0) && !db.runningSandboxes.has(r.id)) {
      const at = iso(Math.min(Date.now(), p.endMs + 4000));
      // Like the backend: one container per image used — the default one, then each platform the builder tests on.
      const containers = [{ platform: 'default', image: def.image, createdAt: at, kind: 'build' as const }, ...def.platforms.map((x) => ({ platform: x.name, image: x.image, createdAt: at, kind: 'build' as const }))];
      db.runningSandboxes.set(r.id, { createdAt: at, builderSessionId: s.id, containers });
      if (sb && def.platforms.length && def.build !== 'host') sb.platformsUsed = ['default', ...def.platforms.map((x) => x.name)];
      feed({ type: 'sandboxes', runId: r.id, change: 'created' });
    }
    summary = upd ? `Merged ${upd.target} and resolved the ${upd.migrations.length ? 'migration clash' : 'conflict'}; tests green.` : round > 0 ? 'Addressed review findings; tests green.' : 'Implemented the spec; 9 tests added, all green.';
  } else if (role === 'approver') {
    verdict = plan.approver;
    steps = approverScript(plan.approver, `${r.issueTitle} (${review ? `PR #${r.prNumber}` : `#${r.issueNumber}`})`);
    summary = plan.approver === 'APPROVE'
      ? 'All reviewers pass; merging.\n\n- **Security:** cart ownership is checked in `CartRoutes.kt`.\n- **Code:** quantity handling now lives in `mergeQuantities()`.\n- **Tests:** `./gradlew build` is green.'
      : 'New payment-provider dependency not covered by the spec. A human should confirm.';
    if (plan.approver === 'ESCALATE' && plan.escalation) {
      Object.assign(stage, { headline: plan.escalation.headline, evidence: plan.escalation.evidence, notes: plan.escalation.notes });
    }
  } else {
    const ch = round === 0 ? plan.changes[role] : undefined;
    const sr = plan.structured?.[role]?.[round];
    verdict = sr ? sr.verdict : ch ? 'CHANGES' : 'PASS';
    summary = sr ? sr.summary : ch ? `${ch.length} issue${ch.length > 1 ? 's' : ''} to fix before this can merge.` : passSummary[role];
    findings = sr
      ? sr.findings.map((f) => ({ ...f, detail: f.detail || composeDetail(f), diffAnchor: f.file ? mockDiffAnchor(f.file) : null }))
      : ch
        ? ch.map((d, i) => ({ severity: i === 0 ? 'major' : 'minor', file: role === 'security' ? 'src/main/kotlin/shop/cart/CartRoutes.kt' : 'src/main/kotlin/shop/cart/CartService.kt', detail: d }))
        : role === 'ux'
          ? [{ severity: 'nit', file: null, detail: 'Consider a toast when carts are merged on login.' }]
          : [];
    if (sr) Object.assign(stage, { headline: sr.headline, checked: sr.checked });
    steps = reviewerScript(role, verdict, summary);
    // Like the backend: an approved run's ux reviewer starts the app in the read-only review sandbox.
    const reviewDef = r.sandbox?.state === 'approved' ? db.sandboxFiles.get(r.repo)?.definition : null;
    if (role === 'ux' && reviewDef && r.sandbox) {
      const reviewPrep = reviewDef.setup && r.sandbox.sha256 ? takePreparedImage(r.repo, r.sandbox.sha256, reviewDef.image, p.endMs) : null;
      steps = [...reviewSandboxSteps(reviewDef.image, reviewDef.setup, reviewPrep), ...steps];
      r.sandbox.reviewUsed = true;
    }
    if (live) steps = [{ kind: 'pause', ms: reviewerMs[role] * 1500 }, ...steps];
    const captions = plan.noScreenshots ? [] : screenshotCaptions[role]?.(round) ?? [];
    if (plan.noScreenshots && (role === 'ux' || role === 'ui-design'))
      summary += " Screenshots could not be taken: `npm run dev -- --port 41234` failed with \"Cannot find module 'vite'\".";
    if (captions.length) summary += ` Attached ${captions.length} screenshot${captions.length > 1 ? 's' : ''}.`;
    const pair = role === 'ux' ? plan.pair : undefined;
    if (pair) {
      summary += round === 0 ? ` Attached the before/after pair \`${pair.id}\`.` : ` Re-captured the after of pair \`${pair.id}\`.`;
      if (!live) attachPair(r, stage, pair, iso(p.endMs));
      else setTimeout(() => {
        if (stage.status === 'running' && stage.sessionId === s.id) attachPair(r, stage, pair, iso(Date.now()));
      }, reviewerMs[role] * 1500 * 0.2);
    }
    captions.forEach((caption, i) => {
      if (!live) attachScreenshot(r, stage, caption, iso(p.endMs));
      // While the stage runs, one after the other, so the run page shows them arriving.
      else setTimeout(() => {
        if (stage.status === 'running' && stage.sessionId === s.id) attachScreenshot(r, stage, caption, iso(Date.now()));
      }, reviewerMs[role] * 1500 * ((i + 1) / (captions.length + 1)));
    });
  }
  play(s, steps, p, {
    init: true,
    onDone: (endMs) => {
      db.players.delete(s.id);
      const ts = iso(endMs);
      setStatus(s, 'done', ts);
      stage.status = 'done';
      stage.verdict = verdict;
      stage.summary = summary;
      stage.findings = findings;
      stage.endedAt = ts;
      touchRun(r, ts);
      done(endMs, stage);
    },
  });
}

function pipeline(r: Run, plan: Plan, owner: User, startMs: number) {
  const fail = () => r.status === 'cancelled';
  const spec = () => {
    setRunStatus(r, 'spec', iso(startMs));
    runStage(r, 'spec-writer', 0, plan, startMs, owner, (t) => !fail() && build(0, t));
  };
  const build = (round: number, t: number) => {
    r.round = round;
    if (round > 0) for (const role of ['builder', ...reviewers] as StageRole[]) pendingStage(r, role, round);
    setRunStatus(r, 'building', iso(t));
    runStage(r, 'builder', round, plan, t, owner, (t2) => {
      if (fail()) return;
      if (!r.prNumber) {
        r.prNumber = 80 + (r.issueNumber % 17);
        r.prUrl = `https://github.com/${ORG}/${r.targetRepo ?? r.repo}/pull/${r.prNumber}`;
      }
      review(round, t2);
    });
  };
  const review = (round: number, t: number) => {
    setRunStatus(r, 'reviewing', iso(t));
    let pending = reviewers.length;
    let end = t;
    for (const role of reviewers) {
      runStage(r, role, round, plan, t, owner, (t2) => {
        end = Math.max(end, t2);
        if (--pending > 0 || fail()) return;
        if (plan.noScreenshots) {
          const ui = r.stages.filter((x) => x.round === round && (x.role === 'ux' || x.role === 'ui-design'));
          ui.forEach((x) => { x.warning = UI_WARNING; });
          r.warnings = [...(r.warnings ?? []), { round, roles: ui.map((x) => x.role), text: UI_WARNING }];
        }
        const changes = r.stages.some((x) => x.round === round && x.verdict === 'CHANGES');
        if (changes && round < r.maxRounds) build(round + 1, end + 400);
        else if (changes) {
          for (const st of r.stages) if (st.role === 'approver' && st.status === 'pending') st.status = 'skipped';
          r.error = `Reviewers still request changes after ${round} fix round(s).`;
          dropSandbox(r.id);
          setRunStatus(r, 'needs_human', iso(end));
        } else approve(round, end + 400);
      });
    }
  };
  const approve = (round: number, t: number) => {
    dropSandbox(r.id);
    for (const st of r.stages) if (st.role === 'approver' && st.status === 'pending') st.round = round;
    setRunStatus(r, 'approving', iso(t));
    runStage(r, 'approver', round, plan, t, owner, (t2, stage) => {
      if (fail()) return;
      // Like the server: what the verdict does follows the policy stored on the run (ARCHITECTURE §6 "Merge policy").
      if (r.mergePolicy === 'github') {
        r.escalation = stage.verdict === 'ESCALATE' && plan.escalation ? escalationFrom(plan.escalation) : null;
        r.error = null;
        setRunStatus(r, 'ready', iso(t2 + 1500));
        return;
      }
      // Like the server: a structured escalation is stored with every blocker open, and the error names its headline.
      r.escalation = stage.verdict === 'ESCALATE' && plan.escalation ? escalationFrom(plan.escalation) : null;
      if (stage.verdict === 'ESCALATE') r.error = `The approver escalated: ${r.escalation?.headline ?? stage.summary}`;
      else if (r.mergePolicy === 'owner_approves') {
        r.error = `The approver recommends merging: ${stage.summary} This project requires the run owner's approval before every merge.`;
      }
      if (stage.verdict === 'APPROVE' && r.mergePolicy !== 'owner_approves' && plan.refuseMerge) return refuseMerge(r, plan.refuseMerge, iso(t2 + 1500));
      setRunStatus(r, stage.verdict === 'APPROVE' && r.mergePolicy !== 'owner_approves' ? 'merged' : 'needs_human', iso(t2 + 1500));
    });
  };
  spec();
}

// ---------------------------------------------------------------- review runs (docs/ARCHITECTURE.md §6 "Review runs")

/**
 * A pull request a person opened on GitHub, as the mock's review runs read it. Title, author and refs are untrusted.
 * `headRepo`: the fork it comes from; `checks`: what a release page shows (docs/ARCHITECTURE.md §6 "External pull requests").
 */
type MockPull = {
  number: number; title: string; author: string; headRef: string; baseRef: string; linkedIssue: number | null; state: 'open' | 'merged' | 'closed';
  draft?: boolean; headRepo?: string | null; checks?: ReleasePullChecks;
};

/** The pull requests people opened, per repository (the mock has no other source of them). */
const mockPulls: Record<string, MockPull[]> = {
  'web-shop': [
    // Its review run is seeded and merges it.
    { number: 118, title: 'Show delivery estimates on the product page', author: 'dana-k', headRef: 'feature/delivery-estimates', baseRef: 'main', linkedIssue: null, state: 'open' },
    { number: 124, title: 'Remember the chosen currency across visits', author: 'mikkel', headRef: 'currency-cookie', baseRef: 'main', linkedIssue: 65, state: 'open' },
    { number: 131, title: 'Add a size guide to the product pages', author: 'dana-k', headRef: 'size-guide', baseRef: 'main', linkedIssue: null, state: 'open' },
    // Against release/1.3 (docs/ARCHITECTURE.md §6 "External pull requests"): reviewable, a draft, a fork, merged, closed,
    // and one in the release order. A title containing `fake:changes` makes its reviewers ask for changes.
    { number: 140, title: 'Fix rounding of VAT on mixed carts', author: 'dana-k', headRef: 'fix/vat-rounding', baseRef: 'release/1.3', linkedIssue: null, state: 'open', checks: { state: 'passed', detail: '4 checks passed' } },
    { number: 141, title: 'Translate the checkout into Swedish', author: 'mikkel', headRef: 'i18n-sv', baseRef: 'release/1.3', linkedIssue: null, state: 'open', draft: true, checks: { state: 'pending', detail: 'Pending: e2e' } },
    { number: 142, title: 'Faster product image thumbnails', author: 'outside-dev', headRef: 'thumbs', baseRef: 'release/1.3', linkedIssue: null, state: 'open', headRepo: 'outside-dev/web-shop', checks: { state: 'failed', detail: 'Failed: lint (failure)' } },
    { number: 143, title: 'Typo on the order confirmation page', author: 'dana-k', headRef: 'typo-confirm', baseRef: 'release/1.3', linkedIssue: null, state: 'open', checks: { state: 'passed', detail: '4 checks passed' } },
    { number: 144, title: 'Experiment: one-page checkout', author: 'mikkel', headRef: 'one-page', baseRef: 'release/1.3', linkedIssue: null, state: 'closed', checks: { state: 'none', detail: 'No checks' } },
    { number: 145, title: 'Keep the basket when logging in', author: 'dana-k', headRef: 'keep-basket', baseRef: 'release/1.3', linkedIssue: null, state: 'open', checks: { state: 'passed', detail: '4 checks passed' } },
  ],
};

/** The summary of a review run's spec-writer and builder, like the server's. */
const REVIEW_SKIPPED = 'Skipped (external pull request)';

/** Like the server's `POST /api/projects/{repo}/review-runs`: the same refusals, codes and messages (those the mock can meet). */
export function startReviewRun(
  repo: string, prNumber: number, owner: User, plan?: Partial<Plan>, createdMs = Date.now(), release: Release | null = null,
): Run {
  if (!Number.isInteger(prNumber) || prNumber < 1) throw new MockError(400, 'bad_request', 'prNumber must be a pull request number (1 or more)');
  const all = [...db.runs.values()].filter((x) => x.repo === repo);
  const pull = mockPulls[repo]?.find((p) => p.number === prNumber);
  if (!pull) throw new MockError(404, 'not_found', `Pull request #${prNumber} not found`);
  if (pull.state !== 'open') throw new MockError(409, 'pull_request_not_open', `Pull request #${prNumber} is ${pull.state}; only open pull requests can be reviewed.`);
  if (pull.draft) throw new MockError(409, 'pull_request_draft', `Pull request #${prNumber} is a draft. Mark it ready for review on GitHub first.`);
  if (pull.headRepo)
    throw new MockError(409, 'fork_not_supported', `Pull request #${prNumber} comes from the fork \`${pull.headRepo}\`. Review runs for pull requests from forks are not supported yet.`);
  if (all.some((x) => x.kind !== 'review' && x.prNumber === prNumber))
    throw new MockError(409, 'pull_request_own', `Pull request #${prNumber} was opened by Agern; it is reviewed by its own run.`);
  const active = all.find((x) => x.kind === 'review' && x.prNumber === prNumber && ACTIVE_RUN_STATUSES.includes(x.status));
  if (active) throw new MockError(409, 'active_run_exists', `Pull request #${prNumber} already has an active run (run ${active.id}, ${active.status}). Cancel it or wait for it to end.`);
  const id = uid();
  const r: Run = {
    id,
    repo,
    issueNumber: 0,
    issueTitle: pull.title,
    issueKind: 'task',
    status: 'queued',
    round: 0,
    maxRounds: 0,
    updateRounds: 0,
    maxUpdateRounds: 0,
    // Local only: Agern never pushes for a review run.
    branch: `factory/review-${prNumber}-${id.replace(/[^a-z0-9]/gi, '').slice(0, 8).toLowerCase()}`,
    prNumber,
    prUrl: `https://github.com/${ORG}/${repo}/pull/${prNumber}`,
    owner: ownerOf(owner),
    startedBySessionId: null,
    error: null,
    createdAt: iso(createdMs),
    updatedAt: iso(createdMs),
    endedAt: null,
    stages: [],
    sandbox: runSandboxFor(repo),
    sandboxVm: null,
    projectFiles: null,
    // A release-linked review run of a pull item merges into its release branch: policy automatic, as release runs.
    releaseId: release?.id ?? null,
    baseBranch: pull.baseRef,
    conversation: { sessionId: null, review: 'none', followUpFrom: null },
    mergePolicy: release ? 'automatic' : policyOf(repo),
    mergedOnGitHub: false,
    mergedBy: null,
    checkReruns: [],
    kind: 'review',
    review: { author: pull.author, headRef: pull.headRef, headSha: fakeSha(), baseRef: pull.baseRef, linkedIssue: pull.linkedIssue },
  };
  for (const role of ['spec-writer', 'builder'] as StageRole[]) {
    Object.assign(pendingStage(r, role, 0), { status: 'skipped', summary: REVIEW_SKIPPED, startedAt: r.createdAt, endedAt: r.createdAt });
  }
  for (const role of [...reviewers, 'approver'] as StageRole[]) pendingStage(r, role, 0);
  db.runs.set(r.id, r);
  touchRun(r, iso(createdMs));
  touchPullRelease(r);
  const full: Plan = { changes: {}, approver: 'APPROVE', liveFrom: () => true, ...plan };
  if (createdMs < Date.now() - 1000) reviewPipeline(r, full, owner, createdMs);
  else setTimeout(() => reviewPipeline(r, full, owner, Date.now()), 900);
  return r;
}

/** A review run's pipeline: the four reviewers, then the approver and the merge; any CHANGES ends it `changes_requested`. */
function reviewPipeline(r: Run, plan: Plan, owner: User, startMs: number) {
  const fail = () => r.status === 'cancelled';
  setRunStatus(r, 'reviewing', iso(startMs));
  let pending = reviewers.length;
  let end = startMs;
  for (const role of reviewers) {
    runStage(r, role, 0, plan, startMs, owner, (t) => {
      end = Math.max(end, t);
      if (--pending > 0 || fail()) return;
      const asking = r.stages.filter((x) => reviewers.includes(x.role) && x.verdict === 'CHANGES').map((x) => x.role);
      if (asking.length) {
        for (const st of r.stages) if (st.role === 'approver' && st.status === 'pending') Object.assign(st, { status: 'skipped', endedAt: iso(end) });
        r.error = `Reviewers request changes: ${asking.join(', ')}. The review was posted on pull request #${r.prNumber}; start a new review run when the author has pushed fixes.`;
        dropSandbox(r.id);
        setRunStatus(r, 'changes_requested', iso(end));
        return;
      }
      dropSandbox(r.id);
      setRunStatus(r, 'approving', iso(end + 400));
      runStage(r, 'approver', 0, plan, end + 400, owner, (t2, stage) => {
        if (fail()) return;
        if (r.mergePolicy === 'github') {
          r.error = null;
          setRunStatus(r, 'ready', iso(t2 + 1500));
          return;
        }
        if (stage.verdict === 'ESCALATE') r.error = `The approver escalated: ${stage.summary}`;
        else if (r.mergePolicy === 'owner_approves') {
          r.error = `The approver recommends merging: ${stage.summary} This project requires the run owner's approval before every merge.`;
        }
        setRunStatus(r, stage.verdict === 'APPROVE' && r.mergePolicy !== 'owner_approves' ? 'merged' : 'needs_human', iso(t2 + 1500));
      });
    });
  }
}

/** Like the server: what a review run refuses (it never changes its pull request). */
function refuseReviewRun(r: Run, what: string) {
  if (r.kind === 'review') throw new MockError(409, 'review_run', `A review run cannot be ${what}; start a new review run on the pull request instead.`);
}

// ---------------------------------------------------------------- update and merge (docs/ARCHITECTURE.md §6 "Retrying a run")

const targetOf = (r: Run) => r.baseBranch ?? 'main';
/** Like the server's rule for "Update from base branch". */
const updatableOnDemand = (r: Run) =>
  !r.releaseId && (r.kind ?? 'issue') === 'issue' && (r.status === 'needs_human' || (r.status === 'ready' && r.mergePolicy === 'github')) &&
  !!r.branch && !!r.prNumber && (r.updateRounds ?? 0) < (r.maxUpdateRounds ?? 2);
const updatable = (r: Run) =>
  r.status === 'needs_human' && (r.failureKind === 'migration_conflict' || r.failureKind === 'merge_conflict') && !!r.branch && !!r.prNumber &&
  (r.updateRounds ?? 0) < (r.maxUpdateRounds ?? 0);

/** Like the server's summary line of an update round. */
function updateSummary(u: RunUpdate): string {
  const n = (k: number, one: string) => `${k} ${one}${k === 1 ? '' : 's'}`;
  const parts: string[] = [];
  if (u.mergeStatus === 'up_to_date') parts.push(`already up to date with \`${u.target}\``);
  else if (u.mergeStatus) parts.push(`merged \`${u.target}\` (${n(u.incomingCount, 'commit')})`);
  if (u.conflicts.length) parts.push(n(u.conflicts.length, 'conflicted file'));
  if (u.migrations.length) parts.push(n(u.migrations.length, 'migration problem'));
  if (u.commits.length) parts.push(`builder added ${n(u.commits.length, 'commit')}`);
  return `Update round ${u.number} of ${u.maxRounds}${u.trigger === 'release' || u.trigger === 'base_moved' ? ' (automatic)' : ''}${parts.length ? `: ${parts.join('; ')}` : ''} — ${u.status}`;
}

function syncUpdateFields(r: Run) {
  r.updateAvailable = updatable(r);
  r.updateOnDemand = updatableOnDemand(r);
  for (const u of r.updates ?? []) u.summary = updateSummary(u);
}

/** The approved merge is refused because the target moved, as the server words it. */
function refuseMerge(r: Run, kind: 'migration' | 'conflict', ts: string) {
  const t = targetOf(r);
  r.maxUpdateRounds ??= 2;
  r.updateRounds ??= 0;
  const used = r.updateRounds;
  const max = r.maxUpdateRounds;
  const ending = used < max
    ? `Use "Update and merge" to have Agern merge \`${t}\` into the branch and let the builder ${kind === 'migration' ? 'renumber the migration' : 'resolve the conflicts'} (update round ${used + 1} of ${max}), or ${kind === 'migration' ? 'fix the migration on the pull request\'s branch' : 'resolve them on the pull request\'s branch'} and approve again.`
    : `The limit of ${max} update round(s) is reached: ${kind === 'migration' ? 'fix the migration' : 'resolve the conflicts'} on the pull request's branch and approve again, or build the issue again from the current \`${t}\` (in a release: Retry).`;
  r.failureKind = kind === 'migration' ? 'migration_conflict' : 'merge_conflict';
  r.failedStep = kind === 'migration' ? null : 'merge';
  r.error = kind === 'migration'
    ? `Database migration conflict with \`${t}\`: \`src/main/resources/db/migration/V7__saved_carts.sql\` has the same version (7) as \`src/main/resources/db/migration/V7__gift_cards.sql\`. Pull request #${r.prNumber} was not merged. Migrations already on \`${t}\` must stay unchanged, and a new migration needs a version above all of them. ${ending}`
    : `Merging pull request #${r.prNumber} failed: Pull Request has merge conflicts. The branch conflicts with \`${t}\` or is behind it. ${ending}`;
  dropSandbox(r.id);
  // The status first: whether the run can be updated depends on it (and a release reads it when its run ends).
  r.status = 'needs_human';
  syncUpdateFields(r);
  setRunStatus(r, 'needs_human', ts);
}

/** Like the server's "Update and merge": same checks and codes; the round always resolves in the mock. */
/** Like the server's "Update from base branch": the same round as "Update and merge", or a clean one on demand. */
export function updateRunFromBase(r: Run, by: User): Run {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can update it');
  refuseReviewRun(r, 'updated from its base branch');
  if (!by.claudeCredentialKind) throw new MockError(422, 'claude_credential_required', 'Register a Claude credential in Settings first');
  if (!updatableOnDemand(r)) throw new MockError(409, 'update_unavailable', 'Cannot update this run from its base branch');
  if (updatable(r)) return updateRun(r, by);
  return updateRun(r, by, 'owner', undefined, true);
}

export function updateRun(r: Run, by: User, trigger: RunUpdate['trigger'] = 'owner', instantAt?: number, onDemand = false): Run {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can update and merge it');
  refuseReviewRun(r, 'updated and merged');
  if (!by.claudeCredentialKind) throw new MockError(422, 'claude_credential_required', 'Register a Claude credential in Settings first');
  if (!onDemand && !updatable(r)) throw new MockError(409, 'retry_mode_unavailable', 'Cannot update and merge this run');
  if (r.conversation.review === 'running') throw new MockError(409, 'review_in_progress', 'The changes from the conversation are being reviewed; update when the reviews are in');
  const adv = r.conversation.sessionId ? db.sessions.get(r.conversation.sessionId) : undefined;
  if (adv && (adv.status === 'running' || adv.status === 'starting')) throw new MockError(409, 'agent_busy', 'The agent is still answering; wait for it or interrupt it');
  const kind = onDemand ? 'clean' : r.failureKind === 'migration_conflict' ? 'migration' : 'conflict';
  stopBlockerChecks(r, "The run's sandbox was removed");
  const round = Math.max(...r.stages.map((x) => x.round)) + 1;
  const t = targetOf(r);
  r.updateRounds = (r.updateRounds ?? 0) + 1;
  const u: RunUpdate = {
    number: r.updateRounds, round, maxRounds: r.maxUpdateRounds ?? 2, trigger, target: t,
    reason: onDemand ? `The run owner asked to bring the branch up to date with \`${t}\`.` : r.error, status: 'running',
    mergeStatus: kind === 'conflict' ? 'conflict' : 'merged', targetSha: '7c1e0a94b2d3f5e6a7b8c9d0e1f2a3b4c5d6e7f8', incomingCount: 3,
    incoming: ['Gift cards at checkout (#71)', 'Fix VAT rounding on invoices (#70)', 'Bump Kotlin to 2.1 (#69)'],
    conflicts: kind === 'conflict' ? ['src/main/kotlin/shop/cart/CartService.kt'] : [],
    migrations: kind === 'migration' ? ['`src/main/resources/db/migration/V7__saved_carts.sql` has the same version (7) as `src/main/resources/db/migration/V7__gift_cards.sql`'] : [],
    commits: [], error: null, startedAt: iso(Date.now()), endedAt: null, summary: '',
  };
  r.updates = [...(r.updates ?? []), u];
  r.error = null;
  r.failureKind = null;
  r.failedStep = null;
  r.round = round;
  if (adv) setStatus(adv, 'idle', iso(Date.now()));
  for (const role of ['builder', ...reviewers, 'approver'] as StageRole[]) pendingStage(r, role, round);
  // Like the server: the round's own approver decides again; the previous escalation no longer applies.
  r.escalation = null;
  syncUpdateFields(r);
  // instantAt: a seeded round from the past, played at once.
  const plan: Plan = { changes: {}, approver: 'APPROVE', liveFrom: () => instantAt === undefined };
  const t0 = instantAt ?? Date.now();
  u.startedAt = iso(t0);
  setRunStatus(r, 'building', iso(t0));
  runStage(r, 'builder', round, plan, t0, by, (t1) => {
    if (r.status === 'cancelled') return;
    u.commits = kind === 'clean' ? [] : [kind === 'migration' ? 'c41d2e9 Renumber the saved-carts migration to V8' : '9b0e7a1 Merge ' + t + ' into the run branch'];
    u.status = 'resolved';
    u.endedAt = iso(t1);
    syncUpdateFields(r);
    setRunStatus(r, 'reviewing', iso(t1));
    let pending = reviewers.length;
    for (const role of reviewers) {
      runStage(r, role, round, plan, t1, by, (t2) => {
        if (--pending > 0 || r.status === 'cancelled') return;
        setRunStatus(r, 'approving', iso(t2));
        runStage(r, 'approver', round, plan, t2 + 400, by, (t3) => {
          if (r.status === 'cancelled') return;
          // By the run's merge policy, as after the pipeline's approver.
          const end = r.mergePolicy === 'github' ? 'ready' : r.mergePolicy === 'owner_approves' ? 'needs_human' : 'merged';
          if (end === 'needs_human') r.error = 'The approver recommends merging. This project requires the run owner’s approval before every merge.';
          r.status = end;
          syncUpdateFields(r);
          setRunStatus(r, end, iso(t3 + 1500));
        });
      });
    }
  });
  return r;
}

// ---------------------------------------------------------------- sandboxes (docs/ARCHITECTURE.md §5 "Sandboxes")

export type MockSandboxFile = { content: string; sha256: string; definition: SandboxDefinition | null; errors: string[] };

export function sandboxStatus(repo: string, branch = 'main'): SandboxStatus {
  const f = db.sandboxFiles.get(repo);
  const approval = db.sandboxApprovals.get(repo) ?? null;
  const approvers = db.users.filter((u) => u.isAdmin).map(ownerOf);
  const base = { repo, enabled: db.sandboxEnabled, path: '.agern/sandbox.yml', branch, approval, approvers };
  if (!f) return { ...base, state: 'none', sha256: null, content: null, errors: [], definition: null };
  const state = f.definition === null ? 'invalid' : approval?.sha256 === f.sha256 ? 'approved' : 'pending';
  return { ...base, state, sha256: f.sha256, content: f.content, errors: f.errors, definition: f.definition };
}

export function approveSandbox(repo: string, sha256: string, by: User): SandboxStatus {
  if (!by.isAdmin) throw new MockError(403, 'forbidden', 'Only an admin can approve a sandbox definition');
  const f = db.sandboxFiles.get(repo);
  if (!f) throw new MockError(404, 'not_found', `${repo} has no .agern/sandbox.yml on main`);
  if (f.sha256 !== sha256.trim().toLowerCase()) {
    throw new MockError(409, 'sandbox_definition_changed', `.agern/sandbox.yml on main has changed (it is now ${f.sha256}); review it again`);
  }
  if (!f.definition) throw new MockError(422, 'sandbox_definition_invalid', `The definition is invalid: ${f.errors.join('; ')}`);
  const approval = { sha256: f.sha256, content: f.content, approvedBy: ownerOf(by), approvedAt: iso(Date.now()) };
  db.sandboxApprovals.set(repo, approval);
  feed({ type: 'sandbox_approval', repo, approval });
  return sandboxStatus(repo);
}

export function revokeSandboxApproval(repo: string, by: User): SandboxStatus {
  if (!by.isAdmin) throw new MockError(403, 'forbidden', 'Only an admin can revoke a sandbox approval');
  if (db.sandboxApprovals.delete(repo)) feed({ type: 'sandbox_approval', repo, approval: null });
  return sandboxStatus(repo);
}

/**
 * Sets the project's icon like the server (ARCHITECTURE §8 "Project icons"); the caller checked admin and visibility.
 * An SVG is recognised by its type or `.svg` name; unlike the server, the mock does not validate the SVG's content.
 */
export function setProjectIcon(repo: string, file: File) {
  if (file.size === 0) throw new MockError(400, 'empty_icon', 'The file is empty');
  if (file.size > PROJECT_ICON_MAX_BYTES) throw new MockError(413, 'icon_too_large', 'The icon is larger than 1.0 MB');
  const svg = file.type === 'image/svg+xml' || file.name.toLowerCase().endsWith('.svg');
  if (!svg && !PROJECT_ICON_TYPES.includes(file.type)) {
    throw new MockError(415, 'unsupported_icon_type', 'The icon must be a PNG, JPEG, WebP, GIF or SVG image');
  }
  // Typed explicitly so `<img>` renders an SVG whose file came without a type.
  replaceProjectIcon(repo, URL.createObjectURL(svg ? new Blob([file], { type: 'image/svg+xml' }) : file));
}

const MOCK_SVG_LOGO =
  'data:image/svg+xml,' +
  encodeURIComponent(
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="14" fill="#1f6feb"/>' +
      '<path d="M16 44 32 16l16 28z" fill="#fff"/></svg>',
  );
/** An 8×8 green PNG. */
const MOCK_PNG_LOGO =
  'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAgAAAAICAIAAABLbSncAAAAEUlEQVR4nGPQn5eNFTEMLQkAa4pOAbGDLyUAAAAASUVORK5CYII=';

/** Image files on the default branch of some mock repositories, by path. */
const REPOSITORY_IMAGES: Record<string, Record<string, string>> = {
  'web-shop': { 'logo.svg': MOCK_SVG_LOGO, 'web/public/logo.svg': MOCK_SVG_LOGO, 'art/icon.png': MOCK_PNG_LOGO },
  'billing-service': { 'docs/logo.png': MOCK_PNG_LOGO },
};

/** Like the server: a path inside the repository, trimmed and without one leading `/`. */
function repositoryPath(raw: string): string {
  const path = raw.trim().replace(/^\//, '');
  const bad =
    !path ||
    path.length > 1024 ||
    // eslint-disable-next-line no-control-regex
    /[\\\u0000-\u001f\u007f-\u009f]/.test(path) ||
    path.split('/').some((s) => s === '' || s === '.' || s === '..');
  if (bad) throw new MockError(400, 'bad_request', 'path must be a file path inside the repository');
  return path;
}

/** Sets the icon from a seeded repository file (a one-time copy); the caller checked admin and visibility. */
export function setProjectIconFromRepository(repo: string, rawPath: string) {
  const path = repositoryPath(rawPath);
  const url = REPOSITORY_IMAGES[repo]?.[path];
  if (!url) throw new MockError(404, 'icon_file_not_found', `No file \`${path}\` on the default branch`);
  replaceProjectIcon(repo, url);
}

const LOGIN_RE = /^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})$/;
const TEAM_RE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,99}$/;

/** The branches every mock project has on "GitHub" (a base branch must be one of them). */
const MOCK_BRANCHES = ['main', 'dev', 'staging'];
const BRANCH_RE = /^[A-Za-z0-9][A-Za-z0-9._/-]{0,199}$/;

/** The base branch of a settings request, checked like the server (ARCHITECTURE §6 "Base branch"); null when blank. */
function validBaseBranch(raw: string | null | undefined): string | null {
  const b = (raw ?? '').trim();
  if (!b) return null;
  const bad = (why: string) => new MockError(400, 'bad_request', `baseBranch: '${b.slice(0, 100)}' ${why}`);
  if (!BRANCH_RE.test(b)) throw bad('is not a valid branch name (letters, digits, `.`, `_`, `-` and `/`, at most 200)');
  if (b.includes('..') || b.includes('//')) throw bad('must not contain `..` or `//`');
  if (b.endsWith('/') || b.endsWith('.') || b.endsWith('.lock')) throw bad('must not end in `/`, `.` or `.lock`');
  if (b.split('/').some((c) => c.startsWith('.'))) throw bad('must not have a path component starting with `.`');
  if (b.startsWith('factory/')) throw bad("must not be one of Agern's own `factory/` branches");
  return b;
}

/** The base branch new single runs of [repo] use now (ARCHITECTURE §6 "Base branch"). */
function baseBranchOf(repo: string): string {
  const p = db.projects.find((x) => x.name === repo);
  return p?.settings.baseBranch ?? p?.defaultBranch ?? 'main';
}

/** The project's merge policy now (ARCHITECTURE §6 "Merge policy"). */
export function policyOf(repo: string): MergePolicy {
  return db.projects.find((x) => x.name === repo)?.settings.mergePolicy ?? 'automatic';
}

/** Validates and stores the project's settings like the server; the caller checked admin and visibility. */
export function setProjectSettings(repo: string, body: Partial<ProjectSettings>) {
  const p = db.projects.find((x) => x.name === repo);
  if (!p) throw new MockError(404, 'not_found', `No repository ${repo} in ${ORG}.`);
  if (!body.mergePolicy || !['automatic', 'owner_approves', 'github'].includes(body.mergePolicy)) {
    throw new MockError(400, 'bad_request', 'mergePolicy must be one of automatic, owner_approves, github');
  }
  const list = (raw: string[] | undefined, re: RegExp, what: string, field: string) => {
    const out: string[] = [];
    for (const entry of raw ?? []) {
      const e = entry.trim().replace(/^@/, '').trim();
      if (!e) continue;
      if (!re.test(e)) throw new MockError(400, 'bad_request', `${field}: '${e.slice(0, 100)}' is not a valid ${what}`);
      if (!out.some((x) => x.toLowerCase() === e.toLowerCase())) out.push(e);
    }
    if (out.length > 15) throw new MockError(400, 'bad_request', `${field}: at most 15 entries`);
    return out;
  };
  const reviewers = list(body.reviewers, LOGIN_RE, 'GitHub login', 'reviewers');
  const teamReviewers = list(body.teamReviewers, TEAM_RE, 'team slug', 'teamReviewers');
  let baseBranch = validBaseBranch(body.baseBranch);
  if (baseBranch === p.defaultBranch) baseBranch = null;
  if (baseBranch && !MOCK_BRANCHES.includes(baseBranch)) {
    throw new MockError(422, 'base_branch_not_found', `Branch \`${baseBranch}\` does not exist in ${ORG}/${repo}.`);
  }
  const releaseTag = body.releaseTag ?? true;
  const githubRelease = (body.githubRelease ?? 'off').trim() as GitHubReleaseMode;
  if (!['off', 'agern', 'workflow'].includes(githubRelease)) {
    throw new MockError(400, 'bad_request', 'githubRelease must be one of off, agern, workflow');
  }
  if (githubRelease !== 'off' && !releaseTag) throw new MockError(400, 'bad_request', 'githubRelease needs releaseTag');
  const pattern = validTagPattern(body.releaseTagPattern);
  if ('error' in pattern) throw new MockError(400, 'bad_request', pattern.error);
  const rerunChecks = body.rerunChecks ?? true;
  const maxBuildingReleases = body.maxBuildingReleases ?? 1;
  if (!Number.isInteger(maxBuildingReleases) || maxBuildingReleases < MIN_BUILDING_RELEASES || maxBuildingReleases > MAX_BUILDING_RELEASES) {
    throw new MockError(400, 'bad_request', `maxBuildingReleases must be between ${MIN_BUILDING_RELEASES} and ${MAX_BUILDING_RELEASES}`);
  }
  p.settings = { mergePolicy: body.mergePolicy, reviewers, teamReviewers, baseBranch, releaseTag, releaseTagPattern: pattern.pattern, githubRelease, rerunChecks, maxBuildingReleases };
  for (const r of db.releases.values()) if (r.repo === repo) touchRelease(r);
}

export function deleteProjectIcon(repo: string) {
  replaceProjectIcon(repo, null);
}

function replaceProjectIcon(repo: string, url: string | null) {
  const p = db.projects.find((x) => x.name === repo);
  if (!p) throw new MockError(404, 'not_found', `No repository ${repo} in ${ORG}.`);
  if (p.iconUrl?.startsWith('blob:')) URL.revokeObjectURL(p.iconUrl);
  p.iconUrl = url;
}

/** Like the backend: the run's sandbox containers are gone; admins hear about it on the feed. */
function dropSandbox(runId: string, change: 'removed' | 'stopped' = 'removed') {
  if (db.runningSandboxes.delete(runId)) feed({ type: 'sandboxes', runId, change });
}

const PREPARED_MAX_AGE_DAYS = 7;
const preparedExpired = (createdAt: string, atMs = Date.now()) => atMs - Date.parse(createdAt) > PREPARED_MAX_AGE_DAYS * 86400_000;

/** Like the backend's key: 16 hex characters from the project, platform, definition and base image (here: a plain string hash). */
function preparedKey(repo: string, platform: string, sha256: string, image: string): string {
  let a = 0x811c9dc5;
  let b = 0x01000193;
  for (const ch of `agern-prepared-v1\n${repo}\n${platform}\n${sha256}\n${image}`) {
    a = Math.imul(a ^ ch.charCodeAt(0), 0x01000193) >>> 0;
    b = Math.imul(b + ch.charCodeAt(0), 0x5bd1e995) >>> 0;
  }
  return (a.toString(16).padStart(8, '0') + b.toString(16).padStart(8, '0')).slice(0, 16);
}

/**
 * Like the backend at a sandbox's creation (default platform): reuses the project's prepared image when there is one
 * younger than the max age, else "runs setup" and stores a new one (announced on the admins' feed).
 */
function takePreparedImage(repo: string, sha256: string, image: string, atMs: number): PreparedUse {
  const key = preparedKey(repo, 'default', sha256, image);
  const img = db.preparedImages.find((x) => x.key === key);
  if (img && !preparedExpired(img.createdAt, atMs)) return { mode: 'reused', key, createdAt: img.createdAt };
  const createdAt = iso(Math.min(Date.now(), atMs + 50_000));
  db.preparedImages = [
    { repo, platform: 'default', key, definition: sha256, baseImage: image, createdAt, sizeBytes: 1_288_490_189, expired: false },
    ...db.preparedImages.filter((x) => x.key !== key),
  ].sort((x, y) => y.createdAt.localeCompare(x.createdAt));
  feed({ type: 'sandboxes', runId: '', change: 'prepared' });
  return { mode: 'prepared', key, createdAt, stale: img?.createdAt };
}

/** Like the backend: removes every prepared image no running sandbox uses (here: of projects with a running sandbox). */
export function removePreparedImages(): SandboxOverview {
  const inUse = new Set([...db.runningSandboxes.keys()].map((id) => db.runs.get(id)?.repo));
  db.preparedImages = db.preparedImages.filter((x) => inUse.has(x.repo));
  feed({ type: 'sandboxes', runId: '', change: 'prepared' });
  return sandboxOverview();
}

export function sandboxOverview(): SandboxOverview {
  const sandboxes: RunningSandbox[] = [];
  for (const [runId, sb] of db.runningSandboxes) {
    const r = db.runs.get(runId);
    const def = r && db.sandboxFiles.get(r.repo)?.definition;
    if (!r || !def) continue;
    sandboxes.push({
      runId, repo: r.repo, visible: true, issueNumber: r.issueNumber, issueTitle: r.issueTitle, runStatus: r.status, owner: r.owner,
      image: def.image, services: def.services.map((x) => x.name), sha256: r.sandbox?.sha256 ?? '', createdAt: sb.createdAt,
      cpus: def.limits.cpus, memory: def.limits.memory,
      containers: sb.containers, platforms: def.platforms.map((x) => x.name), slots: sb.containers.length,
      memoryTotal: `${parseInt(def.limits.memory, 10) * (sb.containers.length + def.services.length)}${def.limits.memory.replace(/^[0-9]+/, '')}`,
    });
  }
  sandboxes.sort((a, b) => a.createdAt.localeCompare(b.createdAt));
  return {
    enabled: db.sandboxEnabled,
    runtime: db.sandboxEnabled ? 'podman' : 'off',
    inUse: sandboxes.reduce((n, x) => n + x.slots, 0),
    limits: { maxCpus: 2, maxMemory: '4g', maxConcurrent: 4, execTimeoutMinutes: 30, registries: ['docker.io', 'ghcr.io', 'quay.io', 'mcr.microsoft.com'], maxPlatforms: 4, preparedMaxAgeDays: PREPARED_MAX_AGE_DAYS },
    sandboxes,
    prepared: db.sandboxEnabled ? db.preparedImages.map((x) => ({ ...x, expired: preparedExpired(x.createdAt) })) : [],
    preparedBytes: db.sandboxEnabled ? db.preparedImages.reduce((n, x) => n + x.sizeBytes, 0) : 0,
  };
}

export function pendingSandboxes(): PendingSandbox[] {
  const out: PendingSandbox[] = [];
  for (const [repo, f] of db.sandboxFiles) {
    const approved = db.sandboxApprovals.get(repo)?.sha256 ?? null;
    if (f.definition && approved !== f.sha256) out.push({ repo, sha256: f.sha256, image: f.definition.image, approvedSha256: approved });
  }
  return out.sort((a, b) => a.repo.localeCompare(b.repo));
}

/** Like the backend: removes the run's sandbox now; the run continues (its builder's next command would create a new one). */
export function stopSandbox(runId: string, by: User): SandboxOverview {
  const sb = db.runningSandboxes.get(runId);
  if (!sb) throw new MockError(404, 'not_found', `Run ${runId} has no sandbox right now`);
  dropSandbox(runId, 'stopped');
  emit(sb.builderSessionId, 'system', {
    level: 'warn',
    text: `An admin (${by.username}) stopped this run's sandbox: its containers and network were removed (cache volumes are kept). The run continues; the next sandbox command creates a new sandbox.`,
  }, iso(Date.now()));
  return sandboxOverview();
}

/** What a run starting now decides, like the backend's RunSandbox. */
function runSandboxFor(repo: string): RunSandbox {
  const st = sandboxStatus(repo);
  const short = st.sha256?.slice(0, 12);
  if (!st.enabled) return { state: 'disabled', reason: 'Sandboxes are switched off on this server (FACTORY_SANDBOX=off).', sha256: null, image: null, platforms: [], platformsUsed: [] };
  switch (st.state) {
    case 'none':
      return { state: 'none', reason: 'The repository has no .agern/sandbox.yml on its default branch (origin/main).', sha256: null, image: null, platforms: [], platformsUsed: [] };
    case 'invalid':
      return { state: 'invalid', reason: `.agern/sandbox.yml on origin/main is invalid: ${st.errors.join('; ')}`, sha256: st.sha256, image: null, platforms: [], platformsUsed: [] };
    case 'pending':
      return {
        state: 'unapproved',
        reason: `.agern/sandbox.yml (${short}) is not approved: ${st.approval ? `it changed since an admin approved version ${st.approval.sha256.slice(0, 12)}` : 'no version of it has been approved by an admin'}. An admin can approve it in the project's sandbox settings.`,
        sha256: st.sha256,
        image: st.definition?.image ?? null,
        platforms: [],
        platformsUsed: [],
      };
    case 'approved':
      return {
        state: 'approved',
        reason: `Sandbox definition ${short} approved by ${st.approval!.approvedBy.username}; image ${st.definition!.image}${st.definition!.platforms.length ? `; platforms ${st.definition!.platforms.map((x) => `${x.name} (${x.image})`).join(', ')}` : ''}. It is created on the builder's first sandbox command.${st.definition!.build === 'host' ? ' The project builds on the host (build: host): the sandbox is only for commands that need it.' : ''}`,
        sha256: st.sha256,
        image: st.definition!.image,
        platforms: st.definition!.platforms.map((x) => x.name),
        platformsUsed: [],
        build: st.definition!.build,
        commands: [],
        commandCount: 0,
      };
  }
}

function makeRun(repo: string, issue: Issue, owner: User, createdMs: number, startedBy: string | null, release: Release | null): Run {
  const slug = issue.title.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-|-$/g, '').slice(0, 30);
  const id = uid();
  // Like the server: every run has its own branch, suffixed with the first 8 characters of its id.
  const suffix = id.replace(/[^a-z0-9]/gi, '').slice(0, 8).toLowerCase();
  const r: Run = {
    id,
    repo,
    issueNumber: issue.number,
    issueTitle: issue.title,
    issueKind: issue.kind,
    status: 'queued',
    round: 0,
    maxRounds: effective(owner.username).maxFixRounds,
    updateRounds: 0,
    maxUpdateRounds: 2,
    branch: release
      ? `factory/release-${release.name}/issue-${issue.number}-${slug}-${suffix}`
      : `factory/issue-${issue.number}-${slug}-${suffix}`,
    prNumber: null,
    prUrl: null,
    owner: ownerOf(owner),
    startedBySessionId: startedBy,
    error: null,
    createdAt: iso(createdMs),
    updatedAt: iso(createdMs),
    endedAt: null,
    stages: [],
    sandbox: runSandboxFor(repo),
    sandboxVm: runSandboxVmFor(repo),
    projectFiles: null,
    releaseId: release?.id ?? null,
    baseBranch: release ? `release/${release.name}` : baseBranchOf(repo),
    conversation: { sessionId: null, review: 'none', followUpFrom: null },
    // The policy in force now, fixed for the run; a release run merges into its release branch as `automatic`.
    mergePolicy: release ? 'automatic' : policyOf(repo),
    mergedOnGitHub: false,
    mergedBy: null,
    checkReruns: [],
  };
  for (const role of ['spec-writer', 'builder', ...reviewers, 'approver'] as StageRole[]) pendingStage(r, role, 0);
  db.runs.set(r.id, r);
  issue.activeRunId = r.id;
  return r;
}

/** A declared workspace member (ARCHITECTURE §5 "Workspace projects"). */
type MockMember = { directory: string; repository: string; branch: string | null; label: string; visibleTo?: string[]; submodule?: boolean };

const canRead = (m: MockMember, user: User) => !m.visibleTo || m.visibleTo.includes(user.username);

/** Like `GET /api/projects/{repo}`'s `workspace`: null for a project that is one repository. */
export function workspaceOf(repo: string, user: User): Workspace | null {
  const w = db.workspaces[repo];
  if (!w) return null;
  return {
    path: '.agern/workspace.yml',
    valid: w.valid,
    errors: w.errors,
    members: w.valid
      ? w.members.map((m) => ({
          directory: m.directory, repository: m.repository, branch: canRead(m, user) ? m.branch ?? 'main' : m.branch, label: m.label,
          accessible: canRead(m, user), submodule: m.submodule ?? false,
        }))
      : [],
    contextOnly: [],
    missingLabels: [],
  };
}

/** The members whose label [issue] carries (case-insensitive), as in `Issue.workspaceMembers`. */
export function issueMembers(repo: string, issue: Issue): { directory: string; repository: string }[] {
  const w = db.workspaces[repo];
  if (!w?.valid) return [];
  const labels = new Set(issue.labels.map((l) => l.name.toLowerCase()));
  return w.members.filter((m) => labels.has(m.label.toLowerCase())).map((m) => ({ directory: m.directory, repository: m.repository }));
}

/**
 * The member [issue] belongs to by its label, with the server's refusals for a missing or ambiguous label
 * (ARCHITECTURE §6 "Workspace runs"); null outside a workspace. The mock's workspaces are all workspace.yml ones, so an
 * unlabelled issue is always refused (in a submodule workspace it would belong to the workspace repository).
 */
function workspaceMember(repo: string, issue: Issue): MockMember | null {
  const w = db.workspaces[repo];
  if (!w) return null;
  if (!w.valid) {
    const more = w.errors.length > 1 ? ` (and ${w.errors.length - 1} more)` : '';
    throw new MockError(409, 'workspace_invalid', `The workspace definition .agern/workspace.yml is invalid: ${w.errors[0]}${more}. Fix it on \`main\` first.`);
  }
  const labels = new Set(issue.labels.map((l) => l.name.toLowerCase()));
  const matching = w.members.filter((m) => labels.has(m.label.toLowerCase()));
  if (matching.length === 0) {
    throw new MockError(
      409,
      'member_label_missing',
      `Issue #${issue.number} has no member label. Add exactly one of these labels on GitHub to say which repository it belongs to: ${w.members.map((m) => `\`${m.label}\` (${m.repository})`).join(', ')}.`,
    );
  }
  if (matching.length > 1) {
    throw new MockError(
      409,
      'member_label_ambiguous',
      `Issue #${issue.number} carries the labels of several members (${matching.map((m) => m.label).join(', ')}). A run changes one member: keep exactly one of them.`,
    );
  }
  return matching[0];
}

/** The member a run of [issue] changes, with the server's refusals (ARCHITECTURE §6 "Workspace runs"); null outside a workspace. */
function workspaceTarget(repo: string, issue: Issue, user: User): { repository: string; directory: string; branch: string } | null {
  const m = workspaceMember(repo, issue);
  if (!m) return null;
  if (!canRead(m, user)) {
    throw new MockError(403, 'member_not_accessible', `Your GitHub token cannot read ${ORG}/${m.repository} (member \`${m.directory}\`), so you cannot run this issue.`);
  }
  return { repository: m.repository, directory: m.directory, branch: m.branch ?? 'main' };
}

export class MockError extends Error {
  constructor(public status: number, public code: string, message: string, public lockedUntil: string | null = null) {
    super(message);
  }
}

export function startRun(repo: string, issueNumber: number, owner: User, startedBy: string | null = null, plan?: Partial<Plan>, createdMs = Date.now(), release: Release | null = null): Run {
  const issue = db.issues[repo]?.find((i) => i.number === issueNumber);
  if (!issue) throw new MockError(404, 'not_found', `Issue #${issueNumber} not found in ${repo}.`);
  const target = release ? null : workspaceTarget(repo, issue, owner);
  if (issue.activeRunId) throw new MockError(409, 'active_run_exists', `Issue #${issueNumber} already has an active run`);
  const r = makeRun(repo, issue, owner, createdMs, startedBy, release);
  if (target) Object.assign(r, { targetRepo: target.repository, targetDirectory: target.directory, baseBranch: target.branch, sandbox: runSandboxFor(target.repository), sandboxVm: runSandboxVmFor(target.repository) });
  touchRun(r, iso(createdMs));
  const full: Plan = {
    changes: { code: ['Merge logic duplicates quantity handling from `CheckoutService`; extract a **shared helper**.'], security: ['Cart routes accept any cart id; ownership is not checked (**IDOR**).', 'Log line prints the full cart including email.'] },
    approver: 'APPROVE',
    liveFrom: () => true,
    ...plan,
  };
  if (createdMs < Date.now() - 1000) pipeline(r, full, owner, createdMs);
  else setTimeout(() => pipeline(r, full, owner, Date.now()), 900);
  return r;
}

/**
 * Test hook of the manual's screenshot tour (web/scripts/screenshots.mjs, via `window.__agernMock.addRuns`): seeds
 * [count] finished runs of [repo], each on a new issue and each newer than every run the project had before. They push
 * older runs out of the project page's list of the 12 newest, which the tour's self-check needs.
 */
export function addExtraRuns(repo: string, count: number): void {
  const issues = db.issues[repo];
  if (!issues) throw new MockError(404, 'not_found', `Project ${repo} not found.`);
  const now = Date.now();
  const newest = Math.max(now - 3600_000, ...[...db.runs.values()].filter((r) => r.repo === repo).map((r) => Date.parse(r.createdAt)));
  // Between the newest run and a few seconds ago, so that startRun plays the pipeline at once.
  const step = Math.max(1, Math.floor((now - 5000 - newest) / (count + 1)));
  let number = Math.max(0, ...issues.map((i) => i.number));
  for (let k = 0; k < count; k++) {
    number += 1;
    issues.push(issue(repo, number, 'task', `Extra run ${k + 1}`, 'alice', 0));
    startRun(repo, number, alice, null, { changes: {}, liveFrom: () => false }, newest + (k + 1) * step);
  }
}

// ---------------------------------------------------------------- escalation blockers (docs/ARCHITECTURE.md §6 "Escalation blockers")

/** A structured escalation as the server stores it: every blocker open, no check yet. */
function escalationFrom(e: PlanEscalation): RunEscalation {
  return {
    headline: e.headline, evidence: [...e.evidence], notes: [...e.notes],
    blockers: e.blockers.map((b) => ({
      title: b.title, why: b.why ?? null, resolve: b.resolve ?? null, commands: b.commands ?? [], decision: !!b.decision,
      state: 'open', note: null, by: null, at: null, check: null,
    })),
  };
}

/** Like the server's `openBlockers` of a release issue: open blockers while its run needs a human; null otherwise. */
/** The side of a mock screenshot of a before/after pair; null for a plain one or an unknown id. */
export function screenshotSide(runId: string, id: string): 'before' | 'after' | null {
  const run = db.runs.get(runId);
  return run?.stages.flatMap((st) => st.screenshots).find((x) => x.id === id)?.side ?? null;
}

/** How many screenshots a run's reviewers attached (the release row links to them). */
export const shotsOf = (run: Run): number => run.stages.reduce((n, st) => n + st.screenshots.length, 0);

export function openBlockersOf(run: Run): number | null {
  const b = run.escalation?.blockers;
  if (run.status !== 'needs_human' || !b?.length) return null;
  return b.filter((x) => x.state === 'open').length;
}

/** The release issue of [run] shows the current number of open blockers. */
function syncReleaseBlockers(run: Run) {
  const rel = run.releaseId ? db.releases.get(run.releaseId) : undefined;
  const it = rel?.issues.find((i) => i.runId === run.id);
  if (!rel || !it) return;
  it.openBlockers = openBlockersOf(run);
  touchRelease(rel);
}

/** A run's running check: the blocker it runs for, its timers and the command in flight. */
const checkJobs = new Map<string, { n: number; timers: ReturnType<typeof setTimeout>[] }>();

/** Like the server's common refusals of the blocker routes, in order (403, 409, 404); visibility is checked by the caller. */
function requireBlocker(r: Run, by: User, n: number) {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can work on its blockers');
  if (r.status !== 'needs_human') throw new MockError(409, 'run_not_waiting', `Run is ${r.status}; its blockers can only be worked on while it needs a human`);
  const b = r.escalation?.blockers[n - 1];
  if (!b || !Number.isInteger(n) || n < 1) throw new MockError(404, 'blocker_not_found', `Blocker ${n} not found`);
  return b;
}

/** `PUT /api/runs/{id}/blockers/{n}`: resolve (a decision blocker: confirm with its text) or reopen. Never changes the check. */
export function setBlocker(r: Run, by: User, n: number, state: string, note?: string): Run {
  const b = requireBlocker(r, by, n);
  if (state !== 'resolved' && state !== 'open') throw new MockError(400, 'bad_request', 'state must be resolved or open');
  if (note != null && note.length > 2000) throw new MockError(400, 'bad_request', 'note is too long (at most 2000 characters)');
  const text = note?.trim() || null;
  const at = iso(Date.now());
  if (state === 'open') Object.assign(b, { state: 'open', note: null, by: by.username, at });
  else if (b.decision) {
    if (!text) throw new MockError(422, 'decision_required', 'Write the decision to confirm this blocker');
    Object.assign(b, { state: 'confirmed', note: text, by: by.username, at });
  } else Object.assign(b, { state: 'resolved', note: text, by: by.username, at });
  touchRun(r, at);
  syncReleaseBlockers(r);
  return r;
}

/** Like the sandbox tool: a command that contains `exit <n>` (n ≠ 0) or `false` fails. */
function mockExit(command: string): number {
  const m = /\bexit\s+(\d+)/.exec(command);
  if (m && Number(m[1]) !== 0) return Number(m[1]);
  return /\bfalse\b/.test(command) ? 1 : 0;
}

/** `POST /api/runs/{id}/blockers/{n}/check`: runs the blocker's commands one by one (simulated, ~600 ms each). */
export function startBlockerCheck(r: Run, by: User, n: number): Run {
  const b = requireBlocker(r, by, n);
  if (!b.commands.length) throw new MockError(409, 'blocker_has_no_commands', 'This blocker has no commands to run');
  if (r.conversation.review === 'running') throw new MockError(409, 'review_in_progress', 'The changes from the conversation are being reviewed; continue when the reviews are in');
  const adv = r.conversation.sessionId ? db.sessions.get(r.conversation.sessionId) : undefined;
  if (adv && (adv.status === 'running' || adv.status === 'starting' || db.players.has(adv.id))) throw new MockError(409, 'agent_busy', 'The agent is still answering; wait for it or interrupt it');
  if (checkJobs.has(r.id) || r.escalation?.blockers.some((x) => x.check?.state === 'running'))
    throw new MockError(409, 'check_running', 'The commands of a blocker are running in the sandbox; wait for them or stop them');
  if (r.sandbox?.state !== 'approved') throw new MockError(409, 'sandbox_unavailable', `This run has no sandbox: ${r.sandbox?.reason ?? 'The run has no sandbox decision.'}`);
  const now = Date.now();
  const check: BlockerCheck = { state: 'running', by: by.username, startedAt: iso(now), endedAt: null, message: null, results: [] };
  b.check = check;
  const approver = [...r.stages].reverse().find((x) => x.role === 'approver' && x.sessionId);
  const sid = approver?.sessionId ?? null;
  // Like the server: a sandbox is created for the check and removed afterwards.
  const image = r.sandbox.image ?? 'sandbox';
  db.runningSandboxes.set(r.id, { createdAt: iso(now), builderSessionId: sid ?? '', containers: [{ platform: 'default', image, createdAt: iso(now), kind: 'build' }] });
  feed({ type: 'sandboxes', runId: r.id, change: 'created' });
  const job = { n, timers: [] as ReturnType<typeof setTimeout>[] };
  checkJobs.set(r.id, job);
  const finish = (state: BlockerCheck['state']) => {
    checkJobs.delete(r.id);
    Object.assign(check, { state, endedAt: iso(Date.now()) });
    dropSandbox(r.id);
    touchRun(r);
  };
  const step = (i: number) => {
    if (i >= b.commands.length) return finish('passed');
    job.timers.push(setTimeout(() => {
      if (check.state !== 'running') return;
      const command = b.commands[i];
      const exitCode = mockExit(command);
      const output = exitCode === 0 ? `ran: ${command}\n` : `ran: ${command}\nerror: the command failed with status ${exitCode}\n`;
      const durationMs = 600;
      check.results = [...check.results, { command, exitCode, timedOut: false, durationMs, output, truncated: false }];
      if (r.sandbox) {
        r.sandbox.commands = [...(r.sandbox.commands ?? []), { command: command.split('\n')[0].slice(0, 200), platform: null }].slice(0, 50);
        r.sandbox.commandCount = (r.sandbox.commandCount ?? 0) + 1;
      }
      if (sid) {
        emit(sid, 'system', {
          level: exitCode === 0 ? 'info' : 'warn',
          text: `Sandbox \`${command}\`: exit ${exitCode} in ${durationMs / 1000} s`,
          sandbox: { kind: 'exec', command, exitCode, timedOut: false, durationMs, output, outputTruncated: false, platform: null },
        }, iso(Date.now()));
      }
      if (exitCode !== 0) return finish('failed');
      touchRun(r);
      step(i + 1);
    }, 600));
  };
  step(0);
  touchRun(r, iso(now));
  return r;
}

/** Ends run [r]'s running check `stopped` with [message] (Stop, approve, cancel, update); its sandbox is removed. */
function stopBlockerChecks(r: Run, message: string) {
  const job = checkJobs.get(r.id);
  if (!job) return;
  job.timers.forEach(clearTimeout);
  checkJobs.delete(r.id);
  const c = r.escalation?.blockers[job.n - 1]?.check;
  if (c?.state === 'running') Object.assign(c, { state: 'stopped', endedAt: iso(Date.now()), message });
  dropSandbox(r.id);
  touchRun(r);
}

/** `DELETE /api/runs/{id}/blockers/{n}/check`: stops that blocker's running check. */
export function stopBlockerCheck(r: Run, by: User, n: number): Run {
  requireBlocker(r, by, n);
  if (checkJobs.get(r.id)?.n !== n) throw new MockError(409, 'check_not_running', 'No check of this blocker is running');
  stopBlockerChecks(r, `Stopped by ${by.username}`);
  return r;
}

/**
 * The owner marks a `needs_human` run as a partial delivery or a complete one (docs/ARCHITECTURE.md §6 "Partial delivery").
 */
export function setRunPartial(r: Run, by: User, partial: boolean) {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can change whether it is a partial delivery');
  if (r.releaseId || r.kind === 'sync')
    throw new MockError(409, 'partial_not_supported', "A release run's issue is closed by its release; partial delivery does not apply.");
  if (r.kind === 'review') throw new MockError(409, 'partial_not_supported', 'A review run belongs to no issue; partial delivery does not apply.');
  if (r.status !== 'needs_human') throw new MockError(409, 'run_not_waiting', `Run is ${r.status}, not needs_human`);
  if (!!r.partial === partial) return;
  r.partial = partial;
  r.partialSetBy = by.username;
  touchRun(r, iso(Date.now()));
}

/** [closeIssue]: false keeps the issue open (partial delivery), true closes it, undefined merges as the run is marked. */
export function approveRun(r: Run, by: User, closeIssue?: boolean) {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner can approve this run.');
  if (r.mergePolicy === 'github') {
    throw new MockError(409, 'merge_on_github', `This project merges on GitHub: Agern does not merge. Review and merge pull request ${r.prUrl ?? '(none)'} on GitHub.`);
  }
  if (r.status === 'merged' && r.mergedOnGitHub) {
    throw new MockError(409, 'pull_request_merged', `Pull request #${r.prNumber} was already merged on GitHub${r.mergedBy ? ` by @${r.mergedBy}` : ''}; run ${r.id} is merged and nothing was merged again.`);
  }
  if (r.status !== 'needs_human') throw new MockError(409, 'conflict', 'Run is not waiting for a human.');
  if (r.workflowReview) throw new MockError(409, 'workflow_review_pending', 'Decide about the workflow files of this run first.');
  if (closeIssue !== undefined) {
    if (!closeIssue && r.kind === 'review') throw new MockError(409, 'partial_not_supported', 'A review run belongs to no issue; partial delivery does not apply.');
    if (!closeIssue && (r.releaseId || r.kind === 'sync'))
      throw new MockError(409, 'partial_not_supported', "A release run's issue is closed by its release; partial delivery does not apply.");
    if (!r.releaseId && r.kind !== 'sync' && r.kind !== 'review') setRunPartial(r, by, !closeIssue);
  }
  const adv = r.conversation.sessionId ? db.sessions.get(r.conversation.sessionId) : undefined;
  if (r.conversation.review === 'running') throw new MockError(409, 'review_in_progress', 'Changes from the conversation are being reviewed; wait for the reviews.');
  if (adv && (adv.status === 'running' || adv.status === 'starting')) throw new MockError(409, 'agent_busy', 'The agent is still answering; wait for it or interrupt it');
  if (r.conversation.review === 'required') throw new MockError(409, 'review_required', 'Changes from the conversation have not been reviewed yet. Review them again first.');
  stopBlockerChecks(r, "The run's sandbox was removed");
  if (adv) setStatus(adv, 'done', iso(Date.now()));
  r.error = null;
  setRunStatus(r, 'merged', iso(Date.now()));
}

/** The difference of the seeded run's workflow files; one line has a hidden character. */
export const WORKFLOW_DIFF = `diff --git a/.github/workflows/nightly.yml b/.github/workflows/nightly.yml
--- a/.github/workflows/nightly.yml
+++ b/.github/workflows/nightly.yml
@@ -1,3 +1,3 @@
 name: Nightly
-on: workflow_dispatch
+on: push
 jobs:
diff --git a/.github/workflows/test.yml b/.github/workflows/test.yml
--- a/.github/workflows/test.yml
+++ b/.github/workflows/test.yml
@@ -2,3 +2,4 @@
 on:
+  pull_request:
   push:
-    branches: [main]
+    branches: [main, 'release/**'] # all\u200b
`;

/** The owner allows or rejects a run's workflow files (docs/ARCHITECTURE.md §6 "Workflow files"). */
export function decideRunWorkflows(r: Run, by: User, key: string, allow: boolean) {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can decide about its workflow files');
  if (r.status !== 'needs_human' || !r.workflowReview) throw new MockError(409, 'run_not_waiting', 'No workflow files wait on this run');
  if (r.workflowReview.key !== key) throw new MockError(409, 'workflow_review_changed', 'The workflow files changed since you looked. Look at them again.');
  r.workflowReview = null;
  r.failureKind = null;
  if (allow) {
    r.error = null;
    r.prNumber = 183;
    r.prUrl = `https://github.com/${ORG}/${r.repo}/pull/183`;
    setRunStatus(r, 'merged', iso(Date.now()));
    return;
  }
  r.error = `@${by.username} did not allow the branch's workflow files. Nothing was pushed.`;
  setRunStatus(r, 'failed', iso(Date.now()));
}

/** "Merge anyway" (docs/ARCHITECTURE.md §6 "Checks before a merge"): owner only, bound to the checks' head commit. */
export function mergeAnywayRun(r: Run, by: User, headSha: string) {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can merge it.');
  const c = r.checks;
  if ((r.status !== 'needs_human' && r.status !== 'waiting_for_checks') || !r.prNumber || !c || !['failed', 'pending', 'awaiting', 'unknown'].includes(c.state))
    throw new MockError(409, 'run_not_overridable', 'Only a run whose checks blocked its merge can be merged anyway.');
  if (c.byRules)
    throw new MockError(409, 'rules_block_merge', `GitHub's rules on \`${c.base ?? r.baseBranch ?? 'main'}\` require checks that have not passed; Agern cannot merge over them.`);
  if (c.sha !== headSha) throw new MockError(409, 'checks_changed', 'The checks changed since you looked. Look at them again before merging.');
  const now = iso(Date.now());
  stopBlockerChecks(r, "The run's sandbox was removed");
  r.checks = { ...c, waitingSince: null, deadline: null, overriddenBy: by.username, overriddenAt: now, watchUntil: null };
  r.error = null;
  setRunStatus(r, 'merged', now);
}

export function cancelRun(r: Run) {
  stopBlockerChecks(r, "The run's sandbox was removed");
  const adv = r.conversation.sessionId ? db.sessions.get(r.conversation.sessionId) : undefined;
  if (adv && !['done', 'failed', 'stopped'].includes(adv.status)) stopSession(adv);
  if (r.conversation.review === 'running') r.conversation.review = 'required';
  for (const st of r.stages) {
    if (st.status === 'running' && st.sessionId) {
      const s = db.sessions.get(st.sessionId);
      if (s) stopSession(s);
      st.status = 'failed';
      st.endedAt = iso(Date.now());
    } else if (st.status === 'pending') {
      st.status = 'skipped';
      st.endedAt = iso(Date.now());
    }
  }
  dropSandbox(r.id);
  setRunStatus(r, 'cancelled', iso(Date.now()));
}

// ---------------------------------------------------------------- conversation (docs/ARCHITECTURE.md §6 "Conversation")

const shortSha = () => Math.random().toString(16).slice(2, 9).padEnd(7, '0');

/** Like the backend: the owner's message to the run's advisor while it needs a human. Same checks and codes. */
export function talkToRun(r: Run, text: string, by: User): { status: 'accepted'; sessionId: string } {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can talk to its agent');
  refuseReviewRun(r, 'talked to');
  if (r.status !== 'needs_human') throw new MockError(409, 'run_not_waiting', `Run is ${r.status}; the agent can only be talked to while the run needs a human`);
  if (!text.trim()) throw new MockError(400, 'bad_request', 'text must not be empty');
  if (text.length > 100_000) throw new MockError(400, 'bad_request', 'text is too long');
  if (r.conversation.review === 'running') throw new MockError(409, 'review_in_progress', 'Changes from the conversation are being reviewed; wait for the reviews.');
  let s = r.conversation.sessionId ? db.sessions.get(r.conversation.sessionId) : undefined;
  if (s && (s.status === 'running' || s.status === 'starting' || db.players.has(s.id))) throw new MockError(409, 'agent_busy', 'The agent is still answering; wait for it or interrupt it');
  if (checkJobs.has(r.id)) throw new MockError(409, 'check_running', 'The commands of a blocker are running in the sandbox; wait for them or stop them');
  if (!by.claudeCredentialKind) throw new MockError(422, 'claude_credential_required', 'Register a Claude credential in Settings first');
  const ts = iso(Date.now());
  if (!s) {
    s = newSession(r.repo, 'advisor', by, { runId: r.id, issueNumber: r.issueNumber, title: `advisor · #${r.issueNumber}` });
    r.conversation.sessionId = s.id;
    touchRun(r, ts);
  }
  const first = (db.events.get(s.id) ?? []).every((e) => e.type !== 'claude');
  if (first || !s.live) emit(s.id, 'system', { level: 'info', text: 'The agent was given the run’s context: the issue, the spec, the diff, the reviewers’ findings and why the run needs a human.' }, ts);
  const change = /change/i.test(text);
  const reason = r.error?.split('\n\n')[0] ?? 'The run needs a human.';
  const steps: Step[] = change
    ? [
        { kind: 'think', text: 'The owner asks for a change. Keep it minimal, run the checks, commit.' },
        { kind: 'tool', name: 'Bash', input: { command: 'git diff --stat origin/main...HEAD' }, result: ' AGERN_FAKE.md | 1 +\n 1 file changed, 1 insertion(+)' },
        { kind: 'tool', name: 'Bash', input: { command: 'git commit -am "Apply the change the run owner asked for"' }, result: '[factory 3f2a1c9] Apply the change the run owner asked for\n 1 file changed, 1 insertion(+)' },
        { kind: 'text', text: 'Done: I committed the change. The factory pushes it and the four reviewers look at it again; only you can approve the run.' },
      ]
    : [
        { kind: 'tool', name: 'Bash', input: { command: 'git diff --stat origin/main...HEAD' }, result: ' AGERN_FAKE.md | 1 +\n 1 file changed, 1 insertion(+)' },
        { kind: 'text', text: `Advisor: ${text}\n\n${reason}\n\nThe diff touches \`AGERN_FAKE.md\`. The reviewers' findings are in the rounds above; ask me for a change if you want one before approving.` },
      ];
  const p = new Player('live', Date.now());
  db.players.set(s.id, p);
  const sess = s;
  play(sess, steps, p, {
    userText: text,
    init: true,
    onDone: () => {
      db.players.delete(sess.id);
      setStatus(sess, 'idle', iso(Date.now()));
      if (change && r.status === 'needs_human') followUpReview(r, by);
    },
  });
  return { status: 'accepted', sessionId: s.id };
}

/** Like the backend's follow-up review: four reviewers in a new round; the approver does not run again. */
function followUpReview(r: Run, owner: User) {
  const round = Math.max(...r.stages.map((x) => x.round)) + 1;
  r.round = round;
  r.conversation.followUpFrom ??= round;
  r.conversation.review = 'running';
  for (const role of reviewers) pendingStage(r, role, round);
  touchRun(r, iso(Date.now()));
  const plan: Plan = { changes: {}, approver: 'APPROVE', liveFrom: () => true };
  let pending = reviewers.length;
  const sha = shortSha();
  const n = round - r.conversation.followUpFrom + 1;
  for (const role of reviewers) {
    runStage(r, role, round, plan, Date.now(), owner, () => {
      if (--pending > 0 || r.status !== 'needs_human') return;
      const changes = r.stages.filter((x) => x.round === round && x.verdict === 'CHANGES').map((x) => x.role);
      const base = (r.error ?? '').split('\n\n**Follow-up review')[0];
      r.error = `${base}\n\n**Follow-up review ${n}** (commit \`${sha}\`): ${changes.length ? `${changes.join(', ')} still request changes.` : 'all four reviewers pass.'}`;
      r.conversation.review = 'none';
      const adv = r.conversation.sessionId;
      if (adv) emit(adv, 'system', { level: 'info', text: `Follow-up review ${n}: ${reviewers.map((x) => `${x} ${r.stages.find((st) => st.role === x && st.round === round)?.verdict ?? '—'}`).join(', ')}.` }, iso(Date.now()));
      touchRun(r, iso(Date.now()));
    });
  }
}

/** Like the backend's "Review again". */
export function reviewRun(r: Run, by: User) {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can review it again');
  refuseReviewRun(r, 'reviewed again');
  if (r.status !== 'needs_human') throw new MockError(409, 'run_not_waiting', `Run is ${r.status}; the agent can only be talked to while the run needs a human`);
  if (r.conversation.review === 'running') throw new MockError(409, 'review_in_progress', 'Changes from the conversation are being reviewed; wait for the reviews.');
  const s = r.conversation.sessionId ? db.sessions.get(r.conversation.sessionId) : undefined;
  if (s && (s.status === 'running' || s.status === 'starting')) throw new MockError(409, 'agent_busy', 'The agent is still answering; wait for it or interrupt it');
  if (!by.claudeCredentialKind) throw new MockError(422, 'claude_credential_required', 'Register a Claude credential in Settings first');
  if (r.conversation.review === 'none' || !s) throw new MockError(409, 'nothing_to_review', 'Nothing changed since the last review.');
  followUpReview(r, by);
}

// ---------------------------------------------------------------- releases (same rules and error codes as the server)

const RELEASE_NAME = /^[A-Za-z0-9][A-Za-z0-9._-]{0,49}$/;
const RELEASE_NAME_RULE =
  "A release name is 1 to 50 letters, digits, '.', '_' or '-', starts with a letter or digit, and must not contain '..' or end with '.' or '.lock'.";

/** The project's settings now (defaults for a project the mock does not know). */
function settingsOf(repo: string): ProjectSettings {
  return (
    db.projects.find((x) => x.name === repo)?.settings ?? {
      mergePolicy: 'automatic', reviewers: [], teamReviewers: [], baseBranch: null, releaseTag: true, releaseTagPattern: 'v{name}', githubRelease: 'off', rerunChecks: true, maxBuildingReleases: 1,
    }
  );
}

/** The web page of tag [tag] of [repo], each segment encoded. */
const tagUrl = (repo: string, tag: string) => `https://github.com/${ORG}/${repo}/releases/tag/${tag.split('/').map(encodeURIComponent).join('/')}`;

/** Strictly increasing `updatedAt`, like the server's touch. */
function touchRelease(r: Release) {
  r.mergePolicy = policyOf(r.repo);
  r.plannedTag = r.status === 'released' || r.status === 'cancelled' ? null : plannedTag(settingsOf(r.repo), r.name);
  // As the server: an approval ends when the release leaves `ready` (built again, cancelled or released).
  if (r.approval && r.status !== 'ready') {
    const text = r.status === 'released' ? null : `The approval ended: the release is ${r.status === 'building' ? 'building again' : r.status}.`;
    r.approval = null;
    if (text) addReleaseEvent(r, 'approval_withdrawn', null, text);
  }
  if (r.status !== 'ready') r.gate = null;
  r.pulls = releasePulls(r);
  const now = Date.now();
  r.updatedAt = iso(Math.max(now, Date.parse(r.updatedAt) + 1));
  feed({ type: 'release', repo: r.repo, release: r });
}

function validRelease(repo: string, rawName: string, rawDescription: string, self?: string) {
  const name = rawName.trim();
  if (!RELEASE_NAME.test(name) || name.includes('..') || name.endsWith('.') || name.endsWith('.lock')) throw new MockError(400, 'bad_request', RELEASE_NAME_RULE);
  const description = rawDescription.trim();
  if (description.length > 2000) throw new MockError(400, 'bad_request', 'The description is too long (at most 2000 characters)');
  const taken = [...db.releases.values()].some((r) => r.repo === repo && r.id !== self && r.name.toLowerCase() === name.toLowerCase());
  if (taken) throw new MockError(409, 'release_name_taken', `A release named "${name}" already exists in this project`);
  return { name, description };
}

export const releasesOf = (repo: string) =>
  [...db.releases.values()].filter((r) => r.repo === repo).sort((a, b) => b.createdAt.localeCompare(a.createdAt) || a.id.localeCompare(b.id));

export function releaseOfIssue(repo: string, n: number): { id: string; name: string } | null {
  const r = releasesOf(repo).find((x) => x.issues.some((i) => i.number === n));
  return r ? { id: r.id, name: r.name } : null;
}

export function getRelease(id: string): Release {
  const r = db.releases.get(id);
  if (!r) throw new MockError(404, 'not_found', 'Release not found');
  // Like the server: each row counts its run's screenshots when it is read.
  for (const it of r.issues) {
    const run = it.runId ? db.runs.get(it.runId) : undefined;
    it.screenshots = run ? shotsOf(run) : 0;
  }
  return r;
}

function validMode(raw: string | undefined): ReleaseMode {
  const m = (raw ?? '').trim().toLowerCase() || 'manual';
  if (m !== 'manual' && m !== 'automatic') throw new MockError(400, 'bad_request', 'The release mode must be "manual" or "automatic"');
  return m;
}

export function createRelease(
  repo: string,
  body: { name: string; description: string; mode?: ReleaseMode },
  by: User,
  createdMs = Date.now(),
): Release {
  const { name, description } = validRelease(repo, body.name, body.description ?? '');
  const mode = validMode(body.mode);
  if (mode === 'automatic') requireAutomaticAllowed(repo);
  const r: Release = {
    id: uid(),
    repo,
    name,
    description,
    status: 'planning',
    createdBy: ownerOf(by),
    createdAt: iso(createdMs),
    updatedAt: iso(createdMs),
    issues: [],
    owner: null,
    branch: null,
    startedAt: null,
    endedAt: null,
    pause: null,
    scheduledAt: null,
    waitingFor: null,
    startFailure: null,
    prNumber: null,
    prUrl: null,
    targetBranch: null,
    mergeState: 'unknown',
    mergeMethod: null,
    notice: null,
    readyAt: null,
    releasedAt: null,
    releasedBy: null,
    mergeCommit: null,
    mode,
    mergePolicy: policyOf(repo),
    releasedAutomatically: false,
    checks: null,
    repositories: [],
    gate: null,
    approval: null,
    history: [],
  };
  db.releases.set(r.id, r);
  feed({ type: 'release', repo, release: r });
  return r;
}

const RELEASE_STATUS_TEXT: Record<Release['status'], string> = {
  planning: 'in preparation',
  scheduled: 'scheduled',
  building: 'building',
  paused: 'paused',
  ready: 'ready to release',
  released: 'released',
  cancelled: 'cancelled',
};

/** One release for `/factory releases`: status, progress, and each issue's state when it is not waiting. */
function releaseSummary(r: Release): string {
  const n = r.issues.length;
  const merged = r.issues.filter((i) => i.state === 'merged').length;
  const planned = r.status === 'planning' || r.status === 'scheduled';
  const progress = planned ? `${n} issue${n === 1 ? '' : 's'}` : `${merged} of ${n} merged`;
  const lines = r.issues.map((i) => `    #${i.number} ${i.title}${i.state === 'waiting' ? '' : ` — ${i.state}`}${(i.state === 'held' || i.state === 'skipped') && i.note ? ` (${i.note})` : ''}`);
  return [`• ${r.name} — ${planned ? releaseState(r) : RELEASE_STATUS_TEXT[r.status]}, ${progress}`, ...lines].join('\n');
}

const isActiveRelease = (r: Release) => r.status === 'building' || r.status === 'paused';
/** Started and still open: building, paused or ready (owner rules apply). */
const isStartedOpen = (r: Release) => isActiveRelease(r) || r.status === 'ready';

function notEditable(r: Release): never {
  throw new MockError(409, 'release_not_editable', `Release "${r.name}" is released and kept as history.`);
}

/**
 * Who may change a started release (a `planning` release: anyone who can see the project). `owner`: only the user who
 * started it; `ownerOrAdmin`: admins too. Same 403 message as the server.
 */
function guardRelease(r: Release, by: User, who: 'owner' | 'ownerOrAdmin') {
  if (r.status === 'planning' || r.status === 'scheduled' || !r.owner) return;
  if (r.owner.username === by.username || (who === 'ownerOrAdmin' && by.isAdmin)) return;
  throw new MockError(403, 'forbidden', `Only ${r.owner.username}, who started this release, ${who === 'ownerOrAdmin' ? 'or an admin ' : ''}can do this`);
}

/**
 * Manual or automatic (as the server: planned → anyone; scheduled or started → automatic owner only, manual owner or
 * admin; released or cancelled → 409). Switched to automatic, a ready release that is green goes out at once.
 */
export function setReleaseMode(r: Release, rawMode: string, by: User) {
  const mode = validMode(rawMode);
  if (r.status === 'released') notEditable(r);
  if (r.status === 'cancelled') throw new MockError(409, 'release_closed', 'The release is cancelled');
  if (r.status !== 'planning') guardRelease(r, by, mode === 'automatic' ? 'owner' : 'ownerOrAdmin');
  if (mode === 'automatic') requireAutomaticAllowed(r.repo);
  if (r.mode === mode) return r;
  r.mode = mode;
  touchRelease(r);
  evaluateRelease(r);
  return r;
}

export function updateRelease(r: Release, body: { name: string; description: string }, by: User) {
  if (r.status === 'released') notEditable(r);
  guardRelease(r, by, 'ownerOrAdmin');
  const v = validRelease(r.repo, body.name, body.description ?? '', r.id);
  if (r.status !== 'planning' && r.status !== 'scheduled' && v.name !== r.name) throw new MockError(409, 'release_name_locked', 'The name is fixed once the release is started');
  Object.assign(r, v);
  touchRelease(r);
  return r;
}

export function deleteRelease(r: Release, by: User) {
  if (r.status === 'scheduled') throw new MockError(409, 'release_scheduled', 'Cancel the scheduled start before deleting this release');
  if (r.status === 'released') notEditable(r);
  if (isStartedOpen(r)) throw new MockError(409, 'release_active', 'Cancel the release first');
  guardRelease(r, by, 'ownerOrAdmin');
  db.releases.delete(r.id);
  feed({ type: 'release_deleted', repo: r.repo, releaseId: r.id });
}

/** Assigns (moving from other releases) or, with `releaseId` null, unassigns. All-or-nothing. */
export function assignIssues(repo: string, numbers: number[], releaseId: string | null, by: User, pullNumbers: number[] = []) {
  const total = numbers.length + pullNumbers.length;
  if (!total || total > 100 || [...numbers, ...pullNumbers].some((n) => !Number.isInteger(n) || n <= 0)) throw new MockError(400, 'bad_request', 'Give 1 to 100 issue numbers');
  // Taking out works by number, whichever list names it.
  if (releaseId === null) numbers = [...numbers, ...pullNumbers];
  const pulls = releaseId === null ? [] : [...new Set(pullNumbers)];
  const nums = [...new Set(numbers)];
  const changed = new Set<Release>();
  const sourceOf = (n: number) => releasesOf(repo).find((r) => r.issues.some((i) => i.number === n));
  let target: Release | null = null;
  if (releaseId !== null) {
    target = db.releases.get(releaseId) ?? null;
    if (!target || target.repo !== repo) throw new MockError(404, 'not_found', 'Release not found');
    if (target.status === 'cancelled') throw new MockError(409, 'release_closed', `Release "${target.name}" is cancelled; it takes no more issues`);
    if (target.status === 'released') notEditable(target);
    guardRelease(target, by, 'owner');
    // Pull requests against the release branch (docs/ARCHITECTURE.md §6 "External pull requests"), as the server checks them.
    if (pulls.length && (!target.branch || !isStartedOpen(target)))
      throw new MockError(409, 'release_not_started', 'Pull requests can only be put into the order of a started release.');
    for (const n of pulls) {
      const p = mockPulls[repo]?.find((x) => x.number === n);
      if (!p) throw new MockError(404, 'not_found', `Pull request #${n} not found`);
      if (p.state !== 'open') throw new MockError(409, 'pull_request_not_open', `Pull request #${n} is ${p.state}; only open pull requests can be put into the release order.`);
      if (p.baseRef !== target.branch) throw new MockError(409, 'pull_request_wrong_base', `Pull request #${n} targets \`${p.baseRef}\`, not \`${target.branch}\`.`);
      if (p.headRepo)
        throw new MockError(409, 'fork_not_supported', `Pull request #${n} comes from the fork \`${p.headRepo}\`. Review runs for pull requests from forks are not supported yet.`);
    }
  }
  // Check everything before changing anything.
  const moving = nums.flatMap((n) => {
    const i = db.issues[repo]?.find((x) => x.number === n);
    if (target) {
      if (!i) throw new MockError(404, 'not_found', `Issue #${n} not found`);
      if (i.state !== 'open') throw new MockError(409, 'issue_closed', `Issue #${n} is closed; only open issues can be planned in a release`);
      // A workspace's issue is built in the member its label names: the same label rules as a run.
      if (!target.issues.some((x) => x.number === n)) workspaceMember(repo, i);
    }
    const source = sourceOf(n);
    if (!source || source === target) return [];
    if (source.status === 'released') notEditable(source);
    guardRelease(source, by, 'ownerOrAdmin');
    const state = source.issues.find((x) => x.number === n)!.state;
    if (isStartedOpen(source) && state !== 'waiting' && state !== 'held' && state !== 'skipped')
      throw new MockError(409, 'release_issue_started', `Issue #${n} is ${state} in release "${source.name}"; only waiting, held or skipped issues can be taken out`);
    return [{ n, source }];
  });
  // A ready release builds again for new issues: it needs a free building slot of the project.
  const adds = target ? nums.filter((n) => !target!.issues.some((x) => x.number === n)) : [];
  const pullAdds = target ? pulls.filter((n) => !target!.issues.some((x) => x.number === n)) : [];
  if (target && target.status === 'ready' && adds.length + pullAdds.length) requireSlot(target);
  for (const { n, source } of moving) {
    source.issues = source.issues.filter((i) => i.number !== n);
    changed.add(source);
  }
  if (target) {
    for (const n of adds) {
      const i = db.issues[repo]!.find((x) => x.number === n)!;
      const m = workspaceMember(repo, i);
      target.issues.push({
        number: n, title: i.title, kind: i.kind, state: 'waiting', runId: null, note: null, prNumber: null, prUrl: null,
        targetRepo: m?.repository ?? null, targetDir: m?.directory ?? null,
      });
      changed.add(target);
    }
    for (const n of pullAdds) {
      const p = mockPulls[repo]!.find((x) => x.number === n)!;
      target.issues.push({ number: n, title: p.title, kind: 'task', state: 'waiting', runId: null, note: null, prNumber: null, prUrl: null, targetRepo: null, targetDir: null, pull: true });
      changed.add(target);
    }
    if (adds.length + pullAdds.length && target.status === 'ready') Object.assign(target, { status: 'building', readyAt: null });
  }
  changed.forEach(touchRelease);
  // New issues are built; a source may have nothing left to build, a ready one may be complete now.
  changed.forEach((r) => advanceRelease(r));
  return releasesOf(repo);
}

// Scheduled start (docs/ARCHITECTURE.md §6 "Scheduled start"): a release whose time comes starts through the same
// start as "start now", as its owner; a refusal returns it to planning with the reason as its start failure.

const ISO_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,9})?)?(Z|[+-]\d{2}:\d{2})$/i;
const scheduleTimers = new Map<string, ReturnType<typeof setTimeout>>();

/** `/factory releases` state text, as the server's `ReleaseService.describe`. */
export function releaseState(r: Release): string {
  if (r.status === 'scheduled') {
    const at = r.scheduledAt ? new Date(r.scheduledAt).toISOString().replace('.000Z', 'Z') : '?';
    return `scheduled for ${at} by ${r.owner?.username ?? 'unknown'}${r.waitingFor ? `, waiting for release "${r.waitingFor.name}"` : ''}`;
  }
  if (r.status === 'planning') return `in preparation${r.startFailure ? ` (scheduled start failed: ${r.startFailure.reason})` : ''}`;
  return r.status;
}

function armSchedule(r: Release) {
  clearTimeout(scheduleTimers.get(r.id));
  scheduleTimers.delete(r.id);
  if (r.status !== 'scheduled' || !r.scheduledAt) return;
  // setTimeout holds at most ~24.8 days; longer waits re-arm when they fire.
  const wait = Math.min(Math.max(0, Date.parse(r.scheduledAt) - Date.now()), 2 ** 31 - 1);
  scheduleTimers.set(r.id, setTimeout(() => releaseDue(r.id), wait));
}

function releaseDue(id: string) {
  scheduleTimers.delete(id);
  const r = db.releases.get(id);
  if (!r || r.status !== 'scheduled' || !r.scheduledAt) return;
  if (Date.parse(r.scheduledAt) > Date.now()) return armSchedule(r);
  // Waits while every building slot is occupied, naming the oldest release in one; a held release never makes it wait.
  const busy = slotHoldersWhenFull(r)[0];
  if (busy) {
    if (r.waitingFor?.id !== busy.id) {
      r.waitingFor = { id: busy.id, name: busy.name };
      touchRelease(r);
    }
    scheduleTimers.set(r.id, setTimeout(() => releaseDue(r.id), 15_000));
    return;
  }
  if (r.waitingFor) r.waitingFor = null;
  const owner = r.owner ?? r.createdBy;
  const user = userNamed(owner.username);
  let reason: string | null = null;
  if (!user) reason = "The owner's account no longer exists.";
  else if (!user.hasClaudeCredential) reason = `${user.username} has no Claude credential registered. Register one in Settings and schedule the release again.`;
  else if (!user.hasGithubToken) reason = `${user.username} has no GitHub token registered. Register one in Settings and schedule the release again.`;
  else {
    try {
      startReleaseAs(r, user, 'scheduled');
      return;
    } catch (e) {
      reason = e instanceof MockError ? e.message : 'Internal error while starting the release; see the server log.';
    }
  }
  Object.assign(r, { status: 'planning', owner: null, scheduledAt: null, waitingFor: null, startFailure: { at: iso(Date.now()), owner, reason } });
  touchRelease(r);
}

function requireScheduleOwner(r: Release, by: User) {
  if (!by.isAdmin && r.owner?.username !== by.username)
    throw new MockError(403, 'forbidden', `Only ${r.owner?.username ?? 'its owner'} or an admin can change this schedule`);
}

/** Sets (caller becomes the owner) or changes (owner or admin) the scheduled start. */
export function scheduleRelease(r: Release, startAt: string, by: User): Release {
  const ms = Date.parse(startAt);
  if (!ISO_INSTANT.test(startAt.trim()) || Number.isNaN(ms)) throw new MockError(400, 'bad_request', 'startAt must be an ISO-8601 time');
  if (ms <= Date.now()) throw new MockError(400, 'bad_request', 'The start time must be in the future');
  if (ms > Date.now() + 366 * 86400_000) throw new MockError(400, 'bad_request', 'The start time is too far ahead (at most a year)');
  if (r.status === 'planning') {
    if (!by.hasClaudeCredential) throw new MockError(422, 'claude_credential_required', 'Register a Claude credential in Settings first');
    if (!by.hasGithubToken) throw new MockError(403, 'forbidden', 'Register a GitHub token in Settings first');
    Object.assign(r, { status: 'scheduled', owner: ownerOf(by), scheduledAt: iso(ms), waitingFor: null, startFailure: null });
  } else if (r.status === 'scheduled') {
    requireScheduleOwner(r, by);
    Object.assign(r, { scheduledAt: iso(ms), waitingFor: null });
  } else {
    throw new MockError(409, 'release_not_schedulable', `Release is ${r.status}; only a release in preparation can be scheduled`);
  }
  armSchedule(r);
  touchRelease(r);
  return r;
}

/** Back to a shared plan: owner, time and waiting cleared; an earlier start failure is kept. */
export function cancelReleaseSchedule(r: Release, by: User): Release {
  if (r.status !== 'scheduled') throw new MockError(409, 'release_not_scheduled', 'This release has no scheduled start');
  requireScheduleOwner(r, by);
  Object.assign(r, { status: 'planning', owner: null, scheduledAt: null, waitingFor: null });
  armSchedule(r);
  touchRelease(r);
  return r;
}

export function reorderRelease(r: Release, numbers: number[], by: User) {
  if (r.status === 'cancelled') throw new MockError(409, 'release_closed', `Release "${r.name}" is cancelled`);
  if (r.status === 'released') notEditable(r);
  guardRelease(r, by, 'owner');
  const current = r.issues.map((i) => i.number);
  const same = numbers.length === current.length && new Set(numbers).size === numbers.length && numbers.every((n) => current.includes(n));
  if (!same) throw new MockError(409, 'release_issues_changed', "The release's issues changed in the meantime; reload and try again.");
  if (isStartedOpen(r)) {
    const moved = r.issues.find((i, idx) => i.state !== 'waiting' && numbers[idx] !== i.number);
    if (moved) throw new MockError(409, 'release_issue_started', `Issue #${moved.number} is ${moved.state}; only waiting issues can be moved`);
  }
  r.issues = numbers.map((n) => r.issues.find((i) => i.number === n)!);
  touchRelease(r);
  return r;
}

// ---------------------------------------------------------------- building releases (same rules as the server)

/** Branches that exist on the (pretend) GitHub, as `<repo>:<branch>`; a cancelled release's branch stays. */
const releaseBranches = new Set<string>();

const userNamed = (username: string) => db.users.find((u) => u.username === username);

/** Takes an issue out of the build when it cannot be built: closed on GitHub, or busy in a run outside the release. */
function skipIfUnbuildable(r: Release, it: Release['issues'][number]): boolean {
  const issue = db.issues[r.repo]?.find((i) => i.number === it.number);
  let note: string | null = null;
  if (!issue || issue.state !== 'open') note = 'Closed on GitHub';
  else if (issue.activeRunId && db.runs.get(issue.activeRunId)?.releaseId !== r.id) note = 'Has an active run outside the release';
  if (!note) return false;
  it.state = 'skipped';
  it.note = note;
  return true;
}

/**
 * Starts the next waiting issue of a building release when none is running; with nothing left to build the release
 * becomes `ready`. A ready release is then evaluated (pull request, mergeability), as on the server.
 */
function advanceRelease(r: Release) {
  if (r.status === 'ready') return evaluateRelease(r);
  if (r.status !== 'building' || r.issues.some((i) => i.state === 'running')) return;
  const owner = r.owner && userNamed(r.owner.username);
  if (!owner) return;
  let changed = false;
  let started = false;
  for (const it of r.issues) {
    if (it.state !== 'waiting') continue;
    if (it.pull) {
      // A pull item at its turn (docs/ARCHITECTURE.md §6 "External pull requests").
      const p = mockPulls[r.repo]?.find((x) => x.number === it.number);
      if (!p || p.state === 'closed' || p.baseRef !== r.branch) {
        Object.assign(it, { state: 'skipped', note: !p ? 'Not found on GitHub' : p.state === 'closed' ? 'Closed on GitHub without being merged' : `No longer targets \`${r.branch}\`` });
        changed = true;
        continue;
      }
      if (p.state === 'merged') {
        Object.assign(it, { state: 'merged', note: 'Merged on GitHub' });
        changed = true;
        continue;
      }
      if (p.draft) {
        // Strict build order: the release waits here, and is not ready.
        if (it.note !== DRAFT_NOTE) {
          it.note = DRAFT_NOTE;
          changed = true;
        }
        if (changed) touchRelease(r);
        return;
      }
      const run = startReviewRun(r.repo, it.number, owner, { changes: p.title.includes('fake:changes') ? { code: ['The new code has no tests.'] } : {} }, Date.now(), r);
      Object.assign(it, { state: 'running', runId: run.id, note: null });
      changed = true;
      started = true;
      break;
    }
    if (skipIfUnbuildable(r, it)) {
      changed = true;
      continue;
    }
    const previous = it.retryMode === 'update' && it.runId ? db.runs.get(it.runId) : undefined;
    if (previous) {
      // "Update and merge" in the issue's turn, on the same run.
      Object.assign(it, { state: 'running', note: null, retryMode: null });
      updateRun(previous, owner);
      changed = true;
      started = true;
      break;
    }
    const run = startRun(r.repo, it.number, owner, null, { changes: {} }, Date.now(), r);
    it.state = 'running';
    it.runId = run.id;
    it.note = null;
    changed = true;
    started = true;
    break;
  }
  if (!started) {
    Object.assign(r, { status: 'ready', readyAt: iso(Date.now()), mergeState: 'unknown' });
    return evaluateRelease(r);
  }
  if (changed) touchRelease(r);
}

/** Release branches (`<repo>:<branch>`) whose pull request does not merge cleanly into the default branch. */
export const conflictingReleases = new Set<string>();
/** Repositories that only allow squash merges (no rebase, no merge commit). */
export const squashOnlyRepos = new Set<string>();
/** Release branches (`<repo>:<branch>`) GitHub cannot rebase (e.g. main was merged into them): a merge commit is used. */
export const unrebaseableReleases = new Set<string>();
/** The checks on each release branch's pull request (`<repo>:<branch>`); none listed: no checks at all. */
export const releaseChecks = new Map<string, Omit<ReleaseChecks, 'sha'>>();
let nextReleasePr = 120;

/** Adds an entry to a release's approval history (newest first, at most 50). */
function addReleaseEvent(r: Release, kind: ReleaseEvent['kind'], actor: string | null, text: string) {
  r.history = [{ at: iso(Date.now()), kind, actor, text }, ...(r.history ?? [])].slice(0, 50);
}

/** A notice about a pending or withdrawn approval: an evaluation does not clear it (as the server). */
const approvalNotice = (n: string | null) =>
  !!n && (n.startsWith('The approval by ') || n.startsWith('Not released: ') || n.endsWith('Agern will merge when they pass.'));

/** The gate of a ready, complete release with a pull request (as the server computes it from the stored checks). */
function gateOf(r: Release): ReleaseGate | null {
  const complete = r.issues.some((i) => i.state === 'merged') && !r.issues.some((i) => i.state === 'held');
  if (r.status !== 'ready' || !complete || !r.prNumber || !r.checks) return null;
  const c = r.checks;
  const items = c.items ?? [];
  const passed = c.passed ?? 0;
  const total = c.total ?? 0;
  const target = r.targetBranch ?? 'main';
  const blocker = c.ruleBlockers?.[0];
  if (blocker) return { state: 'blocked', byRules: true, passed, total, reason: blocker };
  if (c.state === 'failed') {
    const failed = items.filter((i) => i.state === 'failed');
    const required = failed.some((i) => i.required);
    const names = failed.map((i) => `${i.name}${i.conclusion ? ` (${i.conclusion})` : ''}`).join(', ') || (c.detail ?? '').replace(/^Failed: /, '');
    const reason = required
      ? `Required checks failed on pull request #${r.prNumber}: ${names}. (required by the repository's rules on \`${target}\`)`
      : `Checks failed on pull request #${r.prNumber}: ${names}.`;
    return { state: 'blocked', byRules: required, passed, total, reason };
  }
  if (c.state === 'unknown') return { state: 'blocked', byRules: false, passed, total, reason: `${(c.detail ?? 'Could not read the checks').replace(/\.$/, '')} (pull request #${r.prNumber}).` };
  if (c.state === 'pending' || c.state === 'awaiting')
    return { state: 'waiting', byRules: items.some((i) => i.state === 'pending' && (i.required || i.expected)), passed, total, reason: null };
  return { state: 'clear', byRules: false, passed, total, reason: null };
}

/** Clears a pending approval with a notice and a history entry (as the server, without the pull request comment). */
function withdrawApprovalBecause(r: Release, text: string, kind: ReleaseEvent['kind'] = 'approval_withdrawn') {
  r.approval = null;
  r.notice = text;
  addReleaseEvent(r, kind, null, text);
}

/** A ready release: open its pull request when complete, then check mergeability and the merge method. */
function evaluateRelease(r: Release) {
  if (r.status !== 'ready') return;
  const complete = r.issues.some((i) => i.state === 'merged') && !r.issues.some((i) => i.state === 'held');
  r.targetBranch = 'main';
  if (!r.prNumber && complete) {
    r.prNumber = nextReleasePr++;
    r.prUrl = `https://github.com/${ORG}/${r.repo}/pull/${r.prNumber}`;
  }
  if (r.prNumber) {
    r.mergeState = conflictingReleases.has(`${r.repo}:${r.branch}`) ? 'conflict' : 'clean';
    r.mergeMethod = squashOnlyRepos.has(r.repo) ? 'unavailable' : unrebaseableReleases.has(`${r.repo}:${r.branch}`) ? 'merge' : 'rebase';
    const checks = releaseChecks.get(`${r.repo}:${r.branch}`) ?? { state: 'none', detail: 'No checks' };
    r.checks = { ...checks, sha: `${r.name.length}f3a9c1e7b2d4${r.prNumber}`.slice(0, 40) };
  } else r.mergeState = 'unknown';
  r.syncNeeded = !r.repositories.length && !!r.branch && (r.mergeState === 'conflict' || (r.behindBy ?? 0) > 0 || !!r.migrationConflict);
  if (!approvalNotice(r.notice)) r.notice = null;
  r.gate = gateOf(r);
  touchRelease(r);
  // A pending approval comes before the automatic-mode logic (docs/ARCHITECTURE.md §6 "Approved, waiting for checks").
  if (r.approval) {
    const name = r.approval.by.username;
    if (r.mergeState === 'conflict') withdrawApprovalBecause(r, `The approval by ${name} was withdrawn: \`${r.branch}\` no longer merges cleanly into \`main\`.`);
    else if (r.gate?.state === 'blocked')
      withdrawApprovalBecause(r, `Not released: ${r.gate.reason ?? 'checks failed'} The approval by ${name} was withdrawn.`, 'checks_failed');
    else if (r.gate?.state === 'clear' && r.mergeState === 'clean') {
      const approver = userNamed(name);
      if (approver) return finishRelease(r, approver, false);
    }
    touchRelease(r);
    return;
  }
  // Automatic release: the same merge as an approval by the owner, once complete, clean and green; blockers wait.
  if (r.mode !== 'automatic' || !complete || !r.prNumber || r.mergeState !== 'clean' || r.mergeMethod === 'unavailable') return;
  if (r.checks?.state === 'failed') {
    r.notice = `Checks failed on pull request #${r.prNumber} (${r.checks.detail}), so it is not released automatically. Fix the release branch or re-run the checks; the owner can also approve it by hand.`;
    touchRelease(r);
    return;
  }
  if (r.checks?.state !== 'none' && r.checks?.state !== 'passed') return;
  const owner = r.owner && userNamed(r.owner.username);
  if (owner) finishRelease(r, owner, true);
}

// Building slots (docs/ARCHITECTURE.md §6 "Building slots"), as the server's ReleaseStore: a release occupies one while
// building or paused for a reason that resumes by itself; one paused by a person or for a credential is held.

const occupiesSlot = (r: Release) => r.status === 'building' || (r.status === 'paused' && !isReleaseHeld(r));

/** The releases of [repo] other than [exceptId] that occupy a building slot, oldest started first. */
function slotHolders(repo: string, exceptId: string | null): Release[] {
  return releasesOf(repo)
    .filter((x) => x.id !== exceptId && occupiesSlot(x))
    .sort((a, b) => (a.startedAt ?? '').localeCompare(b.startedAt ?? '') || a.id.localeCompare(b.id));
}

/** The releases occupying the slots when none is free for [r]; empty when one is. */
function slotHoldersWhenFull(r: Release): Release[] {
  const holders = slotHolders(r.repo, r.id);
  return holders.length >= settingsOf(r.repo).maxBuildingReleases ? holders : [];
}

const SELF_RESUMING: Record<string, string> = { usage_limit: 'usage limit', network: 'network', upgrade: 'Agern upgrade' };

/** 409 `release_already_building` with the server's text: the limit, the releases in the slots and the setting. */
function noBuildingSlot(limit: number, holders: Release[]): MockError {
  const list = holders
    .map((h) => {
      const held = h.issues.filter((i) => i.state === 'held').length;
      const why = h.status === 'paused'
        ? `paused: ${SELF_RESUMING[h.pause?.reason ?? ''] ?? h.pause?.reason ?? 'no reason'}, resumes by itself`
        : held > 0 ? `building; ${held} held` : 'building';
      return `"${h.name}" (${why})`;
    })
    .join(', ');
  const m = holders.length;
  return new MockError(
    409, 'release_already_building',
    `This project builds at most ${limit} ${limit === 1 ? 'release' : 'releases'} at once, and ${m} ${m === 1 ? 'is' : 'are'} in progress: ${list}. ` +
      'Wait for one to finish, pause one, or have an admin raise "Releases building at once" in the project settings (⚙ on the project page).',
  );
}

/**
 * The file paths each mock run's spec names (the server reads them from the spec with `Overlaps.paths`). Seeded by the
 * `parallel-releases` scenario; other runs name none.
 */
export const runSpecPaths = new Map<string, string[]>();

/**
 * `GET /api/releases/{id}/building` for [viewer]: the other building or paused releases of [r]'s project, the limit, the
 * slots in use, and the files each shares with [r] (only between runs of the same member, members [viewer] can read).
 */
export function releaseBuildingOf(r: Release, viewer: User): ReleaseBuilding {
  const active = releasesOf(r.repo)
    .filter((x) => x.status === 'building' || x.status === 'paused')
    .sort((a, b) => (a.startedAt ?? '').localeCompare(b.startedAt ?? '') || a.id.localeCompare(b.id));
  const compare = r.status !== 'planning' && r.status !== 'scheduled' && r.status !== 'released' && r.status !== 'cancelled';
  const members = db.workspaces[r.repo]?.members ?? [];
  const readable = (repo: string | null) => {
    const m = repo ? members.find((x) => x.repository === repo) : undefined;
    return !m || canRead(m, viewer);
  };
  const filesOf = (x: Release) => {
    const out = new Map<string, Set<string>>();
    for (const i of x.issues) {
      const run = i.runId ? db.runs.get(i.runId) : undefined;
      if (!run || !readable(run.targetRepo ?? null)) continue;
      const key = run.targetRepo ?? '';
      const set = out.get(key) ?? new Set<string>();
      for (const path of runSpecPaths.get(run.id) ?? []) set.add(path);
      out.set(key, set);
    }
    return out;
  };
  const mine = compare ? filesOf(r) : new Map<string, Set<string>>();
  return {
    limit: settingsOf(r.repo).maxBuildingReleases,
    inProgress: active.filter(occupiesSlot).length,
    others: active
      .filter((x) => x.id !== r.id)
      .map((x) => {
        const theirs = compare ? filesOf(x) : new Map<string, Set<string>>();
        const shared = new Set<string>();
        for (const [key, paths] of mine) for (const path of paths) if (theirs.get(key)?.has(path)) shared.add(path);
        return {
          id: x.id, name: x.name, status: x.status as 'building' | 'paused', pauseReason: x.pause?.reason ?? null, held: isReleaseHeld(x),
          owner: x.owner?.username ?? null, files: [...shared].sort().slice(0, 20),
        };
      }),
  };
}

/** Throws [noBuildingSlot] unless a building slot of [r]'s project is free for it. */
function requireSlot(r: Release) {
  const holders = slotHoldersWhenFull(r);
  if (holders.length) throw noBuildingSlot(settingsOf(r.repo).maxBuildingReleases, holders);
}

const conflictOf = (r: Release) =>
  new MockError(409, 'release_not_ready', `Release is ${r.status === 'planning' ? 'in preparation' : RELEASE_STATUS_TEXT[r.status]}, not ready to release`);

/** "Check again" (owner only). */
export function checkRelease(r: Release, by: User) {
  if (r.status === 'planning' || r.status === 'scheduled') throw conflictOf(r);
  guardRelease(r, by, 'owner');
  if (r.status !== 'ready') throw conflictOf(r);
  evaluateRelease(r);
  return r;
}

/**
 * "Bring up to date" (owner or admin). The mock has no agents for it: it records a finished sync at once and the
 * release merges cleanly afterwards.
 */
export function syncRelease(r: Release, by: User) {
  if (r.status === 'planning' || r.status === 'scheduled') throw conflictOf(r);
  guardRelease(r, by, 'ownerOrAdmin');
  if (r.status !== 'ready') throw conflictOf(r);
  if (r.repositories.length)
    throw new MockError(409, 'release_sync_unsupported', `Bringing a release of several repositories up to date is not supported yet; merge the base branch into \`${r.branch}\` in each repository by hand.`);
  if (r.sync?.state === 'running')
    throw new MockError(409, 'release_sync_running', `Release "${r.name}" is already being brought up to date (run ${r.sync.runId}).`);
  if (!r.syncNeeded)
    throw new MockError(409, 'release_up_to_date', `\`${r.branch}\` is not behind \`main\` and has no conflicts. Use "Check again" if that changed.`);
  const now = new Date().toISOString();
  r.sync = {
    runId: uid(),
    state: 'done',
    by: { username: by.username, displayName: by.displayName },
    startedAt: now,
    endedAt: now,
    pushedSha: Array.from({ length: 40 }, () => '0123456789abcdef'[Math.floor(Math.random() * 16)]).join(''),
    error: null,
  };
  conflictingReleases.delete(`${r.repo}:${r.branch}`);
  r.mergeState = 'clean';
  r.behindBy = 0;
  r.migrationConflict = false;
  r.syncNeeded = false;
  touchRelease(r);
  return r;
}

/** Owner-only approval: merges the release pull request (rebase, or a merge commit if it cannot be rebased), closes the issues, deletes the branch. */
function requireAutomaticAllowed(repo: string) {
  if (policyOf(repo) !== 'automatic') {
    throw new MockError(409, 'release_mode_not_allowed', 'This project requires a human approval; its releases cannot be released automatically.');
  }
}

export function approveRelease(r: Release, by: User, despiteChecks = false) {
  if (r.status === 'planning' || r.status === 'scheduled') throw conflictOf(r);
  guardRelease(r, by, 'owner');
  if (policyOf(r.repo) === 'github') {
    throw new MockError(409, 'merge_on_github', 'This project merges on GitHub: Agern does not merge. Review and merge the release pull request on GitHub.');
  }
  if (r.status !== 'ready') throw conflictOf(r);
  const held = r.issues.filter((i) => i.state === 'held');
  if (held.length)
    throw new MockError(409, 'release_incomplete', `${held.length} issue(s) are held: ${held.map((i) => `#${i.number}`).join(', ')}. Approve or retry their runs, or move them out of the release first.`);
  const merged = r.issues.filter((i) => i.state === 'merged');
  if (!merged.length) throw new MockError(409, 'release_empty', 'Nothing was merged into the release branch, so there is nothing to release.');
  evaluateRelease(r);
  if (r.mergeState === 'conflict') throw new MockError(409, 'release_conflict', `\`${r.branch}\` no longer merges cleanly into \`main\`. Nothing was merged.`);
  if (r.mergeMethod === 'unavailable')
    throw new MockError(409, 'release_merge_method_unavailable', 'This repository only allows squash merges. Allow rebase merging or merge commits in its GitHub settings to release.');
  if (r.status !== 'ready') return r;
  // The gate (docs/ARCHITECTURE.md §6 "Approving a release"): merge now, record the approval and wait, or refuse.
  const g = r.gate;
  const target = r.targetBranch ?? 'main';
  if (g?.state === 'blocked') {
    if (g.byRules) {
      const failed = (r.checks?.items ?? []).filter((i) => i.state === 'failed' && i.required).map((i) => i.name).join(', ');
      throw new MockError(
        409, 'release_rules_blocking',
        `${r.checks?.ruleBlockers?.[0] ?? `Required checks failed: ${failed}.`} GitHub's rules on \`${target}\` do not let Agern merge this. Nothing was merged.`,
      );
    }
    if (!despiteChecks)
      throw new MockError(
        409, 'release_checks_blocking',
        `Checks have not passed on pull request #${r.prNumber} (${r.checks?.detail ?? 'unknown'}). Nothing was merged. Approve on the release page to release anyway, or fix the checks.`,
      );
  }
  if (g?.state === 'waiting' && (g.byRules || !despiteChecks)) {
    if (!r.approval) {
      r.approval = { by: ownerOf(by), at: iso(Date.now()) };
      r.notice = null;
      addReleaseEvent(r, 'approved', by.username, `Approved by ${by.displayName}; waiting for checks on \`${(r.checks?.sha ?? '').slice(0, 7)}\` (${g.passed} of ${g.total} passed).`);
      touchRelease(r);
    }
    return r;
  }
  return finishRelease(r, by, false);
}

/** Withdraws an approval that waits for checks (owner or admin). */
export function withdrawReleaseApproval(r: Release, by: User) {
  if (r.status === 'planning' || r.status === 'scheduled' || !r.owner)
    throw new MockError(409, 'release_not_approved', `Release "${r.name}" has no approval to withdraw.`);
  guardRelease(r, by, 'ownerOrAdmin');
  if (!r.approval || r.status !== 'ready') throw new MockError(409, 'release_not_approved', `Release "${r.name}" has no approval waiting for checks.`);
  r.approval = null;
  if (approvalNotice(r.notice)) r.notice = null;
  addReleaseEvent(r, 'approval_withdrawn', by.username, `Approval withdrawn by ${by.username}.`);
  touchRelease(r);
  return r;
}

/** The merge and its clean-up, shared by an approval and an automatic release. */
function finishRelease(r: Release, by: User, automatic: boolean) {
  if (r.status !== 'ready') return r;
  const merged = r.issues.filter((i) => i.state === 'merged');
  for (const it of merged) {
    const issue = db.issues[r.repo]?.find((i) => i.number === it.number);
    if (issue) issue.state = 'closed';
  }
  releaseBranches.delete(`${r.repo}:${r.branch}`);
  const now = iso(Date.now());
  Object.assign(r, {
    status: 'released',
    releasedAt: now,
    endedAt: now,
    releasedBy: ownerOf(by),
    releasedAutomatically: automatic,
    mergeCommit: Array.from({ length: 40 }, (_, i) => '0123456789abcdef'[(i * 7 + r.name.length) % 16]).join(''),
    mergeState: 'clean',
    notice: null,
    approval: null,
    gate: null,
  });
  addReleaseEvent(r, 'released', by.username, automatic ? `Released automatically for ${by.username}.` : `Released by ${by.username}.`);
  tagRelease(r);
  touchRelease(r);
  return r;
}

/**
 * As the server after the merge (ARCHITECTURE §6 "Tag and GitHub release"): the tag is created at the merge commit and,
 * in mode `agern`, the GitHub release. The mock's GitHub never has the tag already.
 */
function tagRelease(r: Release) {
  const settings = settingsOf(r.repo);
  const name = r.prNumber !== null ? plannedTag(settings, r.name) : null;
  if (!name || !r.mergeCommit) return;
  r.tag = { name, state: 'created', sha: r.mergeCommit, url: tagUrl(r.repo, name), detail: null };
  addReleaseEvent(r, 'tagged', null, `Tag \`${name}\` created at \`${r.mergeCommit.slice(0, 12)}\`.`);
  if (settings.githubRelease === 'agern') {
    r.githubRelease = { mode: 'agern', state: 'created', url: tagUrl(r.repo, name), detail: null };
    addReleaseEvent(r, 'github_release', null, `GitHub release created: ${r.githubRelease.url}`);
  } else if (settings.githubRelease === 'workflow') {
    r.githubRelease = { mode: 'workflow', state: null, url: null, detail: null };
  }
}

/** "Try again" on the tag (owner only): the mock's GitHub does not change by itself, so a conflict stays one. */
export function retryReleaseTag(r: Release, by: User) {
  if (!r.owner || r.owner.username !== by.username) throw new MockError(403, 'forbidden', `Only ${r.owner?.username ?? 'the owner'} can do this.`);
  if (r.status !== 'released') throw new MockError(409, 'release_not_released', `Release "${r.name}" is not released.`);
  const t = r.tag;
  const open = (t && ['conflict', 'failed', 'pending'].includes(t.state)) || ['failed', 'pending'].includes(r.githubRelease?.state ?? '');
  if (!open) throw new MockError(409, 'release_tag_nothing_to_do', `Release "${r.name}" has no tag or GitHub release left to try again.`);
  touchRelease(r);
  return r;
}

/** A release run reached `merged`, `needs_human`, `failed` or `cancelled`: update its issue and go on. */
function releaseRunEnded(run: Run) {
  const r = run.releaseId ? db.releases.get(run.releaseId) : undefined;
  const it = r?.issues.find((i) => i.runId === run.id);
  // Retried or taken out meanwhile, or the release was cancelled (that sets the issue states itself).
  if (!r || !it || r.status === 'cancelled') return;
  it.prNumber = run.prNumber;
  it.prUrl = run.prUrl;
  Object.assign(it, {
    updateAvailable: updatable(run), updateRounds: run.updateRounds ?? 0, maxUpdateRounds: run.maxUpdateRounds ?? 0,
    updateSummary: run.updates?.length ? updateSummary(run.updates[run.updates.length - 1]) : null,
    openBlockers: openBlockersOf(run),
  });
  if (run.status === 'merged') {
    it.state = 'merged';
    it.note = null;
  } else if (it.state === 'running' || it.state === 'held') {
    it.state = 'held';
    it.note = run.error ?? 'Run failed';
  }
  touchRelease(r);
  advanceRelease(r);
}

export function startRelease(r: Release, by: User) {
  if (r.status === 'scheduled')
    throw new MockError(409, 'release_not_planning', `Release "${r.name}" is scheduled; cancel the scheduled start to start it now`);
  return startReleaseAs(r, by, 'planning');
}

/** "Start now" (`planning`) and the scheduled start (`scheduled`, as the owner) share this path, as on the server. */
function startReleaseAs(r: Release, by: User, from: 'planning' | 'scheduled') {
  if (r.status !== from) throw new MockError(409, 'release_not_planning', `Release "${r.name}" has already been started`);
  if (!by.hasClaudeCredential) throw new MockError(422, 'claude_credential_required', 'Register a Claude credential in Settings first');
  if (!by.hasGithubToken) throw new MockError(403, 'forbidden', 'Register a GitHub token in Settings first');
  if (r.issues.length === 0) throw new MockError(409, 'release_empty', 'Add an issue before starting the release');
  requireSlot(r);
  const branch = `release/${r.name}`;
  if (releaseBranches.has(`${r.repo}:${branch}`)) throw new MockError(409, 'release_branch_exists', `The branch ${branch} already exists on GitHub`);
  releaseBranches.add(`${r.repo}:${branch}`);
  Object.assign(r, { status: 'building', owner: ownerOf(by), branch, startedAt: iso(Date.now()), endedAt: null, pause: null, scheduledAt: null, waitingFor: null });
  for (const it of r.issues) skipIfUnbuildable(r, it);
  touchRelease(r);
  advanceRelease(r);
  return r;
}

export function pauseRelease(r: Release, by: User) {
  guardRelease(r, by, 'ownerOrAdmin');
  if (r.status !== 'building') throw new MockError(409, 'release_not_building', `Release "${r.name}" is not building`);
  r.status = 'paused';
  r.pause = { reason: 'manual', note: `Paused by ${by.username}`, resumeAt: null };
  touchRelease(r);
  return r;
}

export function resumeRelease(r: Release, by: User) {
  guardRelease(r, by, 'owner');
  if (r.status !== 'paused') throw new MockError(409, 'release_not_paused', `Release "${r.name}" is not paused`);
  if (!by.hasClaudeCredential) throw new MockError(422, 'claude_credential_required', 'Register a Claude credential in Settings first');
  // A held release occupies no slot: it needs a free one to build again. Other pauses kept theirs.
  if (isReleaseHeld(r)) requireSlot(r);
  r.status = 'building';
  r.pause = null;
  touchRelease(r);
  advanceRelease(r);
  return r;
}

export function cancelRelease(r: Release, by: User) {
  if (r.status === 'released') notEditable(r);
  guardRelease(r, by, 'ownerOrAdmin');
  if (!isStartedOpen(r)) throw new MockError(409, 'release_not_building', `Release "${r.name}" is not building or paused`);
  r.status = 'cancelled';
  r.pause = null;
  r.endedAt = iso(Date.now());
  for (const it of r.issues) {
    if (it.state === 'running') {
      it.state = 'held';
      it.note = 'Cancelled with the release';
    }
    const run = it.runId ? db.runs.get(it.runId) : undefined;
    if (run && ['queued', 'spec', 'building', 'reviewing', 'approving', 'needs_human'].includes(run.status)) cancelRun(run);
  }
  touchRelease(r);
  return r;
}

/** Retry options as the server computes them, simplified: a mock branch "has commits" unless the builder made none. */
export function retryOptionsFor(run: Run | undefined): RetryOptions {
  if (!run) {
    return {
      runId: '', recommended: 'start_over', reason: 'The issue has no run to continue from.', step: null, commits: null, releaseId: null,
      options: [
        { mode: 'update', available: false, detail: 'The issue has no run.' },
        { mode: 'step', available: false, detail: 'The issue has no run.' },
        { mode: 'continue', available: false, detail: 'The issue has no run.' },
        { mode: 'start_over', available: true, detail: 'A new run from scratch.' },
      ],
    };
  }
  const blocked = /no commits/i.test(run.error ?? '') || run.stages.every((s) => s.role !== 'builder' || s.status !== 'done' && s.status !== 'failed');
  const commits = blocked ? 0 : 2;
  const canContinue = commits > 0 && ['failed', 'cancelled', 'needs_human'].includes(run.status);
  const update = updatable(run);
  const recommended: RetryMode = update ? 'update' : !canContinue || run.status === 'cancelled' ? 'start_over' : 'continue';
  const reason = update
    ? `The work is finished; only the merge into \`${targetOf(run)}\` was refused: ${(run.error ?? '').split('\n')[0].slice(0, 157)}`
    : recommended === 'continue'
    ? `The run failed after ${commits} commits${run.error ? ` (${run.error.split('\n')[0].slice(0, 120)})` : ''}; continue from them.`
    : run.status === 'cancelled' && canContinue ? `The run was cancelled; its branch has ${commits} commits if you want to continue.` : "The run's branch has no commits of its own.";
  return {
    runId: run.id, recommended, reason, step: null, commits, releaseId: run.releaseId,
    options: [
      {
        mode: 'update', available: update,
        detail: update
          ? `Agern merges \`${targetOf(run)}\` into branch ${run.branch} on this run, the builder resolves the conflict, the reviewers and the approver run again, and the pull request is merged (update round ${(run.updateRounds ?? 0) + 1} of ${run.maxUpdateRounds}); no new spec or build.`
          : 'Only when a finished run could not be merged because of a migration or merge conflict with its target branch.',
      },
      { mode: 'step', available: false, detail: 'Only when the builder finished and a later step (push, pull request, merge) failed.' },
      { mode: 'continue', available: canContinue, detail: canContinue ? `A new run starts from branch ${run.branch} (${commits} commits), reuses the spec and finishes the work.` : "Only when the run's branch has commits of its own." },
      { mode: 'start_over', available: true, detail: 'A new run on a new branch from scratch; the old branch is left as it is.' },
    ],
  };
}

function checkMode(opts: RetryOptions, mode: RetryMode | undefined): RetryMode {
  const m = mode ?? 'start_over';
  const o = opts.options.find((x) => x.mode === m);
  if (!o?.available) throw new MockError(409, 'retry_mode_unavailable', `Cannot retry with '${m}': ${o?.detail ?? ''}`);
  return m;
}

export function retryRun(r: Run, mode: RetryMode | undefined, by: User): Run {
  if (r.owner.username !== by.username) throw new MockError(403, 'forbidden', 'Only the owner of this run can retry it');
  refuseReviewRun(r, 'retried');
  if (r.releaseId) throw new MockError(409, 'release_run', "This run builds an issue of a release; retry the issue on the release's page");
  if (r.status === 'needs_human') {
    const opts = retryOptionsFor(r);
    if (mode !== 'update')
      throw new MockError(409, 'run_not_retryable', `Run is ${r.status}; only failed or cancelled runs can be retried, or updated and merged`);
    checkMode(opts, 'update');
    return updateRun(r, by);
  }
  if (r.status !== 'failed' && r.status !== 'cancelled') throw new MockError(409, 'run_not_retryable', `Run is ${r.status}; only failed or cancelled runs can be retried`);
  const m = checkMode(retryOptionsFor(r), mode);
  const next = startRun(r.repo, r.issueNumber, by);
  if (m === 'continue') {
    next.continuesRunId = r.id;
    r.continuedByRunId = next.id;
  }
  return next;
}

export function retryReleaseIssue(r: Release, n: number, by: User, mode?: RetryMode) {
  const held = r.issues.find((i) => i.number === n);
  if (held?.pull) {
    // A pull request is reviewed again from the start (docs/ARCHITECTURE.md §6 "External pull requests").
    if (mode && mode !== 'start_over') throw new MockError(409, 'retry_mode_unavailable', 'A pull request is reviewed again from the start.');
    return retryReleaseIssueOver(r, n, by);
  }
  const oldRun = held?.runId ? db.runs.get(held.runId) : undefined;
  const m = held ? checkMode(retryOptionsFor(oldRun), mode) : 'start_over';
  if (m === 'update' && held && oldRun) {
    if (r.status === 'released') notEditable(r);
    guardRelease(r, by, 'owner');
    if (held.state !== 'held') throw new MockError(409, 'release_issue_not_held', `Issue #${n} is ${held.state}; only held or skipped issues can be retried`);
    if (r.status === 'ready') {
      requireSlot(r);
      Object.assign(r, { status: 'building', readyAt: null });
    }
    Object.assign(held, { state: 'waiting', note: `Retry: updates run ${oldRun.id} with \`${targetOf(oldRun)}\` and merges it`, retryMode: 'update' });
    touchRelease(r);
    advanceRelease(r);
    return r;
  }
  const result = retryReleaseIssueOver(r, n, by);
  const now = r.issues.find((i) => i.number === n);
  const newRun = now?.runId ? db.runs.get(now.runId) : undefined;
  if (m === 'continue' && oldRun && newRun) {
    newRun.continuesRunId = oldRun.id;
    oldRun.continuedByRunId = newRun.id;
  }
  return result;
}

function retryReleaseIssueOver(r: Release, n: number, by: User) {
  if (r.status === 'released') notEditable(r);
  if (!isStartedOpen(r)) throw new MockError(409, 'release_not_building', `Release "${r.name}" is not building or paused`);
  guardRelease(r, by, 'owner');
  const it = r.issues.find((i) => i.number === n);
  if (!it) throw new MockError(404, 'not_found', `Issue #${n} is not in release "${r.name}"`);
  if (it.state !== 'held' && it.state !== 'skipped') throw new MockError(409, 'release_issue_not_held', `Issue #${n} is ${it.state}; only held or skipped issues can be retried`);
  if (r.status === 'ready') {
    requireSlot(r);
    Object.assign(r, { status: 'building', readyAt: null });
  }
  const run = it.runId ? db.runs.get(it.runId) : undefined;
  it.state = 'waiting';
  it.note = null;
  it.runId = null;
  if (run?.status === 'needs_human') cancelRun(run);
  touchRelease(r);
  advanceRelease(r);
  return r;
}

// ---------------------------------------------------------------- seed

const LABEL = { bug: { name: 'bug', color: 'd73a4a' }, feature: { name: 'enhancement', color: 'a2eeef' }, task: { name: 'chore', color: 'c5def5' } };
function issue(repo: string, number: number, kind: IssueKind, title: string, author: string, daysAgo: number, extra: Partial<Issue> = {}): Issue {
  return {
    number,
    title,
    state: 'open',
    kind,
    labels: [LABEL[kind]],
    author,
    assignees: [],
    comments: (number * 7) % 5,
    createdAt: ago(daysAgo * 1440),
    updatedAt: ago(daysAgo * 300),
    htmlUrl: `https://github.com/${ORG}/${repo}/issues/${number}`,
    body: `### Context\n\nReported by @${author}.\n\n### Acceptance\n\n- [ ] Works on desktop and mobile\n- [ ] Covered by tests`,
    activeRunId: null,
    release: null,
    imageCount: 0,
    ...extra,
  } as Issue;
}

function seed() {
  const proj = (name: string, description: string, language: string, openIssues: number, pushedMin: number, priv = true): Project => ({
    name,
    fullName: `${ORG}/${name}`,
    description,
    private: priv,
    defaultBranch: 'main',
    language,
    openIssues,
    pushedAt: ago(pushedMin),
    htmlUrl: `https://github.com/${ORG}/${name}`,
    activeAgents: 0,
    activeRuns: 0,
    iconUrl: null,
    settings: { mergePolicy: 'automatic', reviewers: [], teamReviewers: [], baseBranch: null, releaseTag: true, releaseTagPattern: 'v{name}', githubRelease: 'off', rerunChecks: true, maxBuildingReleases: 1 },
  });
  db.projects = [
    proj('web-shop', 'Storefront and checkout for egernet.dk', 'Kotlin', 9, 4),
    proj('billing-service', 'Invoices, VAT and the payment-provider integration', 'Kotlin', 6, 38),
    proj('ios-companion', 'iPhone app for warehouse pickers', 'Swift', 4, 60 * 26),
    proj('design-system', 'Shared tokens and React components', 'TypeScript', 3, 60 * 5, false),
    proj('data-pipeline', 'Nightly ETL into the warehouse', 'Python', 2, 60 * 24 * 6),
    proj('infra', 'Terraform for the hosting environment', 'HCL', 0, 60 * 24 * 19),
    proj('shop-workspace', 'The shop, its design system and the iOS app, side by side', 'Markdown', 4, 60 * 2),
  ];
  // A workspace project: three members, one of them (ios-companion) not readable by bob.
  db.workspaces['shop-workspace'] = {
    valid: true,
    errors: [],
    members: [
      { directory: 'shop', repository: 'web-shop', branch: 'dev', label: 'shop' },
      { directory: 'libs/design', repository: 'design-system', branch: null, label: 'design', submodule: true },
      { directory: 'ios', repository: 'ios-companion', branch: 'feature/scanner', label: 'ios', visibleTo: ['alice', 'carl', 'dora'] },
    ],
  };
  // Sandbox definitions: web-shop's is approved, billing-service's changed since its approval, design-system's is invalid.
  const webShopSandbox = 'image: docker.io/library/eclipse-temurin:21-jdk\nuser: builder\nsetup: |\n  apt-get update && apt-get install -y nodejs npm\nservices:\n  postgres:\n    image: docker.io/library/postgres:17\n    env: { POSTGRES_PASSWORD: dev }\n    ready: { command: "pg_isready -h 127.0.0.1", timeoutSeconds: 60 }\ncaches: [ /home/builder/.gradle, /home/builder/.npm ]\nresources: { cpus: 2, memory: 4g }\nplatforms:\n  jdk17:\n    image: docker.io/library/eclipse-temurin:17-jdk\n';
  db.sandboxFiles.set('web-shop', {
    content: webShopSandbox,
    sha256: '3f6c1d0e9a8b7c6d5e4f30211a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d',
    definition: {
      image: 'docker.io/library/eclipse-temurin:21-jdk',
      setup: 'apt-get update && apt-get install -y nodejs npm\n',
      env: {},
      services: [{ name: 'postgres', image: 'docker.io/library/postgres:17', env: { POSTGRES_PASSWORD: 'dev' }, ready: { command: 'pg_isready -h 127.0.0.1', timeoutSeconds: 60 } }],
      caches: ['/home/builder/.gradle', '/home/builder/.npm'],
      limits: { cpus: 2, memory: '4g', requestedCpus: 2, requestedMemory: '4g', capped: false },
      platforms: [{ name: 'jdk17', image: 'docker.io/library/eclipse-temurin:17-jdk', setup: 'apt-get update && apt-get install -y nodejs npm\n', setupInherited: true }],
      user: { name: 'builder', uid: 1000 },
      build: 'sandbox',
    },
    errors: [],
  });
  db.sandboxApprovals.set('web-shop', { sha256: '3f6c1d0e9a8b7c6d5e4f30211a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d', content: webShopSandbox, approvedBy: ownerOf(alice), approvedAt: ago(60 * 24 * 3) });
  const billingSandbox = 'image: docker.io/library/eclipse-temurin:21-jdk\nresources: { cpus: 8, memory: 16g }\n';
  db.sandboxFiles.set('billing-service', {
    content: billingSandbox,
    sha256: 'a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90',
    definition: {
      image: 'docker.io/library/eclipse-temurin:21-jdk',
      setup: null,
      env: {},
      services: [],
      caches: [],
      limits: { cpus: 2, memory: '4g', requestedCpus: 8, requestedMemory: '16g', capped: true },
      platforms: [],
      user: null,
      build: 'sandbox',
    },
    errors: [],
  });
  db.sandboxApprovals.set('billing-service', {
    sha256: '0f1e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a69788796a5b4c3d2e1f0',
    content: 'image: docker.io/library/eclipse-temurin:17-jdk\n',
    approvedBy: ownerOf(alice),
    approvedAt: ago(60 * 24 * 9),
  });
  // data-pipeline: a new definition no admin has approved yet (it builds on the host: the approve dialog says so).
  db.sandboxFiles.set('data-pipeline', {
    content: 'image: docker.io/library/python:3.12-slim\nbuild: host\nsetup: pip install -r requirements-dev.txt\nenv: { PYTHONUNBUFFERED: "1" }\nservices:\n  warehouse:\n    image: docker.io/library/postgres:17\n    env: { POSTGRES_PASSWORD: dev, POSTGRES_DB: warehouse }\ncaches: [ /root/.cache/pip ]\n',
    sha256: '5b7e4c2a90d1f3e6b8a7c5d4e3f2a1b0c9d8e7f6a5b4c3d2e1f0a9b8c7d6e5f4',
    definition: {
      image: 'docker.io/library/python:3.12-slim',
      setup: 'pip install -r requirements-dev.txt',
      env: { PYTHONUNBUFFERED: '1' },
      services: [{ name: 'warehouse', image: 'docker.io/library/postgres:17', env: { POSTGRES_PASSWORD: 'dev', POSTGRES_DB: 'warehouse' }, ready: null }],
      caches: ['/root/.cache/pip'],
      limits: { cpus: 2, memory: '4g', requestedCpus: null, requestedMemory: null, capped: false },
      platforms: [],
      user: null,
      build: 'host',
    },
    errors: [],
  });
  // ios-companion: approved, and it builds on the factory host (`build: host`, the host has the Swift toolchain); the
  // sandbox is for the sync API stub its integration tests need and for running the app.
  const iosSandbox =
    'image: docker.io/library/swift:6.0\nbuild: host\nservices:\n  sync-api:\n    image: docker.io/wiremock/wiremock:3.9.1\n    ready: { command: "wget -qO- http://127.0.0.1:8080/__admin/health", timeoutSeconds: 30 }\ncaches: [ /root/.cache/org.swift.swiftpm ]\n';
  const iosSha = '7d3a9e1c5b2f4a6e8c0d1b3f5a7c9e2d4f6b8a0c2e4d6f8a1b3c5e7f9a2b4c6d';
  db.sandboxFiles.set('ios-companion', {
    content: iosSandbox,
    sha256: iosSha,
    definition: {
      image: 'docker.io/library/swift:6.0',
      setup: null,
      env: {},
      services: [{ name: 'sync-api', image: 'docker.io/wiremock/wiremock:3.9.1', env: {}, ready: { command: 'wget -qO- http://127.0.0.1:8080/__admin/health', timeoutSeconds: 30 } }],
      caches: ['/root/.cache/org.swift.swiftpm'],
      limits: { cpus: 2, memory: '4g', requestedCpus: null, requestedMemory: null, capped: false },
      platforms: [],
      user: null,
      build: 'host',
    },
    errors: [],
  });
  db.sandboxApprovals.set('ios-companion', { sha256: iosSha, content: iosSandbox, approvedBy: ownerOf(alice), approvedAt: ago(60 * 24 * 2) });
  db.sandboxFiles.set('design-system', {
    content: 'image: node:22\nprivileged: true\n',
    sha256: '9e8d7c6b5a4f30211e2d3c4b5a69788796a5b4c3d2e1f00f1e2d3c4b5a697887',
    definition: null,
    errors: [
      "image: 'node:22' is not fully qualified; name the registry, e.g. docker.io/library/node:22",
      'privileged: unknown key (allowed here: image, setup, env, services, caches, resources)',
    ],
  });

  db.issues['web-shop'] = [
    issue('web-shop', 42, 'feature', 'Saved carts for signed-in users', 'alice', 3),
    issue('web-shop', 38, 'feature', 'Gift cards at checkout', 'bob', 8),
    issue('web-shop', 51, 'bug', 'Checkout button jumps on iOS Safari', 'bob', 1),
    issue('web-shop', 53, 'task', 'Upgrade Ktor to 3.1', 'alice', 2),
    issue('web-shop', 55, 'bug', 'Search returns discontinued products', 'carl', 4),
    issue('web-shop', 57, 'feature', 'Share a wishlist by link', 'alice', 6),
    issue('web-shop', 58, 'task', 'Remove the legacy coupon endpoint', 'bob', 9),
    issue('web-shop', 60, 'bug', 'Danish characters broken in order e-mails', 'carl', 0.3),
    issue('web-shop', 47, 'bug', 'VAT rounding differs between checkout and invoice', 'alice', 12, { state: 'closed' }),
    issue('web-shop', 44, 'task', 'Move product images to the CDN', 'bob', 15),
    issue('web-shop', 61, 'feature', 'Newsletter sign-up in the footer', 'alice', 10),
    issue('web-shop', 62, 'bug', 'Receipt page shows prices without VAT', 'carl', 9),
    issue('web-shop', 63, 'task', 'Rename the order-status enum', 'bob', 11),
    issue('web-shop', 64, 'bug', 'Cart badge shows a stale count', 'carl', 7),
    issue('web-shop', 65, 'feature', 'Pay by MobilePay', 'alice', 14),
    issue('web-shop', 66, 'bug', 'Refunds fail for split payments', 'bob', 13),
    issue('web-shop', 67, 'feature', 'Product reviews with photos', 'alice', 30, { state: 'closed' }),
    issue('web-shop', 68, 'bug', 'Sitemap misses category pages', 'carl', 28, { state: 'closed' }),
    issue('web-shop', 69, 'task', 'Drop the old promo banner', 'bob', 21),
    // Seeded with partial-delivery runs only (no release plans them).
    issue('web-shop', 70, 'feature', 'Newsletter with double opt-in', 'alice', 2),
    issue('web-shop', 71, 'bug', 'Cart badge misses updates outside the product pages', 'carl', 3),
    // In the approved release `newsletter`.
    issue('web-shop', 72, 'feature', 'Newsletter preferences in the account page', 'alice', 5),
    issue('web-shop', 73, 'bug', 'Newsletter sign-up accepts invalid e-mails', 'carl', 5),
    // Its run waits for a check the rules on main require.
    issue('web-shop', 74, 'task', 'Cache product images for a day', 'alice', 1),
    issue('web-shop', 75, 'bug', 'Order confirmation shows the wrong delivery date', 'carl', 12),
    // Checks Agern re-ran at the merge gate (docs/ARCHITECTURE.md §6 "Checks before a merge").
    issue('web-shop', 80, 'feature', 'Print-friendly order confirmation', 'alice', 1),
    issue('web-shop', 81, 'bug', 'Discount code field ignores lower case', 'alice', 2),
    issue('web-shop', 82, 'task', 'Lazy-load the product gallery', 'alice', 2),
    // Its run waits for its workflow files to be allowed.
    issue('web-shop', 83, 'task', 'Run the unit tests on pull requests', 'alice', 1),
    // Its run needs a human: checks failed, one named with parentheses (the reason escapes them as Markdown).
    issue('web-shop', 76, 'bug', 'Invoice PDF cuts off long product names', 'carl', 2),
  ];
  db.issues['billing-service'] = [
    issue('billing-service', 17, 'feature', 'Switch card payments to the new provider', 'alice', 5),
    issue('billing-service', 21, 'bug', 'Credit notes show the wrong due date', 'bob', 2),
    issue('billing-service', 22, 'task', 'Nightly reconciliation report', 'alice', 7),
    issue('billing-service', 24, 'bug', 'EAN invoices rejected by NemHandel', 'carl', 1),
  ];
  db.issues['ios-companion'] = [
    issue('ios-companion', 8, 'feature', 'Scan shelf labels with the camera', 'bob', 4),
    issue('ios-companion', 9, 'bug', 'Pick list does not refresh after sync', 'alice', 2),
  ];
  const lbl = (name: string) => ({ name, color: 'bfd4f2' });
  db.issues['shop-workspace'] = [
    issue('shop-workspace', 1, 'feature', 'Show prices with the currency sign', 'alice', 1, { labels: [LABEL.feature, lbl('shop')] }),
    issue('shop-workspace', 2, 'task', 'Document how a release is made', 'bob', 2),
    issue('shop-workspace', 3, 'feature', 'Share the price formatter between shop and design system', 'carl', 3, { labels: [LABEL.feature, lbl('shop'), lbl('design')] }),
    issue('shop-workspace', 4, 'bug', 'Scanner crashes on damaged labels', 'alice', 4, { labels: [LABEL.bug, lbl('ios')] }),
    issue('shop-workspace', 5, 'feature', 'Bigger buttons on the product page', 'alice', 9, { labels: [LABEL.feature, lbl('design')] }),
    issue('shop-workspace', 6, 'feature', 'Scanner: remember the last camera', 'alice', 2, { labels: [LABEL.feature, lbl('ios')] }),
  ];
  db.issues['design-system'] = [
    issue('design-system', 12, 'feature', 'Dark theme tokens', 'alice', 20, { state: 'closed' }),
    issue('design-system', 14, 'task', 'Publish to the internal registry', 'bob', 3),
  ];
  db.issues['data-pipeline'] = [issue('data-pipeline', 3, 'bug', 'Duplicate orders on DST change', 'carl', 10)];
  db.issues.infra = [];

  // Release plans: one with issues, one empty, and (below, after the runs) one building.
  const spring = createRelease('web-shop', { name: '1.4', description: 'Checkout polish before the spring campaign.\nShip together.' }, alice, Date.now() - 2 * 86400_000);
  const planned = (repo: string, n: number): Release['issues'][number] => {
    const i = db.issues[repo].find((x) => x.number === n)!;
    return { number: n, title: i.title, kind: i.kind, state: 'waiting', runId: null, note: null, prNumber: null, prUrl: null, targetRepo: null, targetDir: null };
  };
  spring.issues = [51, 55, 57].map((n) => planned('web-shop', n));
  const cleanup = createRelease('web-shop', { name: 'chat-cleanup', description: '' }, bob, Date.now() - 86400_000);
  // Scheduled by its creator for tomorrow 22:00 local time.
  const tomorrow = new Date();
  tomorrow.setDate(tomorrow.getDate() + 1);
  tomorrow.setHours(22, 0, 0, 0);
  Object.assign(cleanup, { status: 'scheduled', owner: ownerOf(bob), scheduledAt: iso(tomorrow.getTime()) });
  armSchedule(cleanup);

  // Historical runs (instant).
  const never = () => false;
  const run47 = startRun('web-shop', 47, alice, null, { changes: {}, liveFrom: never }, Date.now() - 3 * 86400_000);
  // Its target moved before the approver ran: Agern merged main in, the builder resolved a conflict (#35).
  const round47 = Math.max(...run47.stages.map((x) => x.round));
  run47.updateRounds = 1;
  run47.maxUpdateRounds = 2;
  run47.updates = [
    {
      number: 1, round: round47, maxRounds: 2, trigger: 'base_moved', target: 'main', reason: '`main` moved on (2 new commits) before the approver ran',
      status: 'resolved', mergeStatus: 'conflict', targetSha: '5e2c9a10d4b7f3e6a8c1d2e3f4a5b6c7d8e9f0a1', incomingCount: 2,
      incoming: ['Show prices with VAT on the receipt page (#81)', 'Round VAT per line, not per order (#79)'],
      conflicts: ['src/main/kotlin/shop/checkout/VatCalculator.kt'], migrations: [],
      commits: ['e41c0b7 Merge main; keep per-line VAT rounding from #79 and the receipt totals from #81'], error: null,
      startedAt: ago(3 * 1440 - 30), endedAt: ago(3 * 1440 - 26), summary: '',
      pulls: [
        { number: 81, title: 'Show prices with VAT on the receipt page', url: `https://github.com/${ORG}/web-shop/pull/81` },
        { number: 79, title: 'Round VAT per line, not per order', url: `https://github.com/${ORG}/web-shop/pull/79` },
      ],
    },
  ];
  syncUpdateFields(run47);
  // Its code reviewer answered in the structured format over two rounds: two findings resolved, one still open, one new.
  const badge = 'src/components/Badge.tsx';
  startRun('design-system', 12, alice, null, {
    changes: {}, liveFrom: never, noScreenshots: true,
    structured: {
      code: [
        {
          verdict: 'CHANGES',
          headline: 'The new Badge breaks the Button\'s focus ring and has no tests for its variants.',
          summary: 'The tokens are used consistently, but Badge overrides the shared focus style and its variants are untested. One magic number is worth naming.',
          checked: ['Colours come from `tokens.css` in both themes', 'No new dependencies', 'The exports in `index.ts` are sorted'],
          findings: [
            {
              severity: 'major', file: 'src/components/Button.tsx', line: 48, endLine: 61, detail: '',
              problem: 'Badge inside a Button removes the Button\'s focus ring.',
              impact: 'Keyboard users cannot see which button has focus when it carries a badge.',
              reproduce: ['Run `npm run storybook`', 'Open "Button / with badge"', 'Press Tab until the button is focused: no ring is drawn'],
              fix: 'Drop `outline: none` from `.badge` and let the Button\'s `:focus-visible` rule apply.',
            },
            {
              severity: 'minor', file: badge, line: 12, endLine: 30, detail: '',
              problem: 'The `tone` variants have no tests.',
              impact: 'A broken variant ships unnoticed.',
              reproduce: ['Run `npm test -- Badge`', 'Only the default tone is rendered'],
              fix: 'Add one test per tone that checks the class name.',
            },
            {
              severity: 'nit', file: badge, line: 7, detail: '',
              problem: 'The max count 99 is a magic number.',
              impact: 'The next change to the cap is easy to miss in one of the two places.',
              fix: 'Name it `MAX_COUNT`.',
            },
          ],
        },
        {
          verdict: 'PASS',
          headline: 'The focus ring is back; the tone variants are still untested, which does not block the merge.',
          summary: 'Badge no longer touches the focus style, and the cap is named. The variants still lack tests.',
          checked: ['`Button.tsx` keeps its `:focus-visible` rule', '`MAX_COUNT` is used in both places'],
          findings: [
            {
              severity: 'minor', file: badge, line: 14, endLine: 32, detail: '', previous: 2,
              problem: 'The `tone` variants still have no tests.',
              impact: 'A broken variant ships unnoticed.',
              fix: 'Add one test per tone.',
            },
            {
              severity: 'nit', file: 'src/components/Badge.stories.tsx', line: 20, detail: '',
              problem: 'The story uses a hard-coded count of 120.',
              impact: 'The story does not show what happens at the cap.',
              fix: 'Use `MAX_COUNT + 1`.',
            },
          ],
        },
      ],
    },
  }, Date.now() - 5 * 86400_000);
  // Keep it newer than the seeded release runs (the newsletter release's merged runs are about 3 hours old).
  const failed = startRun('web-shop', 44, bob, null, { changes: {}, liveFrom: never }, Date.now() - 1 * 3600_000);
  for (const st of failed.stages.slice(2)) {
    if (st.sessionId) db.sessions.delete(st.sessionId);
    Object.assign(st, { status: 'skipped', sessionId: null, verdict: null, summary: null, findings: [], screenshots: [], images: [], startedAt: null });
  }
  failed.stages[1].status = 'failed';
  const failedBuilder = db.sessions.get(failed.stages[1].sessionId!);
  if (failedBuilder) failedBuilder.status = 'failed';
  failed.stages[1].verdict = null;
  failed.error = 'Server restarted while the builder was running (v1 does not resume runs).';
  failed.status = 'failed';
  failed.prNumber = null;
  failed.prUrl = null;
  failed.endedAt = failed.stages[1].endedAt;
  db.issues['web-shop'].find((i) => i.number === 44)!.activeRunId = null;
  db.issues['web-shop'].find((i) => i.number === 44)!.state = 'open';

  // ios-companion builds on the host: one run needed no sandbox at all, one ran its sync tests and the app there.
  startRun('ios-companion', 9, alice, null, { changes: {}, liveFrom: never, hostSandboxCommands: [] }, Date.now() - 26 * 60 * 60_000);
  startRun('ios-companion', 8, alice, null, {
    changes: {}, liveFrom: never,
    hostSandboxCommands: ['swift test --filter SyncIntegrationTests', 'swift run PickerServer --port 8080 & sleep 5 && curl -fsS http://127.0.0.1:8080/health'],
  }, Date.now() - 25 * 60 * 60_000);

  // Waiting for a human (alice owns it).
  // A structured escalation (docs/ARCHITECTURE.md §6 "Escalation blockers"): the manual's "needs a human" screenshot.
  const run17 = startRun('billing-service', 17, alice, null, {
    changes: {}, approver: 'ESCALATE', liveFrom: never,
    escalation: {
      headline: 'The payment tests could not run, and switching providers needs your decision.',
      blockers: [
        {
          title: 'Server and end-to-end tests for the new provider did not run',
          why: 'the approver has no sandbox; `ProviderClientTest` and the checkout e2e test never started',
          resolve: 'Run the server and end-to-end tests and check they pass',
          commands: ['./gradlew test', 'cd web && npm run e2e'],
        },
        {
          title: 'Card payments move to a new provider',
          why: 'the spec does not name the vendor; it changes the fees and the data processor for every card payment',
          resolve: 'Confirm that this provider is the one the business chose',
          decision: true,
        },
      ],
      evidence: ['`ProviderWebhookTest`: 6 of 6 passed', '`./gradlew build` was not run (no sandbox)'],
      notes: ['Two log lines in `ProviderClient.kt` print the raw provider response', 'The settings page still says "Old provider" in one label'],
    },
  }, Date.now() - 40 * 60_000);
  // Like the server's decision for an approved definition, so "Run in sandbox" works on it.
  run17.sandbox = {
    ...(run17.sandbox ?? { platforms: [], platformsUsed: [] }),
    state: 'approved', reason: 'Sandbox definition 9b1f2c3d4e5a approved by root; image docker.io/library/eclipse-temurin:21-jdk. It is created on the builder\'s first sandbox command.',
    sha256: '9b1f2c3d4e5a6b7c8d9e0f1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e', image: 'docker.io/library/eclipse-temurin:21-jdk',
  };
  // Partial deliveries (docs/ARCHITECTURE.md §6 "Partial delivery"): the spec-writer split the issue into steps. One waits
  // for alice (the approver escalated), one was merged and left its issue open.
  const plan70 = {
    delivers: 'The sign-up form in the footer and the subscribers table; confirmation e-mails are not sent yet.',
    remaining: ['Send the double opt-in confirmation e-mail', 'An unsubscribe link in every newsletter'],
  };
  const partial70 = startRun('web-shop', 70, alice, null, { changes: {}, approver: 'ESCALATE', liveFrom: never }, Date.now() - 25 * 60_000);
  Object.assign(partial70, { partial: true, partialSetBy: null, delivery: plan70 });
  const partial71 = startRun('web-shop', 71, alice, null, { changes: {}, liveFrom: never }, Date.now() - 50 * 60_000);
  Object.assign(partial71, {
    partial: true,
    partialSetBy: null,
    delivery: { delivers: 'Recount the badge after every cart change on the product pages.', remaining: ['The same fix in the mini-cart drawer'] },
  });
  db.issues['web-shop'].find((i) => i.number === 71)!.state = 'open';
  // Approved and waiting for a check the repository's rules on main require, which has not reported yet: no "Merge anyway".
  const waitingRun = startRun('web-shop', 74, alice, null, { changes: {}, liveFrom: never }, Date.now() - 15 * 60_000);
  Object.assign(waitingRun, {
    status: 'waiting_for_checks',
    endedAt: null,
    error: null,
    checks: {
      state: 'pending',
      sha: '5c2e9a1f7d3b8e6c4a2f0d9b7e5c3a1f8d6b4e2c',
      detail: 'Pending: Server (not reported yet), lint',
      items: [
        { name: 'Server', state: 'pending', conclusion: null, url: null, required: true, expected: true },
        { name: 'lint', state: 'pending', conclusion: null, url: `https://github.com/${ORG}/web-shop/actions/runs/7795`, required: false, expected: false },
      ],
      waitingSince: ago(6),
      deadline: iso(Date.now() + 54 * 60_000),
      overriddenBy: null,
      overriddenAt: null,
      byRules: true,
      base: 'main',
    },
  });
  db.issues['web-shop'].find((i) => i.number === 74)!.state = 'open';
  db.issues['web-shop'].find((i) => i.number === 74)!.activeRunId = waitingRun.id;
  // Checks Agern re-ran once (docs/ARCHITECTURE.md §6 "Checks before a merge"): one run waits for the re-run, one needs a
  // human but Agern keeps watching its head commit (failed), one is watched while the checks run again on GitHub.
  // Started before bob's failed run #44 (1 hour ago), so they do not push it out of the 12 runs the project page lists.
  const keepActive = (r: Run, extra: Partial<Run>) => {
    Object.assign(r, { endedAt: null, ...extra });
    const i = db.issues[r.repo].find((x) => x.number === r.issueNumber)!;
    i.state = 'open';
    i.activeRunId = r.id;
  };
  const rerun80 = startRun('web-shop', 80, alice, null, { changes: {}, liveFrom: never }, Date.now() - 80 * 60_000);
  const sha80 = '8e1d4c7a2b9f0e3d6c5a4b7e8f9d0c1b2a3e4f50';
  keepActive(rerun80, {
    status: 'waiting_for_checks',
    error: null,
    checks: {
      state: 'pending',
      sha: sha80,
      detail: 'Re-running: Manual (screenshots and PDF)',
      items: [{ name: 'Manual (screenshots and PDF)', state: 'pending', conclusion: null, url: `https://github.com/${ORG}/web-shop/actions/runs/8101`, required: false, expected: false }],
      waitingSince: ago(4),
      deadline: iso(Date.now() + 56 * 60_000),
      overriddenBy: null,
      overriddenAt: null,
      base: 'main',
    },
    checkReruns: [{ sha: sha80, at: ago(2), items: [{ name: 'Manual (screenshots and PDF)', reason: 'cancelled', marker: null }] }],
  });
  const rerun81 = startRun('web-shop', 81, alice, null, { changes: {}, liveFrom: never }, Date.now() - 75 * 60_000);
  const sha81 = 'abc1234f5e6d7c8b9a0f1e2d3c4b5a6978877665';
  const watch81 = Date.now() + 40 * 60_000;
  keepActive(rerun81, {
    status: 'needs_human',
    failureKind: 'checks',
    failedStep: 'merge',
    error:
      `Checks failed on \`${sha81.slice(0, 7)}\` of #${rerun81.prNumber}, so Agern did not merge it: e2e (failure). Push a fix to the branch or ` +
      're-run the checks, then approve again; the run owner can also merge anyway on the run page. ' +
      `Agern keeps watching \`${sha81.slice(0, 7)}\` until ${new Date(watch81).toISOString().slice(0, 19)}Z: ` +
      'if its checks pass there, the pull request is merged without a new approval.',
    checks: {
      state: 'failed',
      sha: sha81,
      detail: 'Failed: e2e',
      items: [{ name: 'e2e', state: 'failed', conclusion: 'failure', url: `https://github.com/${ORG}/web-shop/actions/runs/8112`, required: false, expected: false }],
      waitingSince: null,
      deadline: null,
      overriddenBy: null,
      overriddenAt: null,
      base: 'main',
      watchUntil: iso(watch81),
    },
    checkReruns: [{ sha: sha81, at: ago(12), items: [{ name: 'e2e', reason: 'infrastructure', marker: 'E: Failed to fetch' }] }],
  });
  const rerun82 = startRun('web-shop', 82, alice, null, { changes: {}, liveFrom: never }, Date.now() - 70 * 60_000);
  const sha82 = '5f0e7d2c9b4a1e8d3c6b5a2f9e0d7c4b1a8e5f23';
  const watch82 = Date.now() + 25 * 60_000;
  keepActive(rerun82, {
    status: 'needs_human',
    failureKind: 'checks',
    failedStep: 'merge',
    error:
      `Checks failed on \`${sha82.slice(0, 7)}\` of #${rerun82.prNumber}, so Agern did not merge it: e2e (failure). Push a fix to the branch or ` +
      're-run the checks, then approve again; the run owner can also merge anyway on the run page. ' +
      `Agern keeps watching \`${sha82.slice(0, 7)}\` until ${new Date(watch82).toISOString().slice(0, 19)}Z: ` +
      'if its checks pass there, the pull request is merged without a new approval.',
    checks: {
      state: 'pending',
      sha: sha82,
      detail: 'Pending: e2e',
      items: [{ name: 'e2e', state: 'pending', conclusion: null, url: `https://github.com/${ORG}/web-shop/actions/runs/8120`, required: false, expected: false }],
      waitingSince: null,
      deadline: null,
      overriddenBy: null,
      overriddenAt: null,
      base: 'main',
      watchUntil: iso(watch82),
    },
    checkReruns: [],
  });
  // Workflow files that wait for the owner before the first push (docs/ARCHITECTURE.md §6 "Workflow files").
  const workflowRun = startRun('web-shop', 83, alice, null, { changes: {}, liveFrom: never }, Date.now() - 65 * 60_000);
  keepActive(workflowRun, {
    status: 'needs_human',
    prNumber: null,
    prUrl: null,
    mergeTarget: null,
    failureKind: 'workflows_unapproved',
    error:
      "Not pushed: GitHub runs the workflows of a commit as soon as it is pushed, so the run's owner must allow them first. " +
      'The branch changes `.github/workflows/test.yml`. The branch did not change `.github/workflows/nightly.yml`, but the version in it is not the current one of `main`.',
    workflowReview: {
      key: '4b1f'.repeat(16), base: 'main', headSha: '7c2e9a41d05b8f3e6a1c4d7b0e9f2a5c8d1b4e70', showable: true,
      files: [{ path: '.github/workflows/nightly.yml', change: 'outdated' }, { path: '.github/workflows/test.yml', change: 'changed' }],
    },
  });
  // Approved, but checks failed: the reason is built like the server's (check names escaped as Markdown text, as links).
  const checksRun = startRun('web-shop', 76, alice, null, { changes: {}, liveFrom: never }, Date.now() - 35 * 60_000);
  const manualUrl = `https://github.com/${ORG}/web-shop/actions/runs/7801`;
  const ciUrl = `https://github.com/${ORG}/web-shop/actions/runs/7802`;
  const checksPr = checksRun.prNumber ?? 93;
  Object.assign(checksRun, {
    status: 'needs_human',
    failureKind: 'checks',
    failedStep: 'merge',
    prNumber: checksPr,
    prUrl: `https://github.com/${ORG}/web-shop/pull/${checksPr}`,
    error:
      `Checks failed on \`1d8870c\` of #${checksPr}, so Agern did not merge it: [Manual \\(screenshots and PDF\\)](${manualUrl}) (failure), ` +
      `[CI](${ciUrl}) (failure). Push a fix to the branch or re-run the checks, then approve again; the run owner can also merge anyway on the run page.`,
    checks: {
      state: 'failed',
      sha: '1d8870c4b2e6a9f3d5c7e1b0a8f6d4c2e0b9a7f5',
      detail: 'Failed: Manual (screenshots and PDF), CI',
      items: [
        { name: 'Manual (screenshots and PDF)', state: 'failed', conclusion: 'failure', url: manualUrl, required: false, expected: false },
        { name: 'CI', state: 'failed', conclusion: 'failure', url: ciUrl, required: false, expected: false },
      ],
      waitingSince: null,
      deadline: null,
      overriddenBy: null,
      overriddenAt: null,
      byRules: false,
      base: 'main',
    },
  });
  // Review runs of pull requests people opened on GitHub (docs/ARCHITECTURE.md §6 "Review runs"): PR #118 was reviewed and
  // merged; PR #124's code reviewer asked for changes, so the run ended `changes_requested` (the pull request stays open).
  startReviewRun('web-shop', 118, alice, { changes: {}, liveFrom: never }, Date.now() - 55 * 60_000);
  startReviewRun('web-shop', 124, alice, {
    changes: {}, liveFrom: never,
    structured: {
      code: [
        {
          verdict: 'CHANGES',
          headline: 'The currency cookie is read without validation and the new code has no tests.',
          summary: 'Remembering the currency works in the happy path, but an unknown currency code from the cookie breaks the price formatting, and nothing tests the cookie.',
          checked: ['The cookie is set with `SameSite=Lax` and `Secure`', 'Prices still come from `PriceService`'],
          findings: [
            {
              severity: 'major', file: 'src/main/kotlin/shop/currency/CurrencyCookie.kt', line: 18, endLine: 27, detail: '',
              problem: 'The currency code from the cookie is used as it is.',
              impact: 'A cookie with an unknown code makes every price on the page fail to format.',
              reproduce: ['Set the cookie `currency=XYZ`', 'Open any product page: the prices are empty'],
              fix: 'Fall back to the shop\'s default currency when the code is not one of the supported ones.',
            },
            {
              severity: 'minor', file: 'src/test/kotlin/shop/currency/CurrencyCookieTest.kt', line: 1, detail: '',
              problem: 'No test covers reading or writing the cookie.',
              impact: 'A regression in the cookie handling ships unnoticed.',
              fix: 'Add tests for a valid code, an unknown code and a missing cookie.',
            },
          ],
        },
      ],
    },
  }, Date.now() - 20 * 60_000);
  // Finished, but its migration clashes with one that landed on main meanwhile: "Update and merge" is offered.
  startRun('data-pipeline', 3, alice, null, { changes: {}, liveFrom: never, refuseMerge: 'migration' }, Date.now() - 30 * 60_000);
  // Updated once after a merge conflict, then merged (history).
  const updated = startRun('shop-workspace', 5, alice, null, { changes: {}, liveFrom: never, refuseMerge: 'conflict' }, Date.now() - 2 * 86400_000);
  // History from two days ago, when alice had a Claude credential: seeded the same in every scenario (in 'fresh'
  // and 'noclaude' she has none today, and updateRun would refuse and break loading the mock).
  updateRun(updated, { ...alice, claudeCredentialKind: alice.claudeCredentialKind ?? 'oauth_token' }, 'owner', Date.now() - 2 * 86400_000 + 3_600_000);
  // A workspace run into a long release branch: the merge node's target line is cut in the middle (stops before the merge).
  const longBase = startRun('shop-workspace', 6, alice, null, { changes: {}, approver: 'ESCALATE', liveFrom: never }, Date.now() - 40 * 60_000);
  longBase.baseBranch = 'release/2026.12-payments-hotfix';

  // Chats.
  const chat = createChat('web-shop', alice, Date.now() - 50 * 60_000);
  // alice edited a file in her checkout, so the server could not fast-forward it.
  emitCheckout(chat, ago(49), { behind: 3, status: 'behind', reason: 'local_changes' });
  // A long conversation: the CLI compacted it automatically, and it has filled up again since (the meter warns).
  contextTokens.set(chat.id, 958_000);
  for (const turn of seededChat) {
    const p = new Player('instant', Date.now() - 48 * 60_000, 20);
    play(chat, turn.steps, p, { userText: turn.user, init: true });
  }
  emitCompactBoundary(chat.id, 'auto', ago(47), 52_000);
  contextTokens.set(chat.id, 808_000);
  play(chat, chatReplies[1].steps, new Player('instant', Date.now() - 46 * 60_000, 20), { userText: 'Which issues are still open?' });
  chat.status = 'idle';
  emit(chat.id, 'status', { status: 'idle' }, ago(45));

  const bobChat = createChat('billing-service', bob, Date.now() - 20 * 60_000);
  const bobLoop = () => {
    const p = new Player('live', Date.now());
    db.players.set(bobChat.id, p);
    play(bobChat, chatReplies[2].steps, p, {
      userText: 'Give me an overview of what changed this week',
      init: (db.events.get(bobChat.id) ?? []).length < 3,
      onDone: () => {
        setStatus(bobChat, 'idle', iso(Date.now()));
        setTimeout(bobLoop, 15_000);
      },
    });
  };
  setTimeout(bobLoop, 1500);

  // Live: alice's run on #42 is in its first review round; bob's run on #38 is building.
  const runStart = Date.now() - 12 * 60_000;
  const run42 = startRun('web-shop', 42, alice, chat.id, { liveFrom: (role, round) => !(round === 0 && (role === 'spec-writer' || role === 'builder')) }, runStart);
  const run38 = startRun('web-shop', 38, bob, null, { changes: {}, liveFrom: (role) => role !== 'spec-writer' }, Date.now() - 4 * 60_000);
  // Bob's run started while alice's was active, and both specs name the cart service (a warning, #35).
  run38.overlaps = [
    {
      runId: run42.id, issueNumber: 42, issueTitle: run42.issueTitle, owner: 'alice', status: 'reviewing', references: false,
      files: ['src/main/kotlin/shop/cart/CartService.kt'],
    },
  ];

  // A release building on release/1.3 (alice started it): one merged, one running, one held, one waiting.
  const building = createRelease('web-shop', { name: '1.3', description: 'Small fixes, shipped together.' }, alice, Date.now() - 3 * 86400_000);
  building.issues = [53, 58, 60, 44].map((n) => planned('web-shop', n));
  Object.assign(building, { status: 'building', owner: ownerOf(alice), branch: 'release/1.3', startedAt: ago(50), updatedAt: ago(1) });
  releaseBranches.add('web-shop:release/1.3');
  const seededRun = (n: number, plan: Partial<Plan>, startMin: number) => {
    const run = startRun('web-shop', n, alice, null, { changes: {}, ...plan }, Date.now() - startMin * 60_000, building);
    const it = building.issues.find((i) => i.number === n)!;
    it.runId = run.id;
    it.state = run.status === 'merged' ? 'merged' : run.status === 'needs_human' ? 'held' : 'running';
    it.note = it.state === 'held' ? run.error : null;
    it.openBlockers = openBlockersOf(run);
  };
  // #53 needed two runs: the first one's builder was stopped before it reported a cost, then the issue was retried.
  const failed53 = startRun('web-shop', 53, alice, null, { changes: {}, liveFrom: never }, Date.now() - 50 * 60_000, building);
  const firstBuilder53 = failed53.stages.find((x) => x.role === 'builder' && x.round === 0)!;
  for (const st of failed53.stages.filter((x) => x.role !== 'spec-writer' && x !== firstBuilder53)) {
    if (st.sessionId) db.sessions.delete(st.sessionId);
  }
  failed53.stages = failed53.stages.filter((x) => x.role === 'spec-writer' || x === firstBuilder53);
  const stopped = db.sessions.get(firstBuilder53.sessionId!)!;
  Object.assign(stopped, { status: 'failed', costUsd: null, numTurns: null });
  Object.assign(firstBuilder53, { status: 'failed', verdict: null, summary: null });
  Object.assign(failed53, { status: 'failed', error: 'builder failed: the agent process exited without a result', prNumber: null, prUrl: null, endedAt: stopped.endedAt });
  seededRun(53, { liveFrom: never }, 42);
  // Held: its migration clashes with release/1.3 (an update round is offered next to Retry and Remove).
  seededRun(60, { liveFrom: never, refuseMerge: 'migration' }, 35);
  const held60 = building.issues.find((i) => i.number === 60)!;
  const run60 = db.runs.get(held60.runId!)!;
  Object.assign(held60, { prNumber: run60.prNumber, prUrl: run60.prUrl, updateAvailable: updatable(run60), updateRounds: 0, maxUpdateRounds: 2 });
  if (scenario === 'upgrade-failed') {
    // Paused between #58 and #44 for an upgrade that failed (docs/ARCHITECTURE.md §9 "Automatic upgrades").
    seededRun(58, { liveFrom: never }, 30);
    Object.assign(building, {
      status: 'paused',
      pause: {
        reason: 'upgrade',
        note: "The upgrade to version 0.1.1 failed: the package did not install or the new version did not start (see 'journalctl -u agern-upgrade.service'). Agern still runs version 0.1.0-mock. Resume the release when you are ready.",
        resumeAt: null,
      },
    });
  } else {
    seededRun(58, { liveFrom: (role) => role !== 'spec-writer' && role !== 'builder' }, 3);
  }
  // Pull requests people opened against release/1.3 (docs/ARCHITECTURE.md §6 "External pull requests"): #143 was reviewed
  // and merged by a review run, #144 was closed, #145 and the draft #141 are in the build order, #140 and the fork #142 are not.
  startReviewRun('web-shop', 143, alice, { changes: {}, liveFrom: never }, Date.now() - 40 * 60_000);
  for (const n of [145, 141]) {
    const p = mockPulls['web-shop'].find((x) => x.number === n)!;
    building.issues.push({ number: n, title: p.title, kind: 'task', state: 'waiting', runId: null, note: null, prNumber: null, prUrl: null, targetRepo: null, targetDir: null, pull: true });
  }
  building.pulls = releasePulls(building);

  // Releasing (step 3): finished releases with their runs, in every state of the release pull request.
  const finished = (name: string, description: string, owner: User, issues: [number, Partial<Plan>][], startedMin: number) => {
    const r = createRelease('web-shop', { name, description }, owner, Date.now() - (startedMin + 60) * 60_000);
    r.issues = issues.map(([n]) => planned('web-shop', n));
    Object.assign(r, { status: 'building', owner: ownerOf(owner), branch: `release/${name}`, startedAt: ago(startedMin) });
    releaseBranches.add(`web-shop:release/${name}`);
    issues.forEach(([n, plan], k) => {
      const run = startRun('web-shop', n, owner, null, { changes: {}, liveFrom: never, ...plan }, Date.now() - (startedMin - k * 20) * 60_000, r);
      const it = r.issues.find((i) => i.number === n)!;
      Object.assign(it, { runId: run.id, prNumber: run.prNumber, prUrl: run.prUrl, state: run.status === 'merged' ? 'merged' : 'held', note: run.status === 'merged' ? null : run.error, openBlockers: openBlockersOf(run), screenshots: shotsOf(run) });
    });
    return r;
  };
  // Ready, complete and clean, its checks still running, and one check the rules on main require has not reported yet:
  // approving records the approval and Agern releases it when they pass.
  releaseChecks.set('web-shop:release/1.2', {
    state: 'pending',
    detail: 'Pending: e2e, Server (not reported yet)',
    passed: 7,
    total: 9,
    items: [
      { name: 'e2e', state: 'pending', conclusion: null, url: `https://github.com/${ORG}/web-shop/actions/runs/7781`, required: false, expected: false },
      { name: 'Server', state: 'pending', conclusion: null, url: null, required: true, expected: true },
    ],
    ruleBlockers: [],
  });
  // #62 is a UI bug: its run has a before/after pair (build round and fix round 1) and the row links to it.
  const ready = finished('1.2', 'Footer and receipt fixes.', alice, [[61, {}], [62, {
    changes: { code: ['Round the VAT once per line, as the invoice does.'] },
    pair: { id: 'receipt-vat', caption: 'Receipt page, order with three lines, 1280×800, dark theme' },
  }]], 300);
  advanceRelease(ready);
  // Ready and clean, set to release automatically, but a check no rule requires failed: it waits; alice may release it
  // anyway by hand.
  releaseChecks.set('web-shop:release/cart-fixes', {
    state: 'failed',
    detail: 'Failed: unit-tests',
    passed: 4,
    total: 5,
    items: [{ name: 'unit-tests', state: 'failed', conclusion: 'failure', url: `https://github.com/${ORG}/web-shop/actions/runs/7702`, required: false, expected: false }],
    ruleBlockers: [],
  });
  const conflicting = finished('cart-fixes', '', alice, [[63, {}], [64, {}]], 500);
  conflicting.mode = 'automatic';
  advanceRelease(conflicting);
  // Approved by alice while its checks were running: Agern releases it when they pass. GitHub refused one earlier
  // attempt because a required check had not reported.
  releaseChecks.set('web-shop:release/newsletter', {
    state: 'pending',
    detail: 'Pending: e2e (smoke)',
    passed: 10,
    total: 11,
    items: [{ name: 'e2e (smoke)', state: 'pending', conclusion: null, url: `https://github.com/${ORG}/web-shop/actions/runs/7790`, required: true, expected: false }],
    ruleBlockers: [],
  });
  const approved = finished('newsletter', 'Newsletter sign-up and the cart badge.', alice, [[72, {}], [73, {}]], 200);
  advanceRelease(approved);
  approveRelease(approved, alice);
  approved.history = [
    { at: ago(4), kind: 'merge_refused', actor: null, text: "GitHub's rules on `main` require 11 status checks; 1 have not succeeded yet (1 have not reported)." },
    { at: ago(18), kind: 'approved', actor: 'alice', text: `Approved by ${alice.displayName}; waiting for checks on \`${(approved.checks?.sha ?? '').slice(0, 7)}\` (9 of 11 passed).` },
    { at: ago(40), kind: 'approval_withdrawn', actor: null, text: 'The approval by alice was withdrawn: `release/newsletter` has a new commit (`3e1a0c2` → `9b7f4d1`). Look at it, then approve again.' },
    { at: ago(55), kind: 'approved', actor: 'alice', text: `Approved by ${alice.displayName}; waiting for checks on \`3e1a0c2\` (6 of 11 passed).` },
  ];
  if (approved.approval) approved.approval.at = ago(18);
  // Ready but incomplete: one issue is held (bob's release).
  const incomplete = finished('payments', 'MobilePay and refunds.', bob, [[65, {}], [66, {
    approver: 'ESCALATE',
    escalation: {
      headline: 'Refunds for split payments were not tested against the provider, and partial refunds need a decision.',
      blockers: [
        { title: 'Refund tests did not run', why: 'the provider sandbox was unreachable', resolve: 'Run the refund tests', commands: ['./gradlew test --tests "*RefundTest"'] },
        { title: 'Partial refunds are rounded down', why: 'the spec does not say how to round', resolve: 'Confirm rounding down is intended', decision: true },
        { title: 'The refund e-mail is not translated', why: 'only the English text exists', resolve: 'Add the Danish text or accept English for now' },
      ],
      evidence: ['`SplitPaymentTest`: 4 of 4 passed'],
      notes: ['The refund button has no loading state'],
    },
  }]], 700);
  advanceRelease(incomplete);
  // Released two days ago (history), and a cancelled one.
  const old = finished('1.1', 'Reviews and SEO.', alice, [[67, {}], [68, {}]], 3 * 1440);
  advanceRelease(old);
  approveRelease(old, alice);
  for (const n of [67, 68]) db.issues['web-shop'].find((i) => i.number === n)!.state = 'closed';
  Object.assign(old, { releasedAt: ago(2 * 1440), endedAt: ago(2 * 1440), updatedAt: ago(2 * 1440) });
  // Its GitHub release was created by Agern (ARCHITECTURE §6 "Tag and GitHub release").
  if (old.tag) {
    old.githubRelease = { mode: 'agern', state: 'created', url: old.tag.url, detail: null };
    addReleaseEvent(old, 'github_release', null, `GitHub release created: ${old.tag.url}`);
  }
  // Released a week ago, but `v1.0` already existed on another commit: Agern did not move it.
  const first = finished('1.0', 'The first release.', alice, [[75, {}]], 8 * 1440);
  advanceRelease(first);
  approveRelease(first, alice);
  db.issues['web-shop'].find((i) => i.number === 75)!.state = 'closed';
  if (first.tag) {
    const other = 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4';
    first.tag = { ...first.tag, state: 'conflict', sha: other };
    first.history = (first.history ?? []).filter((e) => e.kind !== 'tagged');
    addReleaseEvent(
      first, 'tag_problem', null,
      `Tag \`${first.tag.name}\` already exists at \`${other.slice(0, 12)}\`, not at the merge commit \`${(first.mergeCommit ?? '').slice(0, 12)}\`. Agern did not move it.`,
    );
  }
  Object.assign(first, { releasedAt: ago(7 * 1440), endedAt: ago(7 * 1440), updatedAt: ago(7 * 1440) });
  const promo = finished('promo', 'Spring promo clean-up.', bob, [[69, { approver: 'ESCALATE' }]], 4 * 1440);
  for (const it of promo.issues) {
    const run = it.runId ? db.runs.get(it.runId) : undefined;
    if (run?.status === 'needs_human') cancelRun(run);
    Object.assign(it, { state: 'held', note: 'Cancelled with the release' });
  }
  Object.assign(promo, { status: 'cancelled', endedAt: ago(3 * 1440), updatedAt: ago(3 * 1440) });

  // `?mock=parallel-releases` (docs/ARCHITECTURE.md §6 "Building slots"): web-shop builds two releases at once, the
  // second one's specs name two files that 1.3's specs name too, and a third release is paused by alice (held).
  if (scenario === 'parallel-releases') {
    const shop = db.projects.find((x) => x.name === 'web-shop')!;
    shop.settings = { ...shop.settings, maxBuildingReleases: 2 };
    db.issues['web-shop'].push(
      issue('web-shop', 90, 'feature', 'Express checkout for returning customers', 'bob', 2),
      issue('web-shop', 91, 'task', 'Split the cart service into reads and writes', 'bob', 3),
      issue('web-shop', 92, 'feature', 'Store pickup as a delivery option', 'alice', 4),
      issue('web-shop', 93, 'task', 'Pickup slots in the order e-mail', 'alice', 4),
    );
    const runOf = (r: Release, n: number) => r.issues.find((i) => i.number === n)?.runId ?? null;
    const paths = (r: Release, n: number, list: string[]) => {
      const id = runOf(r, n);
      if (id) runSpecPaths.set(id, list);
    };
    paths(building, 53, ['gradle/libs.versions.toml', 'src/main/kotlin/shop/Application.kt']);
    paths(building, 58, ['src/main/kotlin/shop/coupon/CouponRoutes.kt', 'src/main/kotlin/shop/cart/CartService.kt']);
    // Held: alice paused it; it waits for her and occupies no building slot.
    const pickup = finished('pickup', 'Store pickup.', alice, [[92, {}]], 120);
    pickup.issues.push(planned('web-shop', 93));
    Object.assign(pickup, { status: 'paused', pause: { reason: 'manual', note: 'Paused by alice', resumeAt: null }, updatedAt: ago(90) });
    // Building next to 1.3 (bob's): one issue merged, the next one running.
    const checkout = finished('checkout', 'Express checkout.', bob, [[90, {}]], 30);
    checkout.issues.push(planned('web-shop', 91));
    paths(checkout, 90, ['src/main/kotlin/shop/Application.kt', 'src/main/kotlin/shop/cart/CartService.kt', 'web/src/checkout/Express.tsx']);
    advanceRelease(checkout);
    paths(checkout, 91, ['src/main/kotlin/shop/cart/CartService.kt', 'src/main/kotlin/shop/cart/CartReads.kt']);
  }

  db.softwareRequests = [
    { id: uid(), name: 'imagemagick', reason: 'Generate product thumbnails in the image pipeline tests', repo: 'web-shop', requestedBy: 'bob', sessionId: null, status: 'pending', note: null, createdAt: ago(90), resolvedAt: null },
    { id: uid(), name: 'xcodes', reason: 'Switch Xcode versions for the iOS build', repo: 'ios-companion', requestedBy: 'alice', sessionId: null, status: 'pending', note: null, createdAt: ago(60 * 7), resolvedAt: null },
    { id: uid(), name: 'postgresql-client-16', reason: 'pg_dump for migration tests', repo: 'billing-service', requestedBy: 'alice', sessionId: null, status: 'installed', note: 'Installed via apt.', createdAt: ago(60 * 50), resolvedAt: ago(60 * 46) },
  ];
}

seed();
