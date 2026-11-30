// Texts for the gate of a ready release: whether its checks and GitHub's rules let it be merged now
// (docs/ARCHITECTURE.md §6 "Releasing", "Approved, waiting for checks"; §10 "Releases").
import type { ReleaseApproval, ReleaseChecks, ReleaseChecksState, ReleaseGate, RunCheckItem } from '../api/types';

/** What a check that has not passed is: "failed (<conclusion>)", "not reported yet" or "pending". */
export function checkStateWords(item: Pick<RunCheckItem, 'state' | 'conclusion' | 'expected'>): string {
  if (item.state === 'failed') return `failed (${item.conclusion ?? 'unknown'})`;
  return item.expected ? 'not reported yet' : 'pending';
}

/** The tone of a release status line: its CSS class `release-status--<tone>`. Only `ready` is green. */
export type StatusTone = 'ready' | 'waiting' | 'blocked';

export type GateLine = { text: string; tone: StatusTone };

/**
 * The status line of a ready, complete release from its gate, after the lines that come first (incomplete, empty,
 * conflict, unusable merge method), which the page decides itself. Null when the gate says nothing: no gate yet, or
 * clear while mergeability is not confirmed (the page then shows its own line as `waiting`).
 *
 * [checksState]: the worst checks state of the open pull requests (tells "awaiting" from "pending"); [clean]: every
 * open pull request merges cleanly; [target]: the branch it merges into; [pulls]: how many pull requests are open (more
 * than one: a release of several repositories).
 */
export function gateStatusLine(
  gate: ReleaseGate | null | undefined,
  approval: ReleaseApproval | null | undefined,
  opts: { checksState: ReleaseChecksState | null; clean: boolean; target: string; pulls: number },
): GateLine | null {
  if (!gate) return null;
  const counts = `${gate.passed} of ${gate.total} passed`;
  if (gate.state === 'blocked') return { text: gate.reason ?? 'Checks have not passed.', tone: 'blocked' };
  if (approval) {
    return {
      text: `Approved by ${approval.by.displayName}, waiting for checks (${counts}). Agern releases it when they pass.`,
      tone: 'waiting',
    };
  }
  if (gate.state === 'waiting') {
    return {
      text: opts.checksState === 'awaiting' && gate.total === 0 ? 'Waiting for checks to appear.' : `Waiting for checks (${counts}).`,
      tone: 'waiting',
    };
  }
  if (!opts.clean) return null;
  if (opts.pulls > 1) return { text: `Ready to release. All ${opts.pulls} pull requests merge cleanly.`, tone: 'ready' };
  return { text: `Ready to release. Merges cleanly into ${opts.target}.`, tone: 'ready' };
}

/** The checks that have not finished yet, by name ("a, b"), for the approve dialog. */
export function pendingNames(checks: (ReleaseChecks | null | undefined)[]): string {
  const names = checks.flatMap((c) => (c?.items ?? []).filter((i) => i.state === 'pending').map((i) => i.name));
  return [...new Set(names)].join(', ');
}
