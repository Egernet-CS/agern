// Inline Markdown parser of the web app's small renderer (components/chat/Markdown.tsx), kept dependency-free so the
// unit tests can import it: code spans, bold, italics, [text](url) links, bare URLs and CommonMark backslash escapes.
//
// Escapes: a backslash before ASCII punctuation stands for that character without its Markdown meaning. Code spans are
// recognised first (nothing is unescaped inside them); each remaining escape is replaced by a private-use sentinel that
// encodes the character, so the inline regex never sees it as markup. Sentinels become the bare character again in
// text, link text and link destinations, and backslash + character in code spans and bare URLs (kept verbatim).

export type InlineToken =
  | { t: 'text'; text: string }
  | { t: 'code'; text: string }
  | { t: 'strong' | 'em'; children: InlineToken[] }
  | { t: 'link'; href: string; children: InlineToken[] }
  | { t: 'autolink'; href: string };

const BASE = 0xe000;
/** Sentinel range: one code point per ASCII character (only punctuation is ever produced). */
const SENTINELS = /[-]/g;
/** Code spans (left untouched) or a backslash escape of ASCII punctuation. */
const ESCAPES = /(`+)([\s\S]*?[^`])\1(?!`)|\\([!-/:-@[-`{-~])/g;

const INLINE = /(`+)([\s\S]*?[^`])\1(?!`)|\*\*([^*]+)\*\*|__([^_]+)__|(?<![\w*])\*([^*\s][^*]*?)\*(?!\w)|(?<![\w])_([^_\s][^_]*?)_(?![\w])|\[([^\]]+)\]\((https?:\/\/[^\s)]+|\/[^\s)]*)\)|(https?:\/\/[^\s<>()]+[^\s<>().,;:!?'"])/g;

function encode(text: string): string {
  // Sentinel-range characters already in the input would otherwise be decoded into punctuation they never were.
  return text
    .replace(SENTINELS, '�')
    .replace(ESCAPES, (m: string, _ticks: string | undefined, _code: string | undefined, punct: string | undefined) =>
      punct === undefined ? m : String.fromCharCode(BASE + punct.charCodeAt(0)),
    );
}

const bare = (s: string) => s.replace(SENTINELS, (c) => String.fromCharCode(c.charCodeAt(0) - BASE));
const verbatim = (s: string) => s.replace(SENTINELS, (c) => `\\${String.fromCharCode(c.charCodeAt(0) - BASE)}`);

function tokens(text: string): InlineToken[] {
  const out: InlineToken[] = [];
  let last = 0;
  const pushText = (s: string) => {
    if (!s) return;
    const prev = out[out.length - 1];
    if (prev?.t === 'text') prev.text += bare(s);
    else out.push({ t: 'text', text: bare(s) });
  };
  for (const m of text.matchAll(INLINE)) {
    const idx = m.index ?? 0;
    if (idx > last) pushText(text.slice(last, idx));
    if (m[2] !== undefined) out.push({ t: 'code', text: verbatim(m[2]) });
    else if (m[3] !== undefined || m[4] !== undefined) out.push({ t: 'strong', children: tokens(m[3] ?? m[4]) });
    else if (m[5] !== undefined || m[6] !== undefined) out.push({ t: 'em', children: tokens(m[5] ?? m[6]) });
    else if (m[7] !== undefined) out.push({ t: 'link', href: bare(m[8]), children: tokens(m[7]) });
    else if (m[9] !== undefined) out.push({ t: 'autolink', href: verbatim(m[9]) });
    last = idx + m[0].length;
  }
  if (last < text.length) pushText(text.slice(last));
  return out;
}

/** Parses one line (or paragraph) of inline Markdown into tokens. */
export function inlineTokens(text: string): InlineToken[] {
  return tokens(encode(text));
}

function plain(ts: InlineToken[]): string {
  return ts
    .map((tk) => {
      switch (tk.t) {
        case 'text':
        case 'code':
          return tk.text;
        case 'autolink':
          return tk.href;
        default:
          return plain(tk.children);
      }
    })
    .join('');
}

/** The text with its inline Markdown syntax removed: links become their text, code its content, escapes unescaped. */
export function inlinePlain(text: string): string {
  return plain(inlineTokens(text));
}
