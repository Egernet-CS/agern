import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, registerCredentials } from './support';

// Review runs (docs/ARCHITECTURE.md §6 "Review runs"): a pull request a person opened on GitHub goes through the four
// reviewers, the approver and the merge, without spec-writer or builder. The fake GitHub opens the pull requests of
// <dataDir>/fake-github-pulls/<repo>/<name>.json on the next pull request read of that repository.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
// Numbers far above the pull requests the other specs' runs open.
const base = 7000 + (Date.now() % 1000) * 2;

function openPull(number: number, title: string, body: string) {
  const dir = process.env.E2E_DATA_DIR;
  if (!dir) throw new Error('E2E_DATA_DIR is not set (run through npm run e2e)');
  const folder = join(dir, 'fake-github-pulls', 'demo-app');
  mkdirSync(folder, { recursive: true });
  writeFileSync(join(folder, `review-${number}.json`), JSON.stringify({ number, head: `feature/review-${tag}-${number}`, base: 'main', title, body, author: 'carol' }));
}

async function startReview(page: Page, number: number): Promise<string> {
  const started = await page.request.post(`${BASE()}/api/projects/demo-app/review-runs`, { headers: mutate, data: { prNumber: number } });
  expect(started.status(), await started.text()).toBe(201);
  const run = await started.json();
  expect(run.kind).toBe('review');
  expect(run.prNumber).toBe(number);
  expect(run.review.author).toBe('carol');
  return run.id as string;
}

const pill = (page: Page) => page.locator('.rh-title .pill');
const node = (page: Page, name: string) => page.locator(`.pipeline g[aria-label^="${name}:"]`);

test('a review run of a pull request ends merged', async ({ page }) => {
  test.setTimeout(120_000);
  await login(page, 'alice');
  await registerCredentials(page, 'alice');
  const number = base;
  openPull(number, `Add a login form ${tag}`, 'Adds a login form.\n\nFixes #1');
  const id = await startReview(page, number);

  await page.goto(`${BASE()}/p/demo-app/runs/${id}`);
  await expect(pill(page)).toHaveText('merged', { timeout: 60_000 });
  await expect(page.locator('.rh-title h1')).toContainText(`PR #${number} Add a login form ${tag}`);
  await expect(page.locator('.rh-title')).toContainText('review');
  await expect(node(page, 'spec-writer')).toHaveAttribute('aria-label', /skipped \(external pull request\)/);
  await expect(node(page, 'builder')).toHaveAttribute('aria-label', /skipped \(external pull request\)/);
  await expect(page.locator('.pipeline g[aria-label^="merge to main: done, verdict MERGED"]')).toBeVisible();
  await expect(page.getByRole('button', { name: /Retry/ })).toHaveCount(0);
  await expect(page.locator('body')).not.toContainText('#0');

  // A second start of a merged pull request is refused with its code.
  const again = await page.request.post(`${BASE()}/api/projects/demo-app/review-runs`, { headers: mutate, data: { prNumber: number } });
  expect(again.status()).toBe(409);
  expect((await again.json()).error.code).toBe('pull_request_not_open');
});

test('a review run whose reviewers request changes ends changes requested', async ({ page }) => {
  test.setTimeout(120_000);
  await login(page, 'alice');
  const number = base + 1;
  openPull(number, `Rework the cart ${tag}`, 'Reworks the cart. fake:changes');
  const id = await startReview(page, number);

  await page.goto(`${BASE()}/p/demo-app/runs/${id}`);
  await expect(pill(page)).toHaveText('changes requested', { timeout: 60_000 });
  await expect(page.locator('.run-error')).toContainText('Changes requested:');
  await expect(page.locator('.run-error')).toContainText('Reviewers request changes');
  await expect(node(page, 'code')).toHaveAttribute('aria-label', /verdict CHANGES/);
  await expect(node(page, 'approver')).toHaveAttribute('aria-label', /skipped/);
  await expect(page.getByRole('button', { name: /Talk to the agent/ })).toHaveCount(0);

  // The project's runs list names it by its pull request.
  await page.goto(`${BASE()}/p/demo-app`);
  const row = page.locator('.run-row', { hasText: `Review of PR #${number}` });
  await expect(row).toBeVisible();
  await expect(row).toContainText('by @carol');
});
