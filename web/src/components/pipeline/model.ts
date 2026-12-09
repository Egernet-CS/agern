import type { AgentSession, Run, Stage, StageRole } from '../../api/types';

export const REVIEWERS: StageRole[] = ['security', 'ux', 'ui-design', 'code'];
export const DEFAULT_MODELS: Record<StageRole, string> = {
  'spec-writer': 'opus',
  builder: 'opus',
  security: 'opus',
  ux: 'sonnet',
  'ui-design': 'sonnet',
  code: 'sonnet',
  approver: 'opus',
};

export type NodeId = 'issue' | StageRole | 'gate' | 'merge' | 'human';
export type NodeState = 'pending' | 'running' | 'done' | 'failed' | 'skipped' | 'stale';

export type NodeView = {
  id: NodeId;
  title: string;
  sub: string | null;
  model: string | null;
  state: NodeState;
  verdict: string | null;
  tone: 'pass' | 'changes' | 'escalate' | 'fail' | null;
  stage: Stage | null;
  startedAt: string | null;
  endedAt: string | null;
  note: string | null;
  round: number | null;
  /** The merge node's short head line ("merge to", "merge on", "push"); null on other nodes. */
  head: string | null;
  /** The merge node's target line (a branch, "release", "GitHub"); null on other nodes. `title` is `${head} ${target}`. */
  target: string | null;
  /** Why the node is in its state, said with the state ("skipped (external pull request)"); null on most nodes. */
  stateNote: string | null;
};

/** The state text of [n] as the diagram shows and announces it: `skipped (external pull request)`. */
export const stateText = (n: Pick<NodeView, 'state' | 'stateNote'>) => `${STATE_TEXT[n.state]}${n.stateNote ? ` (${n.stateNote})` : ''}`;

export const STATE_TEXT: Record<NodeState, string> = { pending: 'pending', running: 'running', done: 'done', failed: 'failed', skipped: 'skipped', stale: 'waiting' };

export const ROLE_TITLE: Record<NodeId, string> = {
  issue: 'issue',
  'spec-writer': 'spec-writer',
  builder: 'builder',
  security: 'security',
  ux: 'ux',
  'ui-design': 'ui-design',
  code: 'code',
  gate: 'wait for all 4',
  approver: 'approver',
  merge: 'merge to main',
  human: 'needs-human',
};

export const ROLE_BLURB: Record<string, string> = {
  'spec-writer': 'Reads the issue and the repo, writes a spec and posts it on the issue.',
  builder: 'Implements the spec on the run branch, commits; resumed with findings on CHANGES.',
  security: 'Read-only review for vulnerabilities, auth and secrets.',
  ux: 'Read-only review of flows and behaviour from the user’s side.',
  'ui-design': 'Read-only review of visual consistency and states.',
  code: 'Read-only review of correctness, tests and maintainability.',
  approver: 'Final gate: APPROVE squash-merges, ESCALATE hands over to a human.',
};

const toneOf = (v: string | null): NodeView['tone'] =>
  v === 'PASS' || v === 'APPROVE' ? 'pass' : v === 'CHANGES' ? 'changes' : v === 'ESCALATE' ? 'escalate' : null;

/** Latest stage for a role (highest round, then last in array). */
export function latestStage(run: Run, role: StageRole): Stage | null {
  let best: Stage | null = null;
  for (const s of run.stages) if (s.role === role && (!best || s.round >= best.round)) best = s;
  return best;
}

/**
 * Why the approver escalated, when the run needs a human because of it (its latest approver verdict is ESCALATE): the
 * owner's merge then asks for an explicit confirmation. Null otherwise.
 */
export function approverEscalation(run: Run): string | null {
  if (run.status !== 'needs_human') return null;
  const approver = latestStage(run, 'approver');
  if (approver?.verdict !== 'ESCALATE') return null;
  return approver.summary?.trim() || 'The approver gave no reason.';
}

/** Open blockers of the run's escalation; null without an escalation that has blockers. */
export function openBlockers(run: Pick<Run, 'escalation'>): number | null {
  const bs = run.escalation?.blockers ?? [];
  return bs.length === 0 ? null : bs.filter((b) => b.state === 'open').length;
}

/** A verdict in the structured format: a headline, or a finding with a `problem`. */
const structured = (s: Stage) => !!s.headline || s.findings.some((f) => !!f.problem);

/**
 * How each finding of [stage] (by its index) fared between rounds of the same role (docs/ARCHITECTURE.md §6 "Verdicts"),
 * from the reviewers' `previous` references: "new" or "still open" against the role's verdict before it (only when this
 * verdict is structured), and "resolved in <round>" or "still open in <round>" against the verdict after it (only when
 * that one is structured). Empty lists when neither applies (old formats).
 */
export function findingStatuses(run: Pick<Run, 'stages' | 'conversation'> & Partial<Pick<Run, 'updates'>>, stage: Stage): string[][] {
  const verdicts = stagesFor(run as Run, stage.role).filter((s) => s.verdict);
  const at = verdicts.findIndex((s) => s.id === stage.id);
  const prev = at > 0 ? verdicts[at - 1] : null;
  const next = at >= 0 && at < verdicts.length - 1 ? verdicts[at + 1] : null;
  const pointed = new Set((next && structured(next) ? next.findings : []).map((f) => f.previous).filter((p): p is number => typeof p === 'number'));
  return stage.findings.map((f, i) => {
    const out: string[] = [];
    if (prev && structured(stage)) {
      const valid = typeof f.previous === 'number' && f.previous >= 1 && f.previous <= prev.findings.length;
      out.push(valid ? 'still open' : 'new');
    }
    if (next && structured(next)) out.push(pointed.has(i + 1) ? `still open in ${roundName(next.round, run)}` : `resolved in ${roundName(next.round, run)}`);
    return out;
  });
}

export function stagesFor(run: Run, role: StageRole): Stage[] {
  return run.stages.filter((s) => s.role === role).sort((a, b) => a.round - b.round);
}

const TERMINAL_FAIL = ['failed', 'cancelled'];

/** Why a review run's spec-writer and builder are skipped (docs/ARCHITECTURE.md §6 "Review runs"). */
export const EXTERNAL_PR = 'external pull request';

export function buildNodes(run: Run, sessions: Map<string, AgentSession>): Record<NodeId, NodeView> {
  const modelFor = (st: Stage | null, role: StageRole) => st?.model || (st?.sessionId && sessions.get(st.sessionId)?.model) || DEFAULT_MODELS[role];
  const nodes = {} as Record<NodeId, NodeView>;
  const base = (id: NodeId): NodeView => ({ id, title: ROLE_TITLE[id], sub: null, model: null, state: 'pending', verdict: null, tone: null, stage: null, startedAt: null, endedAt: null, note: null, round: null, head: null, target: null, stateNote: null });

  const sync = run.kind === 'sync';
  const reviewRun = run.kind === 'review';
  // A review run ends `changes_requested` without the approver, a merge or a human (docs/ARCHITECTURE.md §6 "Review runs").
  const changesRequested = run.status === 'changes_requested';
  const ended = TERMINAL_FAIL.includes(run.status) || changesRequested;
  // A sync run belongs to no issue: its first node is the release branch it brings up to date. A review run's first node is
  // the pull request a person opened, with its author.
  nodes.issue = sync
    ? { ...base('issue'), title: 'sync', sub: run.issueTitle, state: 'done', note: run.baseBranch, startedAt: run.createdAt }
    : reviewRun
      ? { ...base('issue'), title: run.prNumber ? `PR #${run.prNumber}` : 'pull request', sub: run.issueTitle, state: 'done', note: run.review ? `by @${run.review.author}` : null, startedAt: run.createdAt }
      : { ...base('issue'), title: `#${run.issueNumber}`, sub: run.issueTitle, state: 'done', note: run.issueKind, startedAt: run.createdAt };

  // Run.round counts fix rounds: 0 is the initial build, 1..maxRounds are fix rounds.
  const currentRound = Math.max(run.round, latestStage(run, 'builder')?.round ?? 0);

  for (const role of ['spec-writer', 'builder', ...REVIEWERS, 'approver'] as StageRole[]) {
    const st = latestStage(run, role);
    const n = base(role);
    n.model = modelFor(st, role);
    n.stage = st;
    if (st) {
      n.state = st.status;
      n.verdict = st.verdict;
      n.tone = st.status === 'failed' ? 'fail' : toneOf(st.verdict);
      n.startedAt = st.startedAt;
      n.endedAt = st.endedAt;
      n.round = st.round;
      // A reviewer verdict from an earlier round no longer counts once a fix round has started.
      const stale = REVIEWERS.includes(role) && st.round < currentRound && st.status === 'done';
      if (stale) {
        n.state = TERMINAL_FAIL.includes(run.status) ? 'skipped' : 'stale';
        n.note = `${roundName(st.round, run)}: ${st.verdict ?? st.status}`;
        n.verdict = null;
        n.tone = null;
      } else if (st.status === 'pending' && st.round > 0) {
        const prev = stagesFor(run, role).filter((x) => x.round < st.round && x.verdict).pop();
        if (prev) n.note = `${roundName(prev.round, run)}: ${prev.verdict}`;
      }
      if (st.status === 'running' && TERMINAL_FAIL.includes(run.status)) n.state = 'failed';
      if (st.status === 'pending' && changesRequested) n.state = 'skipped';
    } else if (ended) n.state = 'skipped';
    // A review run never writes a spec or builds: the pull request is the person's.
    if (reviewRun && (role === 'spec-writer' || role === 'builder')) {
      n.state = 'skipped';
      n.stateNote = EXTERNAL_PR;
    }
    if (role === 'builder' && st && st.round > 0) {
      const u = updateOf(st.round, run);
      n.note = u ? `update round ${u.number}/${u.maxRounds}` : `fix round ${st.round}/${run.maxRounds}`;
    }
    nodes[role] = n;
  }

  // gate: the four reviewers of the current round
  const cur = REVIEWERS.map((r) => run.stages.find((s) => s.role === r && s.round === currentRound) ?? null);
  const doneCount = cur.filter((s) => s?.status === 'done').length;
  const anyChanges = cur.some((s) => s?.verdict === 'CHANGES');
  const started = cur.some((s) => s && s.status !== 'pending');
  nodes.gate = {
    ...base('gate'),
    state: doneCount === 4 ? 'done' : started ? (ended ? 'failed' : 'running') : ended ? 'skipped' : 'pending',
    sub: `${doneCount}/4 in`,
    verdict: doneCount === 4 ? (anyChanges ? 'CHANGES' : 'ALL PASS') : null,
    tone: doneCount === 4 ? (anyChanges ? 'changes' : 'pass') : null,
    round: currentRound,
  };

  // Merge policy (ARCHITECTURE §6 "Merge policy"): `github` runs are merged on GitHub by the team, never by Agern.
  const onGitHub = run.mergePolicy === 'github';
  const mergedOnGitHub = run.status === 'merged' && !!run.mergedOnGitHub;
  const prSub = run.prNumber ? `PR #${run.prNumber}` : null;
  // The merge node draws a short head and the target on its own line, which fits a long branch name (truncated in the middle).
  const [head, target] = run.targetRepo && run.baseBranch
    ? ['merge to', run.baseBranch]
    : run.releaseId
      ? ['merge to', 'release']
      : onGitHub
        ? ['merge on', 'GitHub']
        : run.baseBranch
          ? ['merge to', run.baseBranch]
          : ['merge to', 'main'];
  nodes.merge = {
    ...base('merge'),
    title: `${head} ${target}`,
    head,
    target,
    state: run.status === 'merged' ? 'done' : ended ? 'skipped' : 'pending',
    sub: mergedOnGitHub ? 'merged on GitHub' : run.status === 'ready' ? `${prSub ?? 'PR'} · waiting on GitHub` : prSub,
    tone: run.status === 'merged' ? 'pass' : null,
    verdict: run.status === 'merged' ? 'MERGED' : null,
    endedAt: run.status === 'merged' ? run.endedAt : null,
  };
  // Checks before the merge (docs/ARCHITECTURE.md §6 "Checks before a merge").
  if (run.status === 'waiting_for_checks') {
    nodes.merge = { ...nodes.merge, state: 'running', sub: 'waiting for checks' };
  } else if (run.status === 'needs_human' && run.failureKind === 'checks') {
    nodes.merge = { ...nodes.merge, state: 'failed', tone: 'fail', sub: 'checks not passed' };
  } else if (run.status === 'merged' && run.checks?.overriddenBy) {
    nodes.merge = { ...nodes.merge, note: 'despite checks' };
  }
  const approver = latestStage(run, 'approver');
  const review = run.conversation.review;
  const waitingSub = review === 'running' ? 'reviewing changes' : review === 'required' ? 'changes not reviewed' : 'waiting for owner';
  // Under `owner_approves` every merge is the owner's, also after an approver APPROVE; a merge on GitHub is nobody's in Agern.
  // A sync run has no approver and nothing for a human to approve: it never merges into the default branch.
  const approvedByHuman =
    !sync && run.status === 'merged' && !mergedOnGitHub && (run.mergePolicy === 'owner_approves' || approver?.verdict === 'ESCALATE' || approver?.status === 'skipped');
  if (sync) {
    const pushed = !!run.syncPushedSha;
    nodes.merge = {
      ...nodes.merge,
      title: `push ${run.baseBranch ?? 'release branch'}`,
      head: 'push',
      target: run.baseBranch ?? 'release branch',
      sub: run.status === 'merged' ? (pushed ? 'up to date' : 'already up to date') : pushed ? `pushed ${run.syncPushedSha!.slice(0, 7)}` : null,
      verdict: run.status === 'merged' ? 'UP TO DATE' : null,
      note: null,
    };
  }
  nodes.human = {
    ...base('human'),
    state: run.status === 'needs_human' ? 'running' : approvedByHuman ? 'done' : sync || ended || run.status === 'merged' || run.status === 'ready' ? 'skipped' : 'pending',
    sub: run.status === 'needs_human' ? waitingSub : approvedByHuman ? 'approved by owner' : sync || changesRequested || run.status === 'merged' || run.status === 'ready' ? 'not needed' : onGitHub ? 'review on GitHub' : '/factory approve',
    tone: run.status === 'needs_human' ? 'escalate' : approvedByHuman ? 'pass' : null,
    verdict: run.status === 'needs_human' ? 'WAITING' : approvedByHuman ? 'APPROVED' : null,
  };
  return nodes;
}

/**
 * [s] cut in the middle with one "…" to at most [n] characters, keeping its start and end; unchanged when it fits.
 */
export function middle(s: string, n: number): string {
  if (s.length <= n) return s;
  const keep = n - 1;
  const head = Math.ceil(keep / 2);
  const tail = Math.floor(keep / 2);
  return `${s.slice(0, head)}…${tail > 0 ? s.slice(-tail) : ''}`;
}

/** How many characters of [charPx] pixels each fit into [widthPx] (at least 4). */
export const fitChars = (widthPx: number, charPx: number): number => Math.max(4, Math.floor(widthPx / charPx));

/** What [roundName] and [isFollowUp] read of a run. */
type RoundsOf = Pick<Run, 'conversation'> & Partial<Pick<Run, 'updates'>>;

/** The update round ("Update and merge") that ran in [round], if it was one. */
export const updateOf = (round: number, run?: Partial<Pick<Run, 'updates'>>) => run?.updates?.find((u) => u.round === round) ?? null;

/** True for a round that reviewed changes made in the conversation while the run needed a human (never an update round). */
export const isFollowUp = (round: number, run?: RoundsOf) =>
  run?.conversation.followUpFrom != null && round >= run.conversation.followUpFrom && !updateOf(round, run);

/**
 * "build" for round 0, "fix round N" after; "update N" for an update round; "follow-up N" for rounds that reviewed changes
 * from the conversation (numbered without the update rounds in between).
 */
export const roundName = (round: number, run?: RoundsOf): string => {
  const update = updateOf(round, run);
  if (update) return `update ${update.number}`;
  if (isFollowUp(round, run)) {
    const from = run!.conversation.followUpFrom!;
    const skipped = (run!.updates ?? []).filter((u) => u.round >= from && u.round <= round).length;
    return `follow-up ${round - from + 1 - skipped}`;
  }
  return round === 0 ? 'build' : `fix round ${round}`;
};

/**
 * The run's selectable conversation node: while it needs a human, or once it has a conversation. A review run has no
 * conversation (talking to the agent is refused).
 */
export const humanSelectable = (run: Run) => run.kind !== 'review' && (run.status === 'needs_human' || run.conversation.sessionId !== null);

export function rounds(run: Run): { round: number; stages: Stage[] }[] {
  const by = new Map<number, Stage[]>();
  for (const s of run.stages) {
    if (s.role === 'spec-writer') continue;
    by.set(s.round, [...(by.get(s.round) ?? []), s]);
  }
  return [...by.entries()].sort((a, b) => a[0] - b[0]).map(([round, stages]) => ({ round, stages }));
}
