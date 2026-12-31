import assert from 'node:assert/strict';
import { test } from 'node:test';
import { workflowChangeText } from './workflowReview.ts';

test('says why a workflow file is listed, also when the branch did not change it', () => {
  assert.equal(workflowChangeText('changed', 'main'), 'changed by the branch');
  assert.equal(workflowChangeText('deleted', 'main'), 'deleted by the branch');
  assert.equal(workflowChangeText('outdated', 'dev'), 'not changed by the branch, but not the current version of dev');
  assert.equal(workflowChangeText('same', 'main'), 'changed by the branch, but to what main has now: no difference');
});
