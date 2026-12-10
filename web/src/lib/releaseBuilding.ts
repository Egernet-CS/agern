// Texts for releases building at the same time in a project (docs/ARCHITECTURE.md §6 "Building slots"): the project
// settings row, the release page's "Also building in this project" section and its overlap warnings.
import type { ProjectSettings, Release, ReleaseBuilding } from '../api/types';

/** What the project settings row says. */
export const buildingReleasesSummary = (s: Pick<ProjectSettings, 'maxBuildingReleases'>) =>
  `Releases building at once: ${s.maxBuildingReleases}`;

/** The slots part of the section's heading, e.g. `(2 of 3 building slots in use)`. */
export const slotsLine = (b: Pick<ReleaseBuilding, 'inProgress' | 'limit'>) =>
  `(${b.inProgress} of ${b.limit} building ${b.limit === 1 ? 'slot' : 'slots'} in use)`;

/** The line of a held release in the section. */
export const HELD_NOTE = 'waiting for a person; uses no building slot';

/** The title of the warning about another release that names the same files. */
export const overlapTitle = (name: string) => `Release "${name}" names the same files`;

/** At most this many shared paths are listed in a warning; the rest are counted. */
export const MAX_SHOWN_FILES = 5;

/**
 * The shared files of an overlap warning: the lead (`3 files: `), the paths shown (at most [MAX_SHOWN_FILES]) and the
 * text for the rest (`and 2 more`, or null).
 */
export function overlapFiles(files: string[]): { lead: string; shown: string[]; more: string | null } {
  const shown = files.slice(0, MAX_SHOWN_FILES);
  const rest = files.length - shown.length;
  return {
    lead: `${files.length} ${files.length === 1 ? 'file' : 'files'}: `,
    shown,
    more: rest > 0 ? `and ${rest} more` : null,
  };
}

/** What follows the files in an overlap warning. */
export const OVERLAP_HINT = 'The release that is merged second will probably have to be brought up to date first.';

/**
 * A signature of the building and paused releases of a project: it changes when one of them changes its status, pause
 * or `updatedAt`, or when a release starts or stops building or being paused, so the section reloads.
 */
export function buildingFeedKey(releases: Pick<Release, 'id' | 'status' | 'pause' | 'updatedAt'>[]): string {
  return releases
    .filter((r) => r.status === 'building' || r.status === 'paused')
    .map((r) => `${r.id}:${r.status}:${r.pause?.reason ?? ''}:${r.updatedAt}`)
    .sort()
    .join('|');
}
