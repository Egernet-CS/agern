// Mock requests from agents that the person confirms (docs/ARCHITECTURE.md §7 "Confirmations").
import type { Confirmation } from '../api/types';

const iso = (ms: number) => new Date(ms).toISOString();
const t0 = Date.now();

const list: Confirmation[] = [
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

/** The request when it still waits; the reason why not otherwise. */
export function decide(id: string, confirm: boolean): Confirmation | 'missing' | 'decided' {
  const c = list.find((x) => x.id === id);
  if (!c) return 'missing';
  if (c.status !== 'pending') return 'decided';
  c.status = confirm ? 'done' : 'declined';
  c.decidedAt = iso(Date.now());
  if (confirm) c.result = '{"target":"kiosk","exitCode":0,"output":"active (running)\\n"}';
  return c;
}
