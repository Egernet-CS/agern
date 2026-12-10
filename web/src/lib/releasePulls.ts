// Texts of the external pull requests of a release (docs/ARCHITECTURE.md §6 "External pull requests"; §10 "Releases").
import type { Release, ReleasePull, ReleasePullChecks } from '../api/types';

/** The checks of an external pull request in words. */
export function pullChecksLabel(checks: ReleasePullChecks | null): string {
  switch (checks?.state) {
    case 'passed':
      return 'checks passed';
    case 'failed':
      return 'checks failed';
    case 'pending':
      return 'checks pending';
    case 'none':
      return 'no checks';
    default:
      return 'checks unknown';
  }
}

/** Whether the checks detail is shown next to the label (failed, pending or unknown). */
export function showChecksDetail(checks: ReleasePullChecks | null): boolean {
  return !!checks?.detail && (checks.state === 'failed' || checks.state === 'pending' || checks.state === 'unknown');
}

/** The head of an external pull request: `<headRef>`, `<owner/repo>:<headRef>` for a fork, `` for a deleted fork. */
export function pullHead(p: ReleasePull): string {
  if (!p.fork) return p.headRef;
  return p.headRepo ? `${p.headRepo}:${p.headRef}` : '';
}

/** The open external pull requests that are not items of the release's order. */
export function unorderedOpenPulls(release: Release): ReleasePull[] {
  return (release.pulls ?? []).filter((p) => p.state === 'open' && !p.ordered);
}

/** A pull request's reference in a list: `#n`, or `repo#n` for a member repository. */
export function pullRef(release: Release, p: ReleasePull): string {
  return p.repo === release.repo ? `#${p.number}` : `${p.repo}#${p.number}`;
}

/** The warning of a `ready` release with open pull requests outside its order; null when there are none. */
export function unorderedWarning(release: Release): string | null {
  const open = unorderedOpenPulls(release);
  if (open.length === 0) return null;
  const branch = release.branch ?? `release/${release.name}`;
  return `${open.length} open pull request${open.length === 1 ? '' : 's'} against ${branch} ${open.length === 1 ? 'is' : 'are'} not in the release order and will not be reviewed by this release: ${open.map((p) => pullRef(release, p)).join(', ')}.`;
}
