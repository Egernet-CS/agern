import type { RunMergeTarget } from '../../api';
import { protectedLine } from '../../lib/confirmations';
import { Notice } from './ui';
import { HiddenTextNotice, VisibleText } from './VisibleText';

/** What approving a run merges: the exact commit and base branch, and what the owner should look at first. */
export function MergeTargetInfo({ target }: { target: RunMergeTarget }) {
  const files = protectedLine(target);
  return (
    <section className="merge-target" aria-label="What approving merges">
      <p className="small muted">
        Approving merges commit <code>{target.headSha.slice(0, 12)}</code> into <code><VisibleText text={target.base} /></code>, and nothing newer.
      </p>
      <HiddenTextNotice texts={[{ text: target.base }, { text: target.lapsed }, { text: target.protectedError }]} />
      {target.lapsed && (
        <Notice tone="warn" title="The earlier approval no longer counts">
          <p><VisibleText text={target.lapsed} /></p>
        </Notice>
      )}
      {!target.reviewed && (
        <Notice tone="warn" title="Agern has not reviewed this commit">
          <p>Look at the pull request’s changes yourself before you approve it.</p>
        </Notice>
      )}
      {files && <ProtectedFiles line={files} paths={target.protectedPaths ?? []} count={target.protectedCount} />}
    </section>
  );
}

export function ProtectedFiles({ line, paths, count = 0 }: { line: string; paths: string[]; count?: number }) {
  const more = count - paths.length;
  return (
    <>
    <HiddenTextNotice texts={paths.map((text) => ({ text }))} />
    <Notice tone="warn" title="This needs your eyes">
      <p><VisibleText text={line} /></p>
      {paths.length > 0 && (
        <ul className="protected-files mono small">
          {paths.map((p) => (
            <li key={p}><VisibleText text={p} /></li>
          ))}
          {more > 0 && <li>… and {more} more, not listed</li>}
        </ul>
      )}
    </Notice>
    </>
  );
}
