/**
 * Client-side check of a new repository name, by the same rules as the server (`POST /api/projects`): letters, digits,
 * `-`, `_` and `.`, at most 100 characters, not `.` or `..`, not ending in `.git`, and not taken (case-insensitive).
 * Returns the first message that applies, or null for a valid name. An empty name has no message (the field is required).
 */
export function repoNameError(name: string, taken: Iterable<string>, org = 'the organization'): string | null {
  if (name === '') return null;
  if (!/^[A-Za-z0-9._-]+$/.test(name)) return "Use letters, digits, '-', '_' and '.' only.";
  if (name.length > 100) return 'The name must be at most 100 characters.';
  if (name === '.' || name === '..') return "'.' and '..' are not valid names.";
  if (name.toLowerCase().endsWith('.git')) return 'The name must not end in .git.';
  const lower = name.toLowerCase();
  for (const t of taken) if (t.toLowerCase() === lower) return `${name} already exists in ${org}.`;
  return null;
}
