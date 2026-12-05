#!/usr/bin/env node
// Report the tests that failed and then passed on retry in CI (issue #187). Plain Node (>= 20), no npm dependencies.
//
//   node scripts/flaky-report.mjs report --suite <server|e2e> [--junit <dir>] [--playwright <file>] --json <out.json>
//   node scripts/flaky-report.mjs issues <json file or directory>...
//
// report: reads the Gradle JUnit XML (every *.xml directly in <dir>; a retry-pass is a <testcase> with
//   <flakyFailure>/<flakyError>, or the same test twice, failed and then passed) and/or the Playwright JSON report
//   (tests with status "flaky"). Always writes <out.json> as {"flaky":[{suite,id,error}]}. When there are flaky
//   tests: a "### Flaky tests" section in $GITHUB_STEP_SUMMARY (stdout when unset) and a ::notice annotation per
//   test (at most 10). Missing or broken input is a ::warning::, never a failure: exit 0, usage errors exit 2.
// issues: merges the JSON files of report mode and opens or comments on one GitHub issue per flaky test
//   ("Flaky test: <id>", label flaky; at most 10 per invocation) through the gh CLI, in $GITHUB_REPOSITORY.
//   A gh failure is a ::warning:: and skips that test: exit 0, usage errors exit 2.
//
// Test names and error texts are untrusted: they never reach a shell, are escaped in workflow commands and
// Markdown table cells, and sit inside a code fence they cannot close in issues.

import { execFile } from 'node:child_process';
import { appendFileSync, mkdirSync, readdirSync, readFileSync, realpathSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

export const MAX_ERROR = 2000;
export const MAX_CELL_ERROR = 200;
export const MAX_NOTICES = 10; // GitHub shows at most 10 annotations of a kind per step
export const MAX_ISSUES = 10; // a broken runner must not flood the tracker
export const MAX_TITLE = 200;
export const LABEL = 'flaky';

// ---------------------------------------------------------------------------------------------------------------
// Parsing

const ATTRS = String.raw`((?:[^>"']|"[^"]*"|'[^']*')*?)`;
const TESTCASE_RE = new RegExp(String.raw`<testcase\b${ATTRS}(?:\/>|>([\s\S]*?)<\/testcase\s*>)`, 'g');
const FLAKY_RE = new RegExp(String.raw`<(?:flakyFailure|flakyError)\b${ATTRS}\/?>`);
const FAILED_RE = new RegExp(String.raw`<(?:failure|error)\b${ATTRS}\/?>`);
const SKIPPED_RE = /<skipped\b/;

/** Decodes the five XML entities and numeric character references, in one pass (no double decoding). */
export function decodeEntities(text) {
  return text.replace(/&(?:(lt|gt|amp|quot|apos)|#(\d+)|#x([0-9a-fA-F]+));/g, (m, named, dec, hex) => {
    if (named) return { lt: '<', gt: '>', amp: '&', quot: '"', apos: "'" }[named];
    const code = dec !== undefined ? Number(dec) : parseInt(hex, 16);
    return code <= 0x10ffff ? String.fromCodePoint(code) : m;
  });
}

function attributes(text) {
  const attrs = {};
  for (const m of text.matchAll(/([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')/g)) {
    attrs[m[1]] = decodeEntities(m[2] ?? m[3]);
  }
  return attrs;
}

function elementMessage(match) {
  if (!match) return '';
  const attrs = attributes(match[1]);
  return attrs.message || attrs.type || '';
}

/** The <testcase> elements of one JUnit XML file. Throws when the text is not a JUnit report. */
export function junitCases(xmlText) {
  // CDATA (system-out/err) and comments first: test output must not be able to fake elements.
  const xml = String(xmlText).replace(/<!\[CDATA\[[\s\S]*?\]\]>/g, '').replace(/<!--[\s\S]*?-->/g, '');
  if (!/<testsuites?\b/.test(xml)) throw new Error('no <testsuite> element');
  const cases = [];
  for (const m of xml.matchAll(TESTCASE_RE)) {
    const attrs = attributes(m[1]);
    const body = m[2] ?? '';
    const failed = body.match(FAILED_RE);
    cases.push({
      classname: attrs.classname ?? '',
      name: attrs.name ?? '',
      flaky: body.match(FLAKY_RE),
      failed,
      skipped: SKIPPED_RE.test(body),
    });
  }
  const opened = xml.match(/<testcase\b/g)?.length ?? 0;
  if (opened !== cases.length) throw new Error(`${opened - cases.length} unterminated <testcase> element(s)`);
  return cases;
}

/**
 * Flaky tests in Gradle JUnit XML: one file's text or the texts of all files of a directory (a test run twice
 * may be reported in one file or, in principle, in two). Throws when a text is not a JUnit report.
 */
export function flakyFromJunit(xmlTexts) {
  const texts = Array.isArray(xmlTexts) ? xmlTexts : [xmlTexts];
  const cases = texts.flatMap((t) => junitCases(t));
  const entries = [];
  const byTest = new Map();
  for (const c of cases) {
    const id = `${c.classname} > ${c.name}`;
    // mergeReruns = true: one <testcase> with <flakyFailure>/<flakyError> and no <failure>/<error>.
    if (c.flaky && !c.failed) entries.push({ id, error: elementMessage(c.flaky) });
    if (!byTest.has(id)) byTest.set(id, []);
    byTest.get(id).push(c);
  }
  // mergeReruns = false: the same test more than once, failed at least once and passed at least once.
  for (const [id, runs] of byTest) {
    if (runs.length < 2) continue;
    const firstFailed = runs.find((r) => r.failed);
    if (firstFailed && runs.some((r) => !r.failed && !r.skipped)) {
      entries.push({ id, error: elementMessage(firstFailed.failed) });
    }
  }
  return entries;
}

// eslint-disable-next-line no-control-regex
const ANSI_RE = /\u001b(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001b]*(?:\u0007|\u001b\\)|[@-Z\\-_])/g;

export function stripAnsi(text) {
  return String(text).replace(ANSI_RE, '');
}

/** Flaky tests (status "flaky") in a Playwright JSON report. Throws when it is not one. */
export function flakyFromPlaywright(report) {
  if (!report || typeof report !== 'object' || !Array.isArray(report.suites)) {
    throw new Error('not a Playwright JSON report (no "suites" array)');
  }
  const entries = [];
  // Top-level suites are the spec files (their title is the file); nested suites are describe() blocks.
  const walk = (suite, titles) => {
    for (const spec of suite.specs ?? []) {
      for (const test of spec.tests ?? []) {
        if (test?.status !== 'flaky') continue;
        const id = [spec.file ?? suite.file ?? suite.title ?? '', ...titles, spec.title ?? ''].join(' › ');
        const failedResult = (test.results ?? []).find((r) => r && r.status !== 'passed' && r.status !== 'skipped');
        const message = failedResult?.error?.message ?? failedResult?.errors?.[0]?.message ?? '';
        entries.push({ id, error: stripAnsi(message) });
      }
    }
    for (const child of suite.suites ?? []) walk(child, [...titles, child.title ?? '']);
  };
  for (const fileSuite of report.suites) walk(fileSuite, []);
  return entries;
}

/** De-duplicated by id, sorted by id (code-unit order, the same everywhere), errors cut to MAX_ERROR characters. */
export function normalise(entries, suite) {
  const byId = new Map();
  for (const e of entries) {
    if (!byId.has(e.id)) byId.set(e.id, { suite, id: e.id, error: String(e.error ?? '').slice(0, MAX_ERROR) });
  }
  return [...byId.values()].sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
}

// ---------------------------------------------------------------------------------------------------------------
// Output

function oneLine(text) {
  return String(text).replace(/\r\n|\r|\n/g, ' ');
}

function tableCell(text, max = Infinity) {
  return oneLine(String(text).replace(/`/g, '').slice(0, max))
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/\\/g, '\\\\')
    .replace(/\|/g, '\\|');
}

/** The "### Flaky tests" job summary section; '' without flaky tests. */
export function summaryMarkdown(entries) {
  if (entries.length === 0) return '';
  const rows = entries.map(
    (e) => `| ${tableCell(e.id)} | ${tableCell(e.suite)} | ${tableCell(e.error, MAX_CELL_ERROR) || '–'} |`,
  );
  return [
    '### Flaky tests',
    '',
    'These tests failed and then passed on retry. The job is green, but they need fixing.',
    '',
    '| Test | Suite | First failure |',
    '| --- | --- | --- |',
    ...rows,
    '',
  ].join('\n');
}

/** GitHub workflow command escaping of the message. */
export function escapeData(text) {
  return String(text).replace(/%/g, '%25').replace(/\r/g, '%0D').replace(/\n/g, '%0A');
}

/** GitHub workflow command escaping of a property value. */
export function escapeProperty(text) {
  return escapeData(text).replace(/:/g, '%3A').replace(/,/g, '%2C');
}

/** One ::notice:: workflow command per flaky test, at most MAX_NOTICES. */
export function noticeCommands(entries) {
  return entries
    .slice(0, MAX_NOTICES)
    .map((e) => `::notice title=${escapeProperty('Flaky test')}::${escapeData(`${e.suite}: ${e.id} passed only on retry`)}`);
}

function warning(prefix, what) {
  console.log(`::warning::${escapeData(`${prefix}: ${what}`)}`);
}

// ---------------------------------------------------------------------------------------------------------------
// Issues

/** "Flaky test: <id>", at most MAX_TITLE characters; the cut is deterministic so later runs find the issue. */
export function issueTitle(entry) {
  const prefix = 'Flaky test: ';
  const id = [...oneLine(entry.id).trim()];
  const room = MAX_TITLE - prefix.length;
  return prefix + (id.length <= room ? id.join('') : `${id.slice(0, room - 1).join('')}…`);
}

function fence(text) {
  // A run of three or more backticks would close the fence: replace it before fencing.
  const safe = String(text).replace(/`{3,}/g, (m) => "'".repeat(m.length));
  return `\`\`\`text\n${safe || '(no error message)'}\n\`\`\``;
}

/** Body of a new issue; ctx: { runUrl, sha }. */
export function issueBody(entry, ctx) {
  return [
    'This test failed and then passed on retry in CI on `main`. The job stayed green, but the test is flaky.',
    '',
    fence(entry.id),
    '',
    `- Suite: ${entry.suite}`,
    `- Run: ${ctx.runUrl}`,
    `- Commit: ${ctx.sha}`,
    '',
    'First failure:',
    '',
    fence(entry.error),
    '',
    'Later occurrences are added to this issue as comments. Close it when the cause is fixed.',
    '',
  ].join('\n');
}

/** Comment on an open issue for a later occurrence; ctx: { runUrl, sha }. */
export function commentBody(entry, ctx) {
  return [
    `Passed only on retry again: ${ctx.runUrl} (commit ${String(ctx.sha).slice(0, 7)}, ${entry.suite}).`,
    '',
    fence(entry.error),
    '',
  ].join('\n');
}

function ghError(err) {
  return oneLine(String(err?.stderr || err?.message || err).trim()).slice(0, 500);
}

/**
 * Opens or comments on one issue per flaky test (at most MAX_ISSUES). gh(args, stdin) runs the gh CLI and
 * resolves with its stdout or rejects. ctx: { repo, runUrl, sha }. Never throws for a gh failure.
 */
export async function fileIssues(entries, ctx, gh) {
  const result = { created: [], commented: [], failed: [], notFiled: [] };
  if (entries.length === 0) {
    console.log('No flaky tests.');
    return result;
  }
  const repo = ['--repo', ctx.repo];
  try {
    await gh(['label', 'create', LABEL, ...repo, '--color', 'FBCA04', '--description', 'A test that passed only on retry in CI']);
  } catch (err) {
    if (!/already exists/i.test(ghError(err))) warning('flaky issues', `cannot create the label ${LABEL}: ${ghError(err)}`);
  }
  const open = new Map();
  try {
    const out = await gh(['issue', 'list', ...repo, '--label', LABEL, '--state', 'open', '--limit', '500', '--json', 'number,title']);
    for (const issue of JSON.parse(out)) open.set(issue.title, issue.number);
  } catch (err) {
    // Without the list every test would get a second issue: file nothing this time.
    warning('flaky issues', `cannot list the open ${LABEL} issues, filing nothing: ${ghError(err)}`);
    result.failed.push(...entries);
    return result;
  }
  for (const entry of entries.slice(0, MAX_ISSUES)) {
    const title = issueTitle(entry);
    const existing = open.get(title);
    try {
      if (existing !== undefined) {
        await gh(['issue', 'comment', String(existing), ...repo, '--body-file', '-'], commentBody(entry, ctx));
        console.log(`Commented on #${existing}: ${oneLine(title)}`);
        result.commented.push(entry);
      } else {
        const out = await gh(['issue', 'create', ...repo, '--title', title, '--label', LABEL, '--body-file', '-'], issueBody(entry, ctx));
        const number = /\/issues\/(\d+)/.exec(String(out))?.[1];
        if (number) open.set(title, Number(number));
        console.log(`Created ${oneLine(String(out).trim()) || 'an issue'}: ${oneLine(title)}`);
        result.created.push(entry);
      }
    } catch (err) {
      warning('flaky issues', `${entry.suite}: ${entry.id}: ${ghError(err)}`);
      result.failed.push(entry);
    }
  }
  for (const entry of entries.slice(MAX_ISSUES)) {
    console.log(`not filed (more than ${MAX_ISSUES} flaky tests): ${oneLine(`${entry.suite}: ${entry.id}`)}`);
    result.notFiled.push(entry);
  }
  return result;
}

// ---------------------------------------------------------------------------------------------------------------
// Command line

class UsageError extends Error {}

const USAGE = [
  'usage: node scripts/flaky-report.mjs report --suite <server|e2e> [--junit <dir>] [--playwright <file>] --json <out.json>',
  '       node scripts/flaky-report.mjs issues <json file or directory>...',
].join('\n');

function parseReportArgs(args) {
  const opts = {};
  for (let i = 0; i < args.length; i += 2) {
    const key = args[i];
    const value = args[i + 1];
    if (!['--suite', '--junit', '--playwright', '--json'].includes(key)) throw new UsageError(`unknown argument ${key}`);
    if (value === undefined || value.startsWith('--')) throw new UsageError(`${key} needs a value`);
    opts[key.slice(2)] = value;
  }
  if (!['server', 'e2e'].includes(opts.suite)) throw new UsageError('--suite must be server or e2e');
  if (!opts.json) throw new UsageError('--json is required');
  if (!opts.junit && !opts.playwright) throw new UsageError('--junit or --playwright is required');
  return opts;
}

function readJunitDir(dir) {
  let names;
  try {
    names = readdirSync(dir, { withFileTypes: true }).filter((d) => d.isFile() && d.name.endsWith('.xml')).map((d) => d.name).sort();
  } catch (err) {
    warning('flaky report', `cannot read ${dir}: ${err.code ?? err.message}`);
    return [];
  }
  if (names.length === 0) {
    warning('flaky report', `no JUnit XML files in ${dir}`);
    return [];
  }
  const texts = [];
  for (const name of names) {
    const path = join(dir, name);
    try {
      const text = readFileSync(path, 'utf8');
      junitCases(text); // validate per file, so one broken file does not hide the others
      texts.push(text);
    } catch (err) {
      warning('flaky report', `cannot parse ${path}: ${err.code ?? err.message}`);
    }
  }
  return flakyFromJunit(texts);
}

function readPlaywright(file) {
  try {
    return flakyFromPlaywright(JSON.parse(readFileSync(file, 'utf8')));
  } catch (err) {
    warning('flaky report', `cannot read ${file}: ${err.code ?? err.message}`);
    return [];
  }
}

function report(args, env) {
  const opts = parseReportArgs(args);
  const found = [];
  if (opts.junit) found.push(...readJunitDir(opts.junit));
  if (opts.playwright) found.push(...readPlaywright(opts.playwright));
  const entries = normalise(found, opts.suite);
  try {
    mkdirSync(dirname(opts.json), { recursive: true });
    writeFileSync(opts.json, `${JSON.stringify({ flaky: entries }, null, 2)}\n`);
  } catch (err) {
    warning('flaky report', `cannot write ${opts.json}: ${err.code ?? err.message}`);
  }
  if (entries.length === 0) {
    console.log('No flaky tests.');
    return;
  }
  const summary = summaryMarkdown(entries);
  if (env.GITHUB_STEP_SUMMARY) {
    try {
      appendFileSync(env.GITHUB_STEP_SUMMARY, `${summary}\n`);
    } catch (err) {
      warning('flaky report', `cannot write the job summary: ${err.code ?? err.message}`);
      console.log(summary);
    }
  } else {
    console.log(summary);
  }
  for (const line of noticeCommands(entries)) console.log(line);
  console.log(`${entries.length} flaky test(s) in the ${opts.suite} suite: passed only on retry.`);
}

function jsonFiles(path) {
  const st = statSync(path);
  if (!st.isDirectory()) return [path];
  return readdirSync(path, { withFileTypes: true })
    .sort((a, b) => (a.name < b.name ? -1 : 1))
    .flatMap((d) => {
      const child = join(path, d.name);
      if (d.isDirectory()) return jsonFiles(child);
      return d.isFile() && d.name.endsWith('.json') ? [child] : [];
    });
}

/** Reads and merges the JSON files of report mode; de-duplicated by suite + id. */
export function readFlakyJson(paths) {
  const byKey = new Map();
  for (const path of paths) {
    let files;
    try {
      files = jsonFiles(path);
    } catch (err) {
      warning('flaky issues', `cannot read ${path}: ${err.code ?? err.message}`);
      continue;
    }
    for (const file of files) {
      let list;
      try {
        list = JSON.parse(readFileSync(file, 'utf8')).flaky;
        if (!Array.isArray(list)) throw new Error('no "flaky" list');
      } catch (err) {
        warning('flaky issues', `cannot read ${file}: ${err.code ?? err.message}`);
        continue;
      }
      for (const e of list) {
        if (typeof e?.id !== 'string' || typeof e?.suite !== 'string' || !/^[a-z0-9-]+$/.test(e.suite)) {
          warning('flaky issues', `skipping a malformed entry in ${file}`);
          continue;
        }
        const key = `${e.suite}\u0000${e.id}`;
        if (!byKey.has(key)) byKey.set(key, { suite: e.suite, id: e.id, error: String(e.error ?? '').slice(0, MAX_ERROR) });
      }
    }
  }
  return [...byKey.values()].sort((a, b) => {
    const ka = `${a.suite}\u0000${a.id}`;
    const kb = `${b.suite}\u0000${b.id}`;
    return ka < kb ? -1 : ka > kb ? 1 : 0;
  });
}

/** Runs gh with an argument array (never a shell); stdin is the --body-file - content. */
function ghCli(args, stdin) {
  return new Promise((resolve, reject) => {
    const child = execFile('gh', args, { maxBuffer: 16 * 1024 * 1024 }, (err, stdout, stderr) => {
      if (err) {
        err.stderr = stderr;
        reject(err);
      } else {
        resolve(stdout);
      }
    });
    child.stdin.on('error', () => {}); // gh may exit before reading stdin; the callback reports the failure
    child.stdin.end(stdin ?? '');
  });
}

async function issues(args, env, gh) {
  if (args.length === 0) throw new UsageError('issues needs at least one JSON file or directory');
  const entries = readFlakyJson(args);
  if (entries.length === 0) {
    console.log('No flaky tests.');
    return;
  }
  if (!env.GITHUB_REPOSITORY) {
    warning('flaky issues', 'GITHUB_REPOSITORY is not set, filing nothing');
    return;
  }
  const server = env.GITHUB_SERVER_URL || 'https://github.com';
  const ctx = {
    repo: env.GITHUB_REPOSITORY,
    runUrl: `${server}/${env.GITHUB_REPOSITORY}/actions/runs/${env.GITHUB_RUN_ID ?? ''}`,
    sha: env.GITHUB_SHA ?? '',
  };
  const r = await fileIssues(entries, ctx, gh);
  console.log(
    `${entries.length} flaky test(s): ${r.created.length} issue(s) created, ${r.commented.length} commented, ` +
      `${r.failed.length} failed, ${r.notFiled.length} not filed.`,
  );
}

export async function main(argv, env = process.env, gh = ghCli) {
  const [mode, ...args] = argv;
  try {
    if (mode === 'report') report(args, env);
    else if (mode === 'issues') await issues(args, env, gh);
    else throw new UsageError(mode ? `unknown mode ${mode}` : 'no mode given');
    return 0;
  } catch (err) {
    if (err instanceof UsageError) {
      console.error(`flaky-report: ${err.message}\n${USAGE}`);
      return 2;
    }
    // Never turn a green job red over the report itself.
    warning(mode === 'issues' ? 'flaky issues' : 'flaky report', `unexpected error: ${err?.message ?? err}`);
    return 0;
  }
}

function isMain() {
  try {
    return process.argv[1] !== undefined && realpathSync(process.argv[1]) === realpathSync(fileURLToPath(import.meta.url));
  } catch {
    return false;
  }
}

if (isMain()) {
  process.exitCode = await main(process.argv.slice(2));
}
