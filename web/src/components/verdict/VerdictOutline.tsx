import { useId, useState } from 'react';
import type { Run, Stage, StageRole } from '../../api/types';
import { roundName, stagesFor } from '../pipeline/model';
import { Verdict } from '../ui/ui';
import { VerdictPanel } from './VerdictPanel';
import { severityCounts } from './model';

const ROLES: StageRole[] = ['security', 'ux', 'ui-design', 'code', 'approver'];

/** The latest stage with a verdict of each reviewer and the approver, in pipeline order. */
export function outlineStages(run: Run): Stage[] {
  return ROLES.map((role) => stagesFor(run, role).filter((s) => s.verdict).pop()).filter((s): s is Stage => !!s);
}

/**
 * A short outline of the verdicts (docs/ARCHITECTURE.md §10 "Run page"): one row per role for its latest verdict, with the
 * headline (or the start of the summary) and the findings by severity. A row expands the full verdict in place; "Open
 * stage" selects that stage and round. Nothing when no stage has a verdict yet.
 */
export function VerdictOutline({ run, onOpen }: { run: Run; onOpen: (role: StageRole, round: number) => void }) {
  const stages = outlineStages(run);
  if (stages.length === 0) return null;
  return (
    <section className="voutline" aria-label="Verdicts">
      <h2 className="sd-h">Verdicts</h2>
      <ul className="voutline-list">
        {stages.map((s) => (
          <OutlineRow key={s.id} run={run} stage={s} onOpen={onOpen} />
        ))}
      </ul>
    </section>
  );
}

function OutlineRow({ run, stage, onOpen }: { run: Run; stage: Stage; onOpen: (role: StageRole, round: number) => void }) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const lead = stage.headline ?? ((stage.summary ?? '').length > 140 ? `${(stage.summary ?? '').slice(0, 140).trimEnd()}…` : stage.summary ?? '');
  return (
    <li className={`voutline-row ${open ? 'is-open' : ''}`}>
      <button type="button" className="voutline-btn" aria-expanded={open} aria-controls={id} onClick={() => setOpen((o) => !o)}>
        <span className="voutline-role">{stage.role}</span>
        <span className="voutline-round muted">{roundName(stage.round, run)}</span>
        <Verdict v={stage.verdict} />
        <span className="voutline-lead">{lead}</span>
        <span className="voutline-count muted">{stage.role === 'approver' ? '' : severityCounts(stage.findings)}</span>
        <span className="voutline-caret" aria-hidden>{open ? '▾' : '▸'}</span>
      </button>
      <div id={id} hidden={!open} className="voutline-body">
        {open && (
          <>
            <VerdictPanel run={run} stage={stage} />
            <button type="button" className="btn btn--sm btn--ghost" onClick={() => onOpen(stage.role, stage.round)}>Open stage</button>
          </>
        )}
      </div>
    </li>
  );
}
