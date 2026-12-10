import { expect, test, type Page } from 'playwright/test';
import { BASE, login, userContext } from './support';

// The project header's settings popover (issue #192): a gear in the meta line discloses the merge policy, base branch,
// release tag, releases building at once (issue #202) and failed-checks rows. It changes no settings and checks the
// labels only, since earlier specs change the values.
test.describe.configure({ mode: 'serial' });

const ROWS = ['.ph-policy', '.ph-base', '.ph-release-tag', '.ph-release-limit', '.ph-rerun-checks'];
const LABELS = ['Merge policy:', 'Base branch:', 'Release tag:', 'Releases building at once:', 'Failed checks:'];

const gear = (page: Page) => page.getByRole('button', { name: 'Project settings' });
const pop = (page: Page) => page.locator('.ph-settings-pop');

async function rowCounts(page: Page) {
  return Promise.all(ROWS.map((r) => page.locator(r).count()));
}

test('an admin opens and closes the popover by clicking, Escape and a click outside', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(`${BASE()}/p/demo-app`);
  const g = page.locator('.ph-meta').getByRole('button', { name: 'Project settings' });
  await expect(g).toBeVisible();
  await expect(g).toHaveAttribute('title', 'Project settings');
  await expect(g).toHaveAttribute('aria-expanded', 'false');
  expect(await rowCounts(page)).toEqual([0, 0, 0, 0, 0]);

  await g.click();
  await expect(g).toHaveAttribute('aria-expanded', 'true');
  await expect(pop(page)).toBeVisible();
  await expect(pop(page)).toHaveAttribute('role', 'group');
  await expect(pop(page)).toHaveAttribute('aria-label', 'Project settings');
  await expect(g).toHaveAttribute('aria-controls', (await pop(page).getAttribute('id')) ?? 'missing');
  const rows = pop(page).locator(':scope > div');
  await expect(rows).toHaveCount(5);
  for (let i = 0; i < 5; i++) {
    await expect(rows.nth(i)).toHaveClass(ROWS[i].slice(1));
    await expect(rows.nth(i)).toContainText(LABELS[i]);
  }
  await expect(pop(page).getByRole('button', { name: /^Change/ })).toHaveCount(5);

  await page.keyboard.press('Escape');
  await expect(pop(page)).toHaveCount(0);
  await expect(g).toHaveAttribute('aria-expanded', 'false');
  await expect(g).toBeFocused();

  await g.click();
  await expect(pop(page)).toBeVisible();
  await g.click();
  await expect(pop(page)).toHaveCount(0);
  await expect(g).toBeFocused();

  await g.click();
  await expect(pop(page)).toBeVisible();
  await page.locator('.ph-title h1').click();
  await expect(pop(page)).toHaveCount(0);
  expect(await rowCounts(page)).toEqual([0, 0, 0, 0, 0]);
});

test('keyboard only: a dialog opened from the popover closes on its own, then the popover', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(`${BASE()}/p/demo-app`);
  await gear(page).focus();
  await page.keyboard.press('Enter');
  await expect(pop(page)).toBeVisible();
  await expect(gear(page)).toBeFocused();

  await page.keyboard.press('Tab');
  const change = page.locator('.ph-policy').getByRole('button', { name: 'Change' });
  await expect(change).toBeFocused();
  await page.keyboard.press('Enter');
  const dialog = page.getByRole('dialog', { name: 'Merge policy' });
  await expect(dialog).toBeVisible();
  // One modal dialog, no second overlay from the popover.
  await expect(page.locator('dialog[open]')).toHaveCount(1);

  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
  await expect(pop(page)).toBeVisible();
  await expect(change).toBeFocused();

  await page.keyboard.press('Escape');
  await expect(pop(page)).toHaveCount(0);
  await expect(gear(page)).toBeFocused();

  // Space toggles it too; tabbing out of the popover closes it.
  await page.keyboard.press(' ');
  await expect(pop(page)).toBeVisible();
  await page.keyboard.press(' ');
  await expect(pop(page)).toHaveCount(0);
  await page.keyboard.press('Enter');
  await expect(pop(page)).toBeVisible();
  for (let i = 0; i < 5; i++) await page.keyboard.press('Tab');
  await expect(page.locator('.ph-rerun-checks').getByRole('button')).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(pop(page)).toHaveCount(0);
});

test('a non-admin sees the gear and the five settings read-only', async ({ browser }) => {
  const bob = await userContext(browser, 'bob');
  await bob.page.goto(`${BASE()}/p/demo-app`);
  await expect(gear(bob.page)).toBeVisible();
  await gear(bob.page).click();
  await expect(pop(bob.page)).toBeVisible();
  const rows = pop(bob.page).locator(':scope > div');
  await expect(rows).toHaveCount(5);
  for (let i = 0; i < 5; i++) await expect(rows.nth(i)).toContainText(LABELS[i]);
  await expect(pop(bob.page).getByRole('button')).toHaveCount(0);
  await bob.context.close();
});

test('on a phone the open popover stays inside the viewport', async ({ page }) => {
  await login(page, 'alice');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto(`${BASE()}/p/demo-app`);
  await gear(page).click();
  await expect(pop(page)).toBeVisible();
  const box = await pop(page).boundingBox();
  expect(box).not.toBeNull();
  expect(box!.x).toBeGreaterThanOrEqual(0);
  expect(box!.x + box!.width).toBeLessThanOrEqual(390);
  expect(box!.y + box!.height).toBeLessThanOrEqual(844);
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
  expect(overflow).toBeLessThanOrEqual(0);
});
