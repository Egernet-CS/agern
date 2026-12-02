// Unit tests of the inline Markdown parser behind components/chat/Markdown.tsx, for Node's built-in runner (`npm test`).
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { inlinePlain, inlineTokens, type InlineToken } from './inlineMarkdown.ts';

const text = (t: string): InlineToken => ({ t: 'text', text: t });

test('escaped punctuation outside a link is plain text', () => {
  assert.deepEqual(inlineTokens('\\(a\\) \\[b\\] \\*c\\* \\_d\\_ \\`e\\` \\\\'), [text('(a) [b] *c* _d_ `e` \\')]);
});

test('every ASCII punctuation character can be escaped', () => {
  const punct = '!"#$%&\'()*+,-./:;<=>?@[\\]^_`{|}~';
  assert.equal(punct.length, 32);
  for (const c of punct) assert.deepEqual(inlineTokens(`\\${c}`), [text(c)], `\\${c}`);
  assert.deepEqual(inlineTokens([...punct].map((c) => `\\${c}`).join('')), [text(punct)]);
});

test('escapes inside link text: the check name of a checks-failed reason', () => {
  assert.deepEqual(inlineTokens('[Manual \\(screenshots and PDF\\)](https://example.test/1) (failure)'), [
    { t: 'link', href: 'https://example.test/1', children: [text('Manual (screenshots and PDF)')] },
    text(' (failure)'),
  ]);
  assert.deepEqual(inlineTokens('[a \\[b\\] c](https://x.test/)'), [
    { t: 'link', href: 'https://x.test/', children: [text('a [b] c')] },
  ]);
});

test('escapes inside bold and italics', () => {
  assert.deepEqual(inlineTokens('**a \\* b**'), [{ t: 'strong', children: [text('a * b')] }]);
  assert.deepEqual(inlineTokens('*a \\_ b*'), [{ t: 'em', children: [text('a _ b')] }]);
});

test('an escaped character never starts markup', () => {
  assert.deepEqual(inlineTokens('\\*x\\*'), [text('*x*')]);
  // No [a] link (the bare URL is still an autolink, as it would be anywhere else).
  const auto = [text('[a]('), { t: 'autolink', href: 'https://x.test' } as InlineToken, text(')')];
  assert.deepEqual(inlineTokens('\\[a\\](https://x.test)'), auto);
  assert.deepEqual(inlineTokens('[a\\](https://x.test)'), auto);
  assert.deepEqual(inlineTokens('\\[a\\](/p/x)'), [text('[a](/p/x)')]);
  assert.deepEqual(inlineTokens('\\`x\\`'), [text('`x`')]);
  assert.deepEqual(inlineTokens('[a](\\/etc)'), [text('[a](/etc)')]);
});

test('nothing is unescaped inside code spans, and a backslash before the closing backtick does not swallow it', () => {
  assert.deepEqual(inlineTokens('`a\\*b`'), [{ t: 'code', text: 'a\\*b' }]);
  assert.deepEqual(inlineTokens('`C:\\dir\\`'), [{ t: 'code', text: 'C:\\dir\\' }]);
  assert.deepEqual(inlineTokens('see `C:\\dir\\` and \\(x\\)'), [text('see '), { t: 'code', text: 'C:\\dir\\' }, text(' and (x)')]);
});

test('a backslash before anything but ASCII punctuation stays', () => {
  assert.deepEqual(inlineTokens('C:\\Users\\me'), [text('C:\\Users\\me')]);
  assert.deepEqual(inlineTokens('end \\'), [text('end \\')]);
  assert.deepEqual(inlineTokens('a\\ b \\1 \\é'), [text('a\\ b \\1 \\é')]);
});

test('link destinations are unescaped; bare URLs are kept verbatim', () => {
  assert.deepEqual(inlineTokens('[x](https://x.test/a\\_b)'), [{ t: 'link', href: 'https://x.test/a_b', children: [text('x')] }]);
  assert.deepEqual(inlineTokens('https://x.test/a\\_b'), [{ t: 'autolink', href: 'https://x.test/a\\_b' }]);
});

test('private-use characters in the input never turn into punctuation or markup', () => {
  const star = String.fromCharCode(0xe000 + 42);
  const out = inlineTokens(`${star}x${star}`);
  assert.equal(out.length, 1);
  assert.equal(out[0].t, 'text');
  assert.ok(!(out[0] as { text: string }).text.includes('*'));
});

test('text without backslashes parses as before', () => {
  assert.deepEqual(
    inlineTokens('Hi **bold** and *it* and _it2_ `code` [ext](https://e.test/a) [rel](/p/x) see https://e.test/b.'),
    [
      text('Hi '),
      { t: 'strong', children: [text('bold')] },
      text(' and '),
      { t: 'em', children: [text('it')] },
      text(' and '),
      { t: 'em', children: [text('it2')] },
      text(' '),
      { t: 'code', text: 'code' },
      text(' '),
      { t: 'link', href: 'https://e.test/a', children: [text('ext')] },
      text(' '),
      { t: 'link', href: '/p/x', children: [text('rel')] },
      text(' see '),
      { t: 'autolink', href: 'https://e.test/b' },
      text('.'),
    ],
  );
  assert.deepEqual(inlineTokens('[no](javascript:alert(1))'), [text('[no](javascript:alert(1))')]);
});

test('inlinePlain strips the Markdown of a checks-failed reason', () => {
  const reason =
    'Checks failed on `1d8870c` of #42, so Agern did not merge it: [Manual \\(screenshots and PDF\\)](https://github.com/acme/web-shop/runs/1) (failure), ' +
    '[CI](https://github.com/acme/web-shop/runs/2) (failure). Push a fix to the branch or re-run the checks, then approve again; the run owner can also merge anyway on the run page.';
  const plain = inlinePlain(reason);
  assert.equal(
    plain,
    'Checks failed on 1d8870c of #42, so Agern did not merge it: Manual (screenshots and PDF) (failure), CI (failure). Push a fix to the branch or re-run the checks, then approve again; the run owner can also merge anyway on the run page.',
  );
  for (const s of ['\\', '[', '](', '`']) assert.ok(!plain.includes(s), s);
  assert.equal(inlinePlain('**a** *b* see https://e.test/x'), 'a b see https://e.test/x');
  assert.equal(inlinePlain(''), '');
});
