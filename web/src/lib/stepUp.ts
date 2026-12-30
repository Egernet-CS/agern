import { ApiError } from '../api/api.ts';

/**
 * Asking for the second factor again (docs/ARCHITECTURE.md §4 "Step-up"). A sensitive request answers 403
 * `step_up_required`; the client then asks once, whoever made the request, and repeats it.
 */
type Ask = () => Promise<boolean>;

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

/** Requests that answer 401 for other reasons than an ended session. */
const SIGN_IN = new Set(['me', 'login', 'totp', 'totpEnroll', 'logout', 'providers', 'health']);

/** [impl] with every request repeated after a step-up it asks for, and an ended session reported. */
export function guarded<T extends object>(impl: T): T {
  return new Proxy(impl, {
    get(target, name, receiver) {
      const f: unknown = Reflect.get(target, name, receiver);
      if (typeof f !== 'function' || name === 'stepUp') return f;
      return (...args: unknown[]) => {
        const call = (): unknown => (f as (...a: unknown[]) => unknown).apply(target, args);
        const result = call();
        if (!(result instanceof Promise)) return result;
        return result.catch(async (e: unknown) => {
          if (!(e instanceof ApiError)) throw e;
          if (e.status === 401 && !SIGN_IN.has(String(name))) reportSignedOut();
          if (e.code !== 'step_up_required' || !ask) throw e;
          asking ??= ask().finally(() => {
            asking = null;
          });
          if (!(await asking)) throw new ApiError(403, 'step_up_required', 'Not done: it needs a code from your authenticator app.');
          return call();
        });
      };
    },
  });
}
