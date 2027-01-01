import type { ConfirmationFile } from '../api/types';

/** Why a file is listed, after its path. */
export function workflowChangeText(change: ConfirmationFile['change'], base: string): string {
  if (change === 'deleted') return 'deleted by the branch';
  if (change === 'outdated') return `not changed by the branch, but not the current version of ${base}`;
  if (change === 'same') return `changed by the branch, but to what ${base} has now: no difference`;
  return 'changed by the branch';
}
