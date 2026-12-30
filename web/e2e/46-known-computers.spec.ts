import { expect, test, type Browser, type Page } from 'playwright/test';
import { BASE, freshCode, login, mutate, registerCredentials, totpAt, typeCode, readState } from './support';

test.describe.configure({ mode: 'serial' });

const prompt = (page: Page) => page.getByRole('textbox', { name: 'Message the agent' });
const log = (page: Page) => page.locator('.chat-log');
const dialog = (page: Page) => page.getByRole('dialog', { name: 'Agern does not know this computer' });

/** Another browser that got hold of the page's cookies, and of nothing else: it makes a key of its own. */
async function thief(browser: Browser, page: Page) {
  const context = await browser.newContext({ baseURL: BASE() });
  await context.addCookies(await page.context().cookies());
  return { context, page: await context.newPage() };
}

let chat = '';
async function newChat(page: Page): Promise<string> {
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/sessions`, { headers: mutate, data: {} });
  expect(r.status()).toBe(201);
  return (chat = (await r.json()).id);
}
// Open chats count towards the agents a user may have running.
test.afterEach(async ({ page }) => {
  await page.request.delete(`${BASE()}/api/sessions/${chat}`, { headers: mutate });
});
const sent = async (page: Page, id: string) => JSON.stringify(await (await page.request.get(`${BASE()}/api/sessions/${id}/events`)).json());

test('a copied session cookie reads, but starts and writes nothing until the code is typed', async ({ browser, page }) => {
  await login(page, 'alice');
  await registerCredentials(page, 'alice');
  const chat = await newChat(page);
  const other = await thief(browser, page);

  await other.page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await expect(other.page.locator('.issue-list .issue').first()).toBeVisible();
  for (const [path, data] of [['projects/demo-app/runs', { issueNumber: 1 }], [`sessions/${chat}/input`, { text: 'stolen' }], ['projects/demo-app/sessions', {}]] as const) {
    const r = await other.page.request.post(`${BASE()}/api/${path}`, { headers: mutate, data });
    expect(r.status(), path).toBe(403);
    expect((await r.json()).error.code).toBe('unknown_device');
  }

  // Typed in the page: the dialog comes, and nothing was sent.
  const text = 'a long message that must not be lost';
  await prompt(other.page).fill(text);
  await prompt(other.page).press('Enter');
  await expect(dialog(other.page)).toBeVisible();
  await dialog(other.page).getByRole('button', { name: 'Cancel' }).click();
  await expect(other.page.getByText('Agern does not know this computer', { exact: false })).toBeVisible();
  await expect(prompt(other.page)).toHaveValue(text);
  expect(await sent(page, chat)).not.toContain(text);

  await prompt(other.page).press('Enter');
  await expect(dialog(other.page)).toBeVisible();
  // A code of an hour ago is a wrong one.
  await typeCode(other.page, totpAt(readState().secrets.alice, Math.floor(Date.now() / 30_000) - 120));
  await expect(dialog(other.page).getByRole('alert')).toContainText('not valid');
  expect(await sent(page, chat)).not.toContain(text);
  await typeCode(other.page, await freshCode('alice'));
  await expect(dialog(other.page)).toBeHidden();
  await expect(log(other.page)).toContainText(`You said: ${text}`);
  await expect(prompt(other.page)).toHaveValue('');
  expect((await sent(page, chat)).split(`"text":"${text}"`).length - 1, 'sent once').toBe(1);

  // Known from now on, also after a reload.
  await other.page.reload();
  await prompt(other.page).fill('and another');
  await prompt(other.page).press('Enter');
  await expect(log(other.page)).toContainText('You said: and another');
  await expect(dialog(other.page)).toBeHidden();
  await other.context.close();
});

test('known computers are listed in Settings, and a forgotten one is asked again', async ({ browser, page }) => {
  await login(page, 'alice');
  const chat = await newChat(page);
  const other = await thief(browser, page);
  await other.page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await prompt(other.page).fill('one');
  await prompt(other.page).press('Enter');
  await typeCode(other.page, await freshCode('alice'));
  await expect(log(other.page)).toContainText('You said: one');

  await other.page.goto(`${BASE()}/settings`);
  const table = other.page.getByRole('table', { name: 'Known computers' });
  const own = table.getByRole('row').filter({ hasText: 'this one' });
  await expect(own).toHaveCount(1);
  const before = await table.getByRole('row').count();
  await own.getByRole('button', { name: /Forget/ }).click();
  await expect(table.getByRole('row')).toHaveCount(before - 1);
  await expect(own).toHaveCount(0);

  await other.page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await prompt(other.page).fill('two');
  await prompt(other.page).press('Enter');
  await expect(dialog(other.page)).toBeVisible();
  // The first computer goes on as before.
  await page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await prompt(page).fill('three');
  await prompt(page).press('Enter');
  await expect(log(page)).toContainText('You said: three');
  await other.context.close();
});

test('a browser that stores nothing works with a code, until it is reloaded', async ({ browser, page }) => {
  await login(page, 'alice');
  const chat = await newChat(page);
  const other = await thief(browser, page);
  await other.page.addInitScript(() => {
    IDBFactory.prototype.open = () => {
      throw new DOMException('no storage here', 'SecurityError');
    };
  });
  await other.page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await prompt(other.page).fill('without storage');
  await prompt(other.page).press('Enter');
  await typeCode(other.page, await freshCode('alice'));
  await expect(log(other.page)).toContainText('You said: without storage');
  await prompt(other.page).fill('still known');
  await prompt(other.page).press('Enter');
  await expect(log(other.page)).toContainText('You said: still known');

  await other.page.reload();
  await prompt(other.page).fill('after a reload');
  await prompt(other.page).press('Enter');
  await expect(dialog(other.page)).toBeVisible();
  await other.context.close();
});
