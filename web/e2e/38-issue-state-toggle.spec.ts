import { expect, test, type Page, type Route } from 'playwright/test';
import { BASE, login, mutate } from './support';

// The issues panel's open/closed toggle (issue #179), with releases present so the release select sits next to it:
// a switch selects the button at once, shows the loading bar (never the other state's rows) until the new list has
// loaded, and both radiogroups follow the WAI-ARIA radio pattern (one tab stop, arrow keys move and select).
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const openTitle = `Toggle open ${tag}`;
const closedTitle = `Toggle closed ${tag}`;
const CLOSED_URL = '**/api/projects/demo-app/issues?state=closed';

const panel = (page: Page) => page.locator('.panel--issues');
const issueRows = (page: Page) => page.locator('.panel--issues .issue-list .issue');
const group = (page: Page, name: string) => page.getByRole('radiogroup', { name });
const stateRadio = (page: Page, s: string) => group(page, 'Issue state').getByRole('radio', { name: s, exact: true });
const kindRadio = (page: Page, k: string) => group(page, 'Issue kind').getByRole('radio', { name: new RegExp(`^${k}\\b`) });

/** A closed issue to list when the fake GitHub has none left (earlier specs normally close some). */
let stubClosed = false;

test.beforeAll(async ({ browser }) => {
  const page = await browser.newPage();
  await login(page, 'alice');
  const rel = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name: `toggle-${tag}` } });
  expect(rel.status()).toBe(201);
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title: openTitle, body: '', kind: 'task' } });
  expect(r.status()).toBe(201);
  const closed = await page.request.get(`${BASE()}/api/projects/demo-app/issues?state=closed`);
  expect(closed.status()).toBe(200);
  stubClosed = ((await closed.json()) as unknown[]).length === 0;
  await page.close();
});

/** Serves a stubbed closed list when the backend has no closed issue; otherwise passes the request through. */
async function closedList(route: Route) {
  if (!stubClosed) return route.continue();
  const now = new Date().toISOString();
  return route.fulfill({
    json: [
      {
        number: 90001,
        title: closedTitle,
        state: 'closed',
        kind: 'bug',
        labels: [],
        author: 'alice',
        assignees: [],
        comments: 0,
        createdAt: now,
        updatedAt: now,
        htmlUrl: 'https://example.invalid/1',
        activeRunId: null,
        release: null,
        imageCount: 0,
      },
    ],
  });
}

async function openProject(page: Page, width = 1440) {
  await login(page, 'alice');
  await page.setViewportSize({ width, height: width <= 760 ? 800 : 900 });
  await page.goto(`${BASE()}/p/demo-app`);
  if (width <= 760) await page.getByRole('tab', { name: 'issues' }).click();
  await expect(panel(page).getByRole('combobox', { name: 'Release', exact: true })).toBeVisible();
  await expect(issueRows(page).filter({ hasText: openTitle })).toHaveCount(1);
}

async function expectState(page: Page, s: 'open' | 'closed') {
  const other = s === 'open' ? 'closed' : 'open';
  await expect(stateRadio(page, s)).toHaveAttribute('aria-checked', 'true');
  await expect(stateRadio(page, s)).toHaveClass(/is-on/);
  await expect(stateRadio(page, other)).toHaveAttribute('aria-checked', 'false');
}

/** The closed list: at least one row, none of them open (no checkbox, no Start run), the new open issue absent. */
async function expectClosedList(page: Page) {
  await expect(issueRows(page).first()).toBeVisible();
  await expect(issueRows(page).filter({ hasText: openTitle })).toHaveCount(0);
  await expect(issueRows(page).locator('.issue-check')).toHaveCount(0);
  await expect(issueRows(page).getByRole('button', { name: /Start run/ })).toHaveCount(0);
}

async function mouseRoundTrip(page: Page) {
  await stateRadio(page, 'closed').click();
  await expectState(page, 'closed');
  await expectClosedList(page);
  await stateRadio(page, 'open').click();
  await expectState(page, 'open');
  await expect(issueRows(page).filter({ hasText: openTitle })).toHaveCount(1);
  await expect(issueRows(page).filter({ hasText: openTitle }).locator('.issue-check')).toHaveCount(1);
}

test('clicking closed and open switches the list', async ({ page }) => {
  await page.route(CLOSED_URL, closedList);
  await openProject(page);
  // The click lands on the button itself, not on the release select or another layer.
  const hit = await stateRadio(page, 'closed').evaluate((b) => {
    const r = b.getBoundingClientRect();
    return document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2) === b;
  });
  expect(hit).toBe(true);
  await mouseRoundTrip(page);
});

test('clicking the selected button does not reload the list', async ({ page }) => {
  await openProject(page);
  let requests = 0;
  page.on('request', (r) => {
    if (r.url().includes('/api/projects/demo-app/issues')) requests++;
  });
  await stateRadio(page, 'open').click();
  await expectState(page, 'open');
  await page.waitForTimeout(300);
  expect(requests).toBe(0);
  await expect(panel(page).getByRole('status')).toHaveCount(0);
});

test('while the closed list loads, no open row is shown', async ({ page }) => {
  let release!: () => void;
  const held = new Promise<void>((r) => (release = r));
  await page.route(CLOSED_URL, async (route) => {
    await held;
    await closedList(route);
  });
  await openProject(page);
  await stateRadio(page, 'closed').click();
  await expectState(page, 'closed');
  await expect(issueRows(page)).toHaveCount(0);
  await expect(panel(page).getByRole('status')).toBeVisible();
  await expect(panel(page).getByText(/^No closed/)).toHaveCount(0);
  release();
  await expectClosedList(page);
  await expect(panel(page).getByRole('status')).toHaveCount(0);
});

test('a failing closed list shows the error, not the open rows', async ({ page }) => {
  let fail = true;
  await page.route(CLOSED_URL, (route) => (fail ? route.fulfill({ status: 502, json: { error: 'GitHub is down' } }) : closedList(route)));
  await openProject(page);
  await stateRadio(page, 'closed').click();
  await expectState(page, 'closed');
  const box = panel(page).getByText('Something went wrong');
  await expect(box).toBeVisible();
  await expect(issueRows(page)).toHaveCount(0);
  fail = false;
  await panel(page).getByRole('button', { name: 'Retry' }).click();
  await expectClosedList(page);
  await expect(box).toHaveCount(0);
});

test('keyboard: arrows move and select, Space selects, one tab stop per group', async ({ page }) => {
  await page.route(CLOSED_URL, closedList);
  await openProject(page);
  const open = stateRadio(page, 'open');
  const closed = stateRadio(page, 'closed');
  await expect(open).toHaveAttribute('tabindex', '0');
  await expect(closed).toHaveAttribute('tabindex', '-1');

  await open.focus();
  await page.keyboard.press('ArrowRight');
  await expect(closed).toBeFocused();
  await expectState(page, 'closed');
  await expectClosedList(page);
  await expect(closed).toHaveAttribute('tabindex', '0');
  await expect(open).toHaveAttribute('tabindex', '-1');

  await page.keyboard.press('ArrowLeft');
  await expect(open).toBeFocused();
  await expectState(page, 'open');
  await expect(issueRows(page).filter({ hasText: openTitle })).toHaveCount(1);

  // Wraps around.
  await page.keyboard.press('ArrowLeft');
  await expect(closed).toBeFocused();
  await expectState(page, 'closed');
  await page.keyboard.press('End');
  await expect(closed).toBeFocused();
  await page.keyboard.press('Home');
  await expect(open).toBeFocused();
  await expectState(page, 'open');

  // One tab stop: Tab leaves the group instead of moving to "closed".
  await open.click();
  await page.keyboard.press('Tab');
  await expect(closed).not.toBeFocused();
  await expect(open).not.toBeFocused();
  // Shift+Tab from the state group goes to the kind group's checked radio, not through every kind.
  await open.focus();
  await page.keyboard.press('Shift+Tab');
  await expect(kindRadio(page, 'all')).toBeFocused();

  // Space selects the focused radio (native button behaviour).
  await closed.focus();
  await page.keyboard.press('Space');
  await expectState(page, 'closed');
  await expectClosedList(page);
});

test('keyboard on the kind segment', async ({ page }) => {
  await openProject(page);
  const all = kindRadio(page, 'all');
  await expect(all).toHaveAttribute('aria-checked', 'true');
  for (const k of ['feature', 'bug', 'task']) await expect(kindRadio(page, k)).toHaveAttribute('tabindex', '-1');
  await all.focus();
  await page.keyboard.press('ArrowRight');
  await expect(kindRadio(page, 'feature')).toBeFocused();
  await expect(kindRadio(page, 'feature')).toHaveAttribute('aria-checked', 'true');
  await page.keyboard.press('ArrowDown');
  await expect(kindRadio(page, 'bug')).toHaveAttribute('aria-checked', 'true');
  await page.keyboard.press('End');
  await expect(kindRadio(page, 'task')).toHaveAttribute('aria-checked', 'true');
  await page.keyboard.press('ArrowRight');
  await expect(all).toBeFocused();
  await expect(all).toHaveAttribute('aria-checked', 'true');
  await expect(issueRows(page).filter({ hasText: openTitle })).toHaveCount(1);
});

test('clicking closed and open switches the list at narrow width', async ({ page }) => {
  await page.route(CLOSED_URL, closedList);
  await openProject(page, 390);
  await mouseRoundTrip(page);
});
