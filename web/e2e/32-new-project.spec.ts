import { expect, test } from 'playwright/test';
import { BASE, login, userContext } from './support';

// "New project" (docs/ARCHITECTURE.md §10): creates a repository in the (fake) organization with the user's own token.
// It sorts after every other spec, since the repositories it creates stay in the shared fake org.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);

test('alice creates a project from the front page and lands on its page', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(`${BASE()}/`);
  await page.locator('.section-head').getByRole('button', { name: 'New project' }).click();
  const dialog = page.getByRole('dialog');
  const nameInput = dialog.getByLabel('Name');
  await expect(nameInput).toBeFocused();
  await expect(dialog.getByRole('heading', { name: 'New project in' })).toBeVisible();

  // A taken name is refused before submitting.
  await nameInput.fill('demo-app');
  await expect(dialog.getByText('demo-app already exists in')).toBeVisible();
  await expect(nameInput).toHaveAttribute('aria-invalid', 'true');
  await expect(dialog.getByRole('button', { name: 'Create project' })).toBeDisabled();

  // A template and the empty-repository warning switch what is shown.
  await dialog.getByLabel('Template').selectOption('demo-app');
  await expect(dialog.getByText('The new repository starts with the template’s files.')).toBeVisible();
  await expect(dialog.getByLabel('Add a README')).toHaveCount(0);
  await dialog.getByLabel('Template').selectOption('');
  await dialog.getByLabel('Add a README').uncheck();
  await expect(dialog.getByText('An empty repository has no branch yet.')).toBeVisible();
  await dialog.getByLabel('Add a README').check();

  const name = `fresh-${tag}`;
  await nameInput.fill(name);
  await dialog.getByLabel('Description').fill('Made by the end-to-end test');
  await expect(dialog.getByText('Only people with access in')).toBeVisible();
  await nameInput.press('Enter');

  await expect(page).toHaveURL(`${BASE()}/p/${name}`);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();

  await page.goto(`${BASE()}/`);
  const card = page.locator('.project-card', { hasText: name });
  await expect(card).toHaveCount(1);
  await expect(card.locator('.tag')).toHaveText('private');
});

test('focus returns to the opener on Esc', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(`${BASE()}/`);
  const opener = page.locator('.section-head').getByRole('button', { name: 'New project' });
  await opener.click();
  await expect(page.getByRole('dialog').getByLabel('Name')).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  await expect(opener).toBeFocused();
});

test('a name only someone else can see is refused by GitHub, inline', async ({ page }) => {
  await login(page, 'bob');
  await page.goto(`${BASE()}/`);
  await page.locator('.section-head').getByRole('button', { name: 'New project' }).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('Name').fill('private-lab');
  await dialog.getByRole('button', { name: 'Create project' }).click();
  await expect(dialog.getByRole('alert')).toContainText('already exists');
  await expect(dialog).toBeVisible();
  await expect(dialog.getByLabel('Name')).toBeFocused();
  await expect(dialog.getByLabel('Name')).toHaveValue('private-lab');
});

test('another user sees a public project appear live', async ({ browser, page }) => {
  await login(page, 'alice');
  const bob = await userContext(browser, 'bob');
  await bob.page.goto(`${BASE()}/`);
  await expect(bob.page.locator('.project-card', { hasText: 'demo-app' })).toHaveCount(1);
  const name = `open-${tag}`;
  // Give bob's feed time to connect: the feed has no replay.
  await bob.page.waitForTimeout(1000);
  const r = await page.request.post(`${BASE()}/api/projects`, { headers: { 'X-Factory-Request': '1' }, data: { name, visibility: 'public' } });
  expect(r.status(), await r.text()).toBe(201);
  await expect(bob.page.locator('.project-card', { hasText: name })).toHaveCount(1);
  await bob.context.close();
});
