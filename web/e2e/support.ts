import { createHash, createHmac, createPrivateKey, createPublicKey, generateKeyPairSync, randomBytes, sign } from 'node:crypto';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { deflateSync } from 'node:zlib';
import { expect, type APIRequestContext, type Browser, type BrowserContext, type Page } from 'playwright/test';

export const BASE = () => {
  const u = process.env.E2E_BASE_URL;
  if (!u) throw new Error('E2E_BASE_URL is not set (the global setup starts the server)');
  return u;
};

export const PASSWORDS: Record<string, string> = { alice: 'alice-pw', bob: 'bob-pw', carol: 'carol-pw', dave: 'dave-pw' };

// ------------------------------------------------------------------ shared state between spec files

type State = { secrets: Record<string, string>; lastStep: Record<string, number>; [k: string]: unknown };

const stateFile = () => join(process.env.E2E_STATE_DIR ?? '.', 'state.json');

export function readState(): State {
  const s = JSON.parse(readFileSync(stateFile(), 'utf8')) as Partial<State>;
  return { ...s, secrets: s.secrets ?? {}, lastStep: s.lastStep ?? {} };
}

export function writeState(patch: Partial<State>) {
  writeFileSync(stateFile(), JSON.stringify({ ...readState(), ...patch }, null, 2));
}

// ------------------------------------------------------------------ TOTP (RFC 6238, SHA-1, 6 digits, 30 s)

function base32Decode(s: string): Buffer {
  const alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = 0;
  let value = 0;
  const out: number[] = [];
  for (const c of s.replace(/[\s=]/g, '').toUpperCase()) {
    const i = alphabet.indexOf(c);
    if (i < 0) throw new Error(`bad base32 character ${c}`);
    value = (value << 5) | i;
    bits += 5;
    if (bits >= 8) {
      out.push((value >>> (bits - 8)) & 0xff);
      bits -= 8;
    }
  }
  return Buffer.from(out);
}

export function totpAt(secret: string, step: number): string {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(step));
  const h = createHmac('sha1', base32Decode(secret)).update(msg).digest();
  const o = h[h.length - 1] & 0x0f;
  const n = ((h[o] & 0x7f) << 24) | (h[o + 1] << 16) | (h[o + 2] << 8) | h[o + 3];
  return String(n % 1_000_000).padStart(6, '0');
}

const currentStep = () => Math.floor(Date.now() / 1000 / 30);

/**
 * The time step to issue a code for, given the last step issued for the user ([last], -1 if none) and the
 * current step ([cur]); `null` means "wait for the clock". It is the current or the next step, never the
 * previous one: the server accepts `now-1..now+1`, so a previous-step code dies at the next step boundary
 * and is rejected when the boundary falls between computing the code and the server checking it. A code
 * for `cur` or `cur + 1` stays valid for at least 30 s. It is always newer than [last] (no replays).
 */
export function nextStep(last: number, cur: number): number | null {
  const step = Math.max(last + 1, cur);
  return step <= cur + 1 ? step : null;
}

/** A code for [secret] at the step `nextStep` picks for [user]; records the step. Waits for the clock when necessary. */
async function codeFor(user: string, secret: string): Promise<string> {
  for (;;) {
    const step = nextStep(readState().lastStep[user] ?? -1, currentStep());
    if (step !== null) {
      writeState({ lastStep: { ...readState().lastStep, [user]: step } });
      return totpAt(secret, step);
    }
    await new Promise((r) => setTimeout(r, 1000));
  }
}

/**
 * A code the server will accept now and for at least the next 30 s: for the current or the next time step
 * (never the previous one, which expires at the next step boundary) and newer than the last step used for
 * this user (the server rejects replays). Waits for the clock when necessary.
 */
export async function freshCode(user: string): Promise<string> {
  const secret = readState().secrets[user];
  if (!secret) throw new Error(`no TOTP secret recorded for ${user}`);
  return codeFor(user, secret);
}

// ------------------------------------------------------------------ UI helpers

export async function typeCode(page: Page, code: string) {
  await page.locator('.code-input input').first().click();
  await page.keyboard.type(code, { delay: 20 });
}

export async function submitPassword(page: Page, user: string, password = PASSWORDS[user]) {
  await page.goto(`${BASE()}/login`);
  await page.locator('#u').fill(user);
  await page.locator('#p').fill(password);
  await page.getByRole('button', { name: 'Continue' }).click();
}

/**
 * Completes the enrolment screen the page is on: enrols TOTP from the secret shown and passes the recovery
 * codes screen. Records the secret only once the server has accepted the code, so the state never holds a
 * secret the server does not know. Returns the recovery codes.
 */
async function completeEnrolment(page: Page, user: string): Promise<string[]> {
  const secret = (await page.locator('code.secret').innerText()).replace(/\s/g, '');
  expect(secret).toMatch(/^[A-Z2-7]{16,}$/);
  await typeCode(page, await codeFor(user, secret));
  await expect(page.getByRole('heading', { name: 'Save your recovery codes' })).toBeVisible();
  writeState({ secrets: { ...readState().secrets, [user]: secret } });
  const codes = await page.locator('.recovery-codes code').allInnerTexts();
  expect(codes).toHaveLength(10);
  await page.getByLabel('I have saved my recovery codes').check();
  await page.getByRole('button', { name: 'Enter the factory' }).click();
  await expect(page.locator('.topbar')).toBeVisible();
  return codes;
}

/** First sign-in: enrol TOTP from the secret shown, pass the recovery codes screen. Returns the codes. */
export async function enrol(page: Page, user: string): Promise<string[]> {
  await submitPassword(page, user);
  await expect(page.getByRole('heading', { name: 'Set up your authenticator' })).toBeVisible();
  return completeEnrolment(page, user);
}

/**
 * Signs in (enrolling when the server asks for it) and lands on the projects page. Reuses the user's last
 * session cookie when it is still valid: every fresh TOTP sign-in needs a new 30-second time step.
 * Follows the screen the server shows after the password, not the state file, so a secret left over from
 * an earlier failed enrolment cannot send it down the wrong path.
 */
export async function login(page: Page, user: string) {
  await actAsComputerOf(page, user);
  const saved = (readState().cookies as Record<string, Cookie[]> | undefined)?.[user];
  if (saved) {
    await page.context().addCookies(saved);
    if ((await page.request.get(`${BASE()}/api/me`)).status() === 200) {
      await page.goto(`${BASE()}/`);
      await expect(page.locator('.topbar')).toBeVisible();
      await keepFresh(page, user);
      return;
    }
    await page.context().clearCookies();
  }
  await submitPassword(page, user);
  const setup = page.getByRole('heading', { name: 'Set up your authenticator' });
  const twoFactor = page.getByRole('heading', { name: 'Two-factor code' });
  await expect(setup.or(twoFactor)).toBeVisible();
  if (await setup.isVisible()) {
    await completeEnrolment(page, user);
  } else {
    await typeCode(page, await freshCode(user));
    await expect(page.locator('.topbar')).toBeVisible();
  }
  const cookies = await page.context().cookies();
  writeState({ cookies: { ...((readState().cookies as Record<string, Cookie[]>) ?? {}), [user]: cookies } });
  provedNow(user);
}

const provedAt = () => (readState().provedAt as Record<string, number> | undefined) ?? {};
const provedNow = (user: string) => writeState({ provedAt: { ...provedAt(), [user]: Date.now() } });

/** Sensitive changes need a second factor from the last ten minutes: proves it again for a session from earlier specs. */
async function keepFresh(page: Page, user: string) {
  if (Date.now() - (provedAt()[user] ?? 0) < 5 * 60_000) return;
  const r = await page.request.post(`${BASE()}/api/auth/step-up`, { headers: mutate, data: { code: await freshCode(user) } });
  expect(r.status()).toBe(204);
  provedNow(user);
}

// ------------------------------------------------------------------ the known computer (web/src/lib/device.ts)

/** One key per user for the whole suite, so that a session can be used from one test's browser context to the next. */
function computerKey(user: string): JsonWebKey {
  const keys = (readState().computerKeys as Record<string, JsonWebKey> | undefined) ?? {};
  if (!keys[user]) {
    keys[user] = generateKeyPairSync('ec', { namedCurve: 'P-256' }).privateKey.export({ format: 'jwk' });
    writeState({ computerKeys: keys });
  }
  return keys[user];
}

const signing = new WeakMap<APIRequestContext, string>();

/**
 * Makes the page's browser context the computer of [user]: the key its pages "generate" is the user's, and requests the
 * tests send themselves through `page.request` are signed with it like the frontend's.
 */
async function actAsComputerOf(page: Page, user: string) {
  const request = page.request;
  const signed = signing.has(request);
  if (signing.get(request) === user) return;
  signing.set(request, user);
  await page.context().addInitScript((jwk) => {
    crypto.subtle.generateKey = (async (algorithm: EcKeyGenParams) => {
      const pub = { kty: jwk.kty, crv: jwk.crv, x: jwk.x, y: jwk.y };
      return {
        privateKey: await crypto.subtle.importKey('jwk', jwk, algorithm, false, ['sign']),
        publicKey: await crypto.subtle.importKey('jwk', pub, algorithm, true, ['verify']),
      };
    }) as unknown as typeof crypto.subtle.generateKey;
  }, computerKey(user));
  if (signed) return;
  const plainGet = request.get.bind(request);
  for (const method of ['get', 'post', 'put', 'patch', 'delete'] as const) {
    const send = request[method].bind(request);
    request[method] = async (url, options = {}) => {
      const { data } = options;
      const body = data === undefined ? Buffer.alloc(0) : Buffer.isBuffer(data) ? data : Buffer.from(typeof data === 'string' ? data : JSON.stringify(data));
      const type: Record<string, string> = data === undefined || Buffer.isBuffer(data) ? {} : { 'Content-Type': 'application/json' };
      const proof = await proofFor(plainGet, signing.get(request)!, method.toUpperCase(), url, body);
      return send(url, { ...options, ...(data === undefined ? {} : { data: body }), headers: { ...type, ...options.headers, ...proof } });
    };
  }
}

async function proofFor(get: APIRequestContext['get'], user: string, method: string, url: string, body: Buffer): Promise<Record<string, string>> {
  const state = await get(`${BASE()}/api/auth/device`);
  if (!state.ok()) return {};
  const { session, time } = (await state.json()) as { session: string; time: number };
  const key = createPrivateKey({ key: computerKey(user), format: 'jwk' });
  const sha256 = (b: Buffer) => createHash('sha256').update(b).digest('hex');
  const id = sha256(createPublicKey(key).export({ type: 'spki', format: 'der' }));
  const { pathname, search } = new URL(url);
  const nonce = randomBytes(16).toString('base64url');
  const text = ['agern-request-v1', method, pathname + search, sha256(body), time, nonce, session].join('\n');
  const signature = sign('sha256', Buffer.from(text), { key, dsaEncoding: 'ieee-p1363' }).toString('base64url');
  return { 'X-Agern-Proof': [id, time, nonce, sha256(body), signature].join('.') };
}

type Cookie = Awaited<ReturnType<BrowserContext['cookies']>>[number];

/** A fresh browser context (own cookie jar) signed in as [user]. */
export async function userContext(browser: Browser, user: string): Promise<{ context: BrowserContext; page: Page }> {
  const context = await browser.newContext({ baseURL: BASE() });
  const page = await context.newPage();
  await login(page, user);
  return { context, page };
}

/** Calls the API with the page's cookies, the way the frontend does (CSRF header on mutations). */
export function apiOf(page: Page): APIRequestContext {
  return page.request;
}

/** Restarts the server: same address, same database; what it kept in memory is gone. */
export async function restartServer() {
  const flag = join(process.env.E2E_DATA_DIR!, 'e2e-restart');
  writeFileSync(flag, '');
  await expect.poll(() => existsSync(flag), { timeout: 60_000 }).toBe(false);
}

export const mutate = { 'X-Factory-Request': '1' };

/** Registers the fake GitHub token and a Claude credential through the Settings page. */
export async function registerCredentials(page: Page, user: string) {
  await page.goto(`${BASE()}/settings`);
  const gh = page.locator('#github');
  await gh.getByLabel('Personal access token').fill(`fake-${user}`);
  await gh.getByRole('button', { name: /^(Save|Replace)$/ }).click();
  await expect(gh.getByText(`connected as @${user}`)).toBeVisible();
  const claude = page.locator('#claude');
  await claude.getByLabel('Token', { exact: true }).fill(`sk-ant-oat01-fake-${user}`);
  await claude.getByRole('button', { name: /^(Save|Replace)$/ }).click();
  await expect(claude.getByText('OAuth token registered')).toBeVisible();
}

// ------------------------------------------------------------------ test images

/** A PNG of [w]×[h] pixels: red left half, blue right half. */
export function pngBytes(w: number, h: number): Buffer {
  const crcTable = Array.from({ length: 256 }, (_, n) => {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    return c >>> 0;
  });
  const crc = (b: Buffer) => {
    let c = 0xffffffff;
    for (const x of b) c = crcTable[(c ^ x) & 0xff] ^ (c >>> 8);
    return (c ^ 0xffffffff) >>> 0;
  };
  const chunk = (type: string, data: Buffer) => {
    const len = Buffer.alloc(4);
    len.writeUInt32BE(data.length);
    const td = Buffer.concat([Buffer.from(type, 'ascii'), data]);
    const c = Buffer.alloc(4);
    c.writeUInt32BE(crc(td));
    return Buffer.concat([len, td, c]);
  };
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(w, 0);
  ihdr.writeUInt32BE(h, 4);
  ihdr[8] = 8;
  ihdr[9] = 2;
  const rows: Buffer[] = [];
  for (let y = 0; y < h; y++) {
    const row = Buffer.alloc(1 + w * 3);
    for (let x = 0; x < w; x++) row.set(x < w / 2 ? [255, 0, 0] : [0, 0, 255], 1 + x * 3);
    rows.push(row);
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', ihdr),
    chunk('IDAT', deflateSync(Buffer.concat(rows))),
    chunk('IEND', Buffer.alloc(0)),
  ]);
}

/** Opens the project header's settings popover (the gear) unless it is already open, and waits for it. */
export async function openProjectSettings(page: Page) {
  const gear = page.getByRole('button', { name: 'Project settings' });
  if ((await gear.getAttribute('aria-expanded')) !== 'true') await gear.click();
  await expect(page.locator('.ph-settings-pop')).toBeVisible();
}
