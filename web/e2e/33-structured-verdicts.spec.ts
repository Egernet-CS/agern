import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, userContext } from './support';

// Structured verdicts (docs/ARCHITECTURE.md §6 "Verdicts", "Escalation blockers") against the real backend with
// fake-claude's `fake:structured` and FACTORY_SANDBOX=fake: the escalation checklist, Run in sandbox, resolving and
// confirming blockers, asking the agent, approving with open blockers, reviewer finding cards and the outline.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const HEADLINE = 'Tests could not run in the approver\'s checkout; the new behaviour needs a human decision.';

/** Puts `.agern/sandbox.yml` on demo-app's default branch in the fake GitHub (null removes it). */
function definition(content: string | null) {
  const dir = process.env.E2E_DATA_DIR;
  if (!dir) throw new Error('E2E_DATA_DIR is not set (the global setup starts the server)');
  const file = join(dir, 'fake-github', 'demo-app', '.agern', 'sandbox.yml');
  if (content === null) rmSync(file, { force: true });
  else {
    mkdirSync(dirname(file), { recursive: true });
    writeFileSync(file, content);
  }
}

async function newIssue(page: Page, title: string, body: string): Promise<number> {
  const issue = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title, body, kind: 'task' } });
  expect(issue.status()).toBe(201);
  return (await issue.json()).number as number;
}

async function startRun(page: Page, title: string, body: string): Promise<string> {
  const run = await page.request.post(`${BASE()}/api/projects/demo-app/runs`, { headers: mutate, data: { issueNumber: await newIssue(page, title, body) } });
  expect(run.status()).toBe(201);
  return (await run.json()).id as string;
}

const pill = (page: Page) => page.locator('.rh-title .pill');
const panel = (page: Page) => page.getByRole('region', { name: 'Why this run needs a human' });
const blocker = (page: Page, n: number) => panel(page).locator('.blocker').nth(n - 1);

let runUrl = '';

test.beforeAll(async ({ browser }) => {
  const { context, page } = await userContext(browser, 'alice');
  definition(`image: docker.io/library/debian:12\nsetup: echo ready ${tag}\n`);
  const status = await (await page.request.get(`${BASE()}/api/projects/demo-app/sandbox`)).json();
  expect((await page.request.post(`${BASE()}/api/projects/demo-app/sandbox/approval`, { headers: mutate, data: { sha256: status.sha256 } })).status()).toBe(200);
  await context.close();
});

test.afterAll(async ({ browser }) => {
  definition(null);
  const { context, page } = await userContext(browser, 'alice');
  await page.request.delete(`${BASE()}/api/projects/demo-app/sandbox/approval`, { headers: mutate });
  await context.close();
});

test('a structured escalation is a checklist; a non-owner sees it without actions', async ({ page, browser }) => {
  await login(page, 'alice');
  const runId = await startRun(page, `Structured escalation ${tag}`, 'The approver escalates. fake:structured fake:escalate');
  runUrl = `${BASE()}/p/demo-app/runs/${runId}`;
  await page.goto(runUrl);
  await expect(pill(page)).toHaveText('needs human', { timeout: 45_000 });

  const p = panel(page);
  await expect(p.getByRole('heading', { name: HEADLINE })).toBeVisible();
  await expect(p.getByRole('status').first()).toHaveText('3 of 3 blockers open');
  await expect(p.locator('.blocker-title')).toHaveText(['Build and end-to-end tests did not run', 'The change alters a public behaviour', 'The migration check fails']);
  await expect(blocker(page, 1)).toContainText('the approver has no sandbox to run them in');
  await expect(blocker(page, 1).locator('.cmd-code')).toHaveText(['echo build ok', 'echo e2e ok']);
  await expect(blocker(page, 1).getByRole('button', { name: 'Copy command: echo build ok' })).toBeVisible();
  await expect(blocker(page, 2).locator('.tag--decision')).toHaveText('decision');
  // Evidence, notes and the full text are collapsed.
  const evidence = p.locator('details', { hasText: 'Evidence' }).first();
  await expect(evidence).not.toHaveAttribute('open', '');
  await evidence.locator('summary').click();
  await expect(evidence).toContainText('Fake unit tests: 4 of 4 passed');
  await expect(p.locator('details', { hasText: 'Minor notes' }).first().locator('summary')).toContainText('2');
  await expect(p.locator('details', { hasText: 'Show full text' }).first().locator('summary')).toBeVisible();
  // The reason line repeats the headline: only the panel shows it.
  await expect(page.locator('.run-error')).toHaveCount(0);
  await expect(page.locator('#blockers-open')).toHaveText('3 of 3 blockers open');

  const bob = await userContext(browser, 'bob');
  await bob.page.goto(runUrl);
  await expect(panel(bob.page).getByRole('heading', { name: HEADLINE })).toBeVisible();
  // Only the commands' copy buttons: nothing that acts on the run.
  await expect(panel(bob.page).getByRole('button').filter({ hasNotText: 'Copy' })).toHaveCount(0);
  await expect(panel(bob.page).getByRole('button', { name: /^Copy command: / })).toHaveCount(5);
  await expect(panel(bob.page).locator('.blocker-actions')).toHaveCount(0);
  await bob.context.close();
});

test('Run in sandbox: the passing commands offer Mark resolved, a failing one stops the rest', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(runUrl);
  const a = blocker(page, 1);
  await a.getByRole('button', { name: 'Run in sandbox' }).click();
  await expect(a.locator('.bcheck-line')).toContainText('Passed', { timeout: 30_000 });
  await expect(a.locator('.bcheck-exit')).toHaveText(['exit 0', 'exit 0']);
  await a.getByRole('button', { name: 'Mark resolved', exact: true }).click();
  await expect(a.locator('.tag--resolved')).toHaveText('resolved');
  await expect(a.locator('.blocker-note')).toContainText('Resolved by alice');
  await expect(a.locator('.blocker-note')).toContainText('Commands passed in the sandbox.');
  await expect(a.locator('.blocker-title')).toBeFocused();

  const c = blocker(page, 3);
  await c.getByRole('button', { name: 'Run in sandbox' }).click();
  await expect(c.locator('.bcheck-line')).toContainText('Failed', { timeout: 30_000 });
  await expect(c.locator('.bcheck-exit')).toHaveText(['exit 0', 'exit 3']);
  await expect(c.locator('.bcheck-cmd code')).toHaveText(['echo before', 'exit 3']);
  // The failing command's output is open.
  await expect(c.locator('details.bcheck-out').nth(1)).toHaveAttribute('open', '');
  await expect(c.getByRole('button', { name: 'Mark resolved', exact: true })).toHaveCount(0);
  // The commands are in the approver's transcript, and nothing is left running.
  await page.locator('.pipeline g[aria-label^="approver:"]').click();
  await expect(page.locator('.stage-detail .chat-log .t-sbx', { hasText: 'echo before' })).toBeVisible();
  await expect(page.locator('.stage-detail .chat-log .t-sbx', { hasText: 'echo never' })).toHaveCount(0);
});

test('a decision needs its text; Ask the agent quotes the blocker into the composer', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(runUrl);
  const b = blocker(page, 2);
  await b.getByRole('button', { name: 'Confirm…' }).click();
  const confirm = b.getByRole('button', { name: 'Confirm decision' });
  await expect(confirm).toBeDisabled();
  await b.getByLabel('Decision').fill('Intended: the old behaviour was a bug.');
  await confirm.click();
  await expect(b.locator('.tag--confirmed')).toHaveText('confirmed');
  await expect(b.locator('.blocker-note')).toContainText('Decision confirmed by alice');
  await expect(b.locator('.blocker-note')).toContainText('Intended: the old behaviour was a bug.');

  await blocker(page, 3).getByRole('button', { name: 'Ask the agent' }).click();
  const box = page.locator('.conv-panel textarea');
  await expect(box).toBeFocused();
  await expect(box).toHaveValue(
    '> **Blocker 3: The migration check fails**\n> the check exits with status 3\n> To resolve: Run the check and fix what it reports\n\n',
  );
});

test('approve with open blockers asks first and lists them; with all resolved it merges directly', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(runUrl);
  await expect(page.locator('#blockers-open')).toHaveText('1 of 3 blockers open');
  await page.getByRole('button', { name: '✓ Approve & merge' }).click();
  const dialog = page.getByRole('dialog', { name: 'Merge against the approver\'s advice?' });
  await expect(dialog.getByRole('note', { name: 'Open blockers' })).toContainText('These blockers are still open:');
  await expect(dialog.getByRole('note', { name: 'Open blockers' }).locator('li')).toHaveText(['The migration check fails']);
  await dialog.getByRole('button', { name: 'Don’t merge' }).click();
  await expect(dialog).toBeHidden();
  await expect(pill(page)).toHaveText('needs human');

  const c = blocker(page, 3);
  await c.getByRole('button', { name: 'Mark resolved…' }).click();
  await c.getByLabel(/Note/).fill('Fixed by hand.');
  await c.getByRole('button', { name: 'Mark resolved', exact: true }).click();
  await expect(page.locator('#blockers-open')).toHaveText('All blockers resolved');
  await expect(panel(page).getByRole('status').first()).toHaveText('All 3 blockers resolved');
  await page.getByRole('button', { name: '✓ Approve & merge' }).click();
  await expect(pill(page)).toHaveText('merged');
  // The record stays on the merged run, read-only.
  await expect(panel(page).locator('.tag--resolved')).toHaveCount(2);
  await expect(panel(page).locator('.tag--confirmed')).toHaveCount(1);
  await expect(panel(page).getByRole('button', { name: 'Reopen' })).toHaveCount(0);
});

test('reviewer findings are cards with labelled parts, round status and an outline', async ({ page }) => {
  await login(page, 'alice');
  const runId = await startRun(page, `Structured findings ${tag}`, 'Reviewers want changes. fake:structured fake:always-changes');
  await page.goto(`${BASE()}/p/demo-app/runs/${runId}`);
  await expect(pill(page)).toHaveText('needs human', { timeout: 60_000 });

  // The outline: one row per reviewer, collapsed, expanding in place.
  const outline = page.getByRole('region', { name: 'Verdicts' });
  const row = outline.getByRole('button', { name: /^security/ });
  await expect(row).toHaveAttribute('aria-expanded', 'false');
  await expect(row).toContainText('One major problem in AGERN_FAKE.md must be fixed.');
  await expect(row).toContainText('1 major');
  await row.click();
  await expect(row).toHaveAttribute('aria-expanded', 'true');
  await expect(outline.locator('.finding-title')).toHaveText(['Fake finding from security.']);
  await outline.getByRole('button', { name: 'Open stage' }).click();

  const detail = page.locator('.stage-detail');
  await expect(detail.getByRole('tab', { selected: true })).toHaveText(/fix round/);
  const card = detail.locator('.findings .finding').first();
  await expect(card.locator('.finding-title')).toHaveText('Fake finding from security.');
  await expect(card.locator('.finding-round')).toContainText(['still open']);
  await expect(card.locator('.fpart dt')).toHaveText(['Why it matters', 'How to reproduce', 'Suggested fix']);
  await expect(card.locator('.fsteps li')).toHaveText(['Run cat AGERN_FAKE.md', 'Count the lines']);
  await expect(card.locator('.finding-loc a')).toHaveAttribute('href', /\/files#diff-[0-9a-f]{64}R1-R2$/);
  await expect(card.locator('.finding-loc')).toContainText('AGERN_FAKE.md:1–2');
  // What was checked is collapsed; the summary is behind "Show full text".
  const checked = detail.locator('details', { hasText: 'What was checked' }).first();
  await expect(checked).not.toHaveAttribute('open', '');
  await expect(detail.locator('.verdict-headline')).toHaveText('One major problem in AGERN_FAKE.md must be fixed.');

  // The build round's finding says it is still open in the next round.
  await detail.getByRole('tab', { name: 'build' }).click();
  await expect(detail.locator('.findings .finding').first().locator('.finding-round')).toContainText(['still open in fix round 1']);

  await page.request.post(`${BASE()}/api/runs/${runId}/cancel`, { headers: mutate });
});

test('at 390 px nothing scrolls sideways and the titles are visible', async ({ page }) => {
  await login(page, 'alice');
  const runId = await startRun(page, `Narrow escalation ${tag}`, 'fake:structured fake:escalate');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(`${BASE()}/p/demo-app/runs/${runId}`);
  await expect(pill(page)).toHaveText('needs human', { timeout: 45_000 });
  await expect(panel(page).getByRole('heading', { name: HEADLINE })).toBeVisible();
  for (const t of await panel(page).locator('.blocker-title').all()) await expect(t).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
  // The headline and the titles come before evidence, notes and the full text.
  const lastTitle = (await panel(page).locator('.blocker-title').last().boundingBox())!;
  const evidence = (await panel(page).locator('details', { hasText: 'Evidence' }).first().boundingBox())!;
  expect(lastTitle.y).toBeLessThan(evidence.y);
  await page.request.post(`${BASE()}/api/runs/${runId}/cancel`, { headers: mutate });
});

test('a held release issue shows the headline and its open blockers', async ({ page }) => {
  await login(page, 'alice');
  const n = await newIssue(page, `Release structured ${tag}`, 'fake:structured fake:escalate');
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name: `sv-${tag}` } });
  expect(r.status()).toBe(201);
  const id = (await r.json()).id as string;
  expect((await page.request.post(`${BASE()}/api/projects/demo-app/releases/assign`, { headers: mutate, data: { issueNumbers: [n], releaseId: id } })).ok()).toBe(true);
  expect((await page.request.post(`${BASE()}/api/releases/${id}/start`, { headers: mutate })).ok()).toBe(true);
  await page.goto(`${BASE()}/p/demo-app/releases/${id}`);
  const item = page.locator('.release-order li', { hasText: `Release structured ${tag}` });
  await expect(item).toContainText(`The approver escalated: ${HEADLINE}`, { timeout: 60_000 });
  await expect(item.locator('.ro-blockers')).toHaveText('3 open blockers');
  await page.request.post(`${BASE()}/api/releases/${id}/cancel`, { headers: mutate });
});
