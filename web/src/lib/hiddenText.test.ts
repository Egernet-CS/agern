import assert from 'node:assert/strict';
import { test } from 'node:test';
import { hiddenCount, sizeLine, visibleParts } from './hiddenText.ts';

const shown = (s: string, multiline = false) => visibleParts(s, multiline).map((p) => (p.hidden ? `⟨${p.text}⟩` : p.text)).join('');

test('bidi, zero-width, control and filler characters are written out', () => {
  const all = [
    0x00, 0x07, 0x1b, 0x7f, 0x85, 0xa0, 0xad, 0x34f, 0x61c, 0x115f, 0x180e, 0x2003, 0x200b, 0x200c, 0x200d, 0x200e, 0x200f, 0x2028, 0x2029, 0x202a, 0x202b,
    0x202c, 0x202d, 0x202e, 0x2060, 0x2065, 0x2066, 0x2067, 0x2068, 0x2069, 0x2800, 0x3000, 0x3164, 0xe000, 0xfe0f, 0xfeff, 0xffa0, 0xe0041, 0xe0100,
  ];
  for (const cp of all) {
    const name = `U+${cp.toString(16).toUpperCase().padStart(4, '0')}`;
    assert.equal(shown(`a${String.fromCodePoint(cp)}b`, true), `a⟨${name}⟩b`, name);
  }
  assert.equal(shown('a\ud800b'), 'a⟨U+D800⟩b');
});

test('ordinary text stays as it is', () => {
  for (const s of ['echo "blåbærgrød" && ls -la', '日本語 עברית', '🚀 done', '']) {
    assert.equal(shown(s), s);
    assert.equal(hiddenCount(s), 0);
  }
});

test('newlines and tabs show as such only where several lines are expected', () => {
  assert.equal(shown('a\n\tb', true), 'a\n\tb');
  assert.equal(shown('a\n\tb'), 'a⟨U+000A⟩⟨U+0009⟩b');
  // Windows line ends are plain line ends; a lone carriage return is not.
  assert.equal(shown('a\r\nb', true), 'a\nb');
  assert.equal(shown('a\rb', true), 'a⟨U+000D⟩b');
});

test('long and multi-line text says how much there is', () => {
  assert.equal(sizeLine('restart'), null);
  assert.equal(sizeLine('one\ntwo'), '2 lines, 7 characters, shown in full');
  assert.equal(sizeLine('x'.repeat(5000)), '1 line, 5,000 characters, shown in full');
});
