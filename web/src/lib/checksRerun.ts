// Texts for the checks Agern re-runs at a run's merge gate and for the checks of a run that needs a human after they
// failed (docs/ARCHITECTURE.md §6 "Checks before a merge").
import type { ProjectSettings, RunCheckRerunItem, RunChecks } from '../api/types';

/** One line of the run page's re-run note: what happened to the check and that Agern re-ran it once. */
export function rerunSentence(item: Pick<RunCheckRerunItem, 'name' | 'reason' | 'marker'>): string {
  switch (item.reason) {
    case 'cancelled':
      return `${item.name} was cancelled; re-ran it once`;
    case 'timed_out':
      return `${item.name} timed out; re-ran it once`;
    case 'startup_failure':
      return `${item.name} did not start (startup failure); re-ran it once`;
    case 'infrastructure':
      return item.marker ? `${item.name} failed on infrastructure (${item.marker}); re-ran it once` : `${item.name} failed on infrastructure; re-ran it once`;
    default:
      return `${item.name} failed (${item.reason}); re-ran it once`;
  }
}

/** The first 7 characters of a commit, as the run page shows it. */
export const sha7 = (sha: string) => sha.slice(0, 7);

/** A checks detail without its trailing period or spaces, so a sentence can go on after it. */
export const detailText = (detail: string) => detail.replace(/[.\s]+$/, '');

/**
 * Which notice a `needs_human` run with failed checks shows: Agern is watching the head commit (`watch-*`) or not
 * (`now-*`), and whether its checks failed, are running again or pass now.
 */
export type NeedsHumanChecks = 'watch-failed' | 'watch-pending' | 'watch-passed' | 'now-passed' | 'now-pending' | 'now-failed';

export function needsHumanChecks(checks: Pick<RunChecks, 'state' | 'watchUntil'>): NeedsHumanChecks {
  const kind = checks.state === 'passed' || checks.state === 'none' ? 'passed' : checks.state === 'pending' || checks.state === 'awaiting' ? 'pending' : 'failed';
  return `${checks.watchUntil ? 'watch' : 'now'}-${kind}`;
}

/** What the project page's row says about re-running failed checks. */
export const rerunChecksSummary = (s: Pick<ProjectSettings, 'rerunChecks'>) =>
  s.rerunChecks ? 'Failed checks: re-run infrastructure failures once' : 'Failed checks: not re-run automatically';
