// Unit tests of how runs are named, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { isReviewRun, runLabel, runRef } from './types.ts';

test('an issue run is named by its issue', () => {
  assert.equal(runRef({ kind: 'issue', issueNumber: 42 }), '#42');
  assert.equal(runRef({ issueNumber: 42 }), '#42');
  assert.equal(runLabel({ kind: 'issue', issueNumber: 42, issueTitle: 'Saved carts' }), '#42 Saved carts');
});

test('a sync run is named sync, never #0', () => {
  assert.equal(runRef({ kind: 'sync', issueNumber: 0 }), 'sync');
  assert.equal(runLabel({ kind: 'sync', issueNumber: 0, issueTitle: 'Bring release/1.2 up to date with main' }), 'Bring release/1.2 up to date with main');
});

test('a review run is named by its pull request, never #0 or sync', () => {
  const r = { kind: 'review' as const, issueNumber: 0, prNumber: 124, issueTitle: 'Remember the chosen currency' };
  assert.equal(runRef(r), 'PR #124');
  assert.equal(runLabel(r), 'Review of PR #124 Remember the chosen currency');
  assert.equal(isReviewRun(r), true);
  assert.equal(isReviewRun({ kind: 'issue' }), false);
  // Without its number (never sent by the server) it still reads as a pull request.
  assert.equal(runRef({ ...r, prNumber: null }), 'PR');
});

test('a review run label keeps the title as it is (plain text, not markup)', () => {
  const title = '<img src=x onerror=alert(1)> **bold** `code`';
  assert.equal(runLabel({ kind: 'review', issueNumber: 0, prNumber: 7, issueTitle: title }), `Review of PR #7 ${title}`);
});
