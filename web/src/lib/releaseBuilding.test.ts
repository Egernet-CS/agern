// Unit tests of the texts for releases building at the same time, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { buildingFeedKey, buildingReleasesSummary, HELD_NOTE, overlapFiles, overlapTitle, OVERLAP_HINT, slotsLine } from './releaseBuilding.ts';

test('the settings row names the limit', () => {
  assert.equal(buildingReleasesSummary({ maxBuildingReleases: 1 }), 'Releases building at once: 1');
  assert.equal(buildingReleasesSummary({ maxBuildingReleases: 3 }), 'Releases building at once: 3');
});

test('the slots line agrees with the limit', () => {
  assert.equal(slotsLine({ inProgress: 1, limit: 1 }), '(1 of 1 building slot in use)');
  assert.equal(slotsLine({ inProgress: 2, limit: 3 }), '(2 of 3 building slots in use)');
  assert.equal(slotsLine({ inProgress: 0, limit: 2 }), '(0 of 2 building slots in use)');
});

test('the overlap warning lists at most five files and counts the rest', () => {
  assert.equal(overlapTitle('1.4'), 'Release "1.4" names the same files');
  assert.deepEqual(overlapFiles(['a/b.kt']), { lead: '1 file: ', shown: ['a/b.kt'], more: null });
  const five = ['a/1.ts', 'a/2.ts', 'a/3.ts', 'a/4.ts', 'a/5.ts'];
  assert.deepEqual(overlapFiles(five), { lead: '5 files: ', shown: five, more: null });
  const seven = [...five, 'a/6.ts', 'a/7.ts'];
  assert.deepEqual(overlapFiles(seven), { lead: '7 files: ', shown: five, more: 'and 2 more' });
  assert.match(OVERLAP_HINT, /merged second/);
  assert.match(HELD_NOTE, /uses no building slot/);
});

test('the feed key follows building and paused releases only', () => {
  const r = (id: string, status: string, updatedAt = 't1', reason: string | null = null) =>
    ({ id, status, updatedAt, pause: reason ? { reason, note: null, resumeAt: null } : null }) as Parameters<typeof buildingFeedKey>[0][number];
  const base = buildingFeedKey([r('a', 'building'), r('b', 'planning'), r('c', 'ready')]);
  assert.equal(base, 'a:building::t1');
  // A planned or ready release changing does not count.
  assert.equal(buildingFeedKey([r('a', 'building'), r('b', 'planning', 't2'), r('c', 'ready', 't3')]), base);
  // Its status, pause or updatedAt does; so does another release starting; order does not matter.
  assert.notEqual(buildingFeedKey([r('a', 'paused', 't1', 'manual')]), base);
  assert.notEqual(buildingFeedKey([r('a', 'building', 't2')]), base);
  assert.equal(buildingFeedKey([r('b', 'building'), r('a', 'building')]), buildingFeedKey([r('a', 'building'), r('b', 'building')]));
  assert.notEqual(buildingFeedKey([r('a', 'building'), r('b', 'building')]), base);
});
