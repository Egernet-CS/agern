// The run's screenshots: the "Screenshots" section near the top of the run page with its before/after pairs, and the
// screenshots of one stage (docs/ARCHITECTURE.md §6 "Screenshots", §10). Captions, pair ids and ref names are untrusted
// and only ever rendered as text.
import { useState, type ReactNode } from 'react';
import { api, type Run, type Screenshot, type Stage } from '../../api';
import { bytes } from '../../lib/format';
import { roundName } from '../pipeline/model';
import { ApiImage, ApiImageLink } from '../ui/ApiFile';
import { Dialog } from '../ui/ui';
import { otherShots, pairsOf, shotCount, shotLabel, stagePairs, stageUnpaired, type ShotPair } from './model';

/** What the lightbox shows: the screenshot and its label (e.g. "Before (main @ abc1234)"), if it is one side of a pair. */
type Opened = { shot: Screenshot; label: string | null };

function ShotLightbox({ runId, opened, onClose }: { runId: string; opened: Opened | null; onClose: () => void }) {
  return (
    <Dialog open={opened !== null} onClose={onClose} title="Screenshot" wide>
      {opened && (
        <div className="att-lightbox shot-lightbox">
          <ApiImage src={api.screenshotUrl(runId, opened.shot.id)} alt={opened.label ? `${opened.label}: ${opened.shot.caption}` : opened.shot.caption} />
          {opened.label && <p className="shot-side-label">{opened.label}</p>}
          <p className="shot-caption">{opened.shot.caption}</p>
          <p className="muted small">
            {opened.shot.mediaType} · {bytes(opened.shot.size)} · {opened.shot.width}×{opened.shot.height} ·{' '}
            <ApiImageLink href={api.screenshotUrl(runId, opened.shot.id)}>Open full size ↗</ApiImageLink>
          </p>
        </div>
      )}
    </Dialog>
  );
}

/** The thumbnail grid of plain screenshots. */
function ShotGrid({ runId, shots, onOpen }: { runId: string; shots: Screenshot[]; onOpen: (o: Opened) => void }) {
  return (
    <ul className="shots">
      {shots.map((s) => (
        <li key={s.id}>
          <figure className="shot">
            <button type="button" className="shot-thumb" onClick={() => onOpen({ shot: s, label: null })} aria-label={`Open screenshot: ${s.caption}`}>
              <ApiImage src={api.screenshotUrl(runId, s.id)} alt={s.caption} loading="lazy" width={s.width} height={s.height} />
            </button>
            <figcaption>{s.caption}</figcaption>
          </figure>
        </li>
      ))}
    </ul>
  );
}

/** One side of a pair card: its label and the image as a button, or "Not captured". */
function PairSide({ runId, side, shot, caption, onOpen }: {
  runId: string; side: 'before' | 'after'; shot: Screenshot | null; caption: string; onOpen: (o: Opened) => void;
}) {
  const label = shotLabel(shot, side);
  const name = side === 'before' ? 'Before' : 'After';
  return (
    <div className={`pair-side pair-side--${side}`}>
      <p className="pair-label">{label}</p>
      {shot ? (
        <button type="button" className="pair-img" onClick={() => onOpen({ shot, label })} aria-label={`Open screenshot: ${name} — ${shot.caption}`}>
          <ApiImage src={api.screenshotUrl(runId, shot.id)} alt={`${name}: ${shot.caption}`} loading="lazy" width={shot.width} height={shot.height} />
        </button>
      ) : (
        <p className="pair-missing muted">Not captured</p>
      )}
      {shot && shot.caption !== caption && <p className="pair-caption small">{shot.caption}</p>}
    </div>
  );
}

/** A before/after pair side by side (stacked on phones), with the caption and the role. */
function PairCard({ runId, before, after, role, onOpen, tabs }: {
  runId: string; before: Screenshot; after: Screenshot | null; role: string; onOpen: (o: Opened) => void; tabs?: ReactNode;
}) {
  return (
    <figure className="pair">
      <figcaption className="pair-head">
        <span className="pair-title">{before.caption}</span>
        <span className="tag">{role}</span>
      </figcaption>
      {tabs}
      <div className="pair-cols">
        <PairSide runId={runId} side="before" shot={before} caption={before.caption} onOpen={onOpen} />
        <PairSide runId={runId} side="after" shot={after} caption={before.caption} onOpen={onOpen} />
      </div>
    </figure>
  );
}

/** A pair of the run with round tabs when it has afters in several rounds (the latest selected). */
function RunPair({ run, p, onOpen }: { run: Run; p: ShotPair; onOpen: (o: Opened) => void }) {
  const [picked, setPicked] = useState<number | null>(null);
  const latest = p.rounds[p.rounds.length - 1];
  const shown = p.rounds.find((r) => r.round === picked) ?? latest;
  const tabs = p.rounds.length > 1 && (
    <div className="seg seg--small pair-rounds" role="tablist" aria-label={`Rounds of ${p.rounds[0].before.caption}`}>
      {p.rounds.map((r) => (
        <button key={r.round} type="button" role="tab" aria-selected={r === shown} className={r === shown ? 'is-on' : ''} onClick={() => setPicked(r.round)}>
          {roundName(r.round, run)}
        </button>
      ))}
    </div>
  );
  return <PairCard runId={run.id} before={shown.before} after={shown.after} role={p.role} onOpen={onOpen} tabs={tabs || undefined} />;
}

/**
 * The "Screenshots" section near the top of the run page: one card per before/after pair, then the unpaired
 * screenshots of the latest round that has any in a closed details element. Nothing when the run has no screenshot.
 */
export function RunScreenshots({ run }: { run: Run }) {
  const [opened, setOpened] = useState<Opened | null>(null);
  const total = shotCount(run);
  if (total === 0) return null;
  const pairs = pairsOf(run);
  const other = otherShots(run);
  const otherCount = other?.shots.length ?? 0;
  return (
    <section id="screenshots" className="run-shots" aria-labelledby="screenshots-h">
      <h2 id="screenshots-h" className="run-shots-h">
        Screenshots{' '}
        <span className="muted">{pairs.length > 0 ? `${pairs.length} ${pairs.length === 1 ? 'pair' : 'pairs'}` : total}</span>
      </h2>
      {pairs.length > 0 && (
        <ul className="pairs">
          {pairs.map((p) => (
            <li key={`${p.role}:${p.pair}`}><RunPair run={run} p={p} onOpen={setOpened} /></li>
          ))}
        </ul>
      )}
      {other && (
        <details className="run-shots-other">
          <summary>Other screenshots <span className="muted">{otherCount}</span> <span className="muted small">· {roundName(other.round, run)}</span></summary>
          <ShotGrid runId={run.id} shots={other.shots.map((x) => x.shot)} onOpen={setOpened} />
        </details>
      )}
      <ShotLightbox runId={run.id} opened={opened} onClose={() => setOpened(null)} />
    </section>
  );
}

/**
 * The screenshots a UX or UI design reviewer attached to the selected stage: its pairs as cards (an after with its
 * matched before, which may be an earlier round's), then its other screenshots as a grid. Renders nothing when the
 * stage has none.
 */
export function StageScreenshots({ run, stage }: { run: Run; stage: Stage }) {
  const [opened, setOpened] = useState<Opened | null>(null);
  const screenshots = stage.screenshots ?? [];
  if (screenshots.length === 0) return null;
  const cards = stagePairs(run, stage);
  const rest = stageUnpaired(stage, cards);
  return (
    <>
      <h3 className="sd-h">Screenshots <span className="muted">{screenshots.length}</span></h3>
      {cards.length > 0 && (
        <ul className="pairs">
          {cards.map((c) => (
            <li key={`${c.pair}:${c.after?.id ?? c.before.id}`}>
              <PairCard runId={run.id} before={c.before} after={c.after} role={stage.role} onOpen={setOpened} />
            </li>
          ))}
        </ul>
      )}
      {rest.length > 0 && <ShotGrid runId={run.id} shots={rest} onOpen={setOpened} />}
      <ShotLightbox runId={run.id} opened={opened} onClose={() => setOpened(null)} />
    </>
  );
}
