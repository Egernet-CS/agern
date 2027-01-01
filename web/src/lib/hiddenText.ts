// Characters a person cannot see, or that change the order other characters are shown in (docs/ARCHITECTURE.md §7
// "Confirmations"). The server's HiddenText.kt knows the same characters.

// Joiners and variation selectors are meant one by one here.
// eslint-disable-next-line no-misleading-character-class
const HIDDEN = new RegExp('[\\p{Cc}\\p{Cf}\\p{Cs}\\p{Co}\\p{Zl}\\p{Zp}\\u034F\\u115F\\u1160\\u17B4\\u17B5\\u180B-\\u180F\\u2065\\u2800\\u3164\\uFE00-\\uFE0F\\uFFA0\\uFFF0-\\uFFF8\\u{E0000}-\\u{E0FFF}]|(?! )\\p{Zs}', 'gu');

export type TextPart = { text: string; hidden: boolean };

const escaped = (c: string) => `U+${c.codePointAt(0)!.toString(16).toUpperCase().padStart(4, '0')}`;

/** [text] in pieces, each hidden character as its own piece such as `U+202E`. [multiline]: newlines and tabs stay. */
export function visibleParts(text: string, multiline = false): TextPart[] {
  const s = multiline ? text.replace(/\r\n/g, '\n') : text;
  const out: TextPart[] = [];
  let at = 0;
  for (const m of s.matchAll(HIDDEN)) {
    if (multiline && (m[0] === '\n' || m[0] === '\t')) continue;
    if (m.index > at) out.push({ text: s.slice(at, m.index), hidden: false });
    out.push({ text: escaped(m[0]), hidden: true });
    at = m.index + m[0].length;
  }
  if (at < s.length) out.push({ text: s.slice(at), hidden: false });
  return out;
}

export const hiddenCount = (text: string, multiline = false): number => visibleParts(text, multiline).filter((p) => p.hidden).length;

/** What a person should know about how much there is to read: `3 lines, 1,204 characters`; null for one short line. */
export function sizeLine(text: string): string | null {
  const s = text.replace(/\r\n/g, '\n');
  const lines = s.split('\n').length;
  if (lines === 1 && s.length <= 200) return null;
  return `${lines} line${lines === 1 ? '' : 's'}, ${s.length.toLocaleString('en-GB')} characters, shown in full`;
}
