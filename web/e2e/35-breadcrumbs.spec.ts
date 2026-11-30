import { expect, test, type Locator, type Page } from 'playwright/test';
import { BASE, login, mutate } from './support';

// Breadcrumbs below a project (issue #155): one trail per page, built from the run's release, not the history. The
// run page leads back to its release, the releases list and the project, on desktop and on phones.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const BUILD = { timeout: 90_000 };
const item = (page: Page, title: string) => page.locator('.release-order li', { hasText: title });
const trail = (page: Page) => page.getByRole('navigation', { name: 'Breadcrumb' });
const crumb = (page: Page, name: string) => trail(page).getByRole('link', { name, exact: true });
const current = (page: Page) => trail(page).locator('[aria-current="page"]');

/** Creates an open issue through the API; the body steers the fake CLI. */
async function newIssue(page: Page, title: string, body: string): Promise<number> {
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title, body, kind: 'task' } });
  expect(r.status()).toBe(201);
  return (await r.json()).number as number;
}

/** Creates a planned release with the issues in this order; returns its id. */
async function newRelease(page: Page, name: string, numbers: number[]): Promise<string> {
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name } });
  expect(r.status()).toBe(201);
  const id = (await r.json()).id as string;
  const a = await page.request.post(`${BASE()}/api/projects/demo-app/releases/assign`, { headers: mutate, data: { issueNumbers: numbers, releaseId: id } });
  expect(a.status()).toBe(200);
  return id;
}

async function startRelease(page: Page, id: string) {
  const r = await page.request.post(`${BASE()}/api/releases/${id}/start`, { headers: mutate });
  expect(r.status(), await r.text()).toBe(200);
}

async function cancelRelease(page: Page, id: string) {
  const r = await page.request.post(`${BASE()}/api/releases/${id}/cancel`, { headers: mutate });
  expect([200, 409]).toContain(r.status());
  expect((await (await page.request.get(`${BASE()}/api/releases/${id}`)).json()).status).toBe('cancelled');
}

async function openRelease(page: Page, id: string, name: string) {
  await page.goto(`${BASE()}/p/demo-app/releases/${id}`);
  await expect(page.getByRole('heading', { level: 1, name })).toBeVisible();
  await expect(page.locator('.live-count')).toHaveAttribute('title', /feed live/);
}

/** Whether the element at the centre of `l` is `l` or inside it: nothing covers it. */
async function hitAtCentre(l: Locator): Promise<boolean> {
  return l.evaluate((el) => {
    const r = el.getBoundingClientRect();
    const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
    return !!hit && (hit === el || el.contains(hit));
  });
}

// The release and its run, shared by the tests below (the release is cancelled once its run has merged; the run
// keeps its release).
const releaseName = `crumbs-${tag}`;
let releaseId = '';
let runId = '';

test('release → run → back to the release by the breadcrumb', async ({ page }) => {
  await login(page, 'alice');
  const title = `Breadcrumb issue ${tag}`;
  const number = await newIssue(page, title, 'Plain.');
  releaseId = await newRelease(page, releaseName, [number]);
  await startRelease(page, releaseId);
  await openRelease(page, releaseId, releaseName);
  await expect(item(page, title).locator('.issue-state')).toHaveText('merged', BUILD);

  await item(page, title).getByRole('link', { name: 'run' }).click();
  await expect(page).toHaveURL(/\/p\/demo-app\/runs\/[0-9a-f-]+/);
  runId = new URL(page.url()).pathname.split('/').pop()!;

  await expect(crumb(page, 'projects')).toHaveAttribute('href', '/');
  await expect(crumb(page, 'demo-app')).toHaveAttribute('href', '/p/demo-app');
  await expect(crumb(page, 'releases')).toHaveAttribute('href', '/p/demo-app#releases');
  await expect(crumb(page, releaseName)).toHaveAttribute('href', `/p/demo-app/releases/${releaseId}`);
  await expect(trail(page).getByRole('link')).toHaveCount(4);
  await expect(current(page)).toHaveText(new RegExp(`^#${number} run [0-9a-f]{8}$`));
  await expect(trail(page).getByRole('link')).toHaveText(['projects', 'demo-app', 'releases', releaseName]);

  // Desktop: every link is hit-testable and at least 24px high.
  for (const name of ['projects', 'demo-app', 'releases', releaseName]) {
    const l = crumb(page, name);
    expect(await hitAtCentre(l), name).toBe(true);
    expect((await l.boundingBox())!.height, name).toBeGreaterThanOrEqual(24);
  }
  // The collapse button is for phones only.
  await expect(trail(page).getByRole('button', { name: 'Show full path' })).toBeHidden();

  await crumb(page, releaseName).click();
  await expect(page).toHaveURL(new RegExp(`/p/demo-app/releases/${releaseId}$`));
  await expect(page.getByRole('heading', { level: 1, name: releaseName })).toBeVisible();
  // The release page's own trail.
  await expect(crumb(page, 'releases')).toHaveAttribute('href', '/p/demo-app#releases');
  await expect(current(page)).toHaveText(releaseName);
  await cancelRelease(page, releaseId);
});

test('a run opened by direct URL has the release crumb; "releases" opens the releases list', async ({ browser }) => {
  expect(runId).not.toBe('');
  const ctx = await browser.newContext({ baseURL: BASE() });
  const page = await ctx.newPage();
  await login(page, 'alice');
  await page.goto(`${BASE()}/p/demo-app/runs/${runId}?stage=builder`);
  await expect(crumb(page, releaseName)).toHaveAttribute('href', `/p/demo-app/releases/${releaseId}`);

  await crumb(page, 'releases').click();
  await expect(page).toHaveURL(/\/p\/demo-app#releases$/);
  await expect(page.locator('.panel--activity .release-list').first()).toBeInViewport();
  await expect(page.locator('#releases')).toBeInViewport();
  expect(await page.evaluate(() => document.scrollingElement!.scrollTop)).toBe(0);
  await ctx.close();
});

test('a single run has only the project as parent', async ({ page }) => {
  await login(page, 'alice');
  const number = await newIssue(page, `Breadcrumb single ${tag}`, 'Plain. fake:slow');
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/runs`, { headers: mutate, data: { issueNumber: number } });
  expect(r.status(), await r.text()).toBeLessThan(300);
  const id = (await r.json()).id as string;
  await page.goto(`${BASE()}/p/demo-app/runs/${id}`);
  await expect(current(page)).toHaveText(`#${number} run ${id.slice(0, 8)}`);
  await expect(trail(page).getByRole('link')).toHaveCount(2);
  await expect(crumb(page, 'projects')).toBeVisible();
  await expect(crumb(page, 'demo-app')).toBeVisible();
  await expect(crumb(page, 'releases')).toHaveCount(0);
  expect((await page.request.post(`${BASE()}/api/runs/${id}/cancel`, { headers: mutate })).status()).toBe(200);
});

test('phone: the trail collapses to the release and the run, and expands on demand', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true, baseURL: BASE() });
  const page = await ctx.newPage();
  await login(page, 'alice');
  await page.goto(`${BASE()}/p/demo-app/runs/${runId}`);
  const more = trail(page).getByRole('button', { name: 'Show full path' });
  await expect(more).toBeVisible();
  await expect(more).toHaveAttribute('aria-expanded', 'false');
  await expect(crumb(page, 'projects')).toBeHidden();
  await expect(crumb(page, releaseName)).toBeVisible();
  await expect(current(page)).toBeVisible();
  const rel = crumb(page, releaseName);
  expect(await hitAtCentre(rel)).toBe(true);
  expect((await rel.boundingBox())!.height).toBeGreaterThanOrEqual(36);
  expect((await more.boundingBox())!.height).toBeGreaterThanOrEqual(36);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);

  await more.tap();
  await expect(more).toHaveCount(0);
  for (const name of ['projects', 'demo-app', 'releases']) {
    await expect(crumb(page, name)).toBeVisible();
    expect(await hitAtCentre(crumb(page, name)), name).toBe(true);
  }
  await expect(crumb(page, 'projects')).toBeFocused();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);

  await rel.tap();
  await expect(page).toHaveURL(new RegExp(`/p/demo-app/releases/${releaseId}$`));
  await expect(page.getByRole('heading', { level: 1, name: releaseName })).toBeVisible();
  // The release page collapses to its parent, the releases list; the expanded state did not carry over.
  await expect(trail(page).getByRole('button', { name: 'Show full path' })).toBeVisible();
  await expect(crumb(page, 'releases')).toBeVisible();

  // "releases" on a phone opens the agents & runs tab at the Releases section; the document does not scroll.
  await crumb(page, 'releases').tap();
  await expect(page).toHaveURL(/\/p\/demo-app#releases$/);
  await expect(page.getByRole('tab', { name: /agents & runs/ })).toHaveAttribute('aria-selected', 'true');
  await expect(page.locator('#releases')).toBeInViewport();
  expect(await page.evaluate(() => document.scrollingElement!.scrollTop)).toBe(0);
  // The hash does not pin the tab.
  await page.getByRole('tab', { name: 'issues' }).click();
  await expect(page.getByRole('tab', { name: 'issues' })).toHaveAttribute('aria-selected', 'true');
  await ctx.close();
});

// The server allows release names of up to 50 characters (ReleaseService.validName).
test('phone: a long release name does not make the page scroll sideways', async ({ browser }) => {
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 2, isMobile: true, hasTouch: true, baseURL: BASE() });
  const page = await ctx.newPage();
  await login(page, 'alice');
  const name = `long-${tag}-`.padEnd(50, 'x');
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/releases`, { headers: mutate, data: { name } });
  expect(r.status()).toBe(201);
  const id = (await r.json()).id as string;
  await page.goto(`${BASE()}/p/demo-app/releases/${id}`);
  await expect(current(page)).toHaveText(name);
  await expect(current(page)).toHaveAttribute('title', name);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
  await trail(page).getByRole('button', { name: 'Show full path' }).tap();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
  expect((await page.request.delete(`${BASE()}/api/releases/${id}`, { headers: mutate })).status()).toBeLessThan(300);
  await ctx.close();
});

test('keyboard: Tab walks the crumbs in order and Enter follows one', async ({ page }) => {
  await login(page, 'alice');
  await page.goto(`${BASE()}/p/demo-app/runs/${runId}`);
  await expect(crumb(page, releaseName)).toBeVisible();
  await crumb(page, 'projects').focus();
  for (const name of ['demo-app', 'releases', releaseName]) {
    await page.keyboard.press('Tab');
    await expect(crumb(page, name)).toBeFocused();
    // The focus ring is drawn.
    expect(await crumb(page, name).evaluate((el) => getComputedStyle(el).boxShadow), name).not.toBe('none');
  }
  await page.keyboard.press('Enter');
  await expect(page).toHaveURL(new RegExp(`/p/demo-app/releases/${releaseId}$`));
  await expect(page.getByRole('heading', { level: 1, name: releaseName })).toBeVisible();
});

test('the other pages below a project share the trail', async ({ page }) => {
  await login(page, 'alice');
  for (const sub of ['sandbox', 'files']) {
    await page.goto(`${BASE()}/p/demo-app/${sub}`);
    await expect(trail(page)).toHaveText(`projects/demo-app/${sub}`);
    await expect(trail(page).getByRole('link')).toHaveCount(2);
    await expect(current(page)).toHaveText(sub);
  }
  await page.goto(`${BASE()}/p/demo-app`);
  await expect(page.locator('.ph-title').getByRole('navigation', { name: 'Breadcrumb' }).getByRole('link', { name: 'projects' })).toHaveAttribute('href', '/');
  await expect(page.locator('.ph-title .project-icon')).toBeVisible();
});
