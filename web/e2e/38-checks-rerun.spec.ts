import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, registerCredentials } from './support';

// Failed checks Agern re-runs once (docs/ARCHITECTURE.md §6 "Checks before a merge"): the fake GitHub reads the checks of
// a branch's head from <dataDir>/fake-github-checks/<repo>/<branch>.json. Once Agern asked it to re-run a workflow run of
// the branch, it reports the file's `rerun` block instead of the top-level checks.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const pill = (page: Page) => page.locator('.rh-title .pill');

type WorkflowRun = { id: number; name: string; workflow_id: number; status: string; conclusion?: string };
type Checks = { workflowRuns: WorkflowRun[]; rerun?: { workflowRuns: WorkflowRun[] } };

function setChecks(branch: string, checks: Checks) {
  const dir = process.env.E2E_DATA_DIR;
  if (!dir) throw new Error('E2E_DATA_DIR is not set (run through npm run e2e)');
  const file = join(dir, 'fake-github-checks', 'demo-app', `${branch}.json`);
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, JSON.stringify(checks));
}

/** Starts a slow run (every stage ~1.5 s) and sets [checks] on its branch as soon as it has one, before the approver. */
async function startRun(page: Page, title: string, checks: Checks): Promise<{ id: string; branch: string }> {
  const issue = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title, body: 'Gated by checks. fake:slow', kind: 'task' } });
  expect(issue.status()).toBe(201);
  const started = await page.request.post(`${BASE()}/api/projects/demo-app/runs`, { headers: mutate, data: { issueNumber: (await issue.json()).number } });
  expect(started.status(), await started.text()).toBe(201);
  const id = (await started.json()).id as string;
  let branch: string | null = null;
  await expect
    .poll(async () => {
      branch = ((await (await page.request.get(`${BASE()}/api/runs/${id}`)).json()) as { branch: string | null }).branch;
      return branch;
    }, { intervals: [100] })
    .not.toBeNull();
  setChecks(branch!, checks);
  await page.goto(`${BASE()}/p/demo-app/runs/${id}`);
  return { id, branch: branch! };
}

const manual = { id: 501, name: 'Manual (screenshots and PDF)', workflow_id: 7 };

test('a cancelled check is re-run once: the run keeps waiting, says so, and merges once it passes', async ({ page }) => {
  test.setTimeout(150_000);
  await login(page, 'alice');
  await registerCredentials(page, 'alice');
  const { branch } = await startRun(page, `Re-runs a cancelled check ${tag}`, {
    workflowRuns: [{ ...manual, status: 'completed', conclusion: 'cancelled' }],
    rerun: { workflowRuns: [{ ...manual, status: 'in_progress' }] },
  });

  await expect(pill(page)).toHaveText('waiting for checks', { timeout: 60_000 });
  const note = page.getByRole('note', { name: 'Checks re-run by Agern' });
  await expect(note).toContainText('Manual (screenshots and PDF) was cancelled; re-ran it once');

  // Green: merged without anyone approving again (the next poll, at most 30 s later); the note stays.
  setChecks(branch, { workflowRuns: [{ ...manual, status: 'completed', conclusion: 'success' }] });
  await expect(pill(page)).toHaveText('merged', { timeout: 60_000 });
  await expect(note).toContainText('Manual (screenshots and PDF) was cancelled; re-ran it once');
});
