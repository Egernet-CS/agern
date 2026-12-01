// Unit tests of the release tag texts and pattern validation, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { plannedTag, releaseTagSummary, shortSha, validTagPattern } from './releaseTag.ts';

test('the project row names the pattern and the GitHub release mode, or nothing when off', () => {
  assert.deepEqual(releaseTagSummary({ releaseTag: true, releaseTagPattern: 'v{name}', githubRelease: 'off' }), { pattern: 'v{name}', githubRelease: 'off' });
  assert.equal(releaseTagSummary({ releaseTag: true, releaseTagPattern: 'r/{name}', githubRelease: 'agern' })?.githubRelease, 'created by Agern');
  assert.equal(releaseTagSummary({ releaseTag: true, releaseTagPattern: 'v{name}', githubRelease: 'workflow' })?.githubRelease, 'left to the repository’s workflow');
  assert.equal(releaseTagSummary({ releaseTag: false, releaseTagPattern: 'v{name}', githubRelease: 'off' }), null);
});

test('the planned tag replaces {name}', () => {
  assert.equal(plannedTag({ releaseTag: true, releaseTagPattern: 'release/{name}' }, '1.2'), 'release/1.2');
  assert.equal(plannedTag({ releaseTag: false, releaseTagPattern: 'v{name}' }, '1.2'), null);
});

test('patterns are validated like the server does', () => {
  assert.deepEqual(validTagPattern('  '), { pattern: 'v{name}' });
  assert.deepEqual(validTagPattern(' release/{name} '), { pattern: 'release/{name}' });
  for (const bad of ['v', '{name}{name}', 'v {name}', '-{name}', '/{name}', '.{name}', '{name}/', '{name}.lock', 'a..{name}', 'a//{name}', 'a/.b/{name}', 'a.lock/{name}', 'x'.repeat(95) + '{name}']) {
    assert.ok('error' in validTagPattern(bad), bad);
  }
});

test('short commits', () => {
  assert.equal(shortSha('0123456789abcdef'), '0123456789ab');
  assert.equal(shortSha(null), 'unknown');
});
