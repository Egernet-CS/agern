import { useId, useState, type ReactNode } from 'react';
import type { Finding, Run, Stage } from '../../api/types';
import { Markdown } from '../chat/Markdown';
import { findingStatuses } from '../pipeline/model';
import { diffLink, locationText, needsClamp, sortFindings } from './model';

/**
 * A stage's verdict (docs/ARCHITECTURE.md §6 "Verdicts"): the headline as the lead, "What was checked", the approver's
 * evidence and minor notes, the summary (behind "Show full text" when there is a headline) and the findings as cards
 * sorted by severity. Old-format verdicts render as before: the summary, then file and detail per finding. All agent
 * text goes through Markdown or is plain text.
 */
export function VerdictPanel({ run, stage }: { run: Run; stage: Stage }) {
  const checked = stage.checked ?? [];
  const evidence = stage.evidence ?? [];
  const notes = stage.notes ?? [];
  const statuses = findingStatuses(run, stage);
  const blockersAbove = stage.role === 'approver' && stage.verdict === 'ESCALATE' && !!run.escalation;
  return (
    <div className="vpanel">
      {stage.headline ? (
        <p className="verdict-headline">{stage.headline}</p>
      ) : (
        stage.summary && <div className="sd-summary"><Markdown text={stage.summary} /></div>
      )}
      {blockersAbove && (
        <p className="small"><a href="#escalation">See the blockers above</a></p>
      )}
      <ListDetails title="What was checked" items={checked} />
      <ListDetails title="Evidence" items={evidence} />
      <ListDetails title="Minor notes" items={notes} />
      {stage.headline && stage.summary && (
        <details className="verdict-more">
          <summary>Show full text</summary>
          <div className="sd-summary"><Markdown text={stage.summary} /></div>
        </details>
      )}
      {stage.findings.length > 0 && (
        <>
          <h3 className="sd-h">Findings <span className="muted">{stage.findings.length}</span></h3>
          <ul className="findings">
            {sortFindings(stage.findings).map(({ finding, index }) => (
              <FindingCard key={index} finding={finding} prUrl={run.prUrl} statuses={statuses[index] ?? []} />
            ))}
          </ul>
        </>
      )}
    </div>
  );
}

/** A collapsed list of short lines ("What was checked", "Evidence", "Minor notes"); nothing when empty. */
export function ListDetails({ title, items }: { title: string; items: string[] }) {
  if (items.length === 0) return null;
  return (
    <details className="verdict-more">
      <summary>
        {title} <span className="muted">{items.length}</span>
      </summary>
      <ul className="verdict-list">
        {items.map((t, i) => (
          <li key={i}><Markdown text={t} /></li>
        ))}
      </ul>
    </details>
  );
}

const SEV_CLASS = new Set(['blocker', 'major', 'minor', 'nit']);

/** One finding: severity, round status, the problem as its title, the location, then the labelled parts. */
function FindingCard({ finding: f, prUrl, statuses }: { finding: Finding; prUrl: string | null; statuses: string[] }) {
  const sev = f.severity.toLowerCase();
  const loc = locationText(f);
  const href = diffLink(prUrl, f);
  const reproduce = f.reproduce ?? [];
  return (
    <li className={`finding ${SEV_CLASS.has(sev) ? `finding--${sev}` : ''} ${f.problem ? 'finding--card' : ''}`}>
      <div className="finding-tags">
        <span className="sev">{f.severity}</span>
        {statuses.map((s) => (
          <span key={s} className={`finding-round ${s.startsWith('resolved') ? 'finding-round--resolved' : s === 'new' ? 'finding-round--new' : ''}`}>{s}</span>
        ))}
      </div>
      {f.problem ? (
        <div className="finding-body">
          <h4 className="finding-title">{f.problem}</h4>
          {loc && (
            <p className="finding-loc">
              {href ? (
                <a href={href} target="_blank" rel="noreferrer"><code className="finding-file">{loc}</code> ↗</a>
              ) : (
                <code className="finding-file">{loc}</code>
              )}
            </p>
          )}
          <dl className="fparts">
            {f.impact && <Part label="Why it matters" long={needsClamp(f.impact)}><Markdown text={f.impact} /></Part>}
            {reproduce.length > 0 && (
              <Part label="How to reproduce" long={needsClamp(reproduce.join('\n'))}>
                <ol className="fsteps">
                  {reproduce.map((s, i) => (
                    <li key={i}><Markdown text={s} /></li>
                  ))}
                </ol>
              </Part>
            )}
            {f.fix && <Part label="Suggested fix" long={needsClamp(f.fix)}><Markdown text={f.fix} /></Part>}
          </dl>
        </div>
      ) : (
        <div>
          {f.file && <code className="finding-file">{f.file}</code>}
          <Markdown text={f.detail} />
        </div>
      )}
    </li>
  );
}

/** A labelled part of a finding; a long one is clamped behind "more". */
function Part({ label, long, children }: { label: string; long: boolean; children: ReactNode }) {
  const [open, setOpen] = useState(false);
  const id = useId();
  return (
    <div className="fpart">
      <dt>{label}</dt>
      <dd>
        <div id={id} className={long && !open ? 'fpart-clamp' : undefined}>{children}</div>
        {long && (
          <button type="button" className="link fpart-more" aria-expanded={open} aria-controls={id} onClick={() => setOpen((o) => !o)}>
            {open ? 'less' : 'more'}
          </button>
        )}
      </dd>
    </div>
  );
}
