// Unit tests of the GitHub token help data, coverage and error links, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { FEATURES, featureCoverage, tokenHelpAnchor, tokenHelpMarkdown, type TokenFeature } from './githubTokenHelp.ts';

const feature = (id: string): TokenFeature => {
  const f = FEATURES.find((x) => x.id === id);
  assert.ok(f, id);
  return f;
};
const state = (id: string, scopes: string[] | null) => featureCoverage(feature(id), scopes).state;

test('unknown scopes (fine-grained, unknown kind, no token) give no verdict', () => {
  assert.deepEqual(featureCoverage(feature('runs'), null), { state: 'unknown', missing: [], missingRecommended: [] });
});

test('repo and read:org cover runs, checks and new projects', () => {
  for (const id of ['projects', 'chat', 'runs', 'review-runs', 'checks', 'rerun-checks', 'releases', 'new-project']) {
    assert.deepEqual(featureCoverage(feature(id), ['read:org', 'repo']), { state: 'covered', missing: [], missingRecommended: [] }, id);
  }
});

test('a missing recommended scope still covers the feature', () => {
  const f = { ...feature('projects'), classic: { required: ['repo'], recommended: ['read:org'] } };
  assert.deepEqual(featureCoverage(f, ['repo']), { state: 'covered', missing: [], missingRecommended: ['read:org'] });
  assert.deepEqual(featureCoverage(f, ['admin:org', 'repo']).missingRecommended, []);
  assert.deepEqual(featureCoverage(f, ['repo', 'write:org']).missingRecommended, []);
  assert.deepEqual(featureCoverage(feature('projects'), ['repo']).missingRecommended, []);
});

test('public_repo alone works for public repositories only', () => {
  assert.equal(state('runs', ['public_repo']), 'public_only');
  assert.equal(state('new-project', ['public_repo']), 'public_only');
  assert.equal(state('projects', ['public_repo']), 'public_only');
  assert.deepEqual(featureCoverage(feature('workflows'), ['public_repo']), { state: 'missing', missing: ['repo', 'workflow'], missingRecommended: [] });
});

test('a classic token without scopes covers nothing but still lists public repositories', () => {
  assert.deepEqual(featureCoverage(feature('runs'), []), { state: 'missing', missing: ['repo'], missingRecommended: [] });
  assert.equal(state('projects', []), 'public_only');
  assert.equal(state('projects', ['read:org']), 'public_only');
});

test('workflow is implied by nothing', () => {
  assert.deepEqual(featureCoverage(feature('workflows'), ['repo']), { state: 'missing', missing: ['workflow'], missingRecommended: [] });
  assert.deepEqual(featureCoverage(feature('workflows'), ['admin:org', 'repo']).missing, ['workflow']);
  assert.equal(state('workflows', ['repo', 'workflow']), 'covered');
});

test('error codes and the server texts link to their section', () => {
  assert.equal(tokenHelpAnchor({ code: 'github_scope_missing' }), 'new-project');
  assert.equal(tokenHelpAnchor({ code: 'repo_create_forbidden', message: 'GitHub did not let you create a repository in acme.' }), 'new-project');
  // As written by pipeline/Orchestrator.kt (needs human, run checks) and ReleaseMerger.kt (release notice).
  const runChecks =
    'Could not read the checks of pull request #12: HTTP 403 Resource not accessible by personal access token. The run owner\'s GitHub token needs read ' +
    'access to commit statuses and Actions (fine-grained token: the repository permissions "Commit statuses" and "Actions", read-only; classic token: the `repo` scope).';
  const releaseNotice = 'Could not read the checks: HTTP 403 Resource not accessible. It is not released automatically until they can be read.';
  const rerun = 'Checks failed on `abc1234` of pull request #12 (build: failure). Agern could not re-run them (HTTP 403 Resource not accessible). ';
  assert.equal(tokenHelpAnchor({ message: runChecks }), 'checks');
  assert.equal(tokenHelpAnchor({ message: releaseNotice }), 'checks');
  assert.equal(tokenHelpAnchor({ message: rerun }), 'rerun-checks');
  assert.equal(tokenHelpAnchor({ message: `${releaseNotice} ${rerun}` }), 'rerun-checks');
});

test('other errors link nowhere', () => {
  assert.equal(tokenHelpAnchor({}), null);
  assert.equal(tokenHelpAnchor({ code: 'repo_name_taken', message: "A repository called 'x' already exists in acme." }), null);
  assert.equal(tokenHelpAnchor({ code: null, message: 'Checks failed on pull request #3.' }), null);
});

test('every feature is complete and the ids are unique', () => {
  const ids = FEATURES.map((f) => f.id);
  assert.equal(new Set(ids).size, ids.length);
  for (const id of ['projects', 'chat', 'runs', 'review-runs', 'workflows', 'checks', 'rerun-checks', 'releases', 'new-project']) assert.ok(ids.includes(id), id);
  for (const f of FEATURES) {
    assert.ok(f.title.trim() && f.what.trim() && f.ifMissing.trim(), f.id);
    assert.ok(f.classic.required.length, f.id);
    assert.ok(f.fineGrained.repository.length + f.fineGrained.organization.length, f.id);
  }
});

test('docs/GITHUB-TOKEN.md is generated from this module', () => {
  const doc = readFileSync(new URL('../../../docs/GITHUB-TOKEN.md', import.meta.url), 'utf8');
  assert.equal(doc, tokenHelpMarkdown(), 'docs/GITHUB-TOKEN.md is out of date: run `npm run docs:github-token` in web/');
});
