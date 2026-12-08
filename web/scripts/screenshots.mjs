// Screenshot tour of the mock app. Usage (from web/):
//   npm run dev:mock -- --host 127.0.0.1 --port 5174 --strictPort &
//   npm run shots -- [outDir] [baseUrl]          (defaults: screenshots, http://localhost:5174)
//
// Writes NN-name-desktop.png (1440×900, device scale 2) and NN-name-phone.png (390×844, scale 2) per shot,
// plus logo.png (the Agern logo at 512 px, transparent) for the manual's title page. ONLY=<substring>
// runs only the shots whose name contains it. CHROMIUM_PATH=<binary> uses a specific Chromium build.
//
// Exit status: 0 when every shot succeeded, 1 when any failed (a navigation or selector error, a timeout, a
// target missing from the mock data, or a failed self-check such as 35-run-retry-unlisted); the failed names are
// listed at the end and each failure leaves NN-name-size-error.png.
// Console errors of the page are only reported, never a failure.
//
// The getting-started manual (docs/manual/) includes these files: scripts/manual.sh runs this tour into
// build/manual/screenshots/, which is where the manual's \screenshot macro looks for them. A shot the
// manual uses must keep its name.
import { mkdirSync } from 'node:fs';
import { chromium } from 'playwright';

const out = process.argv[2] ?? 'screenshots';
const base = process.argv[3] ?? 'http://localhost:5174';
mkdirSync(out, { recursive: true });

const browser = await chromium.launch(process.env.CHROMIUM_PATH ? { executablePath: process.env.CHROMIUM_PATH } : {});
const sizes = { desktop: { width: 1440, height: 900 }, phone: { width: 390, height: 844 } };
const only = process.env.ONLY;
const failed = [];

// The top bar's "mock" badge is not part of the real app: hidden in every shot.
const HIDE_MOCK_FLAG = () => {
  const add = () => {
    const s = document.createElement('style');
    s.textContent = '.mock-flag { display: none !important; }';
    document.head.appendChild(s);
  };
  if (document.head) add();
  else document.addEventListener('DOMContentLoaded', add);
};

/**
 * One screenshot. Options: `full` (the whole page), `element` (a selector: only that element, via
 * locator.screenshot()), `clip` ({ x, y, width, height } in CSS pixels of the viewport), `height` (a taller
 * viewport, so that a tall element fits without the sticky top bar covering part of it), `check` (a self-check:
 * fn asserts what it needs and nothing is captured on success; a failure is reported like a failed shot).
 */
async function shot(name, size, fn, { full = false, element = null, clip = null, height = null, check = false } = {}) {
  if (only && !name.includes(only)) return;
  const viewport = height ? { ...sizes[size], height } : sizes[size];
  const ctx = await browser.newContext({ viewport, deviceScaleFactor: 2, reducedMotion: 'no-preference' });
  await ctx.addInitScript(HIDE_MOCK_FLAG);
  const page = await ctx.newPage();
  const errors = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => m.type() === 'error' && errors.push(m.text()));
  const path = `${out}/${name}-${size}.png`;
  try {
    await fn(page);
    if (!check) {
      await page.waitForTimeout(400);
      if (element) await page.locator(element).first().screenshot({ path, timeout: 15000 });
      else await page.screenshot({ path, fullPage: full, clip: clip ?? undefined });
    }
    console.log(`ok  ${name}-${size}${errors.length ? `  (console: ${errors.join(' | ').slice(0, 200)})` : ''}`);
  } catch (e) {
    failed.push(`${name}-${size}`);
    console.log(`ERR ${name}-${size}: ${e.message.split('\n')[0]}`);
    await page.screenshot({ path: `${out}/${name}-${size}-error.png` }).catch(() => {});
  }
  await ctx.close();
}

const go = (path) => async (page) => {
  await page.goto(base + path);
  await page.waitForLoadState('networkidle');
  await page.waitForTimeout(900);
};
const login = async (page, user, path = '/login?mock=loggedout') => {
  await page.goto(base + path);
  await page.fill('#u', user);
  await page.fill('#p', 'pw');
  await page.click('button:has-text("Continue")');
  await page.waitForTimeout(500);
};
const typeCode = async (page, code) => {
  await page.locator('.code-input input').first().click();
  await page.keyboard.type(code, { delay: 30 });
  await page.waitForTimeout(700);
};

// Run and release ids are random per page load (the mock creates them anew), so no URL of a run or release page
// is stable. The tour loads the project page, looks the id up in the mock data through `window.__agernMock` (a
// hook that only exists in mock mode, see web/src/mock/index.ts), and navigates inside the loaded page with
// pushState + popstate, which React Router follows. It never picks a run or release by its position in a list:
// the project page shows only the 12 newest runs, so newly seeded runs would push older targets out of it.
const mock = async (page) => {
  try {
    await page.waitForFunction(() => !!window.__agernMock, null, { timeout: 10000 });
  } catch {
    throw new Error('window.__agernMock is missing: is the app running in mock mode (npm run dev:mock)?');
  }
};
/** Client-side navigation inside the loaded app (a page load would create new ids). */
const spa = (page, path) =>
  page.evaluate((to) => {
    history.pushState({}, '', to);
    dispatchEvent(new PopStateEvent('popstate'));
  }, path);
/** Loads the project page of [repo] and waits for the mock hook; returns the time the page had loaded. */
const loadProject = async (page, repo, scenario, settled) => {
  const path = `/p/${repo}${scenario ? `?mock=${scenario}` : ''}`;
  if (settled) await go(path)(page);
  else await page.goto(base + path);
  const loaded = Date.now();
  await mock(page);
  return loaded;
};
/**
 * Opens the run page of the newest run of issue [issue] in [repo] (with [status], any status when omitted); [title]
 * must occur in the run's issue title. Without `at`, the project page settles first (networkidle) and the run page
 * gets 800 ms; with `at`, the run page is ready `at` ms after the page load, so a live run shows a known state.
 * `prepare(page)` runs on the loaded project page before the lookup (the self-check seeds runs there).
 */
const openRun = async (page, { repo, issue, status = null, title = null, scenario = null, at = null }, prepare = null) => {
  const loaded = await loadProject(page, repo, scenario, at == null);
  if (prepare) await prepare(page);
  const runs = await page.evaluate((r) => window.__agernMock.runs(r), repo);
  const what = `run #${issue}${status ? ` (${status})` : ''}`;
  const run = runs.find((r) => r.issueNumber === issue && (!status || r.status === status));
  if (!run) throw new Error(`${what} not found in mock data (${repo})`);
  if (title && !run.issueTitle.includes(title)) throw new Error(`${what} of ${repo} is "${run.issueTitle}", expected "${title}"`);
  await spa(page, `/p/${repo}/runs/${run.id}`);
  await page.waitForSelector('[aria-label="Pipeline diagram"]', { timeout: 10000 });
  await page.waitForTimeout(at == null ? 800 : Math.max(0, loaded + at - Date.now()));
};
/** Opens the page of the release named [name] (exactly) in [repo]. */
const openRelease = async (page, repo, name) => {
  await loadProject(page, repo, null, true);
  const releases = await page.evaluate((r) => window.__agernMock.releases(r), repo);
  const rel = releases.find((r) => r.name === name);
  if (!rel) throw new Error(`release ${name} not found in mock data (${repo})`);
  await spa(page, `/p/${repo}/releases/${rel.id}`);
  await page.waitForSelector('.release-issues', { timeout: 10000 });
  await page.waitForTimeout(600);
};
/** The first element matching [selector], once visible; fails with "<what> not found on <path>" within 10 s. */
const need = async (page, selector, what) => {
  const loc = page.locator(selector).first();
  try {
    await loc.waitFor({ state: 'visible', timeout: 10000 });
  } catch {
    throw new Error(`${what} not found on ${new URL(page.url()).pathname}`);
  }
  return loc;
};
// The live runs as the agents page used to open them: about 2.7 s after the page load (1.2 s there, 1.5 s on the run).
const LIVE = 2700;
const savedCarts = (p) => openRun(p, { repo: 'web-shop', issue: 42, title: 'Saved carts', at: LIVE });
const newProvider = (p) => openRun(p, { repo: 'billing-service', issue: 17, status: 'needs_human', title: 'new provider', at: LIVE });
const stageNode = (page, role) => page.locator(`[aria-label="Pipeline diagram"] [role="button"][aria-label^="${role}:" i]`).first();

for (const size of ['desktop', 'phone']) {
  await shot('01-login', size, go('/login?mock=loggedout'));
  await shot('02-login-totp', size, async (p) => login(p, 'alice'));
  await shot('03-login-enroll', size, async (p) => login(p, 'carl'), { full: true });
  await shot('04-login-recovery-codes', size, async (p) => {
    await login(p, 'carl');
    await typeCode(p, '123456');
  }, { full: true });
  await shot('05-login-locked', size, async (p) => {
    await login(p, 'dora');
    await typeCode(p, '123456');
  });
  await shot('06-projects', size, go('/'), { full: true });
  await shot('07-projects-first-run', size, go('/?mock=fresh'), { full: true });
  await shot('08-project', size, go('/p/web-shop'));
  await shot('09-project-streaming', size, async (p) => {
    await go('/p/web-shop')(p);
    await p.locator('.prompt textarea').fill('Why are the cart tests failing?');
    await p.keyboard.press('Enter');
    await p.waitForTimeout(2600);
  });
  await shot('10-project-autocomplete', size, async (p) => {
    await go('/p/web-shop')(p);
    await p.locator('.prompt textarea').fill('/fa');
    await p.waitForTimeout(200);
  });
  if (size === 'phone') {
    await shot('11-project-issues-tab', size, async (p) => {
      await go('/p/web-shop')(p);
      await p.click('.project-tabs button:has-text("issues")');
    });
    await shot('12-project-activity-tab', size, async (p) => {
      await go('/p/web-shop')(p);
      await p.click('.project-tabs button:has-text("agents")');
    });
  }
  await shot('13-project-no-claude', size, go('/p/web-shop?mock=noclaude'));
  await shot('14-observing', size, async (p) => {
    await go('/p/billing-service')(p);
    if (size === 'phone') await p.click('.project-tabs button:has-text("agents")');
    await (await need(p, '.agent-btn:has-text("bob")', 'agent of bob')).click();
    await p.waitForTimeout(2500);
  });
  await shot('15-run-live', size, async (p) => {
    await savedCarts(p);
  }, { full: true });
  await shot('16-run-live-later', size, async (p) => {
    await savedCarts(p);
    await p.waitForTimeout(16000);
  }, { full: true });
  await shot('17-run-needs-human', size, async (p) => {
    await newProvider(p);
  }, { full: true });
  await shot('18-agents', size, go('/agents'), { full: true });
  await shot('19-settings', size, go('/settings'), { full: true });
  await shot('20-settings-regenerate', size, async (p) => {
    await go('/settings')(p);
    await p.click('button:has-text("Regenerate recovery codes")');
    await typeCode(p, '654321');
  });
  await shot('21-admin', size, go('/admin'), { full: true });
  await shot('22-admin-reset-2fa', size, async (p) => {
    await go('/admin')(p);
    await (await need(p, 'tr:has-text("Bob")', 'user Bob')).locator('button:has-text("Reset 2FA")').click();
  });
  await shot('23-new-issue', size, async (p) => {
    await go('/p/web-shop')(p);
    if (size === 'phone') await p.click('.project-tabs button:has-text("issues")');
    await p.click('button:has-text("+ New")');
  });
}

// ---- Screens of the getting-started manual (desktop). Element and clipped shots keep the text legible.
const D = 'desktop';

// Settings, card by card.
await shot('24-settings-fresh', D, go('/settings?mock=fresh'));
await shot('25-settings-claude', D, go('/settings?mock=fresh'), { element: '#claude', height: 2600 });
await shot('26-settings-github', D, go('/settings'), { element: '#github', height: 2600 });
await shot('27-settings-images', D, go('/settings'), { element: '#images', height: 2600 });
await shot('28-settings-models', D, async (p) => {
  await go('/settings')(p);
  await p.waitForSelector('#models .pref-grid');
}, { element: '#models', height: 2600 });

// The project page: the icon menu (admins) and a chat message with an attachment.
await shot('29-project-icon', D, async (p) => {
  await go('/p/web-shop')(p);
  await p.click('[aria-label="Change project icon"]');
  await p.waitForSelector('.ph-icon-menu');
}, { clip: { x: 0, y: 56, width: 720, height: 250 } });
await shot('30-chat-attachment', D, async (p) => {
  await go('/p/web-shop')(p);
  // Any demo image will do as the attachment: a picture of the issue list.
  const picture = await p.locator('.panel--issues').screenshot();
  await p.setInputFiles('.panel--chat input[type="file"]', { name: 'checkout-total.png', mimeType: 'image/png', buffer: picture });
  await p.waitForSelector('.att-chips');
  await p.waitForTimeout(900);
  await p.locator('.prompt textarea').fill('The total on this screenshot is wrong. Where is it computed?');
  await p.keyboard.press('Enter');
  await p.waitForTimeout(3500);
}, { element: '.panel--chat' });

// Runs.
await shot('31-run-merged', D, async (p) => openRun(p, { repo: 'design-system', issue: 12, status: 'merged', title: 'Dark theme tokens' }));
await shot('32-run-reviewer-screenshots', D, async (p) => {
  await openRun(p, { repo: 'web-shop', issue: 53, status: 'merged', title: 'Upgrade Ktor' });
  await stageNode(p, 'ux').click();
  await p.waitForSelector('.stage-detail .shots');
}, { element: '.stage-detail' });
const startRun57 = async (p) => {
  await go('/p/web-shop')(p);
  await (await need(p, '.panel--issues li:has-text("#57")', 'issue #57')).locator('button:has-text("Start run")').click();
  await p.waitForSelector('[aria-label="Pipeline diagram"]');
  await p.waitForSelector('.chat-steer-note', { timeout: 20000 });
  await p.waitForTimeout(2500);
};
await shot('33-run-started', D, startRun57);
await shot('49-run-steer', D, startRun57, { element: '.stage-detail' });
await shot('34-run-talk', D, async (p) => {
  await newProvider(p);
  await p.click('button:has-text("Talk to the agent")');
  await p.locator('.conv-panel textarea').fill('Why did the approver escalate, and is the new provider covered by tests?');
  await p.keyboard.press('Enter');
  await p.waitForTimeout(6000);
}, { element: '.conv-panel' });
// bob's failed run: only its owner may retry it.
const RETRY_RUN = { repo: 'web-shop', issue: 44, status: 'failed', title: 'Move product images', scenario: 'observer' };
const openRetry = async (p, prepare = null) => {
  await openRun(p, RETRY_RUN, prepare);
  await p.click('button:has-text("Retry…")', { timeout: 10000 });
  await p.waitForSelector('dialog[open], [role="dialog"]', { timeout: 10000 });
  await p.waitForTimeout(600);
};
await shot('35-run-retry', D, (p) => openRetry(p));
// Self-check: 35-run-retry still works when #44 is no longer among the 12 runs the project page lists.
// The extra runs live in the loaded page's mock, so they are seeded inside openRun, before the lookup.
await shot('35-run-retry-unlisted', D, (p) =>
  openRetry(p, async () => {
    const index = await p.evaluate(() => {
      window.__agernMock.addRuns('web-shop', 15);
      return window.__agernMock.runs('web-shop').findIndex((r) => r.issueNumber === 44 && r.status === 'failed');
    });
    if (index < 12) throw new Error('self-check is void: run #44 is still among the 12 newest runs');
  }), { check: true });

// Run pages without their long transcripts: the head and the diagram fill the viewport.
await shot('50-run-reviewing', D, savedCarts);
await shot('51-run-needs-human', D, newProvider);
await shot('52-run', 'phone', savedCarts);

// Releases.
await shot('36-project-releases', D, async (p) => {
  await go('/p/web-shop')(p);
  await p.locator('.release-list').first().scrollIntoViewIfNeeded();
}, { element: '.panel--activity' });
await shot('37-release-planning', D, async (p) => openRelease(p, 'web-shop', '1.4'), { full: true });
await shot('38-release-building', D, async (p) => openRelease(p, 'web-shop', '1.3'), { full: true });
await shot('39-release-ready', D, async (p) => openRelease(p, 'web-shop', '1.2'), { full: true });
await shot('40-release-mode', D, async (p) => openRelease(p, 'web-shop', '1.4'), { element: '.release-mode' });
await shot('41-new-release', D, async (p) => {
  await go('/p/web-shop')(p);
  await p.click('[aria-label="New release"]');
  await p.waitForSelector('#rn');
  await p.fill('#rn', '1.5');
});

// New project (the dialog on the projects overview).
await shot('53-new-project', D, async (p) => {
  await go('/')(p);
  await p.locator('.section-head').getByRole('button', { name: 'New project' }).click();
  await p.waitForSelector('#np-name');
  await p.fill('#np-name', 'returns-portal');
  await p.fill('#np-desc', 'Self-service returns for egernet.dk');
});

// The project settings behind the gear in the project header (merge policy, base branch, release tag, failed checks).
await shot('54-project-settings', D, async (p) => {
  await go('/p/web-shop')(p);
  await p.click('[aria-label="Project settings"]');
  await p.waitForSelector('.ph-settings-pop');
}, { clip: { x: 720, y: 56, width: 720, height: 240 } });

// Sandboxes.
await shot('42-sandbox-approved', D, go('/p/web-shop/sandbox'), { full: true });
await shot('43-sandbox-pending', D, go('/p/data-pipeline/sandbox'), { full: true });
await shot('44-admin-sandboxes', D, async (p) => {
  await go('/admin')(p);
  await p.waitForSelector('section[aria-labelledby="sb-h"]');
}, { element: 'section[aria-labelledby="sb-h"]' });
await shot('45-admin-users', D, async (p) => {
  await go('/admin')(p);
  await p.waitForSelector('section[aria-labelledby="u-h"] tr');
}, { element: 'section[aria-labelledby="u-h"]' });

// The top bar: the usage indicator near a limit, and the user menu with the version.
await shot('46-usage-high', D, async (p) => {
  await go('/?mock=usage-high')(p);
  await p.waitForSelector('.usage-ind');
}, { clip: { x: 720, y: 0, width: 720, height: 58 } });
await shot('47-usage-limit', D, async (p) => {
  await go('/?mock=usage-limit')(p);
  await p.waitForSelector('.usage-ind');
}, { clip: { x: 720, y: 0, width: 720, height: 58 } });
await shot('48-user-menu', D, async (p) => {
  await go('/')(p);
  await p.click('.avatar-btn');
  await p.waitForSelector('.usermenu-version');
}, { clip: { x: 1040, y: 0, width: 400, height: 260 } });

// The logo for the title page, rendered from the app's own SVG (pdfLaTeX cannot read SVG).
if (!only || 'logo'.includes(only)) {
  const ctx = await browser.newContext({ viewport: { width: 600, height: 600 } });
  const page = await ctx.newPage();
  try {
    await page.setContent(`<img id="logo" src="${base}/art/logo.svg" style="width:512px;height:512px;display:block">`);
    await page.waitForFunction(() => document.getElementById('logo')?.complete);
    await page.locator('#logo').screenshot({ path: `${out}/logo.png`, omitBackground: true });
    console.log('ok  logo');
  } catch (e) {
    failed.push('logo');
    console.log(`ERR logo: ${e.message.split('\n')[0]}`);
  }
  await ctx.close();
}

await browser.close();
if (failed.length) {
  console.log(`\n${failed.length} shot(s) failed: ${failed.join(', ')}`);
  process.exitCode = 1;
} else {
  console.log('\nall shots ok');
}
