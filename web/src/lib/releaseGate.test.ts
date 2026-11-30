// Unit tests of the release gate's status line, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { ReleaseGate } from '../api/types';
import { checkStateWords, gateStatusLine, pendingNames } from './releaseGate.ts';

const gate = (state: ReleaseGate['state'], extra: Partial<ReleaseGate> = {}): ReleaseGate => ({
  state, byRules: false, passed: 7, total: 11, reason: null, ...extra,
});
const single = { checksState: 'pending' as const, clean: true, target: 'main', pulls: 1 };

test('green only when the gate is clear and the pull request merges cleanly', () => {
  assert.deepEqual(gateStatusLine(gate('clear'), null, { ...single, checksState: 'passed' }), {
    text: 'Ready to release. Merges cleanly into main.', tone: 'ready',
  });
  assert.equal(gateStatusLine(gate('clear'), null, { ...single, checksState: 'passed', clean: false }), null);
  assert.equal(gateStatusLine(null, null, single), null);
  assert.deepEqual(gateStatusLine(gate('clear'), null, { ...single, checksState: 'passed', pulls: 3 }), {
    text: 'Ready to release. All 3 pull requests merge cleanly.', tone: 'ready',
  });
});

test('pending checks wait, never green, also when the pull request merges cleanly', () => {
  assert.deepEqual(gateStatusLine(gate('waiting', { byRules: true }), null, single), { text: 'Waiting for checks (7 of 11 passed).', tone: 'waiting' });
  assert.deepEqual(gateStatusLine(gate('waiting', { passed: 0, total: 0 }), null, { ...single, checksState: 'awaiting' }), {
    text: 'Waiting for checks to appear.', tone: 'waiting',
  });
});

test('a pending approval says who approved and what it waits for', () => {
  const approval = { by: { username: 'alice', displayName: 'Alice Andersen' }, at: '2026-11-29T10:00:00Z' };
  assert.deepEqual(gateStatusLine(gate('waiting'), approval, single), {
    text: 'Approved by Alice Andersen, waiting for checks (7 of 11 passed). Agern releases it when they pass.', tone: 'waiting',
  });
});

test('a blocked gate shows its blocker, before an approval', () => {
  const reason = 'Required checks failed on pull request #144: Server (failure). (required by the repository\'s rules on `main`)';
  const approval = { by: { username: 'alice', displayName: 'Alice' }, at: '2026-11-29T10:00:00Z' };
  assert.deepEqual(gateStatusLine(gate('blocked', { byRules: true, reason }), approval, single), { text: reason, tone: 'blocked' });
});

test('check items in words, and the names of the pending ones', () => {
  assert.equal(checkStateWords({ state: 'failed', conclusion: 'timed_out' }), 'failed (timed_out)');
  assert.equal(checkStateWords({ state: 'pending', conclusion: null, expected: true }), 'not reported yet');
  assert.equal(checkStateWords({ state: 'pending', conclusion: null }), 'pending');
  const item = (name: string, state: 'failed' | 'pending') => ({ name, state, conclusion: null, url: null });
  assert.equal(
    pendingNames([
      { state: 'pending', detail: null, sha: null, items: [item('e2e', 'pending'), item('lint', 'failed')] },
      { state: 'pending', detail: null, sha: null, items: [item('e2e', 'pending'), item('Server', 'pending')] },
      null,
    ]),
    'e2e, Server',
  );
});
