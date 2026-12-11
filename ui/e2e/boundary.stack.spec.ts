import { readFileSync } from 'node:fs';
import { connect } from 'node:tls';
import { expect, test } from '@playwright/test';
import { refusals, type Held } from '../server/boundary';
import { ask } from '../server/fakeNode';
import { LIMITS } from '../server/serve';
import { servedCertificates, servedPort, sessionPort } from './stack-workspace';

// The boundary of the session gate and the `/admin` proxy in front of the real node: each refusal the gate's contract
// checks in front of a fake node, sent to the UI's server outside development and to the development server in session
// mode, with the session of a person the node knows; the paths of the grammar the node's router takes; the node's login,
// which takes no credential; and the parser's timeouts, measured once on a socket of the UI's server outside development.

const admin = process.env.RAIL8_ADMIN_URL ?? 'http://127.0.0.1:8081';
const token = process.env.RAIL8_ADMIN_TOKEN ?? '';
// Users are never deleted, so each run has a name of its own; it begins with `e`, which a path below percent-encodes.
const run = (Number.MAX_SAFE_INTEGER - Date.now()).toString(36);
const NAME = `e2e-${run}-boundary`;
const PASSWORD = 'the person at the boundary chose this one';
const ca = () => readFileSync(`${servedCertificates}/certificate.pem`);

const SERVERS = [
  { name: "the UI's server outside development", base: `https://localhost:${servedPort}`, cookie: '__Host-rail8-session' },
  { name: 'the development server in session mode', base: `http://localhost:${sessionPort}`, cookie: 'rail8-session' },
] as const;

// The person, made with the emergency key as `rail8 user add` makes one, with a password of their own in place of the first.
test.beforeAll(async ({ request }) => {
  const created = await request.post(`${admin}/admin/users`, { headers: { authorization: `Bearer ${token}` }, data: { name: NAME, kind: 'person', roles: ['administrator'] } });
  expect(created.status(), await created.text()).toBe(201);
  const first = ((await created.json()) as { firstPassword: string }).firstPassword;
  const login = await request.post(`${admin}/admin/sessions`, { data: { name: NAME, password: first } });
  expect(login.status(), await login.text()).toBe(201);
  const session = ((await login.json()) as { session: string }).session;
  const changed = await request.post(`${admin}/admin/me/password`, { headers: { authorization: `Bearer ${session}` }, data: { current: first, next: PASSWORD } });
  expect(changed.status(), await changed.text()).toBe(204);
});

const code = (body: string) => (JSON.parse(body) as { code?: string }).code;

for (const server of SERVERS) {
  test(`${server.name} refuses each request the gate's contract refuses in front of the real node, and passes the grammar's paths on unchanged`, async () => {
    const send = (method: string, path: string, headers: Record<string, string> = {}, body?: string | Buffer) => ask(server.base, method, path, headers, body, ca());
    const page = { 'sec-fetch-site': 'same-origin', origin: server.base };
    const login = await send('POST', '/session', { ...page, 'content-type': 'application/json' }, JSON.stringify({ name: NAME, password: PASSWORD }));
    expect(login.status, login.body).toBe(200);
    const secret = new RegExp(`^${server.cookie}=([^;]+);`).exec(login.headers['set-cookie']?.[0] ?? '')?.[1] ?? '';
    const held: Held = { secret, id: (JSON.parse(login.body) as { session: string }).session };
    const holding = { ...page, cookie: `${server.cookie}=${held.secret}`, 'rail8-session': held.id };

    for (const [by, rows] of Object.entries(refusals({ cookie: server.cookie, origin: server.base }, held))) {
      for (const { method, path, headers, body, status, code: expected } of rows) {
        const answer = await send(method, path, headers, body);
        expect([by, method, path, answer.status, code(answer.body)]).toEqual([by, method, path, status, expected]);
      }
    }

    // the node routes by the path alone, and takes a percent-encoded byte of the grammar as the byte it encodes
    for (const path of ['/admin/me?x=a%2Fb%5C%25/../..//', `/admin/users/%65${NAME.slice(1)}`]) {
      const answer = await send('GET', path, holding);
      expect([path, answer.status, (JSON.parse(answer.body) as { name?: string }).name]).toEqual([path, 200, NAME]);
    }
    expect((await send('POST', '/session/end', holding)).status).toBe(204);
  });
}

test("the node's login refuses a request that carries Authorization with 400, its body unread", async ({ request }) => {
  for (const data of ['x'.repeat(2 * 1024), JSON.stringify({ name: NAME, password: PASSWORD })]) {
    const refused = await request.post(`${admin}/admin/sessions`, { headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' }, data });
    expect([refused.status(), ((await refused.json()) as { code: string }).code]).toEqual([400, 'bad-request']);
  }
  expect((await request.post(`${admin}/admin/sessions`, { data: { name: NAME, password: PASSWORD } })).status()).toBe(201);
});

/** The milliseconds from writing `sent` on a fresh socket of the UI's server outside development until its answer begins, and that answer. */
function timed(sent: string): Promise<{ ms: number; answer: string }> {
  return new Promise((done, fail) => {
    const socket = connect({ host: 'localhost', port: servedPort, ca: ca(), servername: 'localhost' }, () => {
      const start = performance.now();
      socket.write(sent);
      socket.once('data', (chunk: Buffer) => {
        done({ ms: performance.now() - start, answer: chunk.toString('utf8') });
        socket.destroy();
      });
    });
    socket.on('error', fail);
  });
}

test("the UI's server outside development answers 408 once a head or a request does not arrive within its limit", async () => {
  test.setTimeout(LIMITS.requestMs + 30_000);
  const origin = `https://localhost:${servedPort}`;
  const [head, request] = await Promise.all([
    timed('GET /live HTTP/1.1\r\nhost: localhost\r\n'),
    timed(`POST /session HTTP/1.1\r\nhost: localhost\r\nsec-fetch-site: same-origin\r\norigin: ${origin}\r\ncontent-type: application/json\r\ncontent-length: 100\r\n\r\n{"na`),
  ]);
  for (const [{ ms, answer }, limit] of [[head, LIMITS.headersMs], [request, LIMITS.requestMs]] as const) {
    expect([answer.split('\r\n')[0], /"code":"([a-z-]+)"/.exec(answer)?.[1]]).toEqual(['HTTP/1.1 408 Request Timeout', 'request-timeout']);
    // the server checks its connections once a second
    expect(ms).toBeGreaterThanOrEqual(limit);
    expect(ms).toBeLessThan(limit + 3_000);
  }
});
