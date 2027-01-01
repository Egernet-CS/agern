import { hiddenCount, sizeLine, visibleParts } from '../../lib/hiddenText';
import { Notice } from './ui';

/** Untrusted text on one line with invisible and direction-changing characters written out. */
export function VisibleText({ text, multiline }: { text: string; multiline?: boolean }) {
  return (
    <bdi>
      {visibleParts(text, multiline).map((p, i) =>
        p.hidden ? (
          <mark key={i} className="hidden-char" title="A character that is not visible">
            {p.text}
          </mark>
        ) : (
          p.text
        ),
      )}
    </bdi>
  );
}

/** Untrusted text of several lines: numbered, never cut, with its size when it is more than one short line. */
export function VisibleCode({ text }: { text: string }) {
  const size = sizeLine(text);
  return (
    <>
      {size && <p className="small muted confirmation-size">{size}</p>}
      <pre className="confirmation-code confirmation-code--lines">
        {text.replace(/\r\n/g, '\n').split('\n').map((line, i) => (
          <span key={i} className="code-line">
            <VisibleText text={line} multiline />
            {'\n'}
          </span>
        ))}
      </pre>
    </>
  );
}

/** Warns when any of the texts, each with whether several lines are normal in it, has hidden characters. */
export function HiddenTextNotice({ texts }: { texts: { text: string | null | undefined; multiline?: boolean }[] }) {
  const n = texts.reduce((sum, t) => sum + hiddenCount(t.text ?? '', t.multiline), 0);
  if (n === 0) return null;
  return (
    <Notice tone="warn" title="Hidden characters">
      <p>
        {n === 1 ? 'One character here is' : `${n} characters here are`} normally invisible or change the order text is shown in. {n === 1 ? 'It is' : 'They are'}{' '}
        written out as <mark className="hidden-char">U+…</mark>. Do not go on unless you know why.
      </p>
    </Notice>
  );
}
