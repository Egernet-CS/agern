// Writes docs/GITHUB-TOKEN.md from web/src/lib/githubTokenHelp.ts, the single source of the GitHub token help page.
// Usage (from web/, Node ≥ 22.6 for the TypeScript import): npm run docs:github-token
import { writeFileSync } from 'node:fs';
import { tokenHelpMarkdown } from '../src/lib/githubTokenHelp.ts';

const out = new URL('../../docs/GITHUB-TOKEN.md', import.meta.url);
writeFileSync(out, tokenHelpMarkdown());
console.log(`Wrote ${out.pathname}`);
