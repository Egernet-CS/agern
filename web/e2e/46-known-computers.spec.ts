import { readFileSync } from 'node:fs';
import { expect, test, type Browser, type Page } from 'playwright/test';
import { BASE, freshCode, login, mutate, readState, registerCredentials, restartServer, totpAt, typeCode } from './support';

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

/** The page behind the dialog: nothing of it can be seen or used. */
async function expectNothingShown(page: Page) {
  await expect(page.locator('#pages')).toHaveClass('pages--unknown');
  await expect(page.locator('.topbar, .chat-log, .issue-list').filter({ visible: true })).toHaveCount(0);
}
/** Every request of the page to the API, as "METHOD path". */
function requests(page: Page): string[] {
  const seen: string[] = [];
  page.on('request', (r) => seen.push(`${r.method()} ${new URL(r.url()).pathname}${new URL(r.url()).search}`));
  page.on('websocket', (w) => seen.push(`WS ${new URL(w.url()).pathname}${new URL(w.url()).search}`));
  return seen;
}

test('a copied session cookie reads nothing and starts nothing until the code is typed', async ({ browser, page }) => {
  await login(page, 'alice');
  await registerCredentials(page, 'alice');
  const chat = await newChat(page);
  await page.request.post(`${BASE()}/api/sessions/${chat}/input`, { headers: mutate, data: { text: 'a secret plan' } });
  await expect.poll(() => sent(page, chat)).toContain('You said: a secret plan');
  const other = await thief(browser, page);

  for (const path of ['me', 'projects', 'projects/demo-app', 'agents', `sessions/${chat}`, `sessions/${chat}/events`, 'me/devices', 'confirmations', 'config']) {
    const r = await other.page.request.get(`${BASE()}/api/${path}`);
    expect(r.status(), path).toBe(403);
    expect(Object.keys(await r.json())).toEqual(['error']);
  }
  for (const [path, data] of [['projects/demo-app/runs', { issueNumber: 1 }], [`sessions/${chat}/input`, { text: 'stolen' }], ['projects/demo-app/sessions', {}]] as const) {
    const r = await other.page.request.post(`${BASE()}/api/${path}`, { headers: mutate, data });
    expect(r.status(), path).toBe(403);
    expect((await r.json()).error.code).toBe('unknown_device');
  }

  // The page: one dialog, nothing behind it, no socket, and nothing that says whose session it is.
  const seen = requests(other.page);
  await other.page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await expect(dialog(other.page)).toBeVisible();
  await expectNothingShown(other.page);
  expect(await other.page.locator('body').innerHTML()).not.toMatch(/demo-app|alice|secret plan/);
  await expect(other.page.getByRole('dialog')).toHaveCount(1);
  expect(seen.filter((r) => r.startsWith('WS'))).toEqual([]);
  // A socket opened by hand is refused too.
  expect(
    await other.page.evaluate(
      (id) =>
        Promise.all(
          ['/api/ws/feed', `/api/ws/sessions/${id}?after=0`].map(
            (p) => new Promise((done) => { const w = new WebSocket(`ws://${location.host}${p}`); w.onopen = () => done('open'); w.onclose = (e) => done(e.code); }),
          ),
        ),
      chat,
    ),
  ).toEqual([1006, 1006]);

  // Put aside: it does not come back by itself, and nothing goes on in the background.
  await dialog(other.page).getByRole('button', { name: 'Cancel' }).click();
  await expect(dialog(other.page).getByRole('button', { name: 'Type the code' })).toBeVisible();
  const quiet = seen.length;
  await other.page.waitForTimeout(12_000);
  await expect(dialog(other.page).getByRole('button', { name: 'Type the code' })).toBeVisible();
  await expectNothingShown(other.page);
  expect(seen.slice(quiet)).toEqual([]);

  await dialog(other.page).getByRole('button', { name: 'Type the code' }).click();
  // A code of an hour ago is a wrong one.
  await typeCode(other.page, totpAt(readState().secrets.alice, Math.floor(Date.now() / 30_000) - 120));
  await expect(dialog(other.page).getByRole('alert')).toContainText('not valid');
  await expectNothingShown(other.page);
  // The right one: everything loads without a reload, live events too.
  await typeCode(other.page, await freshCode('alice'));
  await expect(dialog(other.page)).toBeHidden();
  await expect(log(other.page)).toContainText('You said: a secret plan');
  await expect(other.page.locator('.issue-list .issue').first()).toBeVisible();
  await prompt(other.page).fill('from the new computer');
  await prompt(other.page).press('Enter');
  await expect(log(other.page)).toContainText('You said: from the new computer');
  expect(seen.filter((r) => r === `GET /p/demo-app?session=${chat}`)).toHaveLength(1);

  // Known from now on, also after a reload.
  await other.page.reload();
  await expect(log(other.page)).toContainText('You said: from the new computer');
  await expect(dialog(other.page)).toBeHidden();
  await other.context.close();
});

test('a computer forgotten while its page is open: the page goes, what was typed stays', async ({ browser, page }) => {
  await login(page, 'alice');
  const chat = await newChat(page);
  const other = await thief(browser, page);
  await other.page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await typeCode(other.page, await freshCode('alice'));
  const text = 'a long message that must not be lost';
  await prompt(other.page).fill(text);

  // Forgotten from the first computer, in Settings.
  await page.goto(`${BASE()}/settings`);
  const table = page.getByRole('table', { name: 'Known computers' });
  await expect(table.getByRole('row').filter({ hasText: 'this one' })).toHaveCount(1);
  const before = await table.getByRole('row').count();
  const list = (await (await page.request.get(`${BASE()}/api/me/devices`)).json()) as { createdAt: string; id: string }[];
  const newest = list.reduce((a, b) => (a.createdAt > b.createdAt ? a : b));
  expect((await page.request.delete(`${BASE()}/api/me/devices/${newest.id}`, { headers: mutate })).status()).toBe(204);
  await page.reload();
  await expect(table.getByRole('row')).toHaveCount(before - 1);

  // The live connection ends at once, so the page finds out by itself.
  await expect(dialog(other.page)).toBeVisible();
  await expectNothingShown(other.page);
  await typeCode(other.page, await freshCode('alice'));
  await expect(dialog(other.page)).toBeHidden();
  await expect(prompt(other.page)).toHaveValue(text);
  await prompt(other.page).press('Enter');
  await expect(log(other.page)).toContainText(`You said: ${text}`);
  expect((await sent(page, chat)).split(`"text":"${text}"`).length - 1, 'sent once').toBe(1);

  // Signing out from the dialog ends in the login page, not in an error.
  await other.page.evaluate(() => new Promise((ok) => (indexedDB.deleteDatabase('agern').onsuccess = ok)));
  await other.page.reload();
  await dialog(other.page).getByRole('button', { name: 'Cancel' }).click();
  // Ends this copy of the session, which is the suite's own.
  await other.page.route('**/api/auth/logout', (r) => r.fulfill({ status: 204 }));
  await other.context.clearCookies();
  await dialog(other.page).getByRole('button', { name: 'Sign out' }).click();
  await expect(other.page.locator('#u')).toBeVisible();
  await expect(dialog(other.page)).toBeHidden();
  await other.context.close();
});

test('a page open while the server restarts goes on by itself, without a code', async ({ page }) => {
  await login(page, 'alice');
  const chat = await newChat(page);
  await page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  await prompt(page).fill('typed before the restart');
  await expect(page.locator('.live-count')).toHaveAttribute('title', /feed live/);
  await restartServer();
  await expect(page.locator('.live-count')).toHaveAttribute('title', /feed live/, { timeout: 30_000 });
  await expect(dialog(page)).toBeHidden();
  await expect(prompt(page)).toHaveValue('typed before the restart');
  await prompt(page).press('Enter');
  await expect(log(page)).toContainText('You said: typed before the restart');
  await expect(dialog(page)).toBeHidden();
});

test('images and downloads work for a known computer, and no address carries a proof', async ({ page }) => {
  await login(page, 'alice');
  const chat = await newChat(page);
  const seen = requests(page);
  await page.goto(`${BASE()}/p/demo-app?session=${chat}`);
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==', 'base64');
  await page.locator('.prompt input[type=file]').setInputFiles([
    { name: 'dot.png', mimeType: 'image/png', buffer: png },
    { name: 'note.txt', mimeType: 'text/plain', buffer: Buffer.from('hello') },
  ]);
  await expect(page.locator('.att-chip-bar')).toHaveCount(0);
  await prompt(page).fill('look');
  await page.getByRole('button', { name: 'Send (Enter)' }).click();
  const img = log(page).locator('.t-att-img img');
  await expect(img).toHaveAttribute('src', /^blob:/);
  await expect.poll(() => img.evaluate((i: HTMLImageElement) => i.naturalWidth)).toBe(1);
  const [small] = await Promise.all([page.waitForEvent('download'), log(page).locator('.t-att-file').click()]);
  expect(small.suggestedFilename()).toBe('note.txt');

  // A project file is saved by the browser itself, straight from the server.
  const content = Buffer.alloc(3_000_000, 'x');
  const created = await (await page.request.post(`${BASE()}/api/projects/demo-app/file-uploads`, { headers: mutate, data: { name: 'big.bin', size: content.length } })).json();
  await page.request.put(`${BASE()}/api/projects/demo-app/file-uploads/${created.id}?offset=0`, { headers: { ...mutate, 'Content-Type': 'application/octet-stream' }, data: content });
  const file = await (await page.request.post(`${BASE()}/api/projects/demo-app/file-uploads/${created.id}/complete`, { headers: mutate })).json();
  await page.request.put(`${BASE()}/api/projects/demo-app/files/${file.id}`, { headers: mutate, data: { downloadable: true } });
  await page.goto(`${BASE()}/p/demo-app/files`);
  const [big] = await Promise.all([page.waitForEvent('download'), page.getByRole('link', { name: 'Download big.bin' }).click()]);
  expect(big.suggestedFilename()).toBe('big.bin');
  expect(big.url()).toBe(`${BASE()}/api/projects/demo-app/files/${file.id}/content`);
  expect(readFileSync(await big.path()).equals(content)).toBe(true);
  await expect(page.getByRole('link', { name: 'Download big.bin' })).toBeVisible();
  await page.request.delete(`${BASE()}/api/projects/demo-app/files/${file.id}`, { headers: mutate });

  // The key's id is in one address only, where it proves nothing.
  const key = await page.evaluate(async () => {
    const db = await new Promise<IDBDatabase>((ok) => { const o = indexedDB.open('agern', 1); o.onsuccess = () => ok(o.result); });
    const pair = await new Promise<CryptoKeyPair>((ok) => { const r = db.transaction('keys').objectStore('keys').get('device'); r.onsuccess = () => ok(r.result); });
    db.close();
    return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', await crypto.subtle.exportKey('spki', pair.publicKey))), (b) => b.toString(16).padStart(2, '0')).join('');
  });
  expect(seen.filter((r) => r.startsWith('WS')).length).toBeGreaterThan(0);
  expect(seen.filter((r) => r.includes(key) && !/^GET \/api\/(auth\/device|me\/devices)\?key=[0-9a-f]{64}$/.test(r))).toEqual([]);
});

test('the dialog gives password managers what the login page does', async ({ browser, page }) => {
  await login(page, 'alice');
  await page.goto(`${BASE()}/settings`);
  await expect(page.locator('.topbar')).toBeVisible();
  const other = await thief(browser, page);
  await other.page.goto(BASE());
  await expect(dialog(other.page).locator('form input[autocomplete=username]')).toHaveCount(0);
  await other.page.evaluate(() => localStorage.setItem('agern.username', 'alice'));
  await other.page.reload();
  await expect(dialog(other.page).locator('form input[name=username][autocomplete=username]')).toHaveValue('alice');
  const code = dialog(other.page).locator('form input[autocomplete=one-time-code]');
  await expect(code).toHaveAttribute('name', 'one-time-code');
  await expect(code).toBeFocused();
  // Not modal, or nothing an extension adds to the page could be clicked.
  expect(await dialog(other.page).evaluate((d) => d.matches(':modal'))).toBe(false);
  await other.page.evaluate(() => {
    const b = document.createElement('button');
    b.textContent = 'fill in';
    b.style.cssText = 'position:fixed;top:0;left:0;z-index:2147483647';
    b.onclick = () => (b.textContent = 'clicked');
    document.body.append(b);
  });
  await other.page.getByRole('button', { name: 'fill in' }).click();
  await expect(other.page.getByRole('button', { name: 'clicked' })).toBeVisible();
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
  await typeCode(other.page, await freshCode('alice'));
  await prompt(other.page).fill('without storage');
  await prompt(other.page).press('Enter');
  await expect(log(other.page)).toContainText('You said: without storage');
  await prompt(other.page).fill('still known');
  await prompt(other.page).press('Enter');
  await expect(log(other.page)).toContainText('You said: still known');

  await other.page.reload();
  await expect(dialog(other.page)).toBeVisible();
  await other.context.close();
});
