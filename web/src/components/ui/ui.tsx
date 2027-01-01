import { useEffect, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { Link } from 'react-router-dom';
import { TOKEN_HELP_PATH } from '../../lib/githubTokenHelp';
import { checkStateWords } from '../../lib/releaseGate';
import type { IssueKind, ReleaseIssueState, ReleaseStatus, RunCheckItem, RunStatus, SessionKind, SessionStatus } from '../../api/types';
import { ApiImage } from './ApiFile';

/** Decorative artwork from /art that degrades to a gradient (never a broken-image icon). */
export function Art({ src, className = '', children }: { src: string; className?: string; children?: ReactNode }) {
  const [state, setState] = useState<'loading' | 'ok' | 'missing'>('loading');
  return (
    <div className={`art art--${state} ${className}`}>
      {state !== 'missing' && (
        <img src={src} alt="" aria-hidden onLoad={() => setState('ok')} onError={() => setState('missing')} decoding="async" />
      )}
      {children}
    </div>
  );
}

/** Fallback acorn mark, used until/unless /art/logo.svg loads. */
function AcornMark() {
  return (
    <svg viewBox="0 0 32 32" aria-hidden className="mark-fallback">
      <path d="M16 3.5c.6 0 1 .4 1 1V7" className="mark-stem" />
      <path d="M5.5 13.2C5.5 9.4 10.2 6.8 16 6.8s10.5 2.6 10.5 6.4c0 .9-.7 1.6-1.6 1.6H7.1c-.9 0-1.6-.7-1.6-1.6z" className="mark-cap" />
      <path d="M7.4 16.2h17.2c0 7-3.9 11.9-8.6 12.6-4.7-.7-8.6-5.6-8.6-12.6z" className="mark-nut" />
      <path d="M10 11h12" className="mark-line" />
    </svg>
  );
}

export function Logo({ size = 28 }: { size?: number }) {
  const [ok, setOk] = useState(true);
  return (
    <span className="mark" style={{ width: size, height: size }}>
      {ok ? <img src="/art/logo.svg" alt="" aria-hidden width={size} height={size} onError={() => setOk(false)} /> : <AcornMark />}
    </span>
  );
}

export function Wordmark({ size = 28, to = '/' }: { size?: number; to?: string }) {
  return (
    <Link to={to} className="wordmark" aria-label="Agern — software factory, home">
      <Logo size={size} />
      <span className="wordmark-text">
        <span className="wordmark-name">Agern</span>
        <span className="wordmark-tag">software factory</span>
      </span>
    </Link>
  );
}

const RUN_TONE: Record<RunStatus, string> = {
  queued: 'idle',
  spec: 'active',
  building: 'active',
  reviewing: 'active',
  approving: 'active',
  waiting_for_checks: 'active',
  merged: 'pass',
  needs_human: 'escalate',
  failed: 'fail',
  cancelled: 'idle',
  // Passed every reviewer; the pull request waits on GitHub (merge policy `github`). An existing tone, no new colour.
  ready: 'pass',
  // A review run whose reviewers asked for changes: the warning tone of needs_human, no new colour.
  changes_requested: 'escalate',
};
/** [kind] `sync`: a merged run that brought a release up to date reads "up to date" (it merged nothing). */
export function RunStatusPill({ status, kind }: { status: RunStatus; kind?: string }) {
  return (
    <span className={`pill pill--${RUN_TONE[status]}`}>
      <span className="pill-dot" aria-hidden />
      {kind === 'sync' && status === 'merged' ? 'up to date' : status.replaceAll('_', ' ')}
    </span>
  );
}

const SESSION_TONE: Record<SessionStatus, string> = { starting: 'active', running: 'active', idle: 'idle', done: 'pass', failed: 'fail', stopped: 'idle' };
export function SessionStatusPill({ status }: { status: SessionStatus }) {
  return (
    <span className={`pill pill--${SESSION_TONE[status]}`}>
      <span className="pill-dot" aria-hidden />
      {status}
    </span>
  );
}

const RELEASE_LABEL: Record<ReleaseStatus, string> = {
  planning: 'in preparation',
  scheduled: 'scheduled',
  building: 'building',
  paused: 'paused',
  ready: 'ready to release',
  released: 'released',
  cancelled: 'cancelled',
};
const RELEASE_TONE: Record<ReleaseStatus, string> = {
  planning: 'idle',
  scheduled: 'active',
  building: 'active',
  paused: 'escalate',
  // As a run waiting for a person, and a merged run.
  ready: 'escalate',
  released: 'pass',
  cancelled: 'idle',
};
/** A state this version does not know yet (from a newer server) shows as its raw text. */
export function ReleaseStatusPill({ status }: { status: ReleaseStatus | (string & {}) }) {
  const known = Object.prototype.hasOwnProperty.call(RELEASE_LABEL, status);
  return (
    <span className={`pill pill--${known ? RELEASE_TONE[status as ReleaseStatus] : 'idle'}`}>
      <span className="pill-dot" aria-hidden />
      {known ? RELEASE_LABEL[status as ReleaseStatus] : status}
    </span>
  );
}

const ISSUE_STATE_TONE: Record<ReleaseIssueState, string> = { waiting: 'idle', running: 'active', merged: 'pass', held: 'escalate', skipped: 'idle' };
/** An issue's state within a release; the text always carries the state (not colour alone). */
export function IssueStateBadge({ state }: { state: ReleaseIssueState }) {
  return (
    <span className={`pill pill--${ISSUE_STATE_TONE[state]} issue-state issue-state--${state}`}>
      <span className="pill-dot" aria-hidden />
      {state}
    </span>
  );
}

export function KindBadge({ kind }: { kind: IssueKind }) {
  return <span className={`kind kind--${kind}`}>{kind}</span>;
}

/**
 * A segmented single choice (WAI-ARIA radio group): one tab stop (the checked radio), arrow keys move to the
 * previous/next radio and select it (wrapping), Home/End go to the first/last one; Space/Enter stay native.
 */
export function Segmented<T extends string>({
  label,
  options,
  value,
  onChange,
  small = false,
  render,
}: {
  label: string;
  options: readonly T[];
  value: T;
  onChange: (v: T) => void;
  small?: boolean;
  render?: (v: T) => ReactNode;
}) {
  const refs = useRef<(HTMLButtonElement | null)[]>([]);
  const onKeyDown = (e: KeyboardEvent<HTMLDivElement>) => {
    if (e.ctrlKey || e.metaKey || e.altKey || !options.length) return;
    const focused = refs.current.findIndex((b) => b === e.target);
    const from = focused >= 0 ? focused : Math.max(0, options.indexOf(value));
    const n = options.length;
    let to: number;
    switch (e.key) {
      case 'ArrowRight':
      case 'ArrowDown':
        to = (from + 1) % n;
        break;
      case 'ArrowLeft':
      case 'ArrowUp':
        to = (from - 1 + n) % n;
        break;
      case 'Home':
        to = 0;
        break;
      case 'End':
        to = n - 1;
        break;
      default:
        return;
    }
    e.preventDefault();
    refs.current[to]?.focus();
    if (options[to] !== value) onChange(options[to]);
  };
  // With no option checked the first one is the group's tab stop.
  const stop = options.includes(value) ? value : options[0];
  return (
    <div className={small ? 'seg seg--small' : 'seg'} role="radiogroup" aria-label={label} onKeyDown={onKeyDown}>
      {options.map((o, i) => (
        <button
          key={o}
          ref={(el) => {
            refs.current[i] = el;
          }}
          type="button"
          role="radio"
          aria-checked={value === o}
          tabIndex={o === stop ? 0 : -1}
          className={value === o ? 'is-on' : ''}
          onClick={() => onChange(o)}
        >
          {render ? render(o) : o}
        </button>
      ))}
    </div>
  );
}

export function RoleBadge({ kind }: { kind: SessionKind }) {
  return <span className={`role role--${kind}`}>{kind}</span>;
}

export function Verdict({ v }: { v: string | null }) {
  if (!v) return null;
  const tone = v === 'PASS' || v === 'APPROVE' ? 'pass' : v === 'CHANGES' ? 'changes' : 'escalate';
  return <span className={`verdict verdict--${tone}`}>{v}</span>;
}

export function Empty({ title, children, art = true }: { title: string; children?: ReactNode; art?: boolean }) {
  return (
    <div className="empty">
      {art && <Art src="/art/empty.webp" className="empty-art" />}
      <h3>{title}</h3>
      {children && <div className="empty-body">{children}</div>}
    </div>
  );
}

export function Notice({ tone = 'info', title, children, action }: { tone?: 'info' | 'warn' | 'error'; title: string; children?: ReactNode; action?: ReactNode }) {
  return (
    <div className={`notice notice--${tone}`} role={tone === 'error' ? 'alert' : 'note'}>
      <div className="notice-text">
        <strong>{title}</strong>
        {children && <div>{children}</div>}
      </div>
      {action && <div className="notice-action">{action}</div>}
    </div>
  );
}

/**
 * A link to the GitHub token help page (`/help/github-token`), optionally to one section. [newTab] opens it in a new
 * tab, e.g. from a dialog whose form must not be lost.
 */
export function TokenHelpLink({ anchor, children, newTab }: { anchor?: string | null; children: ReactNode; newTab?: boolean }) {
  const to = anchor ? `${TOKEN_HELP_PATH}#${anchor}` : TOKEN_HELP_PATH;
  if (newTab)
    return (
      <a href={to} target="_blank" rel="noreferrer">
        {children}
      </a>
    );
  return <Link to={to}>{children}</Link>;
}

export function Loading({ label = 'Loading' }: { label?: string }) {
  return (
    <div className="loading" role="status">
      <span className="loading-bar" aria-hidden />
      <span className="sr-only">{label}…</span>
    </div>
  );
}

export function ErrorBox({ error, retry }: { error: Error; retry?: () => void }) {
  return (
    <Notice tone="error" title="Something went wrong" action={retry && <button className="btn btn--ghost" onClick={retry}>Retry</button>}>
      {error.message}
    </Notice>
  );
}

/**
 * Native <dialog> with focus management and Esc to close. While `locked` (e.g. a request is in flight whose answer
 * must not be lost), Esc and ✕ do nothing.
 */
/**
 * [beside]: not modal, so that what a password manager puts next to a field can be clicked; whoever sets it makes the page
 * behind inert. Over another modal dialog it is modal all the same, or it could not be used itself.
 */
export function Dialog({ open, onClose, title, children, wide, locked, beside }: { open: boolean; onClose: () => void; title: string; children: ReactNode; wide?: boolean; locked?: boolean; beside?: boolean }) {
  const ref = useRef<HTMLDialogElement>(null);
  const lockedRef = useRef(locked);
  lockedRef.current = locked;
  useEffect(() => {
    const d = ref.current;
    if (!d) return;
    if (open && !d.open) {
      if (beside && !document.querySelector('dialog:modal')) d.show();
      else d.showModal();
      // showModal focuses the first focusable element (✕); a child marked data-autofocus gets the focus instead.
      d.querySelector<HTMLElement>('[data-autofocus]')?.focus();
    }
    if (!open && d.open) d.close();
  }, [open, beside]);
  return (
    <dialog
      ref={ref}
      className={`dialog ${wide ? 'dialog--wide' : ''}`}
      onClose={() => {
        // A browser may close the dialog despite a cancelled Esc (repeated Esc without user activation): reopen it.
        if (lockedRef.current && open) ref.current?.showModal();
        else onClose();
      }}
      onCancel={(e) => {
        if (lockedRef.current) e.preventDefault();
        else onClose();
      }}
      onKeyDown={(e) => {
        // A modal dialog hears of Esc through onCancel.
        if (e.key === 'Escape' && !lockedRef.current && !ref.current?.matches(':modal')) onClose();
      }}
      aria-label={title}
    >
      {open && (
        <div className="dialog-inner">
          <header className="dialog-head">
            <h2>{title}</h2>
            <button type="button" className="icon-btn" onClick={() => !locked && onClose()} aria-label="Close" aria-disabled={locked || undefined}>✕</button>
          </header>
          {children}
        </div>
      )}
    </dialog>
  );
}

/** [ariaLabel]: a fuller name when several copy buttons share one visible label. */
export function CopyButton({ text, label = 'Copy', disabled, ariaLabel }: { text: string; label?: string; disabled?: boolean; ariaLabel?: string }) {
  const [done, setDone] = useState(false);
  return (
    <button
      type="button"
      className="btn btn--ghost btn--sm"
      disabled={disabled}
      aria-label={ariaLabel && !done ? ariaLabel : undefined}
      onClick={async () => {
        if (await copyText(text)) {
          setDone(true);
          setTimeout(() => setDone(false), 1500);
        }
      }}
    >
      {done ? 'Copied' : label}
    </button>
  );
}

/** Clipboard API needs a secure context; Agern often runs over plain HTTP on a LAN. */
export async function copyText(text: string): Promise<boolean> {
  try {
    if (navigator.clipboard && window.isSecureContext) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    /* fall through */
  }
  const ta = document.createElement('textarea');
  ta.value = text;
  ta.setAttribute('readonly', '');
  ta.style.position = 'fixed';
  ta.style.opacity = '0';
  document.body.appendChild(ta);
  ta.select();
  let ok = false;
  try {
    ok = document.execCommand('copy');
  } catch {
    ok = false;
  }
  ta.remove();
  return ok;
}

/**
 * A project's icon as a rounded square tile, or its first letter on a coloured tile when it has none (or the image
 * fails to load). Decorative: the project's name is always next to it.
 */
export function ProjectIcon({ name, iconUrl, size }: { name: string; iconUrl: string | null | undefined; size: number }) {
  const [failed, setFailed] = useState(false);
  useEffect(() => setFailed(false), [iconUrl]);
  const letter = (Array.from(name)[0] ?? '?').toUpperCase();
  return (
    <span className={`project-icon ${iconUrl && !failed ? 'has-image' : ''}`} style={{ width: size, height: size }} aria-hidden>
      {iconUrl && !failed ? <ApiImage src={iconUrl} alt="" onMissing={() => setFailed(true)} decoding="async" /> : letter}
    </span>
  );
}

/** A check's name: a link (new tab) when GitHub gave an https URL. Name and URL are untrusted and rendered as text. */
export function CheckName({ item }: { item: Pick<RunCheckItem, 'name' | 'url'> }) {
  return item.url?.startsWith('https://') ? (
    <a href={item.url} target="_blank" rel="noopener noreferrer">{item.name}</a>
  ) : (
    <span>{item.name}</span>
  );
}

/**
 * The checks that have not passed, one per line: the name (a link when it has one), what it is and, for a check the
 * target branch's rules require, a "required" pill naming the rules.
 */
export function CheckList({ items, base, className = 'checks-list' }: { items: RunCheckItem[]; base: string | null | undefined; className?: string }) {
  if (items.length === 0) return null;
  return (
    <ul className={className}>
      {items.map((c, i) => (
        <li key={i}>
          <CheckName item={c} /> — {checkStateWords(c)}
          {c.required && (
            <>
              {' '}
              <span className="pill pill--idle pill--required">required</span>{' '}
              <span className="muted small">
                by the repository&apos;s rules on <code>{base ?? 'the target branch'}</code>
              </span>
            </>
          )}
        </li>
      ))}
    </ul>
  );
}
