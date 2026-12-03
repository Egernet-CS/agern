// Unit tests of the checks re-run texts, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { detailText, needsHumanChecks, rerunChecksSummary, rerunSentence, sha7 } from './checksRerun.ts';

test('one sentence per re-run reason', () => {
  assert.equal(rerunSentence({ name: 'e2e', reason: 'cancelled' }), 'e2e was cancelled; re-ran it once');
  assert.equal(rerunSentence({ name: 'e2e', reason: 'timed_out' }), 'e2e timed out; re-ran it once');
  assert.equal(rerunSentence({ name: 'e2e', reason: 'startup_failure' }), 'e2e did not start (startup failure); re-ran it once');
  assert.equal(rerunSentence({ name: 'e2e', reason: 'infrastructure', marker: 'E: Failed to fetch' }), 'e2e failed on infrastructure (E: Failed to fetch); re-ran it once');
  assert.equal(rerunSentence({ name: 'e2e', reason: 'infrastructure', marker: null }), 'e2e failed on infrastructure; re-ran it once');
  assert.equal(rerunSentence({ name: 'e2e', reason: 'something_new' }), 'e2e failed (something_new); re-ran it once');
});

test('GitHub text stays as it is', () => {
  assert.equal(rerunSentence({ name: '<b>x</b>', reason: 'cancelled' }), '<b>x</b> was cancelled; re-ran it once');
});

test('the notice of a run that needs a human for its checks', () => {
  const until = '2026-12-02T12:00:00Z';
  assert.equal(needsHumanChecks({ state: 'failed', watchUntil: until }), 'watch-failed');
  assert.equal(needsHumanChecks({ state: 'unknown', watchUntil: until }), 'watch-failed');
  assert.equal(needsHumanChecks({ state: 'pending', watchUntil: until }), 'watch-pending');
  assert.equal(needsHumanChecks({ state: 'awaiting', watchUntil: until }), 'watch-pending');
  assert.equal(needsHumanChecks({ state: 'passed', watchUntil: until }), 'watch-passed');
  assert.equal(needsHumanChecks({ state: 'none', watchUntil: until }), 'watch-passed');
  assert.equal(needsHumanChecks({ state: 'passed', watchUntil: null }), 'now-passed');
  assert.equal(needsHumanChecks({ state: 'none' }), 'now-passed');
  assert.equal(needsHumanChecks({ state: 'awaiting', watchUntil: null }), 'now-pending');
  assert.equal(needsHumanChecks({ state: 'failed' }), 'now-failed');
  assert.equal(needsHumanChecks({ state: 'unknown', watchUntil: null }), 'now-failed');
});

test('details and commits', () => {
  assert.equal(detailText('Failing: e2e.'), 'Failing: e2e');
  assert.equal(detailText('Pending: e2e'), 'Pending: e2e');
  assert.equal(sha7('0123456789abcdef'), '0123456');
});

test('the project row', () => {
  assert.equal(rerunChecksSummary({ rerunChecks: true }), 'Failed checks: re-run infrastructure failures once');
  assert.equal(rerunChecksSummary({ rerunChecks: false }), 'Failed checks: not re-run automatically');
});
