import { useEffect, useId, useRef, useState } from 'react';
import type { Project, ProjectSettings } from '../../api/types';
import { BaseBranchControl } from './BaseBranchControl';
import { ChecksRerunControl } from './ChecksRerunControl';
import { MergePolicyControl } from './MergePolicyControl';
import { ReleaseLimitControl } from './ReleaseLimitControl';
import { ReleaseTagControl } from './ReleaseTagControl';

/** A gear in the style of the app's other inline icons (24×24 grid, 1.6 stroke in the current colour, no fill). */
function GearIcon() {
  return (
    <svg className="ph-settings-icon" viewBox="0 0 24 24" width="16" height="16" aria-hidden focusable="false">
      <circle cx="12" cy="12" r="3" />
      <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09a1.65 1.65 0 0 0-1.08-1.51 1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09a1.65 1.65 0 0 0 1.51-1.08 1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9a1.65 1.65 0 0 0 1.51 1H21a2 2 0 0 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z" />
    </svg>
  );
}

/**
 * The project header's settings (ARCHITECTURE §6 "Project settings popover"): a gear button in the meta line that
 * discloses the merge policy, base branch, release tag, releases building at once and failed-checks rows. Everyone sees the rows read-only; the
 * rows give admins their "Change" button and dialog, as before. The settings dialogs are modal `<dialog>`s rendered
 * inside the popover (top layer), so the popover stays open behind them and ignores Escape while one is open.
 */
export function ProjectSettingsControl({ repo, settings, defaultBranch, isAdmin, onChanged }: {
  repo: string;
  settings: ProjectSettings;
  defaultBranch: string;
  isAdmin: boolean;
  onChanged: (p: Project) => void;
}) {
  const [open, setOpen] = useState(false);
  const id = useId();
  const wrap = useRef<HTMLSpanElement>(null);
  const button = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    if (!open) return;
    const outside = (e: PointerEvent) => {
      // A settings dialog and its backdrop are DOM descendants of the wrapper, so they count as inside.
      if (wrap.current?.contains(e.target as Node)) return;
      // Focus inside the popover would vanish with it: park it on the gear; the click's own focus change still follows.
      if (wrap.current?.contains(document.activeElement)) button.current?.focus();
      setOpen(false);
    };
    const escape = (e: KeyboardEvent) => {
      if (e.key !== 'Escape') return;
      // Escape in an open settings dialog closes only that dialog.
      if (wrap.current?.querySelector('dialog[open]')) return;
      setOpen(false);
      button.current?.focus();
    };
    document.addEventListener('pointerdown', outside);
    document.addEventListener('keydown', escape);
    return () => {
      document.removeEventListener('pointerdown', outside);
      document.removeEventListener('keydown', escape);
    };
  }, [open]);

  return (
    <span
      className="ph-settings"
      ref={wrap}
      onBlur={(e) => {
        // Only a real move of focus elsewhere closes it: focus can drop to <body> for a moment (e.g. a Save button
        // disabled while saving), and closing then would unmount the open dialog.
        if (open && e.relatedTarget instanceof Node && !wrap.current?.contains(e.relatedTarget)) setOpen(false);
      }}
    >
      <button
        ref={button}
        type="button"
        className="icon-btn ph-settings-btn"
        aria-label="Project settings"
        title="Project settings"
        aria-expanded={open}
        aria-controls={id}
        onClick={() => setOpen((o) => !o)}
      >
        <GearIcon />
      </button>
      {open && (
        <div className="ph-settings-pop" role="group" aria-label="Project settings" id={id}>
          <MergePolicyControl repo={repo} settings={settings} isAdmin={isAdmin} onChanged={onChanged} />
          <BaseBranchControl repo={repo} settings={settings} defaultBranch={defaultBranch} isAdmin={isAdmin} onChanged={onChanged} />
          <ReleaseTagControl repo={repo} settings={settings} isAdmin={isAdmin} onChanged={onChanged} />
          <ReleaseLimitControl repo={repo} settings={settings} isAdmin={isAdmin} onChanged={onChanged} />
          <ChecksRerunControl repo={repo} settings={settings} isAdmin={isAdmin} onChanged={onChanged} />
        </div>
      )}
    </span>
  );
}
