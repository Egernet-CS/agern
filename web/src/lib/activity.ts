/** How long after the last key, click or scroll a page still counts as used. */
const ACTIVE_MS = 5 * 60_000;

let last = Date.now();

if (typeof window !== 'undefined') {
  const mark = () => {
    last = Date.now();
  };
  for (const e of ['pointerdown', 'pointermove', 'keydown', 'wheel', 'touchstart', 'focus']) window.addEventListener(e, mark, { passive: true, capture: true });
}

/** Whether somebody used this page lately: requests of others do not keep the session alive (docs/ARCHITECTURE.md §4 "Sessions"). */
export const recentlyActive = (now = Date.now()) => now - last < ACTIVE_MS;
