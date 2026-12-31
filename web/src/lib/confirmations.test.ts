import assert from 'node:assert/strict';
import { test } from 'node:test';
import type { Confirmation } from '../api/types';
import { confirmable, confirmationSource, confirmationsBanner, headReviewLine, protectedLine } from './confirmations.ts';

const c = (status: Confirmation['status']) => ({ status }) as Confirmation;

test('the banner counts only what waits', () => {
  assert.equal(confirmationsBanner(undefined), null);
  assert.equal(confirmationsBanner([c('done'), c('lapsed')]), null);
  assert.equal(confirmationsBanner([c('pending'), c('expired')]), '1 request from an agent waits for you');
  assert.equal(confirmationsBanner([c('pending'), c('pending')]), '2 requests from agents wait for you');
});

test('protected files and unreadable lists both need a person', () => {
  assert.equal(protectedLine({ protectedCount: 0 }), null);
  assert.match(protectedLine({ protectedCount: 1 })!, /^It changes 1 protected file\. /);
  assert.match(protectedLine({ protectedError: 'Could not read.' })!, /^Could not read\. It may change protected files/);
});

test('what a release owner should look at', () => {
  assert.equal(headReviewLine(null), null);
  assert.equal(headReviewLine({ foreignCommits: 0, protectedCount: 0 }), null);
  assert.equal(headReviewLine({ foreignCommits: 2, protectedCount: 1 }), '2 commits on the release branch did not come from Agern’s runs. It changes 1 protected file.');
});

test('who asked', () => {
  assert.equal(confirmationSource({ source: 'token', tokenName: 'laptop' }), 'Asked for with your MCP token “laptop”');
  assert.equal(confirmationSource({ source: 'chat' }), 'Asked for by the agent in your chat');
});

test('a push is confirmed only with its whole difference on the page', () => {
  const file = { path: 'CLAUDE.md', change: 'changed' as const, diff: '+a' };
  assert.equal(confirmable({}, undefined), 'yes');
  assert.equal(confirmable({ diffKey: 'k', showable: true }, undefined), 'wait');
  assert.equal(confirmable({ diffKey: 'k', showable: true }, { key: 'other', base: 'main', files: [file] }), 'wait');
  assert.equal(confirmable({ diffKey: 'k', showable: true }, { key: 'k', base: 'main', files: [file] }), 'yes');
  assert.equal(confirmable({ diffKey: 'k', showable: false }, undefined), 'never');
  assert.equal(confirmable({ diffKey: 'k' }, { key: 'k', base: 'main', files: [file, { path: 'x', change: 'changed', notShown: 'it is binary' }] }), 'never');
});
