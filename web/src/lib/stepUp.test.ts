import assert from 'node:assert/strict';
import { test } from 'node:test';
import { ApiError } from '../api/api.ts';
import { guarded, onSignedOut, onStepUp } from './stepUp.ts';

const needed = () => Promise.reject(new ApiError(403, 'step_up_required', 'Confirm with your second factor first'));

test('a request that needs a step-up is repeated after it, and two at once ask once', async () => {
  let fresh = false;
  let asked = 0;
  onStepUp(async () => {
    asked++;
    await new Promise((r) => setTimeout(r, 5));
    fresh = true;
    return true;
  });
  const api = guarded({ save: (v: number) => (fresh ? Promise.resolve(v) : needed()) });
  assert.deepEqual(await Promise.all([api.save(1), api.save(2)]), [1, 2]);
  assert.equal(asked, 1);
});

test('a cancelled step-up leaves the request undone', async () => {
  let calls = 0;
  onStepUp(() => Promise.resolve(false));
  const api = guarded({ save: () => (calls++, needed()) });
  await assert.rejects(api.save(), /Not done/);
  assert.equal(calls, 1);
});

test('other errors pass, and a 401 reports the ended session except while signing in', async () => {
  let out = 0;
  onSignedOut(() => out++);
  const gone = () => Promise.reject(new ApiError(401, 'unauthorized', 'Not logged in'));
  const api = guarded({ projects: gone, login: gone, broken: () => Promise.reject(new ApiError(500, 'internal_error', 'x')), sync: () => 3 });
  await assert.rejects(api.projects());
  await assert.rejects(api.login());
  await assert.rejects(api.broken(), /x/);
  assert.equal(api.sync(), 3);
  assert.equal(out, 1);
});
