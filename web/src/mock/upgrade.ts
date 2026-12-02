// The automatic upgrade the mock server knows about (GET /api/admin/upgrade). Scenarios: default — 0.1.1 is available
// and waits for one run and two agents; upgrade-failed — the upgrade to 0.1.1 failed and release 1.3 of web-shop stays
// paused for it; upgrade-none — up to date; fresh (and any other) — no check has reported.
import type { UpgradeStatus } from '../api/types';
import { db, scenario } from './engine';

const RUNNING = '0.1.0-mock';
const AVAILABLE = '0.1.1';
const ago = (min: number) => new Date(Date.now() - min * 60_000).toISOString();

export const UPGRADE_FAILURE_MESSAGE =
  "the package did not install or the new version did not start (see 'journalctl -u agern-upgrade.service').";

export function upgradeStatus(): UpgradeStatus {
  const pausedReleases = [...db.releases.values()]
    .filter((r) => r.status === 'paused' && r.pause?.reason === 'upgrade')
    .map((r) => ({ id: r.id, repo: r.repo, name: r.name }));
  const base = { runningVersion: RUNNING, channel: 'stable', activeRuns: 0, busyAgents: 0, pausedReleases };
  switch (scenario) {
    case 'default':
      return {
        ...base, state: 'available', availableVersion: AVAILABLE, checkedAt: ago(6), activeRuns: 1, busyAgents: 2,
        waitingFor: '1 run in progress and 2 agents working; it installs before the next issue of release 1.3 if no other run is active then',
      };
    case 'upgrade-failed':
      return {
        ...base, state: 'none', checkedAt: ago(4),
        failure: { version: AVAILABLE, message: UPGRADE_FAILURE_MESSAGE, at: ago(12) },
      };
    case 'upgrade-none':
      return { ...base, state: 'none', checkedAt: ago(9) };
    default:
      return { ...base, state: 'unknown', checkedAt: null };
  }
}
