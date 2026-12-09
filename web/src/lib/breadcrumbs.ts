// The breadcrumb trails of the pages below a project, in one place so every page follows the same rules.
import { runRef, type RunKind } from '../api/types.ts';
import { shortId } from './format.ts';

/** One breadcrumb: a link when `to` is set; the last item without `to` is the current page. */
export type Crumb = { label: string; to?: string };

/** The label of a release crumb whose name is not (yet) known. */
export const RELEASE_FALLBACK = 'release';

/** `projects / <repo>`: the parents of every page below a project. */
export const projectCrumbs = (repo: string): Crumb[] => [
  { label: 'projects', to: '/' },
  { label: repo, to: `/p/${repo}` },
];

/** `projects / <repo> / releases`. The releases list is the "Releases" section of the project page. */
const releasesCrumbs = (repo: string): Crumb[] => [...projectCrumbs(repo), { label: 'releases', to: `/p/${repo}#releases` }];

/** A sub-page of a project: sandbox, deploy, sandbox VM, files. */
export const projectPageCrumbs = (repo: string, label: string): Crumb[] => [...projectCrumbs(repo), { label }];

/** A release page; `releaseName` undefined while it loads (or when it is not found). */
export const releaseCrumbs = (repo: string, releaseName?: string): Crumb[] => [...releasesCrumbs(repo), { label: releaseName || RELEASE_FALLBACK }];

/** The run fields the run trail needs (`prNumber`: a review run is named `PR #<n>`). */
export type RunCrumbSource = { id: string; issueNumber: number; kind?: RunKind; prNumber?: number | null; releaseId?: string | null };

/**
 * A run page. A run in a release (its `releaseId`, never the browser history) gets the release and the releases
 * list as parents; the release crumb links correctly even before its name is known.
 */
export function runCrumbs(repo: string, run: RunCrumbSource, releaseName?: string): Crumb[] {
  const current = { label: `${runRef(run)} run ${shortId(run.id)}` };
  if (!run.releaseId) return [...projectCrumbs(repo), current];
  return [...releasesCrumbs(repo), { label: releaseName || RELEASE_FALLBACK, to: `/p/${repo}/releases/${run.releaseId}` }, current];
}

/** The run page while the run loads or failed to load: only its id from the URL is known. */
export const runPendingCrumbs = (repo: string, runId: string): Crumb[] => [...projectCrumbs(repo), { label: `run ${shortId(runId)}` }];

/** How many leading links collapse into "…" on narrow screens: all but the immediate parent, once there are three links. */
export function collapsedCount(crumbs: Crumb[]): number {
  const links = crumbs.filter((c) => c.to !== undefined).length;
  return links < 3 ? 0 : links - 1;
}
