/**
 * [wanted] when it is a path on this site, else `/`. Browsers read `//host`, `/\host` and `/<tab>/host` as another
 * site, and the router does not stop them in every version (GHSA-wrjc-x8rr-h8h6).
 */
export function localPath(wanted: string | null): string {
  const here = 'https://this.invalid';
  try {
    return wanted?.startsWith('/') && new URL(wanted, here).origin === here ? wanted : '/';
  } catch {
    return '/';
  }
}
