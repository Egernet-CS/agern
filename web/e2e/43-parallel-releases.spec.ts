import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, userContext } from './support';

// Several releases of a project building at once (issue #202, docs/ARCHITECTURE.md §6 "Building slots"): with the
// default limit a second release is refused with a message that names the first one and the setting; an admin raises
// "Releases building at once" in the ⚙ popover; the second release then builds and its page lists the first one.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const ids: string[] = [];

async function newIssue(page: Page, title: string, body: string): Promise<number> {
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title, body, kind: 'task' } });
  expect(r.status()).toBe(201);
  return (await r.json()).number as number;
}

async function newRelease(page: Page, name: string, numbers: number[]): Promise<string> {
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name } });
  expect(r.status()).toBe(201);
  const id = (await r.json()).id as string;
  ids.push(id);
  const a = await page.request.post(`${BASE()}/api/projects/demo-app/releases/assign`, { headers: mutate, data: { issueNumbers: numbers, releaseId: id } });
  expect(a.status()).toBe(200);
  return id;
}

/** Back to one release at a time, every release of this spec cancelled. */
test.afterAll(async ({ browser }) => {
  const { context, page } = await userContext(browser, 'alice');
  for (const id of ids) await page.request.post(`${BASE()}/api/releases/${id}/cancel`, { headers: mutate });
  const settings = (await (await page.request.get(`${BASE()}/api/projects/demo-app`)).json()).settings;
  await page.request.put(`${BASE()}/api/projects/demo-app/settings`, { headers: mutate, data: { ...settings, maxBuildingReleases: 1 } });
  await context.close();
});

test('a second release builds once an admin raises "Releases building at once"', async ({ page }) => {
  await login(page, 'alice');
  const first = `first-${tag}`;
  const second = `second-${tag}`;
  const firstId = await newRelease(page, first, [await newIssue(page, `Parallel first ${tag}`, 'fake:hang-builder')]);
  const started = await page.request.post(`${BASE()}/api/releases/${firstId}/start`, { headers: mutate });
  expect(started.status(), await started.text()).toBe(200);
  const secondId = await newRelease(page, second, [await newIssue(page, `Parallel second ${tag}`, 'fake:hang-builder')]);

  // 1. With the default (one at a time) the start is refused, naming the release that builds and the setting.
  await page.goto(`${BASE()}/p/demo-app/releases/${secondId}`);
  await expect(page.getByRole('heading', { level: 1, name: second })).toBeVisible();
  await page.getByRole('button', { name: '▶ Start release' }).click();
  const dialog = page.getByRole('dialog', { name: 'Start release?' });
  await dialog.getByRole('button', { name: 'Start release' }).click();
  const refusal = dialog.getByRole('alert');
  await expect(refusal).toContainText(`This project builds at most 1 release at once, and 1 is in progress: "${first}" (building).`);
  await expect(refusal).toContainText('"Releases building at once" in the project settings (⚙ on the project page).');
  await dialog.getByRole('button', { name: 'Cancel' }).click();

  // 2. An admin raises the limit to 2 in the ⚙ popover.
  await page.goto(`${BASE()}/p/demo-app`);
  await page.getByRole('button', { name: 'Project settings' }).click();
  const row = page.locator('.ph-release-limit');
  await expect(row).toContainText('Releases building at once: 1');
  const change = row.getByRole('button', { name: 'Change releases building at once' });
  await expect(change).toHaveAttribute('aria-haspopup', 'dialog');
  await change.click();
  const settings = page.getByRole('dialog', { name: 'Releases building at once' });
  const input = settings.getByLabel('Maximum releases building at once');
  await expect(input).toBeFocused();
  await expect(input).toHaveValue('1');
  await expect(settings).toContainText('A release paused by a person, or for a missing credential, does not count.');
  await input.fill('2');
  await settings.getByRole('button', { name: 'Save' }).click();
  await expect(settings).toBeHidden();
  await expect(row).toContainText('Releases building at once: 2');
  await expect(change).toBeFocused();

  // 3. The second release starts, and its page lists the first one with the slots in use.
  await page.goto(`${BASE()}/p/demo-app/releases/${secondId}`);
  await page.getByRole('button', { name: '▶ Start release' }).click();
  await page.getByRole('dialog', { name: 'Start release?' }).getByRole('button', { name: 'Start release' }).click();
  await expect(page.locator('.rh-title .pill')).toHaveText('building');
  const also = page.locator('.release-also');
  await expect(also.getByRole('heading', { name: 'Also building in this project (2 of 2 building slots in use)' })).toBeVisible();
  const link = also.getByRole('link', { name: first });
  await expect(link).toHaveAttribute('href', `/p/demo-app/releases/${firstId}`);
  await expect(also.locator('li', { hasText: first })).toContainText('started by alice');
});
