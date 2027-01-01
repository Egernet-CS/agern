import { expect, test } from 'playwright/test';
import { BASE, freshCode, login, typeCode, userContext } from './support';

test.describe.configure({ mode: 'serial' });

test('the server sends a policy that allows only its own scripts, and pages work under it', async ({ page }) => {
  const problems: string[] = [];
  page.on('console', (m) => {
    if (m.text().includes('Content Security Policy')) problems.push(m.text());
  });
  await login(page, 'alice');
  const res = await page.request.get(`${BASE()}/`);
  expect(res.headers()['content-security-policy']).toContain("script-src 'self';");
  expect(res.headers()['content-security-policy']).toContain("frame-ancestors 'none'");
  for (const path of ['/settings', '/admin', '/p/demo-app']) {
    await page.goto(`${BASE()}${path}`);
    await expect(page.locator('h1').first()).toBeVisible();
  }
  expect(problems).toEqual([]);
});

test('a sensitive change asks for a code and is then done', async ({ page }) => {
  await login(page, 'alice');
  // As the server answers once ten minutes have passed.
  let refused = 0;
  await page.route('**/api/me/mcp-tokens', async (route) => {
    if (route.request().method() === 'POST' && refused++ === 0) {
      await route.fulfill({ status: 403, json: { error: { code: 'step_up_required', message: 'Confirm with your second factor first' } } });
    } else await route.continue();
  });
  await page.goto(`${BASE()}/settings`);
  const name = `step-up-${Date.now()}`;
  const form = page.getByRole('form', { name: 'Create a token' });
  await form.getByLabel('Name').fill(name);
  await form.getByLabel('Project').selectOption('demo-app');
  await form.getByRole('button', { name: 'Create token' }).click();
  const dialog = page.getByRole('dialog', { name: 'Confirm it is you' });
  await expect(dialog).toBeVisible();
  await typeCode(page, await freshCode('alice'));
  await expect(dialog).toBeHidden();
  await expect(page.getByText(name).first()).toBeVisible();
});

test('another browser is listed and can be signed out; the audit log says so', async ({ browser, page }) => {
  await login(page, 'alice');
  const other = await browser.newContext({ baseURL: BASE() });
  const second = await other.newPage();
  await second.goto(`${BASE()}/login`);
  await second.locator('#u').fill('alice');
  await second.locator('#p').fill('alice-pw');
  await second.getByRole('button', { name: 'Continue' }).click();
  await typeCode(second, await freshCode('alice'));
  await expect(second.locator('.topbar')).toBeVisible();

  await page.goto(`${BASE()}/settings`);
  const table = page.getByRole('table', { name: 'Where you are signed in' });
  await expect(table.getByText('this one')).toHaveCount(1);
  const newest = table.getByRole('row').filter({ hasNotText: 'this one' }).nth(1);
  await newest.getByRole('button', { name: /Sign out/ }).click();
  // Its socket closes, so the other page notices without a click.
  await expect(second).toHaveURL(/\/login/);

  await page.goto(`${BASE()}/admin`);
  const log = page.getByRole('table', { name: 'Audit log' });
  await expect(log.getByText('session_ended').first()).toBeVisible();
  await page.getByRole('textbox', { name: 'Event' }).fill('login');
  await page.getByRole('button', { name: 'Show', exact: true }).click();
  await expect(log.getByText('session_ended')).toHaveCount(0);
  await other.close();
});

test('an admin closes an account, whose browser is signed out at once', async ({ browser, page }) => {
  await login(page, 'alice');
  const bob = await userContext(browser, 'bob');
  await page.goto(`${BASE()}/admin`);
  await page.getByRole('button', { name: 'Close the account of bob' }).click();
  await page.getByRole('dialog', { name: /Close the account of bob/ }).getByRole('button', { name: 'Close account' }).click();
  await expect(page.getByRole('button', { name: 'Open the account of bob' })).toBeVisible();
  await expect(bob.page).toHaveURL(/\/login/);
  await page.getByRole('button', { name: 'Open the account of bob' }).click();
  await expect(page.getByRole('button', { name: 'Close the account of bob' })).toBeVisible();
  await bob.context.close();
});
