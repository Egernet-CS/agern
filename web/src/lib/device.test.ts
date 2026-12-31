import assert from 'node:assert/strict';
import { afterEach, test } from 'node:test';
import { ApiError } from '../api/api.ts';
import { deviceKeyId, forgetDeviceSession, proven, publicKey } from './device.ts';

const refused = () => new ApiError(403, 'unknown_device', 'x');
const realFetch = globalThis.fetch;
let asked: string[] = [];
/** The server's answers to `GET /api/auth/device`, the last one again and again. */
function server(...answers: { session?: string; time?: number; known?: boolean }[]) {
  asked = [];
  forgetDeviceSession();
  globalThis.fetch = (async (url: string) => {
    asked.push(url);
    const a = answers.length > 1 ? answers.shift() : answers[0];
    return new Response(JSON.stringify({ session: 's-1', time: Date.now(), known: true, ...a }));
  }) as typeof fetch;
}
afterEach(() => {
  globalThis.fetch = realFetch;
});

async function verified(proof: string, method: string, path: string, body: string, session: string) {
  const [id, time, nonce, hash, signature] = proof.split('.');
  assert.equal(id, await deviceKeyId());
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(body));
  assert.equal(hash, Buffer.from(digest).toString('hex'));
  const key = await crypto.subtle.importKey('spki', Buffer.from((await publicKey())!, 'base64'), { name: 'ECDSA', namedCurve: 'P-256' }, false, ['verify']);
  const text = `agern-request-v1\n${method}\n${path}\n${hash}\n${time}\n${nonce}\n${session}`;
  assert.ok(await crypto.subtle.verify({ name: 'ECDSA', hash: 'SHA-256' }, key, Buffer.from(signature, 'base64url'), new TextEncoder().encode(text)));
  return Number(time);
}

test('a change is signed over what is sent, with the time of the server', async () => {
  const hour = 3_600_000;
  server({ time: Date.now() + hour });
  const proof = await proven('POST', '/api/x?name=a%20b', '{"a":1}', async (h) => h['X-Agern-Proof']);
  const time = await verified(proof, 'POST', '/api/x?name=a%20b', '{"a":1}', 's-1');
  assert.ok(Math.abs(time - Date.now() - hour) < 5000);
  assert.deepEqual(asked, [`/api/auth/device?key=${await deviceKeyId()}`]);
});

test('a file is signed too, and requests at the same time ask the server once', async () => {
  server({});
  const proofs = await Promise.all(['one', 'two'].map((t) => proven('PUT', '/api/f', new Blob([t]), async (h) => h['X-Agern-Proof'])));
  await verified(proofs[0], 'PUT', '/api/f', 'one', 's-1');
  await verified(proofs[1], 'PUT', '/api/f', 'two', 's-1');
  assert.notEqual(proofs[0].split('.')[2], proofs[1].split('.')[2]);
  assert.equal(asked.length, 1);
});

test('a read is signed too; signing in needs no proof', async () => {
  server({});
  const proof = await proven('GET', '/api/x?y=1', undefined, async (h) => h['X-Agern-Proof']);
  await verified(proof, 'GET', '/api/x?y=1', '', 's-1');
  asked = [];
  assert.deepEqual(await proven('GET', '/api/health', undefined, async (h) => h), {});
  assert.deepEqual(await proven('POST', '/api/auth/login', '{}', async (h) => h), {});
  assert.equal(asked.length, 0);
});

test('the address is signed exactly as it is sent, also with an empty query', async () => {
  server({});
  for (const path of ['/api/admin/audit?', '/api/x?q=a+b%2F&r=æ']) {
    const proof = await proven('GET', path, undefined, async (h) => h['X-Agern-Proof']);
    await verified(proof, 'GET', path.replace('æ', '%C3%A6'), '', 's-1');
  }
});

test('a refused proof is made once more with the session of now', async () => {
  server({ session: 'old' }, { session: 'new' });
  await proven('POST', '/api/x', '', async () => null);
  let calls = 0;
  const proof = await proven('POST', '/api/x', '', async (h) => {
    if (calls++ === 0) throw refused();
    return h['X-Agern-Proof'];
  });
  await verified(proof, 'POST', '/api/x', '', 'new');
  assert.equal(calls, 2);
});

test('an unknown computer sends nothing, and one the server goes on refusing gives up', async () => {
  server({ known: false });
  let calls = 0;
  await assert.rejects(proven('POST', '/api/x', '', async () => calls++), { code: 'unknown_device' });
  assert.equal(calls, 0);
  await assert.rejects(proven('GET', '/api/x', undefined, async () => calls++), { code: 'unknown_device', read: true });
  await assert.rejects(proven('PUT', '/api/x', '', async () => calls++), { code: 'unknown_device', read: false });
  assert.equal(calls, 0);
  server({});
  await proven('POST', '/api/x', '', async () => null);
  await assert.rejects(proven('POST', '/api/x', '', async () => (calls++, Promise.reject(refused()))), { code: 'unknown_device' });
  assert.equal(calls, 2);
});
