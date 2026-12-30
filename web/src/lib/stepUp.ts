import { ApiError } from '../api/api.ts';

/**
 * Asking for the second factor again (docs/ARCHITECTURE.md §4 "Step-up", "Known computers"). A sensitive request answers
 * 403 `step_up_required`, any change from an unknown computer 403 `unknown_device`; the client then asks once, whoever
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

/** [impl] with every request repeated after the code it asks for, and an ended session reported. */
export function guarded<T extends object>(impl: T): T {
  return new Proxy(impl, {
    get(target, name, receiver) {
      const f: unknown = Reflect.get(target, name, receiver);
      if (typeof f !== 'function' || ANSWERS.has(String(name))) return f;
      return (...args: unknown[]) => {
        const call = (): unknown => (f as (...a: unknown[]) => unknown).apply(target, args);
        const result = call();
        if (!(result instanceof Promise)) return result;
        return result.catch(async (e: unknown) => {
          if (!(e instanceof ApiError)) throw e;
          if (e.status === 401 && !SIGN_IN.has(String(name))) reportSignedOut();
          const reason = reasonOf(e.code);
          if (!reason || !ask) throw e;
          asking ??= ask(reason).finally(() => {
            asking = null;
          });
          if (!(await asking)) throw new ApiError(403, reason, NOT_DONE[reason]);
          return call();
        });
      };
    },
  });
}
