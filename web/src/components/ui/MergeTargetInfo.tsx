import type { RunMergeTarget } from '../../api';
import { protectedLine } from '../../lib/confirmations';
import { Notice } from './ui';

/** What approving a run merges: the exact commit and base branch, and what the owner should look at first. */
export function MergeTargetInfo({ target }: { target: RunMergeTarget }) {
  const files = protectedLine(target);
  return (
    <section className="merge-target" aria-label="What approving merges">
      <p className="small muted">
        Approving merges commit <code>{target.headSha.slice(0, 12)}</code> into <code>{target.base}</code>, and nothing newer.
      </p>
      {target.lapsed && (
        <Notice tone="warn" title="The earlier approval no longer counts">
          <p>{target.lapsed}</p>
        </Notice>
      )}
      {!target.reviewed && (
        <Notice tone="warn" title="Agern has not reviewed this commit">
          <p>Look at the pull request’s changes yourself before you approve it.</p>
        </Notice>
      )}
      {files && <ProtectedFiles line={files} paths={target.protectedPaths ?? []} />}
    </section>
  );
}

export function ProtectedFiles({ line, paths }: { line: string; paths: string[] }) {
  return (
    <Notice tone="warn" title="This needs your eyes">
      <p>{line}</p>
      {paths.length > 0 && (
        <ul className="protected-files mono small">
          {paths.map((p) => (
            <li key={p}>{p}</li>
          ))}
        </ul>
      )}
    </Notice>
  );
}
