import { expect, test, type Page } from 'playwright/test';
import { BASE, login, mutate, userContext } from './support';

// Workflow files wait for the run's owner before the first push (docs/ARCHITECTURE.md §6 "Workflow files"). The fake builder
// with "fake:workflow" commits .github/workflows/fake.yml with a hidden character.
test.describe.configure({ mode: 'serial' });

const tag = Date.now().toString(36);
const pill = (page: Page) => page.locator('.rh-title .pill');
const panel = (page: Page) => page.getByRole('region', { name: 'Allow these workflow files?' });
const BUILD = { timeout: 90_000 };

async function waitingRun(page: Page, title: string): Promise<string> {
  const issue = await page.request.post(`${BASE()}/api/projects/demo-app/issues`, { headers: mutate, data: { title, body: 'Add a workflow. fake:workflow', kind: 'task' } });
  expect(issue.status()).toBe(201);
  const r = await page.request.post(`${BASE()}/api/projects/demo-app/runs`, { headers: mutate, data: { issueNumber: (await issue.json()).number } });
  expect(r.status(), await r.text()).toBe(201);
  const id = (await r.json()).id as string;
  await page.goto(`${BASE()}/p/demo-app/runs/${id}`);
  await expect(pill(page)).toHaveText('needs human', BUILD);
  return id;
}

test('the owner sees the files and the difference, allows them, and the run goes on', async ({ page, browser }) => {
  await login(page, 'alice');
  const id = await waitingRun(page, `Workflow allowed ${tag}`);
  await expect(page.locator('.run-error')).toContainText('Not pushed: GitHub runs the workflows of a commit as soon as it is pushed');
  await expect(panel(page)).toContainText('.github/workflows/fake.yml — changed by the branch');
  await expect(panel(page)).toContainText('+on: push # all');
  await expect(panel(page).locator('pre .hidden-char')).toHaveText('U+200B');
  await expect(panel(page)).toContainText('Hidden characters');
  await expect(panel(page)).toContainText('It does not cover scripts and other code of the branch that the workflows run.');
  // Nothing is there to merge yet.
  await expect(page.getByRole('button', { name: '✓ Approve & merge' })).toBeHidden();
  expect((await (await page.request.get(`${BASE()}/api/runs/${id}`)).json()).prNumber).toBeNull();

  // Someone else can look, not decide.
  const bob = await userContext(browser, 'bob');
  await bob.page.goto(`${BASE()}/p/demo-app/runs/${id}`);
  await expect(panel(bob.page)).toContainText('Waiting for alice to decide.');
  await expect(bob.page.getByRole('button', { name: 'Allow and push' })).toBeHidden();
  await bob.context.close();

  await panel(page).getByRole('button', { name: 'Allow and push' }).click();
  await expect(panel(page)).toBeHidden();
  await expect(pill(page)).toHaveText('merged', BUILD);
});

test('rejecting ends the run, which can be continued from its commits', async ({ page }) => {
  await login(page, 'alice');
  await waitingRun(page, `Workflow rejected ${tag}`);
  await panel(page).getByRole('button', { name: 'Reject…' }).click();
  const dialog = page.getByRole('dialog', { name: 'Reject these workflow files?' });
  await expect(dialog.getByRole('button', { name: 'Keep waiting' })).toBeFocused();
  await dialog.getByRole('button', { name: 'Reject', exact: true }).click();
  await expect(pill(page)).toHaveText('failed');
  await expect(panel(page)).toBeHidden();
  await expect(page.locator('.run-error')).toContainText("did not allow the branch's workflow files");
  await page.getByRole('button', { name: 'Retry…' }).click();
  await expect(page.getByRole('dialog').getByRole('radio', { name: /Continue from the commits/ })).toBeChecked();
});
