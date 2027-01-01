import { useEffect, useRef, useState, type AnchorHTMLAttributes, type ImgHTMLAttributes } from 'react';
import { api } from '../../api';

/**
 * Files behind an `/api` address. The address alone answers nobody (docs/ARCHITECTURE.md §4 "Known computers"), so an
 * `<img src>` or a plain link cannot load them: they are fetched like everything else and shown from memory.
 */
type Held = { url: Promise<string>; users: number };
const held = new Map<string, Held>();

function hold(path: string): Held {
  let h = held.get(path);
  if (!h) {
    const fresh: Held = { url: api.file(path).then((b) => URL.createObjectURL(b)), users: 0 };
    fresh.url.catch(() => held.delete(path));
    held.set(path, (h = fresh));
  }
  h.users++;
  return h;
}

/** Kept for a minute after its last use: lists are often redrawn, and a click may still be loading it. */
function release(path: string, h: Held) {
  h.users--;
  setTimeout(() => {
    if (h.users > 0 || held.get(path) !== h) return;
    held.delete(path);
    void h.url.then((u) => URL.revokeObjectURL(u));
  }, 60_000);
}

/** The address [path] can be shown from: undefined while it loads, null when it cannot be loaded. */
function useFile(path: string, wanted: boolean): string | null | undefined {
  const [got, setGot] = useState<{ path: string; url: string | null }>();
  useEffect(() => {
    if (!wanted || !path.startsWith('/api/')) return;
    let gone = false;
    const h = hold(path);
    h.url.then((url) => !gone && setGot({ path, url }), () => !gone && setGot({ path, url: null }));
    return () => {
      gone = true;
      release(path, h);
    };
  }, [path, wanted]);
  if (!path.startsWith('/api/')) return path;
  return got?.path === path ? got.url : undefined;
}

/** Takes the place of an image that is still loading, so nothing moves when it arrives. */
const blank = (w: unknown, h: unknown) => (w && h ? `data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='${Number(w)}' height='${Number(h)}'/%3E` : undefined);

/** `<img>` for an `/api` address (any other is used as it is). [onMissing]: it could not be loaded. */
export function ApiImage({ src, loading, onMissing, ...rest }: ImgHTMLAttributes<HTMLImageElement> & { src: string; onMissing?: () => void }) {
  const img = useRef<HTMLImageElement>(null);
  const [near, setNear] = useState(loading !== 'lazy');
  useEffect(() => {
    if (near || !img.current) return;
    // scrollMargin: also inside a box that scrolls, such as the chat. As far as browsers go for lazy images.
    const margin: IntersectionObserverInit & { scrollMargin: string } = { rootMargin: '2500px', scrollMargin: '2500px' };
    const o = new IntersectionObserver((seen) => seen.some((s) => s.isIntersecting) && setNear(true), margin);
    o.observe(img.current);
    return () => o.disconnect();
  }, [near]);
  const url = useFile(src, near);
  const missing = useRef(onMissing);
  missing.current = onMissing;
  useEffect(() => {
    if (url === null) missing.current?.();
  }, [url]);
  return <img {...rest} ref={img} data-src={src} src={url ?? (url === null ? undefined : blank(rest.width, rest.height))} aria-busy={url === undefined || undefined} onError={() => missing.current?.()} />;
}

/** A link that opens an image in a tab of its own, from memory: history and logs see no address that means anything. */
export function ApiImageLink({ href, ...rest }: AnchorHTMLAttributes<HTMLAnchorElement> & { href: string }) {
  return <a {...rest} data-href={href} href={useFile(href, true) ?? undefined} target="_blank" rel="noreferrer" />;
}

/** A link that saves a small file as [name]. */
export function ApiDownload({ href, name, ...rest }: AnchorHTMLAttributes<HTMLAnchorElement> & { href: string; name: string }) {
  const [err, setErr] = useState<string | null>(null);
  const save = async () => {
    setErr(null);
    const h = hold(href);
    try {
      const a = document.createElement('a');
      a.href = await h.url;
      a.download = name;
      a.click();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      release(href, h);
    }
  };
  return (
    <>
      <a {...rest} href={href} download={name} onClick={(e) => (e.preventDefault(), void save())} />
      {err && <span className="form-error small" role="alert"> {err}</span>}
    </>
  );
}
