// Tests of scripts/flaky-report.mjs: node --test scripts/flaky-report.test.mjs
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';

import {
  commentBody,
  fileIssues,
  flakyFromJunit,
  flakyFromPlaywright,
  issueBody,
  issueTitle,
  noticeCommands,
  summaryMarkdown,
} from './flaky-report.mjs';

const here = dirname(fileURLToPath(import.meta.url));
const script = join(here, 'flaky-report.mjs');
const fixtures = join(here, 'flaky-report-fixtures');

const suite = (cases) => `<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="S" tests="1">\n${cases}\n</testsuite>\n`;

function run(args, env = {}) {
  const res = spawnSync(process.execPath, [script, ...args], {
    encoding: 'utf8',
    env: { PATH: process.env.PATH, ...env },
  });
  return { code: res.status, stdout: res.stdout, stderr: res.stderr };
}

function tmp() {
  return mkdtempSync(join(tmpdir(), 'flaky-report-'));
}

describe('JUnit', () => {
  it('reports a merged <flakyFailure> once, with the decoded message (real Gradle output)', () => {
    const xml = readFileSync(join(fixtures, 'junit-merged-rerun.xml'), 'utf8');
    assert.deepEqual(flakyFromJunit(xml), [
      {
        id: 'dk.egernet.factory.TmpFlakyTest > fails only the first time()',
        error: 'org.opentest4j.AssertionFailedError: first attempt fails <on purpose> & "quoted"',
      },
    ]);
  });

  it('recognises <flakyError> and falls back to the type', () => {
    const xml = suite(`<testcase name="t" classname="C"><flakyError type="java.io.IOException"><stackTrace>x</stackTrace></flakyError></testcase>`);
    assert.deepEqual(flakyFromJunit(xml), [{ id: 'C > t', error: 'java.io.IOException' }]);
  });

  it('reports a duplicate <testcase> (failed, then passed) once', () => {
    const xml = suite(
      `<testcase name="t" classname="C"><failure message="boom" type="E">trace</failure></testcase>
       <testcase name="t" classname="C"/>`,
    );
    assert.deepEqual(flakyFromJunit(xml), [{ id: 'C > t', error: 'boom' }]);
  });

  it('finds a duplicate across files of a directory', () => {
    const a = suite(`<testcase name="t" classname="C"><error message="io"/></testcase>`);
    const b = suite(`<testcase name="t" classname="C"></testcase>`);
    assert.deepEqual(flakyFromJunit([a, b]), [{ id: 'C > t', error: 'io' }]);
  });

  it('ignores tests that failed every time, failed once, were skipped or passed', () => {
    const xml = suite(
      `<testcase name="twice" classname="C"><failure message="a"/></testcase>
       <testcase name="twice" classname="C"><failure message="b"/></testcase>
       <testcase name="merged-twice" classname="C"><failure message="a"/><rerunFailure message="b"/></testcase>
       <testcase name="once" classname="C"><failure message="a"/></testcase>
       <testcase name="skip" classname="C"><skipped/></testcase>
       <testcase name="skip-after-fail" classname="C"><failure message="a"/></testcase>
       <testcase name="skip-after-fail" classname="C"><skipped/></testcase>
       <testcase name="ok" classname="C" time="0.1"></testcase>
       <testcase name="ok2" classname="C"/>`,
    );
    assert.deepEqual(flakyFromJunit(xml), []);
  });

  it('ignores a <testcase> look-alike inside CDATA output', () => {
    const xml = suite(
      `<testcase name="ok" classname="C"/>
       <system-out><![CDATA[<testcase name="fake" classname="X"><flakyFailure message="no"/></testcase>
       <testcase name="ok" classname="C"><failure message="fake"/></testcase>]]></system-out>`,
    );
    assert.deepEqual(flakyFromJunit(xml), []);
  });

  it('decodes entities in name and message', () => {
    const xml = suite(`<testcase name="a &lt;b&gt; &amp; &#39;c&#x27;" classname="C"><flakyFailure message="x &quot;y&quot; &apos;z&apos;"/></testcase>`);
    assert.deepEqual(flakyFromJunit(xml), [{ id: `C > a <b> & 'c'`, error: `x "y" 'z'` }]);
  });

  it('rejects text that is not a JUnit report', () => {
    assert.throws(() => flakyFromJunit('not xml at all'));
    assert.throws(() => flakyFromJunit(suite('<testcase name="t" classname="C"><failure message="x"/>')));
  });
});

describe('Playwright', () => {
  const report = {
    suites: [
      {
        title: 'login.spec.ts',
        file: 'login.spec.ts',
        specs: [
          { title: 'passes', file: 'login.spec.ts', tests: [{ status: 'expected', results: [{ retry: 0, status: 'passed' }] }] },
          {
            title: 'fails',
            file: 'login.spec.ts',
            tests: [
              {
                status: 'unexpected',
                results: [
                  { retry: 0, status: 'failed', error: { message: 'a' } },
                  { retry: 1, status: 'failed', error: { message: 'b' } },
                ],
              },
            ],
          },
          { title: 'skipped', file: 'login.spec.ts', tests: [{ status: 'skipped', results: [] }] },
        ],
        suites: [
          {
            title: 'TOTP',
            file: 'login.spec.ts',
            specs: [],
            suites: [
              {
                title: 'enrolment',
                file: 'login.spec.ts',
                specs: [
                  {
                    title: 'enrols',
                    file: 'login.spec.ts',
                    line: 12,
                    tests: [
                      {
                        status: 'flaky',
                        results: [
                          { retry: 0, status: 'timedOut', error: { message: '\u001b[31mTimeout\u001b[39m 15000ms exceeded' } },
                          { retry: 1, status: 'passed' },
                        ],
                      },
                    ],
                  },
                ],
              },
            ],
          },
        ],
      },
    ],
  };

  it('reports a flaky test in nested describes with file, describes and title, ANSI stripped', () => {
    assert.deepEqual(flakyFromPlaywright(report), [
      { id: 'login.spec.ts › TOTP › enrolment › enrols', error: 'Timeout 15000ms exceeded' },
    ]);
  });

  it('reads a real Playwright report (retries: 1, first attempt failed)', () => {
    const real = JSON.parse(readFileSync(join(fixtures, 'playwright-flaky.json'), 'utf8'));
    assert.deepEqual(flakyFromPlaywright(real), [
      {
        id: 'flaky.spec.ts › outer › inner › fails first',
        error: 'Error: first attempt fails\n\nexpect(received).toBe(expected) // Object.is equality\n\nExpected: 1\nReceived: 0',
      },
    ]);
  });

  it('reports nothing for expected, unexpected and skipped tests', () => {
    const clean = structuredClone(report);
    clean.suites[0].suites = [];
    assert.deepEqual(flakyFromPlaywright(clean), []);
  });

  it('rejects JSON that is not a Playwright report', () => {
    assert.throws(() => flakyFromPlaywright({ foo: 1 }));
  });
});

describe('output', () => {
  it('escapes |, newlines and backticks in the summary table and cuts the error', () => {
    const md = summaryMarkdown([
      { suite: 'server', id: 'C > a|b', error: `line1\nline2 \`code\` | ${'x'.repeat(300)}` },
    ]);
    assert.match(md, /^### Flaky tests\n\nThese tests failed and then passed on retry\. The job is green, but they need fixing\.\n/);
    assert.match(md, /\| Test \| Suite \| First failure \|/);
    const row = md.split('\n').find((l) => l.startsWith('| C'));
    assert.ok(row.startsWith('| C &gt; a\\|b | server | line1 line2 code \\| '), row);
    assert.ok(!row.includes('`'));
    // Backticks are removed before the cut.
    assert.equal((row.match(/x/g) ?? []).length, 200 - 'line1\nline2 code | '.length);
  });

  it('escapes notice commands and caps them at 10', () => {
    const entries = Array.from({ length: 12 }, (_, i) => ({ suite: 'e2e', id: `t${i} 100%\n::error::x`, error: '' }));
    const lines = noticeCommands(entries);
    assert.equal(lines.length, 10);
    assert.equal(lines[0], '::notice title=Flaky test::e2e: t0 100%25%0A::error::x passed only on retry');
    for (const l of lines) assert.ok(!l.includes('\n'));
  });

  it('writes the summary, the notices and the JSON for flaky input', () => {
    const dir = tmp();
    const summary = join(dir, 'summary.md');
    writeFileSync(summary, 'before\n');
    const out = join(dir, 'nested', 'out.json');
    const res = run(['report', '--suite', 'server', '--junit', fixtures, '--json', out], { GITHUB_STEP_SUMMARY: summary });
    assert.equal(res.code, 0, res.stderr);
    assert.match(res.stdout, /^::notice title=Flaky test::server: dk\.egernet\.factory\.TmpFlakyTest > fails only the first time\(\) passed only on retry$/m);
    assert.match(res.stdout, /1 flaky test/);
    const md = readFileSync(summary, 'utf8');
    assert.ok(md.startsWith('before\n### Flaky tests\n'), md);
    assert.match(md, /TmpFlakyTest &gt; fails only the first time\(\) \| server \| org\.opentest4j/);
    assert.deepEqual(JSON.parse(readFileSync(out, 'utf8')), {
      flaky: [
        {
          suite: 'server',
          id: 'dk.egernet.factory.TmpFlakyTest > fails only the first time()',
          error: 'org.opentest4j.AssertionFailedError: first attempt fails <on purpose> & "quoted"',
        },
      ],
    });
  });

  it('writes no summary and an empty list for clean input', () => {
    const dir = tmp();
    const junit = join(dir, 'junit');
    mkdirSync(junit);
    writeFileSync(join(junit, 'TEST-C.xml'), suite('<testcase name="t" classname="C"/>'));
    const pw = join(dir, 'pw.json');
    writeFileSync(pw, JSON.stringify({ suites: [] }));
    const summary = join(dir, 'summary.md');
    const out = join(dir, 'out.json');
    const res = run(['report', '--suite', 'e2e', '--junit', junit, '--playwright', pw, '--json', out], { GITHUB_STEP_SUMMARY: summary });
    assert.equal(res.code, 0, res.stderr);
    assert.equal(res.stdout, 'No flaky tests.\n');
    assert.throws(() => readFileSync(summary));
    assert.deepEqual(JSON.parse(readFileSync(out, 'utf8')), { flaky: [] });
  });

  it('exits 0 with a warning for a missing directory or file and invalid JSON or XML', () => {
    const dir = tmp();
    const out = join(dir, 'out.json');
    const cases = [];
    cases.push(['--junit', join(dir, 'missing')]);
    const empty = join(dir, 'empty');
    mkdirSync(empty);
    cases.push(['--junit', empty]);
    const broken = join(dir, 'broken');
    mkdirSync(broken);
    writeFileSync(join(broken, 'TEST-a.xml'), '<<<not xml');
    cases.push(['--junit', broken]);
    cases.push(['--playwright', join(dir, 'missing.json')]);
    const badJson = join(dir, 'bad.json');
    writeFileSync(badJson, '{ nope');
    cases.push(['--playwright', badJson]);
    for (const input of cases) {
      const res = run(['report', '--suite', 'server', ...input, '--json', out]);
      assert.equal(res.code, 0, `${input}: ${res.stderr}`);
      assert.match(res.stdout, /^::warning::flaky report: /m, input.join(' '));
      assert.match(res.stdout, /No flaky tests\./);
      assert.deepEqual(JSON.parse(readFileSync(out, 'utf8')), { flaky: [] });
    }
  });

  it('keeps the good files of a directory with a broken one', () => {
    const dir = tmp();
    writeFileSync(join(dir, 'TEST-a.xml'), '<<<not xml');
    writeFileSync(join(dir, 'TEST-b.xml'), readFileSync(join(fixtures, 'junit-merged-rerun.xml')));
    const out = join(dir, 'out.json');
    const res = run(['report', '--suite', 'server', '--junit', dir, '--json', out]);
    assert.equal(res.code, 0);
    assert.match(res.stdout, /::warning::flaky report: cannot parse/);
    assert.equal(JSON.parse(readFileSync(out, 'utf8')).flaky.length, 1);
  });

  it('exits 2 on wrong usage', () => {
    assert.equal(run([]).code, 2);
    assert.equal(run(['nope']).code, 2);
    assert.equal(run(['report', '--suite', 'web', '--junit', 'x', '--json', 'y']).code, 2);
    assert.equal(run(['report', '--suite', 'server', '--junit', 'x']).code, 2);
    assert.equal(run(['issues']).code, 2);
  });
});

describe('issues', () => {
  const ctx = { repo: 'o/r', runUrl: 'https://github.com/o/r/actions/runs/42', sha: '0123456789abcdef' };
  const entry = (id, error = 'boom') => ({ suite: 'server', id, error });

  function fakeGh({ open = [], fail = () => false } = {}) {
    const calls = [];
    let next = 100;
    const gh = async (args, stdin) => {
      calls.push({ args, stdin });
      if (fail(args)) throw Object.assign(new Error('gh failed'), { stderr: 'HTTP 502' });
      if (args[0] === 'label') throw Object.assign(new Error('exit 1'), { stderr: 'label "flaky" already exists' });
      if (args[0] === 'issue' && args[1] === 'list') return JSON.stringify(open);
      if (args[0] === 'issue' && args[1] === 'create') return `https://github.com/o/r/issues/${next++}\n`;
      return '';
    };
    return { gh, calls };
  }
  const creates = (calls) => calls.filter((c) => c.args[0] === 'issue' && c.args[1] === 'create');

  it('creates an issue with the label, the exact title and the run URL for a new flaky test', async () => {
    const { gh, calls } = fakeGh();
    const r = await fileIssues([entry('C > t')], ctx, gh);
    assert.equal(r.created.length, 1);
    assert.deepEqual(calls[0].args.slice(0, 3), ['label', 'create', 'flaky']);
    assert.deepEqual(calls[1].args, ['issue', 'list', '--repo', 'o/r', '--label', 'flaky', '--state', 'open', '--limit', '500', '--json', 'number,title']);
    const [create] = creates(calls);
    assert.deepEqual(create.args, ['issue', 'create', '--repo', 'o/r', '--title', 'Flaky test: C > t', '--label', 'flaky', '--body-file', '-']);
    assert.ok(create.stdin.includes(ctx.runUrl));
    assert.ok(create.stdin.includes(ctx.sha));
    assert.match(create.stdin, /Close it when the cause is fixed\./);
  });

  it('comments on the open issue with the same title and creates none', async () => {
    const { gh, calls } = fakeGh({ open: [{ number: 7, title: 'Flaky test: C > t' }, { number: 8, title: 'Flaky test: C > t2' }] });
    const r = await fileIssues([entry('C > t')], ctx, gh);
    assert.equal(r.commented.length, 1);
    assert.equal(creates(calls).length, 0);
    const comment = calls.find((c) => c.args[1] === 'comment');
    assert.deepEqual(comment.args, ['issue', 'comment', '7', '--repo', 'o/r', '--body-file', '-']);
    assert.ok(comment.stdin.startsWith(`Passed only on retry again: ${ctx.runUrl} (commit 0123456, server).`));
  });

  it('keeps an error with three or more backticks inside its fence', () => {
    const error = 'a ``` b ```` c\n```\n@someone';
    for (const body of [issueBody(entry('C > t', error), ctx), commentBody(entry('C > t', error), ctx)]) {
      const fences = body.split('\n').filter((l) => l.startsWith('```'));
      assert.equal(fences.length % 2, 0, body);
      assert.ok(!/`{3}/.test(body.replace(/^```(text)?$/gm, '')), body);
      assert.ok(body.includes('@someone'));
    }
  });

  it('files at most 10 tests', async () => {
    const { gh, calls } = fakeGh();
    const entries = Array.from({ length: 11 }, (_, i) => entry(`C > t${String(i).padStart(2, '0')}`));
    const r = await fileIssues(entries, ctx, gh);
    assert.equal(creates(calls).length, 10);
    assert.deepEqual(r.notFiled.map((e) => e.id), ['C > t10']);
  });

  it('does not throw when gh fails and still processes the other tests', async () => {
    const { gh, calls } = fakeGh({ fail: (args) => args[1] === 'create' && args.includes('Flaky test: C > a') });
    const r = await fileIssues([entry('C > a'), entry('C > b')], ctx, gh);
    assert.deepEqual(r.failed.map((e) => e.id), ['C > a']);
    assert.deepEqual(r.created.map((e) => e.id), ['C > b']);
    assert.equal(creates(calls).length, 2);
  });

  it('files nothing when the open issues cannot be listed', async () => {
    const { gh, calls } = fakeGh({ fail: (args) => args[1] === 'list' });
    const r = await fileIssues([entry('C > a')], ctx, gh);
    assert.equal(r.failed.length, 1);
    assert.equal(creates(calls).length, 0);
  });

  it('cuts a long id to a title of at most 200 characters, the same every time', () => {
    const id = `C > ${'very long name '.repeat(30)}`;
    const t1 = issueTitle(entry(id));
    assert.ok(t1.length <= 200);
    assert.ok(t1.startsWith('Flaky test: C > very long'));
    assert.equal(issueTitle(entry(id)), t1);
    assert.equal(issueTitle(entry('C > t\nx')), 'Flaky test: C > t x');
  });

  it('issues mode merges JSON files, exits 0 without entries and when gh is missing', () => {
    const dir = tmp();
    writeFileSync(join(dir, 'e2e.json'), JSON.stringify({ flaky: [] }));
    let res = run(['issues', dir], { GITHUB_REPOSITORY: 'o/r' });
    assert.equal(res.code, 0);
    assert.equal(res.stdout, 'No flaky tests.\n');
    mkdirSync(join(dir, 'flaky-server'));
    writeFileSync(join(dir, 'flaky-server', 'server.json'), JSON.stringify({ flaky: [entry('C > t')] }));
    // An empty PATH: gh cannot be found, which is a warning per gh call, never a failure.
    res = spawnSync(process.execPath, [script, 'issues', dir, join(dir, 'missing')], {
      encoding: 'utf8',
      env: { PATH: '', GITHUB_REPOSITORY: 'o/r', GITHUB_RUN_ID: '1', GITHUB_SHA: 'abc' },
    });
    assert.equal(res.status, 0, res.stderr);
    assert.match(res.stdout, /::warning::flaky issues: cannot read .*missing/);
    assert.match(res.stdout, /::warning::flaky issues: cannot list the open flaky issues/);
  });

  it('never invokes a shell', () => {
    const source = readFileSync(script, 'utf8');
    assert.match(source, /^import \{ execFile \} from 'node:child_process';$/m);
    assert.ok(!/shell\s*:/.test(source));
    assert.ok(source.includes("execFile('gh', args"));
  });
});
