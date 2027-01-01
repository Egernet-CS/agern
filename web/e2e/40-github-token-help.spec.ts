import { expect, test, type Page } from 'playwright/test';
import { BASE, login, registerCredentials } from './support';

// The GitHub token help page (docs/ARCHITECTURE.md §10, /help/github-token). Carol's token is removed and replaced
// here, so the spec runs after every other one that uses her, and her default fake token is restored at the end.
test.describe.configure({ mode: 'serial' });

const SECTIONS = [
  'Seeing projects in the organization',
  'Chat, issues and labels',
  'Runs: branches and pull requests',
  'Review runs: pull requests opened by a person',
  'Changing .github/workflows/*',
  'Checks before a merge',
  'Re-running failed checks',
  'Releases: branches, tags and GitHub releases',
  'Creating a new project',
];

async function setToken(page: Page, token: string) {
  await page.goto(`${BASE()}/settings#github`);
  const gh = page.locator('#github');
  await gh.getByLabel('Personal access token').fill(token);
  await gh.getByRole('button', { name: /^(Save|Replace)$/ }).click();
  await expect(gh.getByText('connected as @carol')).toBeVisible();
}

test('without a token: Settings links to the page, which says no token is saved', async ({ page }) => {
  await login(page, 'carol');
  await page.goto(`${BASE()}/settings#github`);
  const gh = page.locator('#github');
  const remove = gh.getByRole('button', { name: 'Remove' });
  await expect(gh.getByLabel('Personal access token')).toBeVisible();
  if (await remove.isVisible()) await remove.click();
  await expect(gh.getByText('not set — you see no projects')).toBeVisible();

  await gh.getByRole('link', { name: 'Which permissions does my token need?' }).click();
  await expect(page).toHaveURL(`${BASE()}/help/github-token`);
  await expect(page.getByRole('heading', { level: 1, name: 'GitHub token permissions' })).toBeVisible();
  await expect(page.getByText('You have not saved a GitHub token yet.')).toBeVisible();
  await expect(page.getByRole('heading', { level: 2, name: 'A token for everything' })).toBeVisible();
  await expect(page.getByRole('heading', { level: 2 })).toHaveText(['A token for everything', ...SECTIONS]);
  await expect(page.locator('[data-coverage]')).toHaveCount(0);
});

test('a classic token marks what it covers', async ({ page }) => {
  await login(page, 'carol');
  await registerCredentials(page, 'carol');
  await page.goto(`${BASE()}/help/github-token`);
  await expect(page.getByText('Classic token with scopes')).toBeVisible();
  await expect(page.locator('#runs')).toContainText('Your token covers this');
  await expect(page.locator('#workflows')).toContainText('Not covered: add workflow');
});

test('a public_repo token: the Settings warning leads to the projects section; the dialog links a scope error', async ({ page }) => {
  await login(page, 'carol');
  await setToken(page, 'fake-carol~public_repo');
  const warning = page.locator('#github .notice', { hasText: 'This token can only see public repositories and cannot push' });
  await warning.getByRole('link', { name: 'What each feature needs' }).click();
  await expect(page).toHaveURL(`${BASE()}/help/github-token#projects`);
  await expect(page.locator('#projects')).toBeInViewport();
  await expect(page.locator('#runs')).toContainText('Public repositories only');

  // Creating a private repository needs `repo`: the error links to the new-project section, in a new tab.
  await page.goto(`${BASE()}/`);
  await page.locator('.section-head').getByRole('button', { name: 'New project' }).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('Name').fill(`noscope-${Date.now().toString(36)}`);
  await dialog.getByRole('button', { name: 'Create project' }).click();
  const alert = dialog.getByRole('alert');
  await expect(alert).toContainText('lacks the `repo` scope');
  const help = alert.getByRole('link', { name: 'Which token permissions does this need?' });
  await expect(help).toHaveAttribute('href', '/help/github-token#new-project');
  await expect(help).toHaveAttribute('target', '_blank');
  await dialog.getByRole('button', { name: 'Cancel' }).click();

  await setToken(page, 'fake-carol');
  await expect(page.locator('#github').getByText('This token can only see public repositories')).toHaveCount(0);
});

test('a deep link scrolls its section into view', async ({ page }) => {
  await login(page, 'carol');
  await page.goto(`${BASE()}/help/github-token#new-project`);
  await expect(page.locator('#new-project')).toBeInViewport();
  await expect(page.locator('#new-project h2')).toHaveText('Creating a new project');
});
