// What each Agern feature needs from the user's GitHub token (docs/ARCHITECTURE.md §10 "GitHub token help"). This module
// is the single source: the page /help/github-token renders it, and docs/GITHUB-TOKEN.md is generated from it
// (`npm run docs:github-token`; a unit test fails when the file is out of date). Kept dependency-free so Node can import
// it for the tests and the generator. Text fields are inline Markdown (code spans, bold), rendered by the app's inline
// renderer and written verbatim into the doc, so both say the same.

export const TOKEN_HELP_PATH = '/help/github-token';

/** `write` is shown as "read & write". */
export type Access = 'read' | 'write';
export type Permission = { name: string; access: Access; note?: string };

export type TokenFeature = {
  /** Stable section id: links in the app and the doc depend on it. */
  id: string;
  title: string;
  what: string;
  classic: { required: string[]; recommended?: string[]; note?: string };
  fineGrained: { repository: Permission[]; organization: Permission[]; note?: string };
  ifMissing: string;
};

export const INTRO =
  'Agern acts on GitHub with your own personal access token: it lists the repositories you see, and your runs, chats and releases push, open pull requests and comment with it. Below is what the token needs for each feature.';

export const SUMMARY = {
  classic: {
    scopes: [{ name: 'repo' }, { name: 'workflow' }, { name: 'read:org', recommended: true }],
    url: 'https://github.com/settings/tokens/new?scopes=repo,workflow,read:org&description=Agern',
  },
  fineGrained: {
    resourceOwner: 'the organization',
    repositoryAccess: '**All repositories** (needed only for **New project**; otherwise the selected repositories Agern should work on)',
    repository: [
      { name: 'Contents', access: 'write' },
      { name: 'Issues', access: 'write' },
      { name: 'Pull requests', access: 'write' },
      { name: 'Workflows', access: 'write' },
      { name: 'Actions', access: 'write' },
      { name: 'Commit statuses', access: 'read' },
      { name: 'Administration', access: 'write', note: 'New project only' },
      { name: 'Metadata', access: 'read', note: 'GitHub adds it' },
    ] as Permission[],
    url: 'https://github.com/settings/personal-access-tokens/new',
  },
  note:
    'The organization may have to approve a fine-grained token, or you may have to authorise a classic token for its single sign-on (SSO). An agent can do everything the token allows, so limiting a fine-grained token to selected repositories is the way to narrow what Agern and its agents can touch.',
};

export const FEATURES: TokenFeature[] = [
  {
    id: 'projects',
    title: 'Seeing projects in the organization',
    what: 'Agern lists the repositories of the organization that your token can see as projects; private repositories only when the token may read them.',
    classic: {
      required: ['repo'],
      recommended: ['read:org'],
      note: 'Agern itself does not need `read:org`; the `gh` CLI the agents use expects it.',
    },
    fineGrained: {
      repository: [{ name: 'Metadata', access: 'read' }],
      organization: [],
      note: 'Resource owner: the organization; repository access: the repositories Agern should show.',
    },
    ifMissing:
      'Only public repositories, or none, are listed: the Projects page says "Only public repositories are listed." or "No repositories are listed.", and Settings warns "This token can only see public repositories and cannot push".',
  },
  {
    id: 'chat',
    title: 'Chat, issues and labels',
    what: 'The chat agent reads the project’s code and creates, comments on and labels issues; a workspace project also creates its member labels.',
    classic: { required: ['repo'] },
    fineGrained: {
      repository: [
        { name: 'Contents', access: 'read' },
        { name: 'Issues', access: 'write' },
        { name: 'Metadata', access: 'read' },
      ],
      organization: [],
    },
    ifMissing:
      'The chat agent cannot read the code or create, comment on or label issues; GitHub’s refusal is shown in the chat. Creating a workspace’s member labels fails with `labels_forbidden` ("Your GitHub token cannot create labels in …").',
  },
  {
    id: 'runs',
    title: 'Runs: branches and pull requests',
    what: 'A run writes a spec, builds on its own branch, opens a pull request, gets it reviewed and merges it; Agern comments on the issue and the pull request and creates and deletes the run’s branches.',
    classic: { required: ['repo'] },
    fineGrained: {
      repository: [
        { name: 'Contents', access: 'write' },
        { name: 'Issues', access: 'write' },
        { name: 'Pull requests', access: 'write' },
        { name: 'Metadata', access: 'read' },
      ],
      organization: [],
      note: 'Requesting team reviewers (merge policy) may additionally need the organization permission **Members**: read; this is not verified.',
    },
    ifMissing: 'The run fails at its push step, or when it opens or merges the pull request, with GitHub’s refusal as the reason.',
  },
  {
    id: 'review-runs',
    title: 'Review runs: pull requests opened by a person',
    what: 'A review run reads a pull request someone opened on GitHub, fetches its head commit, reads the issue it links, gets it reviewed and merges it; Agern comments on and labels only the pull request and never pushes to it.',
    classic: { required: ['repo'] },
    fineGrained: {
      repository: [
        { name: 'Contents', access: 'write' },
        { name: 'Issues', access: 'read' },
        { name: 'Pull requests', access: 'write' },
        { name: 'Metadata', access: 'read' },
      ],
      organization: [],
      note: 'The same as a run’s reviews and merge, plus reading pull requests: **Contents** to fetch the pull request’s head and merge it, **Issues**: read for the issue it links. The merge also needs the permissions for checks before a merge.',
    },
    ifMissing:
      'Starting the review run fails with GitHub’s refusal (or `Pull request #… not found` when the token cannot read it); without write access, commenting on or merging the pull request is refused by GitHub, and the run shows the refusal.',
  },
  {
    id: 'workflows',
    title: 'Changing `.github/workflows/*`',
    what: 'Only needed when a run (or a release) changes files under `.github/workflows/`: GitHub accepts such a push only from a token that may change workflows.',
    classic: { required: ['repo', 'workflow'] },
    fineGrained: {
      repository: [{ name: 'Workflows', access: 'write' }],
      organization: [],
      note: 'In addition to the permissions for runs.',
    },
    ifMissing: 'GitHub refuses the push, and the run fails at its push step.',
  },
  {
    id: 'checks',
    title: 'Checks before a merge',
    what: 'Before it merges a pull request (of a run, or of a release that is released automatically), Agern reads the commit statuses, check runs and GitHub Actions workflow runs of its head commit.',
    classic: { required: ['repo'] },
    fineGrained: {
      repository: [
        { name: 'Commit statuses', access: 'read' },
        { name: 'Actions', access: 'read' },
      ],
      organization: [],
      note: 'Fine-grained tokens have no Checks permission, so Agern reads the GitHub Actions jobs instead; checks reported only by other check apps are not seen.',
    },
    ifMissing:
      'The run needs a human: "Could not read the checks of …". An automatic release shows "Could not read the checks: … It is not released automatically until they can be read."',
  },
  {
    id: 'rerun-checks',
    title: 'Re-running failed checks',
    what: 'When checks were cancelled or failed for an infrastructure reason, Agern reads their jobs and logs and re-runs them once (project setting "Re-run failed checks").',
    classic: { required: ['repo'] },
    fineGrained: {
      repository: [{ name: 'Actions', access: 'write' }],
      organization: [],
    },
    ifMissing: 'The checks are not re-run, and the run needs a human with "Agern could not re-run them (…)".',
  },
  {
    id: 'releases',
    title: 'Releases: branches, tags and GitHub releases',
    what: 'A release creates its `release/…` branch, opens and merges its pull request, closes the released issues and, when the project asks for it, creates a tag and a GitHub release.',
    classic: { required: ['repo'], note: 'Plus `workflow` when the release contains changes to workflow files.' },
    fineGrained: {
      repository: [
        { name: 'Contents', access: 'write' },
        { name: 'Issues', access: 'write' },
        { name: 'Pull requests', access: 'write' },
        { name: 'Metadata', access: 'read' },
      ],
      organization: [],
      note: 'An automatic release also needs the permissions for checks before a merge.',
    },
    ifMissing:
      '"Your GitHub token cannot create branches in …" (`github_push_denied`); the release page shows "The tag … could not be created: …" or "The GitHub release for … could not be created: …".',
  },
  {
    id: 'new-project',
    title: 'Creating a new project',
    what: '**New project** creates a repository in the organization with your token, empty or from a template repository.',
    classic: { required: ['repo'], note: '`public_repo` is enough for a public repository.' },
    fineGrained: {
      repository: [{ name: 'Administration', access: 'write' }],
      organization: [],
      note: 'Resource owner: the organization; repository access: **All repositories**. Creating from a template may additionally need **Contents**: read on the template; this is not verified.',
    },
    ifMissing:
      '`github_scope_missing` ("Your GitHub token lacks the `repo` scope …") or `repo_create_forbidden` ("GitHub did not let you create a repository in …"). With either kind of token the organization must allow members to create repositories (Organization settings › Member privileges › Repository creation), a template must be readable by the token, and `visibility_not_allowed` means the organization forbids the chosen visibility.',
  },
];

// ------------------------------------------------------------------ shared lines (page and doc)

export const accessWords = (a: Access) => (a === 'write' ? 'read & write' : 'read');

const permissionText = (p: Permission) => `**${p.name}**: ${accessWords(p.access)}${p.note ? ` (${p.note})` : ''}`;

const codes = (scopes: string[]) => scopes.map((s) => `\`${s}\``).join(' + ');

/** The "Classic" line of a feature, inline Markdown. */
export function classicLine(f: TokenFeature): string {
  const rec = f.classic.recommended?.length ? `; recommended: ${codes(f.classic.recommended)}` : '';
  return `${codes(f.classic.required)}${rec}.${f.classic.note ? ` ${f.classic.note}` : ''}`;
}

/** The "Fine-grained" line of a feature, inline Markdown. */
export function fineGrainedLine(f: TokenFeature): string {
  const fg = f.fineGrained;
  const repo = fg.repository.length ? fg.repository.map(permissionText).join(', ') : 'none';
  const org = fg.organization.length ? fg.organization.map(permissionText).join(', ') : 'none';
  return `Repository permissions: ${repo}. Organization permissions: ${org}.${fg.note ? ` ${fg.note}` : ''}`;
}

export const summaryClassicLine = () =>
  SUMMARY.classic.scopes.map((s) => `\`${s.name}\`${'recommended' in s && s.recommended ? ' (recommended)' : ''}`).join(', ');

export const summaryFineGrainedLines = () => [
  `Resource owner: ${SUMMARY.fineGrained.resourceOwner}.`,
  `Repository access: ${SUMMARY.fineGrained.repositoryAccess}.`,
  `Repository permissions: ${SUMMARY.fineGrained.repository.map(permissionText).join(', ')}.`,
  'Organization permissions: none.',
];

// ------------------------------------------------------------------ coverage of a classic token

export type Coverage = { state: 'unknown' | 'covered' | 'public_only' | 'missing'; missing: string[]; missingRecommended: string[] };

/** Classic scopes that grant others (GitHub's scope hierarchy); `workflow` is implied by nothing. */
const IMPLIES: Record<string, string[]> = {
  repo: ['public_repo', 'repo:status', 'repo_deployment', 'repo:invite', 'security_events'],
  'admin:org': ['write:org', 'read:org'],
  'write:org': ['read:org'],
};

function granted(scopes: string[]): Set<string> {
  const out = new Set<string>();
  const add = (s: string) => {
    if (out.has(s)) return;
    out.add(s);
    (IMPLIES[s] ?? []).forEach(add);
  };
  scopes.forEach(add);
  return out;
}

/**
 * Whether a classic token with [scopes] covers [feature]; `unknown` when the scopes are not known (fine-grained,
 * unknown kind or no token). A token missing only `repo` but holding `public_repo` works for public repositories only;
 * any token lists public repositories, so `projects` is `public_only` whenever `repo` is missing.
 */
export function featureCoverage(feature: Pick<TokenFeature, 'id' | 'classic'>, scopes: string[] | null): Coverage {
  if (scopes === null) return { state: 'unknown', missing: [], missingRecommended: [] };
  const g = granted(scopes);
  const missing = feature.classic.required.filter((s) => !g.has(s));
  const missingRecommended = (feature.classic.recommended ?? []).filter((s) => !g.has(s));
  if (!missing.length) return { state: 'covered', missing, missingRecommended };
  const onlyRepo = missing.length === 1 && missing[0] === 'repo';
  if (onlyRepo && (feature.id === 'projects' || g.has('public_repo'))) return { state: 'public_only', missing, missingRecommended };
  return { state: 'missing', missing, missingRecommended };
}

// ------------------------------------------------------------------ errors → sections

const CODE_ANCHORS: Record<string, string> = {
  github_scope_missing: 'new-project',
  repo_create_forbidden: 'new-project',
};

/** Words of the server's texts (pipeline/Orchestrator.kt, pipeline/ReleaseMerger.kt), most specific first. */
const MESSAGE_ANCHORS: [RegExp, string][] = [
  [/could not re-run them/i, 'rerun-checks'],
  [/could not read the checks/i, 'checks'],
];

/** The help page section an error about missing token permissions should link to, or null. */
export function tokenHelpAnchor({ code, message }: { code?: string | null; message?: string | null }): string | null {
  if (code && CODE_ANCHORS[code]) return CODE_ANCHORS[code];
  if (message) for (const [re, anchor] of MESSAGE_ANCHORS) if (re.test(message)) return anchor;
  return null;
}

// ------------------------------------------------------------------ docs/GITHUB-TOKEN.md

/** The full text of docs/GITHUB-TOKEN.md. */
export function tokenHelpMarkdown(): string {
  const inApp = (id: string) => `*In Agern: \`${TOKEN_HELP_PATH}#${id}\`*`;
  const lines: string[] = [
    '<!-- Generated from web/src/lib/githubTokenHelp.ts; do not edit by hand. Regenerate with `npm run docs:github-token` in web/. -->',
    '',
    '# GitHub token permissions',
    '',
    INTRO,
    '',
    `The same content is shown in Agern at \`${TOKEN_HELP_PATH}\` (linked from Settings › GitHub), which also marks what a classic token already covers.`,
    '',
    '## A token for everything',
    '',
    inApp('summary'),
    '',
    `**Classic token:** ${summaryClassicLine()}. [Create a classic token on GitHub](${SUMMARY.classic.url})`,
    '',
    '**Fine-grained token:**',
    '',
    ...summaryFineGrainedLines().map((l) => `- ${l}`),
    '',
    `[Create a fine-grained token on GitHub](${SUMMARY.fineGrained.url})`,
    '',
    SUMMARY.note,
  ];
  for (const f of FEATURES) {
    lines.push(
      '',
      `## ${f.title}`,
      '',
      inApp(f.id),
      '',
      f.what,
      '',
      `- **Classic:** ${classicLine(f)}`,
      `- **Fine-grained:** ${fineGrainedLine(f)}`,
      `- **If missing:** ${f.ifMissing}`,
    );
  }
  return lines.join('\n') + '\n';
}
