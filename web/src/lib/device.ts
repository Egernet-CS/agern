import { ApiError } from '../api/api.ts';

/**
 * Proving that a request comes from a computer Agern knows (docs/ARCHITECTURE.md §4 "Known computers"). The browser keeps
 * a private key no script can read out; the server knows its public half once the user typed a code. Every request is signed
 * with it, so a copied session cookie neither reads nor changes anything.
 */
type Key = { id: string; spki: string; privateKey: CryptoKey };
/** What is signed besides the request; `ahead`: the server's clock minus this one's. */
type Session = { id: string; ahead: number };

const encoder = new TextEncoder();
const base64 = (b: ArrayBuffer | Uint8Array) => btoa(String.fromCharCode(...new Uint8Array(b)));
const base64url = (b: ArrayBuffer | Uint8Array) => base64(b).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const sha256Hex = async (b: BufferSource) => Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', b)), (x) => x.toString(16).padStart(2, '0')).join('');

export const unknownDevice = () => new ApiError(403, 'unknown_device', 'Agern does not know this computer. Type the 6-digit code from your authenticator app.');

// ---- the key

const done = <T>(r: IDBRequest<T>) =>
  new Promise<T>((ok, fail) => {
    r.onsuccess = () => ok(r.result);
    r.onerror = () => fail(r.error ?? new Error('IndexedDB failed'));
  });

/** The pair this browser keeps; [fresh] is stored when it has none. Two tabs at once end up with the same one. */
async function kept(fresh?: CryptoKeyPair): Promise<CryptoKeyPair | undefined> {
  const open = indexedDB.open('agern', 1);
  open.onupgradeneeded = () => open.result.createObjectStore('keys');
  const db = await done(open);
  try {
    const store = db.transaction('keys', fresh ? 'readwrite' : 'readonly').objectStore('keys');
    const found = (await done(store.get('device'))) as CryptoKeyPair | undefined;
    if (found || !fresh) return found;
    await done(store.put(fresh, 'device'));
    return fresh;
  } finally {
    db.close();
  }
}

async function load(): Promise<Key> {
  let pair = await kept().catch(() => undefined);
  if (!pair) {
    const fresh = (await crypto.subtle.generateKey({ name: 'ECDSA', namedCurve: 'P-256' }, false, ['sign', 'verify'])) as CryptoKeyPair;
    // A browser that stores nothing keeps it until the page is reloaded, and is then asked for a code again.
    pair = (await kept(fresh).catch(() => undefined)) ?? fresh;
  }
  const spki = await crypto.subtle.exportKey('spki', pair.publicKey);
  return { id: await sha256Hex(spki), spki: base64(spki), privateKey: pair.privateKey };
}

let key: Promise<Key> | null = null;
function deviceKey(): Promise<Key> {
  key ??= load().catch((e: unknown) => {
    key = null;
    throw e;
  });
  return key;
}

/** This browser's public key, sent with a code to make the computer known; undefined when it cannot make one. */
export const publicKey = () => deviceKey().then((k) => k.spki, () => undefined);
export const deviceKeyId = () => deviceKey().then((k) => k.id, () => '');

// ---- the session

let session: Promise<Session> | null = null;

/** After signing in or out, and when the server refused a proof: another tab may have signed in, or a clock was set. */
export function forgetDeviceSession() {
  session = null;
}

async function loadSession(): Promise<Session> {
  let res: Response;
  try {
    res = await fetch(`/api/auth/device?key=${await deviceKeyId()}`, { headers: { Accept: 'application/json' }, credentials: 'include' });
  } catch {
    throw new ApiError(0, 'network', 'The factory server could not be reached.');
  }
  if (!res.ok) throw new ApiError(res.status, `http_${res.status}`, res.status === 401 ? 'Not logged in' : 'Request failed');
  const s = (await res.json()) as { session: string; time: number; known: boolean };
  if (!s.known) throw unknownDevice();
  return { id: s.session, ahead: s.time - Date.now() };
}

function currentSession(): Promise<Session> {
  if (!session) {
    const mine = loadSession();
    session = mine;
    mine.catch(() => {
      if (session === mine) session = null;
    });
  }
  return session;
}

// ---- the proof

/** The proof of one request; throws `unknown_device` without asking further when the server does not know this computer. */
export async function prove(method: string, path: string, body?: string | Blob): Promise<string> {
  const s = await currentSession();
  const k = await deviceKey();
  // As the browser sends it: `search` would leave out the "?" of an empty query.
  const url = new URL(path, globalThis.location?.href ?? 'http://localhost');
  const target = url.href.slice(url.origin.length).split('#')[0];
  const hash = await sha256Hex(typeof body === 'string' ? encoder.encode(body) : body ? await body.arrayBuffer() : new Uint8Array());
  const time = String(Date.now() + s.ahead);
  const nonce = base64url(crypto.getRandomValues(new Uint8Array(16)));
  const signed = ['agern-request-v1', method, target, hash, time, nonce, s.id].join('\n');
  const signature = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, k.privateKey, encoder.encode(signed));
  return [k.id, time, nonce, hash, base64url(signature)].join('.');
}

/** Is the server there, signing in and out, and making this computer known: these need no proof. */
const UNPROVED = new Set([
  '/api/health', '/api/auth/providers', '/api/auth/login', '/api/auth/totp', '/api/auth/totp/enroll', '/api/auth/logout', '/api/auth/device',
]);

/**
 * Sends a request with the header that proves where it comes from. A refused proof is made once more with the server's
 * session and time as they are now; `unknown_device` then really means that a code is needed (lib/stepUp.ts asks for it).
 */
export async function proven<T>(method: string, path: string, body: string | Blob | undefined, send: (headers: Record<string, string>) => Promise<T>): Promise<T> {
  const read = method === 'GET';
  // Signing in or out changes the session.
  if (UNPROVED.has(path)) return read ? send({}) : send({}).finally(forgetDeviceSession);
  for (let again = session !== null; ; again = false) {
    try {
      return await send({ 'X-Agern-Proof': await prove(method, path, body) });
    } catch (e) {
      if (!(e instanceof ApiError) || e.code !== 'unknown_device') throw e;
      forgetDeviceSession();
      if (!again) throw Object.assign(unknownDevice(), { read });
    }
  }
}
