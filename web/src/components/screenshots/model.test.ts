// Unit tests of the screenshot pair helpers, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { Run, Screenshot, Stage, StageRole } from '../../api/types';
import { otherShots, pairsOf, shotCount, shotLabel, stagePairs, stageUnpaired } from './model.ts';

let n = 0;
const shot = (pair: string | null, side: 'before' | 'after' | null, extra: Partial<Screenshot> = {}): Screenshot => ({
  id: `s${++n}`, caption: `c${n}`, mediaType: 'image/png', size: 1, width: 8, height: 8, createdAt: '2026-01-01T00:00:00Z',
  pair, side, commit: null, ref: null, ...extra,
});
const stage = (role: StageRole, round: number, screenshots: Screenshot[]): Stage =>
  ({ id: `${role}-${round}-${++n}`, role, round, screenshots } as unknown as Stage);
const run = (stages: Stage[]): Run => ({ stages } as unknown as Run);

test('pairs: ordering, rounds, superseding before, a before alone, per-role scoping', () => {
  const b0 = shot('p', 'before'); const a0 = shot('p', 'after'); const q = shot('q', 'before'); const plain = shot(null, null);
  const a1 = shot('p', 'after');
  const b2 = shot('p', 'before'); const a2 = shot('p', 'after');
  const uiB = shot('p', 'before'); const uiA = shot('p', 'after');
  const r = run([
    stage('security', 0, []), stage('ux', 0, [b0, a0, q, plain]), stage('ui-design', 0, [uiB, uiA]),
    stage('ux', 1, [a1]), stage('ux', 2, [b2, a2]),
  ]);
  const pairs = pairsOf(r);
  assert.deepEqual(pairs.map((p) => `${p.role}:${p.pair}`), ['ux:p', 'ux:q', 'ui-design:p']);
  assert.deepEqual(pairs[0].rounds.map((x) => [x.round, x.before.id, x.after?.id]), [[0, b0.id, a0.id], [1, b0.id, a1.id], [2, b2.id, a2.id]]);
  assert.deepEqual(pairs[1].rounds.map((x) => [x.round, x.before.id, x.after]), [[0, q.id, null]]);
  assert.deepEqual(pairs[2].rounds.map((x) => [x.before.id, x.after?.id]), [[uiB.id, uiA.id]]);
  assert.equal(shotCount(r), 9);
});

test('stage pairs: an after with an earlier round\'s before, a before without an after, unpaired rest', () => {
  const b0 = shot('p', 'before'); const a0 = shot('p', 'after');
  const a1 = shot('p', 'after'); const lone = shot('z', 'before'); const plain = shot(null, null);
  const s0 = stage('ux', 0, [b0, a0]); const s1 = stage('ux', 1, [a1, lone, plain]);
  const r = run([s0, s1]);
  const cards = stagePairs(r, s1);
  assert.deepEqual(cards.map((c) => [c.pair, c.before.id, c.after?.id ?? null]), [['p', b0.id, a1.id], ['z', lone.id, null]]);
  assert.deepEqual(stageUnpaired(s1, cards).map((s) => s.id), [plain.id]);
  const own = stagePairs(r, s0);
  assert.deepEqual(own.map((c) => [c.before.id, c.after?.id]), [[b0.id, a0.id]]);
  assert.deepEqual(stageUnpaired(s0, own), [], 'the before inside the card is not repeated');
});

test('other screenshots come from the latest round that has unpaired ones', () => {
  const p0 = shot(null, null); const p1 = shot(null, null); const b = shot('p', 'before');
  const r = run([stage('ux', 0, [p0]), stage('ux', 1, [p1, b]), stage('ux', 2, [])]);
  assert.deepEqual(otherShots(r)?.round, 1);
  assert.deepEqual(otherShots(r)?.shots.map((x) => x.shot.id), [p1.id]);
  assert.equal(otherShots(run([stage('ux', 0, [b])])), null);
});

test('labels fall back without commit and ref', () => {
  assert.equal(shotLabel(shot('p', 'before', { ref: 'main', commit: 'abcdef0123' }), 'before'), 'Before (main @ abcdef0)');
  assert.equal(shotLabel(shot('p', 'after', { ref: 'factory/issue-1' }), 'after'), 'After (factory/issue-1)');
  assert.equal(shotLabel(shot('p', 'after'), 'after'), 'After');
  assert.equal(shotLabel(null, 'after'), 'After');
});
