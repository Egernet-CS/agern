import type { RunWorkflowReview } from '../api/types';

/** Why a file is listed, after its path. */
export function workflowChangeText(change: RunWorkflowReview['files'][number]['change'], base: string): string {
  if (change === 'deleted') return 'deleted by the branch';
  if (change === 'outdated') return `not changed by the branch, but not the current version of ${base}`;
  return 'changed by the branch';
}
