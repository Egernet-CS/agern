import type { Confirmation, ConfirmationDiff, ConfirmationStatus } from '../api/types';

const STATUS_TEXT: Record<ConfirmationStatus, string> = {
  pending: 'waiting for you',
  running: 'running',
  done: 'done',
  failed: 'failed',
  declined: 'declined',
  expired: 'expired',
  lapsed: 'no longer valid',
};

export const confirmationStatusText = (s: ConfirmationStatus): string => STATUS_TEXT[s] ?? s;

/** Who asked, for the line under a request's title. */
export function confirmationSource(c: Pick<Confirmation, 'source' | 'tokenName'>): string {
  return c.source === 'token' ? `Asked for with your MCP token “${c.tokenName ?? '?'}”` : 'Asked for by the agent in your chat';
}

/**
 * Whether Confirm can be used. A request with a difference: only when exactly that is on the page (`wait` until then), and
 * `never` when a part of it cannot be shown.
 */
export function confirmable(c: Pick<Confirmation, 'diffKey' | 'showable'>, diff: ConfirmationDiff | undefined): 'yes' | 'wait' | 'never' {
  if (c.showable === false || diff?.files.some((f) => f.notShown)) return 'never';
  return !c.diffKey || diff?.key === c.diffKey ? 'yes' : 'wait';
}

/** The banner's text; null when nothing waits. */
export function confirmationsBanner(list: Confirmation[] | undefined): string | null {
  const n = (list ?? []).filter((c) => c.status === 'pending').length;
  if (n === 0) return null;
  return n === 1 ? '1 request from an agent waits for you' : `${n} requests from agents wait for you`;
}

/** Why a commit's files need a person; null when they do not. */
export function protectedLine(t: { protectedCount?: number; protectedError?: string | null }): string | null {
  const why = 'They decide what runs automatically or what agents are told, so only a person can approve them.';
  const n = t.protectedCount ?? 0;
  if (n > 0) return `It changes ${n} protected file${n === 1 ? '' : 's'}. ${why}${t.protectedError ? ` ${t.protectedError}` : ''}`;
  return t.protectedError ? `${t.protectedError} It may change protected files, so only a person can approve it.` : null;
}

/** What a release's commits contain that its owner should look at; null for nothing. */
export function headReviewLine(h: { foreignCommits?: number; error?: string | null; protectedCount?: number } | null | undefined): string | null {
  if (!h) return null;
  const parts = [
    h.error ?? null,
    h.foreignCommits ? `${h.foreignCommits} commit${h.foreignCommits === 1 ? '' : 's'} on the release branch did not come from Agern’s runs.` : null,
    h.protectedCount ? `It changes ${h.protectedCount} protected file${h.protectedCount === 1 ? '' : 's'}.` : null,
  ].filter(Boolean);
  return parts.length ? parts.join(' ') : null;
}
