import { useEffect, useRef, useState } from 'react';
import { Link, useLocation } from 'react-router-dom';
import { collapsedCount, type Crumb } from '../../lib/breadcrumbs';

/**
 * The breadcrumb trail of a page below a project (trails built in lib/breadcrumbs). Every item but a trailing current
 * page is a link followed by a `/`. On phones the leading links collapse into a "…" button (see `collapsedCount`), so
 * the immediate parent and the current page stay visible; the button reveals the full path until the route changes.
 */
export function Breadcrumbs({ items, className }: { items: Crumb[]; className?: string }) {
  const { pathname } = useLocation();
  const [expanded, setExpanded] = useState(false);
  const [path, setPath] = useState(pathname);
  if (path !== pathname) {
    setPath(pathname);
    setExpanded(false);
  }
  const focusFirst = useRef(false);
  const firstLink = useRef<HTMLAnchorElement>(null);
  useEffect(() => {
    if (expanded && focusFirst.current) firstLink.current?.focus();
    focusFirst.current = false;
  }, [expanded]);

  const hidden = expanded ? 0 : collapsedCount(items);
  return (
    <nav aria-label="Breadcrumb" className={`rh-crumbs${className ? ` ${className}` : ''}`} data-expanded={expanded || undefined}>
      <ol>
        {hidden > 0 && (
          <li className="crumb-item crumb-item--more">
            <button
              type="button"
              className="crumb crumb-more"
              aria-label="Show full path"
              aria-expanded={false}
              onClick={() => {
                focusFirst.current = true;
                setExpanded(true);
              }}
            >
              …
            </button>
            <span className="crumb-sep" aria-hidden>/</span>
          </li>
        )}
        {items.map((c, i) => (
          <li key={i} className={`crumb-item${c.to === undefined ? ' crumb-item--current' : ''}${i < hidden ? ' crumb-item--collapsible' : ''}`}>
            {c.to !== undefined ? (
              <>
                <Link to={c.to} className="crumb" title={c.label} ref={i === 0 ? firstLink : undefined}>
                  {c.label}
                </Link>
                <span className="crumb-sep" aria-hidden>/</span>
              </>
            ) : (
              <span className="crumb" aria-current="page" title={c.label}>
                {c.label}
              </span>
            )}
          </li>
        ))}
      </ol>
    </nav>
  );
}
