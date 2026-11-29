// Pure helpers of the verdict and escalation panels (docs/ARCHITECTURE.md §6 "Verdicts", "Escalation blockers").
import type { BlockerCheck, Finding, RunBlocker, RunEscalation, Stage } from '../../api/types';

/** Severities, most severe first; anything else sorts after them. */
export const SEVERITIES = ['blocker', 'major', 'minor', 'nit'] as const;

export const severityRank = (s: string): number => {
  const i = (SEVERITIES as readonly string[]).indexOf(s.toLowerCase());
  return i < 0 ? SEVERITIES.length : i;
};

/** The findings sorted by severity, keeping the original order within a severity, each with its original index. */
export function sortFindings(findings: Finding[]): { finding: Finding; index: number }[] {
  return findings
    .map((finding, index) => ({ finding, index }))
    .sort((a, b) => severityRank(a.finding.severity) - severityRank(b.finding.severity) || a.index - b.index);
}

/** "1 major · 2 minor" in severity order; "no findings" without any. */
export function severityCounts(findings: Finding[]): string {
  if (findings.length === 0) return 'no findings';
  const counts = new Map<string, number>();
  for (const { finding } of sortFindings(findings)) {
    const k = finding.severity.toLowerCase();
    counts.set(k, (counts.get(k) ?? 0) + 1);
  }
  return [...counts.entries()].map(([k, n]) => `${n} ${k}`).join(' · ');
}

/** A stage's verdict in the structured format: a headline, or a finding with a `problem`. */
export const isStructured = (s: Pick<Stage, 'headline' | 'findings'>): boolean => !!s.headline || s.findings.some((f) => !!f.problem);

/** Where a finding is: `path`, `path:120` or `path:120–134`; null without a file. */
export function locationText(f: Finding): string | null {
  if (!f.file) return null;
  if (!f.line) return f.file;
  return f.endLine && f.endLine !== f.line ? `${f.file}:${f.line}–${f.endLine}` : `${f.file}:${f.line}`;
}

/** The link into the pull request's files for a finding: `<prUrl>/files#<anchor>R<line>[-R<endLine>]`; null without one. */
export function diffLink(prUrl: string | null | undefined, f: Finding): string | null {
  if (!prUrl || !f.diffAnchor || !/^diff-[0-9a-f]{64}$/.test(f.diffAnchor)) return null;
  const base = `${prUrl.replace(/\/+$/, '')}/files#${f.diffAnchor}`;
  if (!f.line) return base;
  return f.endLine && f.endLine !== f.line ? `${base}R${f.line}-R${f.endLine}` : `${base}R${f.line}`;
}

/** A part longer than this many characters (about six lines) is clamped behind "more". */
export const CLAMP_CHARS = 600;
export const needsClamp = (text: string | null | undefined): boolean => (text?.length ?? 0) > CLAMP_CHARS;

/** The text "Ask the agent" puts into the composer for blocker [n] (1-based), quoted, with an empty line for the question. */
export function blockerQuote(n: number, b: Pick<RunBlocker, 'title' | 'why' | 'resolve'>): string {
  const one = (s: string) => s.replace(/\s*\n\s*/g, ' ').trim();
  const lines = [`> **Blocker ${n}: ${one(b.title)}**`];
  if (b.why) lines.push(`> ${one(b.why)}`);
  if (b.resolve) lines.push(`> To resolve: ${one(b.resolve)}`);
  return `${lines.join('\n')}\n\n`;
}

/** Blockers still open. */
export const openCount = (e: RunEscalation | null | undefined): number => (e?.blockers ?? []).filter((b) => b.state === 'open').length;

/** "N of M blockers open", or "All M blockers resolved". */
export function openLine(e: RunEscalation): string {
  const m = e.blockers.length;
  const n = openCount(e);
  return n === 0 ? `All ${m} blocker${m === 1 ? '' : 's'} resolved` : `${n} of ${m} blocker${m === 1 ? '' : 's'} open`;
}

/** The overall line of a blocker check. */
export function checkSummary(c: BlockerCheck): string {
  switch (c.state) {
    case 'running':
      return 'Running in the sandbox…';
    case 'passed':
      return 'Passed';
    case 'failed':
      return 'Failed';
    case 'stopped':
      return 'Stopped';
    default:
      return `Could not run: ${c.message ?? 'unknown error'}`;
  }
}

/** The index of the command a failed check stopped at (its output opens by itself); -1 otherwise. */
export const failingIndex = (c: BlockerCheck): number =>
  c.state === 'failed' ? c.results.findIndex((r) => r.timedOut || (r.exitCode ?? 0) !== 0) : -1;
