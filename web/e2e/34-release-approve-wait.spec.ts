import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, registerCredentials } from './support';

// Approved, waiting for checks (docs/ARCHITECTURE.md §6 "Releasing", "Approved, waiting for checks"): with GitHub's
// rules on main requiring a check, a release whose check has not reported is not "ready" in green; approving it records
// the approval, and Agern releases it once the check passes, without another approval. A required check that fails
// withdraws the approval, and no approval can go over it. The fake GitHub reads the rules of main from
// <dataDir>/fake-github-checks/demo-app/main.json and the checks of a head from <branch>.json next to it.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const pill = (page: Page) => page.locator('.rh-title .pill');
const BUILD = { timeout: 90_000 };
const REQUIRED = 'ci/required';

function checksFile(branch: string) {
  const dir = process.env.E2E_DATA_DIR;
  if (!dir) throw new Error('E2E_DATA_DIR is not set (run through npm run e2e)');
  return join(dir, 'fake-github-checks', 'demo-app', `${branch}.json`);
}

function write(branch: string, content: unknown) {
  const file = checksFile(branch);
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, JSON.stringify(content));
}

const setChecks = (branch: string, statuses: Record<string, string>) => write(branch, { statuses });

test.beforeAll(() => {
  // GitHub's rules on main: one required status check.
  write('main', { rules: { requiredChecks: [REQUIRED], requiredApprovals: 0 } });
});

test.afterAll(() => {
  // Later specs merge into main: without the rules again.
  rmSync(checksFile('main'), { force: true });
});

async function newIssue(page: Page, title: string): Promise<number> {
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title, body: 'Built for a release.', kind: 'task' } });
  expect(r.status()).toBe(201);
  return (await r.json()).number as number;
}

async function startRelease(page: Page, name: string): Promise<string> {
  const created = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name } });
  expect(created.status()).toBe(201);
  const id = (await created.json()).id as string;
  const n = await newIssue(page, `Waits for required checks ${name}`);
  expect((await page.request.post(`${BASE()}/api/projects/demo-app/releases/assign`, { headers: mutate, data: { issueNumbers: [n], releaseId: id } })).status()).toBe(200);
  const started = await page.request.post(`${BASE()}/api/releases/${id}/start`, { headers: mutate });
  expect(started.status(), await started.text()).toBe(200);
  return id;
}

async function openRelease(page: Page, id: string, name: string) {
  await page.goto(`${BASE()}/p/demo-app/releases/${id}`);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
  await expect(page.locator('.live-count')).toHaveAttribute('title', /feed live/);
}

/** The owner's "Check again", waiting for its own answer (it also merges an approved release once green). */
async function checkAgain(page: Page, id: string) {
  const answered = page.waitForResponse((r) => new URL(r.url()).pathname === `/api/releases/${id}/check` && r.request().method() === 'POST');
  await page.getByRole('region', { name: 'Release pull request' }).getByRole('button', { name: 'Check again' }).click();
  expect((await answered).status()).toBe(200);
}

test('a required check that has not reported: approved, waiting, then released by Agern once it passes', async ({ page }) => {
  test.setTimeout(180_000);
  await login(page, 'alice');
  await registerCredentials(page, 'alice');
  const name = `wait-${tag}`;
  // The head has no checks at all: the required one has not reported yet.
  setChecks(`release/${name}`, {});
  const id = await startRelease(page, name);

  await openRelease(page, id, name);
  await expect(pill(page)).toHaveText('ready to release', BUILD);
  const section = page.getByRole('region', { name: 'Release pull request' });
  const status = section.locator('#release-ready-status');
  await expect(status).toHaveText('Waiting for checks (0 of 1 passed).');
  await expect(status).toHaveClass(/release-status--waiting/);
  await expect(status).not.toHaveClass(/release-status--ready/);
  const list = section.locator('.checks-list');
  await expect(list).toContainText(`${REQUIRED} — not reported yet`);
  await expect(list).toContainText('required');
  await expect(list).toContainText("by the repository's rules on main");

  // Approve: the dialog says Agern waits; the rules forbid releasing now.
  await section.getByRole('button', { name: 'Approve and release' }).click();
  const confirm = page.getByRole('dialog', { name: `Release ${name}?` });
  await expect(confirm).toContainText(`Some checks have not finished yet (0 of 1 passed): ${REQUIRED}.`);
  await expect(confirm).toContainText("They are required by the repository's rules on main, so it cannot be merged before they pass.");
  await expect(confirm.getByRole('button', { name: 'Release now without waiting' })).toHaveCount(0);
  await confirm.getByRole('button', { name: 'Approve', exact: true }).click();
  await expect(confirm).toBeHidden();
  await expect(status).toHaveText(/^Approved by .+, waiting for checks \(0 of 1 passed\)\. Agern releases it when they pass\.$/);
  await expect(section.getByRole('button', { name: 'Withdraw approval' })).toBeVisible();
  await expect(pill(page)).toHaveText('ready to release');
  const history = page.getByRole('region', { name: 'Approval history' });
  await expect(history).toContainText('Approved by');

  // The required check passes: Agern releases it, approved by alice, without another click on approve.
  setChecks(`release/${name}`, { [REQUIRED]: 'success' });
  await checkAgain(page, id);
  await expect(pill(page)).toHaveText('released');
  await expect(page.locator('.release-released')).toContainText('by alice');
  const after = await (await page.request.get(`${BASE()}/api/releases/${id}`)).json();
  expect(after.releasedAutomatically).toBe(false);
  expect(after.releasedBy.username).toBe('alice');
});

test('a required check that fails withdraws the approval, and nothing can release over it', async ({ page }) => {
  test.setTimeout(180_000);
  await login(page, 'alice');
  const name = `fail-${tag}`;
  setChecks(`release/${name}`, { [REQUIRED]: 'pending' });
  const id = await startRelease(page, name);

  await openRelease(page, id, name);
  await expect(pill(page)).toHaveText('ready to release', BUILD);
  const section = page.getByRole('region', { name: 'Release pull request' });
  const status = section.locator('#release-ready-status');
  await expect(status).toHaveText('Waiting for checks (0 of 1 passed).');
  await expect(section.locator('.checks-list')).toContainText(`${REQUIRED} — pending`);

  // Approve, withdraw, approve again.
  await section.getByRole('button', { name: 'Approve and release' }).click();
  const confirm = page.getByRole('dialog', { name: `Release ${name}?` });
  await confirm.getByRole('button', { name: 'Approve', exact: true }).click();
  await expect(confirm).toBeHidden();
  // A frame callback may run before React has rendered the answer: focus must not depend on that order (issue #164).
  await page.evaluate(() => {
    const w = window as unknown as { __raf?: typeof requestAnimationFrame };
    w.__raf = window.requestAnimationFrame;
    window.requestAnimationFrame = (cb) => {
      queueMicrotask(() => cb(performance.now()));
      return 0;
    };
  });
  await section.getByRole('button', { name: 'Withdraw approval' }).click();
  await expect(status).toHaveText('Waiting for checks (0 of 1 passed).');
  await expect(section.getByRole('button', { name: 'Approve and release' })).toBeFocused();
  await page.evaluate(() => {
    const w = window as unknown as { __raf?: typeof requestAnimationFrame };
    if (w.__raf) window.requestAnimationFrame = w.__raf;
    delete w.__raf;
  });
  await expect(page.getByRole('region', { name: 'Approval history' })).toContainText('Approval withdrawn by alice.');
  await section.getByRole('button', { name: 'Approve and release' }).click();
  await confirm.getByRole('button', { name: 'Approve', exact: true }).click();
  await expect(section.getByRole('button', { name: 'Withdraw approval' })).toBeVisible();

  // The required check fails: not released, the approval is withdrawn, the blocker is shown.
  setChecks(`release/${name}`, { [REQUIRED]: 'failure' });
  await checkAgain(page, id);
  await expect(status).toContainText(`Required checks failed on pull request #`);
  await expect(status).toContainText(`${REQUIRED} (failure)`);
  await expect(status).toHaveClass(/release-status--blocked/);
  await expect(page.locator('.release-notice')).toContainText('Not released:');
  await expect(page.locator('.release-notice')).toContainText('was withdrawn.');
  await expect(section.locator('.checks-list')).toContainText(`${REQUIRED} — failed (failure)`);
  await expect(section.getByRole('button', { name: 'Approve and release' })).toBeDisabled();
  await expect(pill(page)).toHaveText('ready to release');

  // Not over GitHub's rules, not even with despiteChecks.
  const refused = await page.request.post(`${BASE()}/api/releases/${id}/approve`, { headers: mutate, data: { despiteChecks: true } });
  expect(refused.status()).toBe(409);
  expect((await refused.json()).error.code).toBe('release_rules_blocking');

  // Leave it so later specs are not held by it: cancelled.
  expect((await page.request.post(`${BASE()}/api/releases/${id}/cancel`, { headers: mutate })).status()).toBe(200);
});
