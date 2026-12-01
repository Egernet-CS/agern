// Texts and validation for the tag and GitHub release of a released release (docs/ARCHITECTURE.md §6 "Tag and
// GitHub release"; §10 "Releases").
import type { GitHubReleaseMode, ProjectSettings } from '../api/types';

/** The default tag pattern; `{name}` is replaced by the release's name. */
export const DEFAULT_TAG_PATTERN = 'v{name}';

/** How the project page names each GitHub release mode, after "GitHub release:". */
export const GITHUB_RELEASE_LABEL: Record<GitHubReleaseMode, string> = {
  off: 'off',
  agern: 'created by Agern',
  workflow: 'left to the repository’s workflow',
};

/** What the project page's row says: the pattern and the mode, or `null` when tagging is off. */
export function releaseTagSummary(s: Pick<ProjectSettings, 'releaseTag' | 'releaseTagPattern' | 'githubRelease'>): {
  pattern: string;
  githubRelease: string;
} | null {
  if (!s.releaseTag) return null;
  return { pattern: s.releaseTagPattern || DEFAULT_TAG_PATTERN, githubRelease: GITHUB_RELEASE_LABEL[s.githubRelease] ?? s.githubRelease };
}

/** The first 12 characters of a commit, or "unknown". */
export const shortSha = (sha: string | null | undefined) => (sha ? sha.slice(0, 12) : 'unknown');

/**
 * The tag pattern as the server validates it (`FactoryService.validTagPattern`): the trimmed pattern, or the message of
 * the 400 the server would answer.
 */
export function validTagPattern(raw: string | null | undefined): { pattern: string } | { error: string } {
  const p = (raw ?? '').trim();
  if (!p) return { pattern: DEFAULT_TAG_PATTERN };
  const bad = (why: string) => ({ error: `releaseTagPattern: '${p.slice(0, 100)}' ${why}` });
  if (p.length > 100) return bad('is longer than 100 characters');
  if (p.split('{name}').length !== 2) return bad('must contain `{name}` exactly once');
  if (!/^[A-Za-z0-9._/-]*$/.test(p.replace('{name}', ''))) {
    return bad('may only contain letters, digits, `.`, `_`, `-` and `/` besides `{name}`');
  }
  const t = p.replace('{name}', '1.0');
  if (/^[-/.]/.test(t)) return bad('must not start with `-`, `/` or `.`');
  if (t.endsWith('/') || t.endsWith('.') || t.endsWith('.lock')) return bad('must not end in `/`, `.` or `.lock`');
  if (t.includes('..') || t.includes('//')) return bad('must not contain `..` or `//`');
  if (t.split('/').some((seg) => seg.startsWith('.') || seg.endsWith('.lock'))) {
    return bad('must not have a path component starting with `.` or ending in `.lock`');
  }
  return { pattern: p };
}

/** The tag of release [name] under [s]; null when tagging is off. */
export const plannedTag = (s: Pick<ProjectSettings, 'releaseTag' | 'releaseTagPattern'>, name: string) =>
  s.releaseTag ? (s.releaseTagPattern || DEFAULT_TAG_PATTERN).replace('{name}', name) : null;
