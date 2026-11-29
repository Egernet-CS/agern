// Unit tests of the new-repository name check, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { repoNameError } from './repoName.ts';

test('valid names pass', () => {
  for (const n of ['a', 'my-app', 'My_App.2', '.github', 'x'.repeat(100), 'git']) assert.equal(repoNameError(n, []), null, n);
});

test('an empty name has no message', () => {
  assert.equal(repoNameError('', ['x']), null);
});

test('each invalid class has its message', () => {
  assert.equal(repoNameError('a b', []), "Use letters, digits, '-', '_' and '.' only.");
  assert.equal(repoNameError('a/b', []), "Use letters, digits, '-', '_' and '.' only.");
  assert.equal(repoNameError('æble', []), "Use letters, digits, '-', '_' and '.' only.");
  assert.equal(repoNameError('x'.repeat(101), []), 'The name must be at most 100 characters.');
  assert.equal(repoNameError('.', []), "'.' and '..' are not valid names.");
  assert.equal(repoNameError('..', []), "'.' and '..' are not valid names.");
  assert.equal(repoNameError('x.git', []), 'The name must not end in .git.');
  assert.equal(repoNameError('X.GIT', []), 'The name must not end in .git.');
});

test('a taken name is refused case-insensitively', () => {
  const taken = new Set(['web-shop', 'Infra']);
  assert.equal(repoNameError('Web-Shop', taken, 'acme'), 'Web-Shop already exists in acme.');
  assert.equal(repoNameError('infra', taken, 'acme'), 'infra already exists in acme.');
  assert.equal(repoNameError('web-shop-2', taken, 'acme'), null);
});
