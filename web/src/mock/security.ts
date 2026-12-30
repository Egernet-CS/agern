import type { AuditEntry, BlockedRepository, KnownDevice, WebSession } from '../api';
import { MockError } from './engine';

/** Mock data of the sign-in security: web sessions, known computers, the step-up, the audit log and replaced repositories. */

const ago = (minutes: number) => new Date(Date.now() - minutes * 60_000).toISOString();
const inDays = (days: number) => new Date(Date.now() + days * 86_400_000).toISOString();

/** The mock starts signed in, a while ago: the first sensitive change asks for a code. */
let steppedUpAt = 0;
let list: WebSession[] = [
  { id: 'ws-1', createdAt: ago(200), lastUsedAt: ago(0), expiresAt: inDays(6), remote: '192.0.2.10', userAgent: navigator.userAgent, current: true },
  {
    id: 'ws-2', createdAt: ago(2900), lastUsedAt: ago(340), expiresAt: inDays(5), remote: '192.0.2.44', current: false,
    userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1',
  },
];
let devices: KnownDevice[] = [
  { id: 'dev-1', createdAt: ago(30_000), lastUsedAt: ago(0), expiresAt: inDays(30), remote: '192.0.2.10', userAgent: navigator.userAgent, current: true },
  { id: 'dev-2', createdAt: ago(90_000), lastUsedAt: ago(9000), expiresAt: inDays(23), remote: '192.0.2.44', userAgent: list[1].userAgent, current: false },
];
let auditId = 3;
const log: AuditEntry[] = [
  { id: 3, at: ago(200), event: 'login', username: 'alice', detail: null, remote: '192.0.2.10', sessionId: 'ws-1' },
  { id: 2, at: ago(1500), event: 'login_failed', username: 'bob', detail: null, remote: '192.0.2.77', sessionId: null },
  { id: 1, at: ago(9000), event: 'mcp_token_created', username: 'bob', detail: '"workstation" for web-shop', remote: '192.0.2.31', sessionId: 'ws-0' },
];
let blocked: BlockedRepository[] = [
  {
    name: 'old-site', knownId: 1201, newId: 88214, since: ago(75),
    data: { runs: 12, releases: 2, files: 0, tokens: 1, deployKey: true, deployApproval: true, settings: true },
  },
];

export function audit(username: string, event: string, detail: string | null = null) {
  log.unshift({ id: ++auditId, at: ago(0), event, username, detail, remote: '192.0.2.10', sessionId: 'ws-1' });
}
export function needStepUp() {
  if (Date.now() - steppedUpAt > 10 * 60_000) throw new MockError(403, 'step_up_required', 'Confirm with your second factor first');
}
export function steppedUp(username: string) {
  steppedUpAt = Date.now();
  audit(username, 'step_up');
}
export function signedIn(username: string) {
  steppedUpAt = Date.now();
  audit(username, 'login');
}
/** The mock checks this where work starts or a message is sent; the server does for every change. */
export function needKnownDevice() {
  if (!devices.some((d) => d.current)) throw new MockError(403, 'unknown_device', 'Agern does not know this computer. Type the 6-digit code from your authenticator app.');
}
export function registerDevice(username: string) {
  steppedUpAt = Date.now();
  if (devices.some((d) => d.current)) return;
  devices = [{ id: `dev-${Date.now()}`, createdAt: ago(0), lastUsedAt: ago(0), expiresAt: inDays(30), remote: '192.0.2.10', userAgent: navigator.userAgent, current: true }, ...devices];
  audit(username, 'device_added');
}
export const knownDevices = () => devices;
export function removeDevice(username: string, id: string) {
  if (!devices.some((d) => d.id === id)) throw new MockError(404, 'not_found', 'Computer not found');
  devices = devices.filter((d) => d.id !== id);
  audit(username, 'device_removed');
}
export function forgetDevices(others = false) {
  devices = others ? devices.filter((d) => d.current) : [];
}
export const sessions = () => list;
/** Whether it was the current one. */
export function endSession(id: string): boolean {
  const s = list.find((x) => x.id === id);
  if (!s) throw new MockError(404, 'not_found', 'Session not found');
  if (!s.current) list = list.filter((x) => x !== s);
  return s.current;
}
export function endOthers() {
  forgetDevices(true);
  list = list.filter((x) => x.current);
}
export const auditLog = (q: { before?: number; user?: string; event?: string }) =>
  log.filter((r) => (q.before === undefined || r.id < q.before) && (!q.user || r.username === q.user) && (!q.event || r.event === q.event)).slice(0, 100);
export const blockedRepositories = () => blocked;
export function decideRepository(username: string, name: string, decision: string) {
  audit(username, 'repository_decided', `${name}: ${decision}`);
  blocked = blocked.filter((r) => r.name !== name);
  return blocked;
}
