import { ApiError } from '../api/api.ts';

/**
 * Asking for the second factor again (docs/ARCHITECTURE.md §4 "Step-up", "Known computers"). A sensitive request answers
 * 403 `step_up_required`, any request from an unknown computer 403 `unknown_device`; the client then asks once, whoever
 * made the request, and repeats it.
 */
export type AskReason = 'step_up_required' | 'unknown_device';
type Ask = (reason: AskReason) => Promise<boolean>;

const NOT_DONE: Record<AskReason, string> = {
  step_up_required: 'Not done: it needs a code from your authenticator app.',
  unknown_device: 'Not done: Agern does not know this computer. Try again and type the code from your authenticator app.',
};
const reasonOf = (code: string): AskReason | null => (code in NOT_DONE ? (code as AskReason) : null);

let ask: Ask | null = null;
let asking: Promise<boolean> | null = null;
let signedOut: (() => void) | null = null;

/** Who shows the dialog; it resolves to whether the second factor was proved. */
export function onStepUp(fn: Ask | null) {
  ask = fn;
}

/** Called when a request or socket finds that the session is over. */
export function onSignedOut(fn: (() => void) | null) {
  signedOut = fn;
}
export const reportSignedOut = () => signedOut?.();

/** What the dialog itself calls. */
const ANSWERS = new Set(['stepUp', 'registerDevice']);
/** Requests that answer 401 for other reasons than an ended session. */
const SIGN_IN = new Set(['me', 'login', 'totp', 'totpEnroll', 'logout', 'providers', 'health']);

// ---- an unknown computer: nothing can be read either, so everything waits for one code

let becoming: Promise<boolean> | null = null;
/** The user put the dialog aside: changes are refused at once, reads go on waiting, and nothing asks again. */
let aside = false;
const changes = new Set<() => void>();
/** Reads that wait, by what they ask for: a page that polls waits once. */
const waiting = new Map<string, Promise<unknown>>();
const watchers = new Set<() => void>();
const tell = () => watchers.forEach((w) => w());

/** Whether the pages must not be shown, because this computer has to become known first. */
export const isUnknown = () => becoming !== null;
export function watchUnknown(fn: () => void) {
  watchers.add(fn);
  return () => void watchers.delete(fn);
}

function becomeKnown(ask: Ask): Promise<boolean> {
  if (!becoming) {
    becoming = ask('unknown_device').finally(() => {
      becoming = null;
      aside = false;
      waiting.clear();
      changes.clear();
      tell();
    });
    tell();
  }
  return becoming;
}

/** The dialog was put aside: what would have changed something is not done, also not when the code is typed later. */
export function putAside() {
  aside = true;
  changes.forEach((refuse) => refuse());
  changes.clear();
}

/** [f], which reads, again once this computer is known. */
export async function untilKnown<T>(f: () => Promise<T>): Promise<T> {
  try {
    return await f();
  } catch (e) {
    if (!(e instanceof ApiError) || e.code !== 'unknown_device' || !ask || !(await becomeKnown(ask))) throw e;
    return f();
  }
}

const KNOWN = 'agern.known';
/** Tells the other tabs, which share the key, that this computer is known now. */
export function announceKnown() {
  try {
    localStorage.setItem(KNOWN, String(Date.now()));
  } catch {
    // Each tab asks for itself then.
  }
}
export function onAnnounced(fn: () => void) {
  const heard = (e: StorageEvent) => e.key === KNOWN && fn();
  window.addEventListener('storage', heard);
  return () => window.removeEventListener('storage', heard);
}

/** [impl] with every request repeated after the code it asks for, and an ended session reported. */
export function guarded<T extends object>(impl: T): T {
  return new Proxy(impl, {
    get(target, name, receiver) {
      const f: unknown = Reflect.get(target, name, receiver);
      if (typeof f !== 'function' || ANSWERS.has(String(name))) return f;
      return (...args: unknown[]) => {
        const call = (): unknown => (f as (...a: unknown[]) => unknown).apply(target, args);
        const key = becoming ? String(name) + JSON.stringify(args) : '';
        if (waiting.has(key)) return waiting.get(key);
        const result = call();
        if (!(result instanceof Promise)) return result;
        return result.catch(async (e: unknown) => {
          if (!(e instanceof ApiError)) throw e;
          if (e.status === 401 && !SIGN_IN.has(String(name))) reportSignedOut();
          const reason = reasonOf(e.code);
          if (!reason || !ask) throw e;
          const again = async (answered: Promise<boolean>) => {
            if (!(await answered)) throw new ApiError(403, reason, NOT_DONE[reason]);
            return call();
          };
          if (reason === 'unknown_device') {
            if (!e.read) {
              if (aside) return again(Promise.resolve(false));
              return again(Promise.race([becomeKnown(ask), new Promise<boolean>((done) => changes.add(() => done(false)))]));
            }
            const what = String(name) + JSON.stringify(args);
            const known = becomeKnown(ask);
            if (!waiting.has(what)) waiting.set(what, again(known));
            return waiting.get(what);
          }
          asking ??= ask(reason).finally(() => {
            asking = null;
          });
          return again(asking);
        });
      };
    },
  });
}
