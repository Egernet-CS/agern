// Unit tests of the verdict helpers, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { BlockerCheck, Finding, RunEscalation } from '../../api/types';
import { blockerQuote, checkSummary, diffLink, failingIndex, locationText, needsClamp, openCount, openLine, severityCounts, sortFindings } from './model.ts';

const f = (severity: string, extra: Partial<Finding> = {}): Finding => ({ severity, file: null, detail: severity, ...extra });
const anchor = `diff-${'a'.repeat(64)}`;

test('findings sort by severity and keep their order within one', () => {
  const list = [f('nit'), f('major', { detail: 'm1' }), f('other'), f('blocker'), f('major', { detail: 'm2' }), f('minor')];
  assert.deepEqual(sortFindings(list).map((x) => x.finding.detail), ['blocker', 'm1', 'm2', 'minor', 'nit', 'other']);
  assert.deepEqual(sortFindings(list).map((x) => x.index), [3, 1, 4, 5, 0, 2]);
});

test('counts by severity', () => {
  assert.equal(severityCounts([f('minor'), f('major'), f('minor')]), '1 major · 2 minor');
  assert.equal(severityCounts([]), 'no findings');
});

test('location and the diff link in all forms', () => {
  assert.equal(locationText(f('minor')), null);
  assert.equal(locationText(f('minor', { file: 'a.kt' })), 'a.kt');
  assert.equal(locationText(f('minor', { file: 'a.kt', line: 3 })), 'a.kt:3');
  assert.equal(locationText(f('minor', { file: 'a.kt', line: 120, endLine: 134 })), 'a.kt:120–134');
  const pr = 'https://github.com/o/r/pull/7';
  assert.equal(diffLink(pr, f('minor', { file: 'a', diffAnchor: anchor, line: 120, endLine: 134 })), `${pr}/files#${anchor}R120-R134`);
  assert.equal(diffLink(pr, f('minor', { file: 'a', diffAnchor: anchor, line: 5 })), `${pr}/files#${anchor}R5`);
  assert.equal(diffLink(pr, f('minor', { file: 'a', diffAnchor: anchor })), `${pr}/files#${anchor}`);
  assert.equal(diffLink(null, f('minor', { file: 'a', diffAnchor: anchor, line: 5 })), null);
  assert.equal(diffLink(pr, f('minor', { file: 'a' })), null);
  // Only a server-made hex anchor goes into the link.
  assert.equal(diffLink(pr, f('minor', { file: 'a', diffAnchor: 'diff-"><script>' })), null);
});

test('the quote for "Ask the agent"', () => {
  assert.equal(
    blockerQuote(2, { title: 'Tests did not run', why: 'initdb\nfails', resolve: 'Run them' }),
    '> **Blocker 2: Tests did not run**\n> initdb fails\n> To resolve: Run them\n\n',
  );
  assert.equal(blockerQuote(1, { title: 'T', why: null, resolve: null }), '> **Blocker 1: T**\n\n');
});

test('open blockers and the line', () => {
  const b = (state: 'open' | 'resolved' | 'confirmed') =>
    ({ title: 't', why: null, resolve: null, commands: [], decision: false, state, note: null, by: null, at: null, check: null });
  const e: RunEscalation = { headline: 'h', evidence: [], notes: [], blockers: [b('open'), b('resolved'), b('confirmed')] };
  assert.equal(openCount(e), 1);
  assert.equal(openCount(null), 0);
  assert.equal(openLine(e), '1 of 3 blockers open');
  assert.equal(openLine({ ...e, blockers: [b('resolved'), b('confirmed')] }), 'All 2 blockers resolved');
});

test('check lines and the failing command', () => {
  const c = (state: BlockerCheck['state'], exits: (number | null)[] = [], message: string | null = null): BlockerCheck => ({
    state, by: 'alice', startedAt: 't', endedAt: null, message,
    results: exits.map((exitCode) => ({ command: 'x', exitCode, timedOut: false, durationMs: 1, output: '', truncated: false })),
  });
  assert.equal(checkSummary(c('passed')), 'Passed');
  assert.equal(checkSummary(c('error', [], 'no sandbox')), 'Could not run: no sandbox');
  assert.equal(failingIndex(c('failed', [0, 3])), 1);
  assert.equal(failingIndex(c('passed', [0, 0])), -1);
  assert.equal(needsClamp('x'.repeat(601)), true);
  assert.equal(needsClamp(null), false);
});
