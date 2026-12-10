// Unit tests of the breadcrumb trails, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { collapsedCount, projectCrumbs, projectPageCrumbs, releaseCrumbs, runCrumbs, runPendingCrumbs } from './breadcrumbs.ts';

const RUN = { id: '25d6d943-e1bd-456c-ab4d-2e90da67a542', issueNumber: 155, kind: 'issue' as const };

test('a run in a release has the releases list and the release as parents', () => {
  assert.deepEqual(runCrumbs('agern', { ...RUN, releaseId: 'rel-1' }, '0.1.1'), [
    { label: 'projects', to: '/' },
    { label: 'agern', to: '/p/agern' },
    { label: 'releases', to: '/p/agern#releases' },
    { label: '0.1.1', to: '/p/agern/releases/rel-1' },
    { label: '#155 run 25d6d943' },
  ]);
});

test('the release crumb links to the release before its name is known', () => {
  const crumbs = runCrumbs('agern', { ...RUN, releaseId: 'rel-1' });
  assert.deepEqual(crumbs[3], { label: 'release', to: '/p/agern/releases/rel-1' });
  assert.deepEqual(runCrumbs('agern', { ...RUN, releaseId: 'rel-1' }, '')[3], { label: 'release', to: '/p/agern/releases/rel-1' });
});

test('a single run has only the project as parent', () => {
  assert.deepEqual(runCrumbs('agern', { ...RUN, releaseId: null }), [
    { label: 'projects', to: '/' },
    { label: 'agern', to: '/p/agern' },
    { label: '#155 run 25d6d943' },
  ]);
});

test('a sync run is named sync and sits under its release', () => {
  const crumbs = runCrumbs('agern', { id: 'abcdef0123', issueNumber: 0, kind: 'sync', releaseId: 'rel-2' }, '0.2.0');
  assert.equal(crumbs.length, 5);
  assert.deepEqual(crumbs[4], { label: 'sync run abcdef01' });
  assert.equal(crumbs[3].to, '/p/agern/releases/rel-2');
});

test('a review run is named by its pull request, never #0 or sync', () => {
  const crumbs = runCrumbs('agern', { id: 'fedcba9876', issueNumber: 0, kind: 'review', prNumber: 214, releaseId: null });
  assert.deepEqual(crumbs, [
    { label: 'projects', to: '/' },
    { label: 'agern', to: '/p/agern' },
    { label: 'PR #214 run fedcba98' },
  ]);
});

test('a run that is still loading shows the id from the URL', () => {
  assert.deepEqual(runPendingCrumbs('agern', '25d6d943-e1bd'), [...projectCrumbs('agern'), { label: 'run 25d6d943' }]);
});

test('release and project sub-page trails', () => {
  assert.deepEqual(releaseCrumbs('agern', '0.1.1'), [
    { label: 'projects', to: '/' },
    { label: 'agern', to: '/p/agern' },
    { label: 'releases', to: '/p/agern#releases' },
    { label: '0.1.1' },
  ]);
  assert.deepEqual(releaseCrumbs('agern').at(-1), { label: 'release' });
  assert.deepEqual(projectPageCrumbs('agern', 'sandbox VM'), [
    { label: 'projects', to: '/' },
    { label: 'agern', to: '/p/agern' },
    { label: 'sandbox VM' },
  ]);
});

test('only trails with three or more links collapse, keeping the immediate parent', () => {
  assert.equal(collapsedCount(projectCrumbs('agern').slice(0, 1)), 0);
  assert.equal(collapsedCount(projectPageCrumbs('agern', 'files')), 0);
  assert.equal(collapsedCount(runCrumbs('agern', { ...RUN, releaseId: null })), 0);
  assert.equal(collapsedCount(runCrumbs('agern', { ...RUN, releaseId: 'rel-1' }, '0.1.1')), 3);
  assert.equal(collapsedCount(releaseCrumbs('agern', '0.1.1')), 2);
});
