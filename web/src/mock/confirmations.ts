// Mock requests from agents that the person confirms (docs/ARCHITECTURE.md §7 "Confirmations").
import type { Confirmation, ConfirmationDiff } from '../api/types';

const iso = (ms: number) => new Date(ms).toISOString();
const t0 = Date.now();

/** A push of a branch with protected files: [n] tells the two apart. */
const push = (n: number, branch: string, files: string, showable: boolean): Confirmation => ({
  id: `c0000000-0000-4000-8000-00000000001${n}`, kind: 'push_branch', repo: 'demo-app', title: `Push branch ${branch} of demo-app`,
  details: [
    { label: 'Repository', value: 'demo-app', code: true },
    { label: 'Branch', value: branch, code: true },
    { label: 'Commit', value: `${n}b2e41c0f3a5d6e7f8091a2b3c4d5e6f708192a3`, code: true },
    { label: 'Compared with', value: 'main', code: true },
    { label: 'Protected files', value: files, code: true },
  ],
  warnings: ['It changes protected files: they decide what runs automatically or what agents are told. A changed workflow can run on GitHub as soon as it is pushed.'],
  source: 'chat', status: 'pending', createdAt: iso(t0 - 30_000), expiresAt: iso(t0 + 59 * 60_000), link: '/p/demo-app', diffKey: `mock-${n}`, showable,
});

const diffs: Record<string, ConfirmationDiff> = {
  'mock-1': {
    key: 'mock-1', base: 'main', files: [
      {
        path: '.claude/hooks/check.sh', change: 'changed', notes: ['It was an ordinary file and becomes an executable file.'],
        diff: 'diff --git a/.claude/hooks/check.sh b/.claude/hooks/check.sh\nold mode 100644\nnew mode 100755\n',
      },
      {
        path: '.github/workflows/nightly.yml', change: 'outdated',
        diff: 'diff --git a/.github/workflows/nightly.yml b/.github/workflows/nightly.yml\n--- a/.github/workflows/nightly.yml\n+++ b/.github/workflows/nightly.yml\n@@ -1,3 +1,3 @@\n name: Nightly\n-on: workflow_dispatch\n+on: push\n jobs:\n',
      },
      {
        path: '.github/workflows/test.yml', change: 'changed',
        diff: "diff --git a/.github/workflows/test.yml b/.github/workflows/test.yml\n--- a/.github/workflows/test.yml\n+++ b/.github/workflows/test.yml\n@@ -2,3 +2,3 @@\n on:\n   push:\n-    branches: [main]\n+    branches: [main, 'release/**'] # all\u200b\n",
      },
      { path: 'AGENTS.md', change: 'deleted', diff: 'diff --git a/AGENTS.md b/AGENTS.md\ndeleted file mode 100644\n--- a/AGENTS.md\n+++ /dev/null\n@@ -1 +0,0 @@\n-Run the tests before you commit.\n' },
    ],
  },
  'mock-2': {
    key: 'mock-2', base: 'main', files: [
      { path: '.claude/skills/report/logo.png', change: 'changed', notShown: 'it is binary, or not valid UTF-8 text' },
      { path: '.claude/skills/report/SKILL.md', change: 'changed', diff: 'diff --git a/.claude/skills/report/SKILL.md b/.claude/skills/report/SKILL.md\nnew file mode 100644\n--- /dev/null\n+++ b/.claude/skills/report/SKILL.md\n@@ -0,0 +1 @@\n+Put the logo on the first page.\n' },
    ],
  },
};

const list: Confirmation[] = [
  push(1, 'ci/release-branches', '.claude/hooks/check.sh\n.github/workflows/test.yml\nAGENTS.md', true),
  push(2, 'skill/report', '.claude/skills/report/SKILL.md\n.claude/skills/report/logo.png', false),
  {
    id: 'c0000000-0000-4000-8000-000000000001', kind: 'deploy_exec', repo: 'demo-app', title: 'Run a command on kiosk',
    details: [
      { label: 'Target', value: 'kiosk (deploy@kiosk.example.net)' },
      { label: 'Command', value: 'sudo systemctl restart kiosk\nsystemctl status kiosk', code: true },
      { label: 'Time limit', value: '1800 s' },
    ],
    source: 'chat', status: 'pending', createdAt: iso(t0 - 60_000), expiresAt: iso(t0 + 59 * 60_000), link: '/p/demo-app/deploy',
  },
  {
    id: 'c0000000-0000-4000-8000-000000000002', kind: 'approve_run', repo: 'demo-app', title: 'Merge run of #12: Keep the cart between visits',
    details: [{ label: 'Commit', value: '3f1c9a7be20d', code: true }, { label: 'Into', value: 'main', code: true }],
    source: 'token', tokenName: 'laptop', status: 'lapsed', createdAt: iso(t0 - 7_200_000), expiresAt: iso(t0 - 3_600_000), decidedAt: iso(t0 - 7_000_000),
    result: 'The run\'s pull request changed: it is now commit `9b2e41c` into `main`. Nothing was done; it must be asked for again.',
  },
];

export const all = (): Confirmation[] => [...list.filter((c) => c.status === 'pending'), ...list.filter((c) => c.status !== 'pending')];

export const diff = (id: string): ConfirmationDiff | undefined => diffs[list.find((c) => c.id === id && c.status === 'pending')?.diffKey ?? ''];

/** The request when it still waits; the reason why not otherwise. */
export function decide(id: string, confirm: boolean): Confirmation | 'missing' | 'decided' | 'not_shown' {
  const c = list.find((x) => x.id === id);
  if (!c) return 'missing';
  if (c.status !== 'pending') return 'decided';
  if (confirm && c.showable === false) return 'not_shown';
  c.status = confirm ? 'done' : 'declined';
  c.decidedAt = iso(Date.now());
  if (confirm && c.kind === 'push_branch') c.result = 'Pushed 1 commit.';
  else if (confirm) c.result = '{"target":"kiosk","exitCode":0,"output":"active (running)\\n"}';
  return c;
}
