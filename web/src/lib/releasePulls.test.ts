// Unit tests of the external pull request texts, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { Release, ReleasePull } from '../api/types';
import { pullChecksLabel, pullHead, showChecksDetail, unorderedOpenPulls, unorderedWarning } from './releasePulls.ts';

const pull = (o: Partial<ReleasePull>): ReleasePull => ({
  repo: 'web-shop', number: 1, title: 't', url: null, author: 'carol', headRef: 'feature/x', fork: false, headRepo: null, draft: false,
  state: 'open', checks: null, review: null, ordered: false, reviewBlocked: null, ...o,
});
const release = (pulls: ReleasePull[]) => ({ repo: 'web-shop', name: '2.0', branch: 'release/2.0', pulls }) as unknown as Release;

test('checks are named in words, with the detail only when it matters', () => {
  assert.equal(pullChecksLabel({ state: 'passed', detail: '3 checks passed' }), 'checks passed');
  assert.equal(pullChecksLabel({ state: 'none', detail: 'No checks' }), 'no checks');
  assert.equal(pullChecksLabel(null), 'checks unknown');
  assert.equal(showChecksDetail({ state: 'failed', detail: 'Failed: build' }), true);
  assert.equal(showChecksDetail({ state: 'passed', detail: '3 checks passed' }), false);
});

test('the head names the fork', () => {
  assert.equal(pullHead(pull({})), 'feature/x');
  assert.equal(pullHead(pull({ fork: true, headRepo: 'mallory/web-shop' })), 'mallory/web-shop:feature/x');
  assert.equal(pullHead(pull({ fork: true, headRepo: null })), '');
});

test('the warning lists open pull requests outside the order only', () => {
  const r = release([pull({ number: 4 }), pull({ number: 5, ordered: true }), pull({ number: 6, state: 'merged' }), pull({ number: 7, repo: 'lib' })]);
  assert.deepEqual(unorderedOpenPulls(r).map((p) => p.number), [4, 7]);
  assert.equal(
    unorderedWarning(r),
    '2 open pull requests against release/2.0 are not in the release order and will not be reviewed by this release: #4, lib#7.',
  );
  assert.equal(unorderedWarning(release([pull({ number: 4 })]))?.startsWith('1 open pull request against release/2.0 is not'), true);
  assert.equal(unorderedWarning(release([])), null);
});
