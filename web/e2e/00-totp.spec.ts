// Pure checks of the TOTP helpers in support.ts: no page, no server, no state file.
import { expect, test } from 'playwright/test';
import { nextStep, totpAt } from './support';

const cur = 1_000_000;

test('nextStep issues the current step for a new user, never the previous one', () => {
  expect(nextStep(-1, cur)).toBe(cur);
});

test('nextStep issues the current step when the last one is in the past', () => {
  expect(nextStep(cur - 100, cur)).toBe(cur);
  expect(nextStep(cur - 1, cur)).toBe(cur);
});

test('nextStep issues the next step when the current one is used up', () => {
  expect(nextStep(cur, cur)).toBe(cur + 1);
});

test('nextStep waits when the current and the next step are used up', () => {
  expect(nextStep(cur + 1, cur)).toBeNull();
  expect(nextStep(cur + 5, cur)).toBeNull();
});

test('every step nextStep issues survives one boundary and is never a replay', () => {
  for (let last = cur - 5; last <= cur + 5; last++) {
    const s = nextStep(last, cur);
    if (s === null) continue;
    // Accepted by a server in step cur (cur-1..cur+1) and still after one boundary, in cur+1 (cur..cur+2).
    expect(s).toBeGreaterThanOrEqual(cur);
    expect(s).toBeLessThanOrEqual(cur + 1);
    expect(s).toBeGreaterThan(last);
  }
});

test('totpAt matches the RFC 6238 SHA-1 test vector', () => {
  // ASCII "12345678901234567890", T = 59 s → step 1.
  expect(totpAt('GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ', 1)).toBe('287082');
});
