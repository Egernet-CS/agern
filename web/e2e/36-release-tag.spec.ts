import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, openProjectSettings, registerCredentials, userContext } from './support';

// The tag and GitHub release after a release is merged (docs/ARCHITECTURE.md §6 "Tag and GitHub release") against the
// real backend. The fake GitHub reads tags that already exist from <dataDir>/fake-github-checks/demo-app/main.json
// (`{"tags": {"v1": "sha-elsewhere"}}`; `"@main"` is the merge commit right after a merge into main).
test.describe.configure({ mode: 'serial' });

const stamp = Date.now().toString(36);
const pill = (page: Page) => page.locator('.rh-title .pill');
const tagRow = (page: Page) => page.locator('.ph-release-tag');
const BUILD = { timeout: 90_000 };

function mainFile() {
  const dir = process.env.E2E_DATA_DIR;
  if (!dir) throw new Error('E2E_DATA_DIR is not set (run through npm run e2e)');
  return join(dir, 'fake-github-checks', 'demo-app', 'main.json');
}

function writeMain(content: unknown) {
  const file = mainFile();
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, JSON.stringify(content));
}

test.afterAll(async ({ browser }) => {
  rmSync(mainFile(), { force: true });
  const { context, page } = await userContext(browser, 'alice');
  await page.request.put(`${BASE()}/api/projects/demo-app/settings`, { headers: mutate, data: { mergePolicy: 'automatic' } });
  await context.close();
});

/** A started release of one new issue, by the logged-in user. */
async function startRelease(page: Page, name: string): Promise<string> {
  const created = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name } });
  expect(created.status(), await created.text()).toBe(201);
  const id = (await created.json()).id as string;
  const issue = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, {
    headers: mutate, data: { title: `Tagged in release ${name}`, body: 'Built for a release.', kind: 'task' },
  });
  expect(issue.status()).toBe(201);
  const n = (await issue.json()).number as number;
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

/** Waits until the release is ready, then approves it through the dialog, which names the tag. */
async function approve(page: Page, id: string, name: string) {
  await openRelease(page, id, name);
  await expect(pill(page)).toHaveText('ready to release', BUILD);
  const section = page.getByRole('region', { name: 'Release pull request' });
  const button = section.getByRole('button', { name: 'Approve and release' });
  await expect(button).toBeEnabled(BUILD);
  await button.click();
  const dialog = page.getByRole('dialog', { name: `Release ${name}?` });
  await expect(dialog).toContainText(`The merge commit is tagged v${name}.`);
  await dialog.getByRole('button', { name: 'Approve and release' }).click();
  await expect(dialog).toBeHidden();
  await expect(pill(page)).toHaveText('released');
}

test('an admin sets the tag and GitHub release; invalid patterns are refused in the dialog', async ({ page }) => {
  await login(page, 'alice');
  await registerCredentials(page, 'alice');
  await page.goto(`${BASE()}/p/demo-app`);
  await openProjectSettings(page);
  await expect(tagRow(page)).toContainText('Release tag: v{name} · GitHub release: off');
  const policyBefore = await page.locator('.ph-policy').textContent();
  const baseBefore = await page.locator('.ph-base').textContent();
  const change = tagRow(page).getByRole('button', { name: 'Change release tag settings' });
  await expect(change).toHaveAttribute('aria-haspopup', 'dialog');

  await change.click();
  const dialog = page.getByRole('dialog', { name: 'Tag and GitHub release' });
  const check = dialog.getByLabel('Tag the merge commit when a release is released');
  await expect(check).toBeFocused();
  await expect(check).toBeChecked();
  const pattern = dialog.getByLabel('Tag pattern');
  await expect(pattern).toHaveValue('v{name}');
  await expect(pattern).toHaveAttribute('aria-describedby', 'release-tag-pattern-hint');
  await expect(dialog).toContainText('A tag pushed by Agern triggers the repository’s workflows that run on tags.');
  await expect(dialog.getByRole('radio', { name: 'Off' })).toBeChecked();
  await expect(dialog).toContainText('Applies to releases released from now on.');

  // Unchecking disables the pattern and the GitHub release choices.
  await check.uncheck();
  await expect(pattern).toBeDisabled();
  await expect(dialog.getByRole('radio', { name: 'Off' })).toBeDisabled();
  await check.check();

  await pattern.fill('v{name}{name}');
  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect(dialog.getByRole('alert')).toContainText('releaseTagPattern');
  await expect(dialog).toBeVisible();
  await expect(pattern).toHaveValue('v{name}{name}');

  await pattern.fill('v{name}');
  await dialog.getByRole('radio', { name: /Agern creates it/ }).check();
  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect(dialog).toBeHidden();
  await expect(change).toBeFocused();
  await expect(tagRow(page)).toContainText('Release tag: v{name} · GitHub release: created by Agern');
  // The other settings are kept.
  await expect(page.locator('.ph-policy')).toHaveText(policyBefore ?? '');
  await expect(page.locator('.ph-base')).toHaveText(baseBefore ?? '');

  // Escape closes without saving and gives the focus back.
  await change.click();
  await expect(dialog.getByRole('radio', { name: /Agern creates it/ })).toBeChecked();
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
  await expect(change).toBeFocused();
});

test('an approved release is tagged and gets a GitHub release', async ({ page }) => {
  test.setTimeout(180_000);
  await login(page, 'alice');
  const name = `t-${stamp}`;
  const id = await startRelease(page, name);
  await approve(page, id, name);
  const facts = page.locator('.release-released');
  const tagLink = facts.getByRole('link', { name: `v${name}` });
  await expect(tagLink).toHaveAttribute('href', new RegExp(`^https://github\\.com/[^/]+/demo-app/releases/tag/v${name.replace(/[.]/g, '\\.')}$`));
  await expect(tagLink).toHaveAttribute('target', '_blank');
  await expect(tagLink).toHaveAttribute('rel', 'noreferrer');
  await expect(facts).toContainText(`Tagged v${name}`);
  await expect(facts.getByRole('link', { name: 'GitHub release' })).toBeVisible();
  const history = page.getByRole('region', { name: 'Approval history' });
  await expect(history).toContainText('Tagged:');
  await expect(history).toContainText('GitHub release:');
});

test('a tag on another commit is not moved; try again after it was removed tags it', async ({ page, browser }) => {
  test.setTimeout(180_000);
  await login(page, 'alice');
  const name = `c-${stamp}`;
  writeMain({ tags: { [`v${name}`]: 'sha-elsewhere' } });
  const id = await startRelease(page, name);
  await approve(page, id, name);
  const problem = page.locator('.release-tag-problem');
  await expect(problem).toHaveAttribute('role', 'alert');
  await expect(problem).toContainText(`The tag v${name} already exists on another commit (sha-elsewher), not on the merge commit (`);
  await expect(problem).toContainText('Agern did not move it. Delete or move the tag on GitHub, then try again; or leave it as it is.');
  await expect(page.locator('.release-released').getByRole('link', { name: 'GitHub release' })).toHaveCount(0);
  await expect(page.getByRole('region', { name: 'Approval history' })).toContainText('Tag problem:');

  // Only the owner can try again.
  const bob = await userContext(browser, 'bob');
  await registerCredentials(bob.page, 'bob');
  await openRelease(bob.page, id, name);
  await expect(bob.page.locator('.release-tag-problem')).toBeVisible();
  await expect(bob.page.getByRole('button', { name: 'Try again' })).toHaveCount(0);
  await bob.context.close();

  const again = problem.getByRole('button', { name: 'Try again' });
  // Still there: it stays a conflict. Answered before the tag is removed, or this attempt would already succeed.
  const answered = page.waitForResponse((r) => r.request().method() === 'POST' && r.url().endsWith('/tag'));
  await again.click();
  await answered;
  await expect(problem).toContainText('already exists on another commit');
  // Removed on GitHub: tagged now.
  rmSync(mainFile(), { force: true });
  await again.click();
  await expect(problem).toHaveCount(0);
  await expect(page.locator('.release-released')).toContainText(`Tagged v${name}`);
  await expect(page.locator('.release-released').getByRole('link', { name: 'GitHub release' })).toBeVisible();
});

test('a tag already at the merge commit is left as it is', async ({ page }) => {
  test.setTimeout(180_000);
  await login(page, 'alice');
  const name = `s-${stamp}`;
  writeMain({ tags: { [`v${name}`]: '@main' } });
  const id = await startRelease(page, name);
  await approve(page, id, name);
  await expect(page.locator('.release-released')).toContainText(`Tagged v${name}`);
  await expect(page.locator('.release-tag-problem')).toHaveCount(0);
  await expect(page.getByRole('region', { name: 'Approval history' })).toContainText(`Tag \`v${name}\` already existed at the merge commit`);
  rmSync(mainFile(), { force: true });
});
