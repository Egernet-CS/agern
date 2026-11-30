// Pure helpers of the run's screenshots and before/after pairs (docs/ARCHITECTURE.md §6 "Screenshots").
// The pairing rule is the server's (pipeline/ScreenshotPairs.kt): pair ids are scoped to (run, role); an `after` in a
// stage of role R and round N belongs with the `before` of role R and the same pair id whose stage round is the
// greatest one ≤ N; ties go to the later stage row.
import type { Run, Screenshot, Stage, StageRole } from '../../api/types';

/** One round of a pair: its after (null: not captured) with the before it pairs with. */
export type PairRound = { round: number; before: Screenshot; after: Screenshot | null };

/** A pair of one role, its rounds in round order: one per round with an after, or the latest before alone. */
export type ShotPair = { role: StageRole; pair: string; rounds: PairRound[] };

/** The roles that attach screenshots, in the order the run page lists their pairs. */
export const SHOT_ROLES: StageRole[] = ['ux', 'ui-design'];

type Placed = { shot: Screenshot; round: number; stageIndex: number; order: number };

const later = (a: Placed, b: Placed): Placed =>
  a.round !== b.round ? (a.round > b.round ? a : b) : a.stageIndex !== b.stageIndex ? (a.stageIndex > b.stageIndex ? a : b) : a.order > b.order ? a : b;

/** Paired screenshots of [role], in attach order. */
function placed(run: Run, role: StageRole): Placed[] {
  const out: Placed[] = [];
  let order = 0;
  run.stages.forEach((st, stageIndex) => {
    for (const shot of st.screenshots ?? []) {
      order += 1;
      if (st.role === role && shot.pair && shot.side) out.push({ shot, round: st.round, stageIndex, order });
    }
  });
  // One role's stages never overlap in time, so stage order and then each stage's order is attach order.
  return out;
}

function matchBefore(befores: Placed[], round: number): Placed | null {
  return befores.filter((b) => b.round <= round).reduce<Placed | null>((m, b) => (m ? later(m, b) : b), null);
}

/** The run's pairs: ux first, then ui-design, each in the order its first before was attached. */
export function pairsOf(run: Run): ShotPair[] {
  return SHOT_ROLES.flatMap((role) => {
    const mine = placed(run, role);
    const ids = [...new Set(mine.filter((p) => p.shot.side === 'before').map((p) => p.shot.pair as string))];
    return ids.map((pair) => {
      const befores = mine.filter((p) => p.shot.pair === pair && p.shot.side === 'before');
      const afters = mine.filter((p) => p.shot.pair === pair && p.shot.side === 'after');
      const byRound = new Map<number, Placed>();
      for (const a of afters) {
        const cur = byRound.get(a.round);
        byRound.set(a.round, cur ? later(cur, a) : a);
      }
      const rounds: PairRound[] = [...byRound.entries()]
        .sort((x, y) => x[0] - y[0])
        .flatMap(([round, a]) => {
          const b = matchBefore(befores, a.round);
          return b ? [{ round, before: b.shot, after: a.shot }] : [];
        });
      if (rounds.length === 0) {
        const alone = befores.reduce((m, b) => later(m, b));
        rounds.push({ round: alone.round, before: alone.shot, after: null });
      }
      return { role, pair, rounds };
    });
  });
}

/**
 * The pair cards of one stage: each after of the stage with its matched before (which may be an earlier round's),
 * then each before of the stage whose pair has no after in this stage (after: null).
 */
export function stagePairs(run: Run, stage: Stage): { pair: string; before: Screenshot; after: Screenshot | null }[] {
  const mine = placed(run, stage.role);
  const own = (stage.screenshots ?? []).filter((s) => s.pair && s.side);
  const out: { pair: string; before: Screenshot; after: Screenshot | null }[] = [];
  for (const a of own.filter((s) => s.side === 'after')) {
    const befores = mine.filter((p) => p.shot.pair === a.pair && p.shot.side === 'before');
    const b = matchBefore(befores, stage.round);
    if (b) out.push({ pair: a.pair as string, before: b.shot, after: a });
  }
  for (const b of own.filter((s) => s.side === 'before')) {
    if (!own.some((s) => s.side === 'after' && s.pair === b.pair)) out.push({ pair: b.pair as string, before: b, after: null });
  }
  return out;
}

/** Screenshots of the stage that are not shown in one of its pair cards. */
export function stageUnpaired(stage: Stage, cards: { before: Screenshot; after: Screenshot | null }[]): Screenshot[] {
  const shown = new Set(cards.flatMap((c) => [c.before.id, c.after?.id]));
  return (stage.screenshots ?? []).filter((s) => !shown.has(s.id));
}

/** The column label: `Before (<ref> @ <sha7>)`, `Before (<ref>)` without a commit, `Before` without both. */
export function shotLabel(shot: Screenshot | null, side: 'before' | 'after'): string {
  const name = side === 'before' ? 'Before' : 'After';
  if (!shot?.ref) return name;
  return shot.commit ? `${name} (${shot.ref} @ ${shot.commit.slice(0, 7)})` : `${name} (${shot.ref})`;
}

/** The unpaired screenshots of the latest round that has any, and that round; null when the run has none. */
export function otherShots(run: Run): { round: number; shots: { stage: Stage; shot: Screenshot }[] } | null {
  const all = run.stages.flatMap((stage) => (stage.screenshots ?? []).filter((s) => !s.pair).map((shot) => ({ stage, shot })));
  if (all.length === 0) return null;
  const round = Math.max(...all.map((x) => x.stage.round));
  return { round, shots: all.filter((x) => x.stage.round === round) };
}

/** How many screenshots the run has in all. */
export const shotCount = (run: Run): number => run.stages.reduce((n, s) => n + (s.screenshots?.length ?? 0), 0);
