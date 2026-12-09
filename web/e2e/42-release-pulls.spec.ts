import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, registerCredentials } from './support';

// External pull requests in a release (docs/ARCHITECTURE.md §6 "External pull requests"): a pull request a person opened
// against release/<name> is put into the build order and reviewed and merged by a review run in its turn. The fake
// GitHub opens the pull requests of <dataDir>/fake-github-pulls/<repo>/<name>.json on the next pull request read.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
// Far above the numbers of the other specs' pull requests (41-review-runs uses 7000–8999).
const number = 9000 + (Date.now() % 1000);
const BUILD = { timeout: 90_000 };

function openPull(n: number, base: string, title: string) {
  const dir = process.env.E2E_DATA_DIR;
  if (!dir) throw new Error('E2E_DATA_DIR is not set (run through npm run e2e)');
  const folder = join(dir, 'fake-github-pulls', 'demo-app');
  mkdirSync(folder, { recursive: true });
  writeFileSync(join(folder, `release-pull-${n}.json`), JSON.stringify({ number: n, head: `feature/rp-${tag}`, base, title, body: 'From outside.', author: 'carol' }));
}

async function newIssue(page: Page, title: string): Promise<number> {
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title, body: 'Plain.', kind: 'task' } });
  expect(r.status()).toBe(201);
  return (await r.json()).number as number;
}

test('a release with one issue and one external pull request ends with both merged', async ({ page }) => {
  test.setTimeout(240_000);
  await login(page, 'alice');
  await registerCredentials(page, 'alice');
  const name = `pulls-${tag}`;
  const issueTitle = `Release issue ${tag}`;
  const pullTitle = `Outside change ${tag}`;
  const issue = await newIssue(page, issueTitle);

  const created = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name } });
  expect(created.status()).toBe(201);
  const id = (await created.json()).id as string;
  const a = await page.request.post(`${BASE()}/api/projects/demo-app/releases/assign`, { headers: mutate, data: { issueNumbers: [issue], releaseId: id } });
  expect(a.status()).toBe(200);
  const started = await page.request.post(`${BASE()}/api/releases/${id}/start`, { headers: mutate });
  expect(started.status(), await started.text()).toBe(200);

  try {
    openPull(number, `release/${name}`, pullTitle);
    const added = await page.request.post(`${BASE()}/api/projects/demo-app/releases/assign`, {
      headers: mutate, data: { issueNumbers: [], pullNumbers: [number], releaseId: id },
    });
    expect(added.status(), await added.text()).toBe(200);

    await page.goto(`${BASE()}/p/demo-app/releases/${id}`);
    await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
    await expect(page.getByRole('heading', { level: 2, name: /Issues and pull requests/ })).toBeVisible();
    const issueRow = page.locator('.release-order li', { hasText: issueTitle });
    const pullRow = page.locator('.release-order li', { hasText: pullTitle }).first();
    await expect(issueRow.locator('.issue-state')).toHaveText('merged', BUILD);
    await expect(pullRow.locator('.issue-state')).toHaveText('merged', BUILD);
    await expect(pullRow).toContainText('PR');
    await expect(pullRow).toContainText('by @carol');
    await expect(pullRow.getByRole('link', { name: `review run of PR #${number}` })).toBeVisible();

    const section = page.locator('section[aria-labelledby="release-pulls-h"]');
    await expect(section.getByRole('heading', { name: 'Pull requests from outside Agern' })).toBeVisible();
    const done = section.locator('details.release-pulls-done');
    await expect(done.locator('summary')).toContainText('Merged and closed', BUILD);
    await done.locator('summary').click();
    await expect(done.locator('li', { hasText: pullTitle })).toContainText('merged');

    await expect(page.locator('.rh-title .pill')).toHaveText('ready to release', BUILD);
  } finally {
    const r = await page.request.post(`${BASE()}/api/releases/${id}/cancel`, { headers: mutate });
    expect([200, 409]).toContain(r.status());
  }
});
