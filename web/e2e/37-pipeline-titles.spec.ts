import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, userContext } from './support';

// Every text of every pipeline node stays inside its node's box (issue #177): the merge node draws "MERGE TO" and the
// target branch on its own line, cut in the middle when it is too long, in the wide layout and on a phone. The fake
// GitHub's demo-app has the long branch `release/2026.12-payments-hotfix` for this.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const branch = 'release/2026.12-payments-hotfix';

test.afterAll(async ({ browser }) => {
  const { context, page } = await userContext(browser, 'alice');
  await page.request.put(`${BASE()}/api/projects/demo-app/settings`, { headers: mutate, data: { mergePolicy: 'automatic' } });
  await context.close();
});

/** Texts sticking out of their node's `.pn-box`, as strings so a failure lists all of them. */
async function overflow(page: Page): Promise<string[]> {
  await page.evaluate(() => document.fonts.ready);
  return page.locator('.pipeline').evaluate((root) => {
    const out: string[] = [];
    const nodes = root.querySelectorAll('g.pn');
    if (nodes.length !== 11) out.push(`expected 11 nodes, found ${nodes.length}`);
    for (const g of Array.from(nodes)) {
      const name = (g.getAttribute('aria-label') ?? '?').split(':')[0];
      const box = g.querySelector('.pn-box')?.getBoundingClientRect();
      if (!box) {
        out.push(`${name}: no .pn-box`);
        continue;
      }
      for (const t of Array.from(g.querySelectorAll('text'))) {
        const r = t.getBoundingClientRect();
        const tol = 0.5;
        if (r.left < box.left - tol || r.right > box.right + tol || r.top < box.top - tol || r.bottom > box.bottom + tol) {
          const f = (n: number) => n.toFixed(1);
          out.push(`${name}: "${t.textContent}" [${f(r.left)},${f(r.top)} – ${f(r.right)},${f(r.bottom)}] outside [${f(box.left)},${f(box.top)} – ${f(box.right)},${f(box.bottom)}]`);
        }
      }
    }
    return out;
  });
}

async function checkMerge(page: Page) {
  const merge = page.locator(`.pipeline g[aria-label^="merge to ${branch}:"]`);
  await expect(merge).toBeVisible();
  await expect(merge.locator('title')).toContainText(`merge to ${branch}`);
  await expect(merge.locator('.pn-role')).toHaveText('MERGE TO');
  const target = (await merge.locator('.pn-target').textContent()) ?? '';
  expect(target).toContain('…');
  expect(target.length).toBeLessThan(branch.length);
  expect(branch.startsWith(target.split('…')[0])).toBe(true);
  expect(branch.endsWith(target.split('…')[1])).toBe(true);
}

test('pipeline node titles stay inside their boxes, also with a long base branch', async ({ page }) => {
  await login(page, 'alice');
  const s = await page.request.put(`${BASE()}/api/projects/demo-app/settings`, { headers: mutate, data: { mergePolicy: 'automatic', baseBranch: branch } });
  expect(s.status()).toBe(200);
  const title = `Long base branch ${tag}`;
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, {
    headers: mutate,
    data: { title, body: 'Keeps the spec-writer running. fake:hang-spec-writer', kind: 'bug' },
  });
  expect(r.status()).toBe(201);
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto(`${BASE()}/p/demo-app`);
  await page.locator('.panel--issues .issue-list .issue').filter({ hasText: title }).getByRole('button', { name: '▶ Start run' }).click();
  await expect(page).toHaveURL(/\/p\/demo-app\/runs\//);
  const runId = page.url().split('/runs/')[1].split(/[?#/]/)[0];
  try {
    await expect(page.locator('.pipeline g[aria-label^="spec-writer: running"]')).toBeVisible({ timeout: 30_000 });
    await expect(page.locator('.pipeline.pipeline--v')).toHaveCount(0);
    await checkMerge(page);
    expect(await overflow(page), 'wide layout, 1440 px').toEqual([]);

    await page.setViewportSize({ width: 390, height: 844 });
    await expect(page.locator('.pipeline.pipeline--v')).toBeVisible();
    await checkMerge(page);
    expect(await overflow(page), 'vertical layout, 390 px').toEqual([]);
  } finally {
    const c = await page.request.post(`${BASE()}/api/runs/${runId}/cancel`, { headers: mutate });
    expect([200, 409]).toContain(c.status());
  }
});
