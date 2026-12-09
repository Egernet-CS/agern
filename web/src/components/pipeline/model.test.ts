// Unit tests of the pipeline model, for Node's built-in runner (`npm test`; Node 22.18+ runs TypeScript as is).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { Run, RunUpdate, Stage, Verdict } from '../../api/types';
import { approverEscalation, buildNodes, findingStatuses, fitChars, humanSelectable, isFollowUp, middle, openBlockers, roundName, stateText } from './model.ts';

const approver = (round: number, verdict: Verdict | null, summary: string | null) =>
  ({ role: 'approver', round, verdict, summary, status: 'done' }) as unknown as Stage;
const run = (status: Run['status'], stages: Stage[]) => ({ status, stages }) as unknown as Run;

test('an escalated run that needs a human gives the approver its reason', () => {
  assert.equal(approverEscalation(run('needs_human', [approver(0, 'ESCALATE', '  A new dependency.  ')])), 'A new dependency.');
  assert.equal(approverEscalation(run('needs_human', [approver(0, 'ESCALATE', null)])), 'The approver gave no reason.');
});

test('the latest approver verdict counts', () => {
  assert.equal(approverEscalation(run('needs_human', [approver(0, 'ESCALATE', 'old'), approver(1, 'APPROVE', 'fine')])), null);
  assert.equal(approverEscalation(run('needs_human', [approver(0, 'APPROVE', 'fine'), approver(1, 'ESCALATE', 'new')])), 'new');
});

test('no escalation: an approved run whose merge failed, or a run that no longer needs a human', () => {
  assert.equal(approverEscalation(run('needs_human', [approver(0, 'APPROVE', 'fine')])), null);
  assert.equal(approverEscalation(run('needs_human', [])), null);
  assert.equal(approverEscalation(run('merged', [approver(0, 'ESCALATE', 'risky')])), null);
});

const update = (number: number, round: number) => ({ number, round, maxRounds: 2 }) as unknown as RunUpdate;
const rounds = (followUpFrom: number | null, updates: RunUpdate[]) =>
  ({ conversation: { followUpFrom }, updates }) as unknown as Run;

test('update rounds are named "update N"', () => {
  const r = rounds(null, [update(1, 2), update(2, 3)]);
  assert.equal(roundName(0, r), 'build');
  assert.equal(roundName(1, r), 'fix round 1');
  assert.equal(roundName(2, r), 'update 1');
  assert.equal(roundName(3, r), 'update 2');
  assert.equal(isFollowUp(2, r), false);
});

test('follow-up numbers skip the update rounds after the first follow-up', () => {
  // Build 0, follow-up 1 in round 1, update 1 in round 2, follow-up 2 in round 3.
  const r = rounds(1, [update(1, 2)]);
  assert.equal(roundName(1, r), 'follow-up 1');
  assert.equal(roundName(2, r), 'update 1');
  assert.equal(isFollowUp(2, r), false);
  assert.equal(roundName(3, r), 'follow-up 2');
  assert.equal(isFollowUp(3, r), true);
  // A follow-up after an update that came before any follow-up.
  const later = rounds(3, [update(1, 2)]);
  assert.equal(roundName(2, later), 'update 1');
  assert.equal(roundName(3, later), 'follow-up 1');
});

test('runs without updates are named as before', () => {
  const r = { conversation: { followUpFrom: 2 } } as unknown as Run;
  assert.equal(roundName(1, r), 'fix round 1');
  assert.equal(roundName(2, r), 'follow-up 1');
  assert.equal(roundName(0), 'build');
});

test('a sync run: spec-writer and approver skipped, nothing approved by a human, no merge into the default branch', () => {
  const st = (role: string, status: string, verdict: Verdict | null = null) =>
    ({ id: role, role, round: 0, status, verdict, summary: null, model: 'm', sessionId: null, startedAt: null, endedAt: null, findings: [] }) as unknown as Stage;
  const r = {
    id: 'r', repo: 'demo-app', issueNumber: 0, issueTitle: 'Bring release/x up to date with main', issueKind: 'task', status: 'merged',
    round: 0, maxRounds: 2, kind: 'sync', baseBranch: 'release/x', syncPushedSha: 'abcdef0123456789', prNumber: null, targetRepo: null,
    conversation: { sessionId: null, review: 'none', followUpFrom: null }, createdAt: '', endedAt: '',
    stages: [st('spec-writer', 'skipped'), st('builder', 'done'), ...['security', 'ux', 'ui-design', 'code'].map((x) => st(x, 'done', 'PASS')), st('approver', 'skipped')],
  } as unknown as Run;
  const n = buildNodes(r, new Map());
  assert.equal(n['spec-writer'].state, 'skipped');
  assert.equal(n.approver.state, 'skipped');
  assert.equal(n.human.state, 'skipped');
  assert.notEqual(n.human.verdict, 'APPROVED');
  assert.equal(n.issue.title, 'sync');
  assert.equal(n.merge.title, 'push release/x');
  assert.equal(n.merge.head, 'push');
  assert.equal(n.merge.target, 'release/x');
  assert.equal(buildNodes({ ...r, baseBranch: null }, new Map()).merge.title, 'push release branch');
  assert.equal(buildNodes({ ...r, baseBranch: null }, new Map()).merge.target, 'release branch');
  assert.equal(n.merge.verdict, 'UP TO DATE');
});

// Review runs (docs/ARCHITECTURE.md §6 "Review runs")
const reviewStage = (role: string, status: string, verdict: Verdict | null = null, summary: string | null = null) =>
  ({ id: role, role, round: 0, status, verdict, summary, model: 'm', sessionId: null, startedAt: null, endedAt: null, findings: [] }) as unknown as Stage;
const reviewRun = (status: Run['status'], reviews: Verdict[], approver: Stage | null, extra: Partial<Run> = {}) =>
  ({
    id: 'r', repo: 'demo-app', issueNumber: 0, issueTitle: 'Remember the chosen currency', issueKind: 'task', status, kind: 'review',
    round: 0, maxRounds: 0, prNumber: 124, prUrl: 'https://github.com/o/demo-app/pull/124', baseBranch: 'main', targetRepo: null,
    releaseId: null, mergePolicy: 'automatic', createdAt: '', endedAt: null, failureKind: null, checks: null,
    review: { author: 'mikkel', headRef: 'currency-cookie', headSha: 'abcdef0123456789', baseRef: 'main', linkedIssue: 65 },
    conversation: { sessionId: null, review: 'none', followUpFrom: null },
    stages: [
      reviewStage('spec-writer', 'skipped', null, 'Skipped (external pull request)'),
      reviewStage('builder', 'skipped', null, 'Skipped (external pull request)'),
      ...['security', 'ux', 'ui-design', 'code'].map((x, i) => reviewStage(x, 'done', reviews[i])),
      ...(approver ? [approver] : []),
    ],
    ...extra,
  }) as unknown as Run;

test('a review run: the pull request first, spec-writer and builder skipped for the external pull request', () => {
  const n = buildNodes(reviewRun('merged', ['PASS', 'PASS', 'PASS', 'PASS'], reviewStage('approver', 'done', 'APPROVE')), new Map());
  assert.equal(n.issue.title, 'PR #124');
  assert.equal(n.issue.sub, 'Remember the chosen currency');
  assert.equal(n.issue.note, 'by @mikkel');
  for (const role of ['spec-writer', 'builder'] as const) {
    assert.equal(n[role].state, 'skipped');
    assert.equal(n[role].stateNote, 'external pull request');
    assert.equal(stateText(n[role]), 'skipped (external pull request)');
  }
  // Nothing else says why it is in its state.
  assert.equal(stateText(n.security), 'done');
  assert.equal(n.gate.verdict, 'ALL PASS');
  assert.equal(n.approver.verdict, 'APPROVE');
  assert.equal(n.merge.title, 'merge to main');
  assert.equal(n.merge.state, 'done');
  assert.equal(n.merge.sub, 'PR #124');
  assert.equal(n.human.state, 'skipped');
  // Never named like an issue or a sync run.
  for (const v of Object.values(n)) {
    assert.ok(!`${v.title} ${v.sub ?? ''} ${v.note ?? ''}`.includes('#0'), v.id);
    assert.notEqual(v.title, 'sync');
  }
});

test('a review run whose reviewers asked for changes: gate CHANGES, approver, merge and needs-human skipped', () => {
  for (const approver of [null, reviewStage('approver', 'pending'), reviewStage('approver', 'skipped')]) {
    const n = buildNodes(reviewRun('changes_requested', ['PASS', 'PASS', 'PASS', 'CHANGES'], approver), new Map());
    assert.equal(n.gate.state, 'done');
    assert.equal(n.gate.verdict, 'CHANGES');
    assert.equal(n.gate.tone, 'changes');
    assert.equal(n.code.verdict, 'CHANGES');
    assert.equal(n.approver.state, 'skipped');
    assert.equal(n.merge.state, 'skipped');
    assert.equal(n.merge.verdict, null);
    assert.equal(n.human.state, 'skipped');
    assert.equal(n.human.sub, 'not needed');
    assert.equal(n['spec-writer'].state, 'skipped');
  }
});

test('a review run merges on GitHub under policy github, and has no conversation', () => {
  const ready = reviewRun('ready', ['PASS', 'PASS', 'PASS', 'PASS'], reviewStage('approver', 'done', 'APPROVE'), { mergePolicy: 'github' });
  assert.equal(buildNodes(ready, new Map()).merge.title, 'merge on GitHub');
  const waiting = reviewRun('needs_human', ['PASS', 'PASS', 'PASS', 'PASS'], reviewStage('approver', 'done', 'ESCALATE', 'Needs a look'));
  const n = buildNodes(waiting, new Map());
  assert.equal(n.human.state, 'running');
  assert.equal(n.human.verdict, 'WAITING');
  assert.equal(humanSelectable(waiting), false);
  assert.equal(humanSelectable({ ...waiting, kind: 'issue' } as Run), true);
});

test('an issue run never shows the external pull request text', () => {
  const r = { ...reviewRun('merged', ['PASS', 'PASS', 'PASS', 'PASS'], reviewStage('approver', 'done', 'APPROVE')), kind: 'issue', issueNumber: 5 } as Run;
  const n = buildNodes(r, new Map());
  assert.equal(n.issue.title, '#5');
  assert.equal(n['spec-writer'].stateNote, null);
  assert.equal(stateText(n.builder), 'skipped');
});

// Merge policy (ARCHITECTURE §6 "Merge policy")
const policyRun = (status: Run['status'], extra: Partial<Run>, verdict: Verdict = 'APPROVE') =>
  ({
    id: 'r', repo: 'demo', issueNumber: 1, issueTitle: 't', issueKind: 'feature', status, round: 0, maxRounds: 2, prNumber: 7,
    stages: [approver(0, verdict, 'ok')], conversation: { sessionId: null, review: 'none', followUpFrom: null }, endedAt: null,
    ...extra,
  }) as unknown as Run;

test('a ready run waits on GitHub and needs nobody in Agern', () => {
  const n = buildNodes(policyRun('ready', { mergePolicy: 'github' }), new Map());
  assert.equal(n.merge.title, 'merge on GitHub');
  assert.equal(n.merge.state, 'pending');
  assert.equal(n.merge.sub, 'PR #7 · waiting on GitHub');
  assert.equal(n.human.state, 'skipped');
  assert.notEqual(n.gate.state, 'failed');
});

test('a run merged on GitHub says so', () => {
  const n = buildNodes(policyRun('merged', { mergePolicy: 'github', mergedOnGitHub: true, mergedBy: 'carol' }), new Map());
  assert.equal(n.merge.state, 'done');
  assert.equal(n.merge.sub, 'merged on GitHub');
  assert.equal(n.human.state, 'skipped');
});

test('under owner_approves a merged run was approved by its owner, also after an approver APPROVE', () => {
  const n = buildNodes(policyRun('merged', { mergePolicy: 'owner_approves' }), new Map());
  assert.equal(n.human.state, 'done');
  assert.equal(n.human.sub, 'approved by owner');
  const auto = buildNodes(policyRun('merged', { mergePolicy: 'automatic' }), new Map());
  assert.equal(auto.human.state, 'skipped');
});

// The merge node and the checks before a merge (docs/ARCHITECTURE.md §6 "Checks before a merge").
const full = (status: Run['status'], extra: Partial<Run> = {}) =>
  ({
    status, stages: [approver(0, 'APPROVE', 'fine')], round: 0, maxRounds: 2, issueNumber: 1, issueTitle: 't', issueKind: 'task',
    createdAt: '2026-01-01T00:00:00Z', endedAt: null, prNumber: 7, baseBranch: null, targetRepo: null,
    conversation: { sessionId: null, review: 'none', followUpFrom: null }, failureKind: null, checks: null, ...extra,
  }) as unknown as Run;
const mergeNode = (r: Run) => buildNodes(r, new Map()).merge;
const checks = (overriddenBy: string | null = null) =>
  ({ state: 'failed', sha: 'abc', detail: 'Failed: build', items: [], waitingSince: null, deadline: null, overriddenBy, overriddenAt: null }) as Run['checks'];

test('the merge node runs while the run waits for checks', () => {
  const n = mergeNode(full('waiting_for_checks'));
  assert.equal(n.state, 'running');
  assert.equal(n.sub, 'waiting for checks');
});

test('the merge node fails when checks blocked the merge, not for other needs-human reasons', () => {
  const n = mergeNode(full('needs_human', { failureKind: 'checks', checks: checks() }));
  assert.equal(n.state, 'failed');
  assert.equal(n.tone, 'fail');
  assert.equal(n.sub, 'checks not passed');
  assert.equal(mergeNode(full('needs_human')).state, 'pending');
});

test('a merge despite checks is noted on the merge node', () => {
  const n = mergeNode(full('merged', { checks: checks('alice') }));
  assert.equal(n.state, 'done');
  assert.equal(n.verdict, 'MERGED');
  assert.equal(n.note, 'despite checks');
  assert.equal(mergeNode(full('merged', { checks: { ...checks()!, state: 'passed' } })).note, null);
});

// Base branch (ARCHITECTURE §6 "Base branch")
test('the merge node names the base branch; "merge to release" only for release runs', () => {
  const merge = (status: Run['status'], extra: Partial<Run>) => {
    const m = buildNodes(policyRun(status, extra), new Map()).merge;
    assert.equal(m.title, `${m.head} ${m.target}`);
    return [m.head, m.target, m.title];
  };
  assert.deepEqual(merge('building', { mergePolicy: 'automatic', baseBranch: 'dev', releaseId: null, targetRepo: null }), ['merge to', 'dev', 'merge to dev']);
  assert.deepEqual(merge('building', { mergePolicy: 'automatic', baseBranch: 'main', releaseId: null, targetRepo: null }), ['merge to', 'main', 'merge to main']);
  assert.deepEqual(merge('building', { mergePolicy: 'automatic', baseBranch: null, releaseId: null, targetRepo: null }), ['merge to', 'main', 'merge to main']);
  assert.deepEqual(merge('building', { mergePolicy: 'automatic', baseBranch: 'release/1.0', releaseId: 'rel-1', targetRepo: null }), [
    'merge to',
    'release',
    'merge to release',
  ]);
  assert.deepEqual(merge('building', { mergePolicy: 'automatic', baseBranch: 'develop', releaseId: null, targetRepo: 'demo-ws-app' }), [
    'merge to',
    'develop',
    'merge to develop',
  ]);
  // A workspace run names its branch also when it belongs to a release.
  assert.deepEqual(merge('building', { mergePolicy: 'automatic', baseBranch: 'release/0.1.2', releaseId: 'rel-1', targetRepo: 'demo-ws-app' }), [
    'merge to',
    'release/0.1.2',
    'merge to release/0.1.2',
  ]);
  assert.deepEqual(merge('ready', { mergePolicy: 'github', baseBranch: 'dev', releaseId: null, targetRepo: null }), ['merge on', 'GitHub', 'merge on GitHub']);
  // Only the merge node has a head and a target.
  const n = buildNodes(policyRun('building', { mergePolicy: 'automatic', baseBranch: 'dev' }), new Map());
  assert.equal(n.human.head, null);
  assert.equal(n.builder.target, null);
});

test('middle keeps the start and the end of a long text', () => {
  assert.equal(middle('release/0.1.2', 16), 'release/0.1.2');
  assert.equal(middle('exactly-16-chars', 16), 'exactly-16-chars');
  assert.equal(middle('release/2026.12-payments-hotfix', 16), 'release/…-hotfix');
  const long = 'feature/' + 'x'.repeat(180) + '-end';
  for (const n of [4, 5, 14, 16, 21]) {
    const out = middle(long, n);
    assert.equal(out.length, n);
    assert.equal(out.split('…').length, 2);
    assert.ok(long.startsWith(out.slice(0, out.indexOf('…'))));
    assert.ok(long.endsWith(out.slice(out.indexOf('…') + 1)));
  }
});

test('fitChars counts whole characters, at least 4', () => {
  assert.equal(fitChars(118, 7), 16);
  assert.equal(fitChars(118, 8), 14);
  assert.equal(fitChars(10, 8), 4);
});

const reviewer = (id: string, round: number, findings: Partial<Stage['findings'][number]>[], headline: string | null = 'h') =>
  ({ id, role: 'code', round, verdict: 'CHANGES', status: 'done', headline, findings: findings.map((x) => ({ severity: 'major', file: null, detail: 'd', ...x })) }) as unknown as Stage;
const runOf = (stages: Stage[]) => ({ stages, conversation: { followUpFrom: null }, updates: [] }) as unknown as Run;

test('round status: new, still open and resolved between structured verdicts', () => {
  const r0 = reviewer('a', 0, [{ problem: 'one' }, { problem: 'two' }, { problem: 'three' }]);
  const r1 = reviewer('b', 1, [{ problem: 'two again', previous: 2 }, { problem: 'fresh' }, { problem: 'bad ref', previous: 9 }]);
  const run = runOf([r0, r1]);
  assert.deepEqual(findingStatuses(run, r0), [['resolved in fix round 1'], ['still open in fix round 1'], ['resolved in fix round 1']]);
  assert.deepEqual(findingStatuses(run, r1), [['still open'], ['new'], ['new']]);
});

test('round status: none for old formats', () => {
  const old0 = reviewer('a', 0, [{}], null);
  const old1 = reviewer('b', 1, [{ previous: 1 }], null);
  assert.deepEqual(findingStatuses(runOf([old0, old1]), old0), [[]]);
  assert.deepEqual(findingStatuses(runOf([old0, old1]), old1), [[]]);
  // A structured verdict after an old one says new / still open, the old one says nothing about the next.
  const s1 = reviewer('c', 1, [{ problem: 'p', previous: 1 }]);
  assert.deepEqual(findingStatuses(runOf([old0, s1]), s1), [['still open']]);
  assert.deepEqual(findingStatuses(runOf([old0, s1]), old0), [['still open in fix round 1']]);
  // A single verdict has no status.
  assert.deepEqual(findingStatuses(runOf([s1]), s1), [[]]);
});

test('open blockers of a run', () => {
  const b = (state: string) => ({ state }) as never;
  assert.equal(openBlockers({ escalation: null }), null);
  assert.equal(openBlockers({ escalation: { headline: 'h', evidence: [], notes: [], blockers: [] } }), null);
  assert.equal(openBlockers({ escalation: { headline: 'h', evidence: [], notes: [], blockers: [b('open'), b('resolved')] } }), 1);
});
