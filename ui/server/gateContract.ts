import { gzipSync } from 'node:zlib';
import { afterEach, describe, expect, it } from 'vitest';
import { ask, fakeNode, NODE_SESSION, type Asked, type FakeNode } from './fakeNode.ts';
import { PROXY_BODY_MAX_BYTES } from './adminProxy.ts';

// The contract of the session gate and the `/admin` proxy, one suite run by every UI server that mounts them: the
// development server's composition and the UI's server outside development.

/** A UI server started for the suite: where to send, the cookie of its session, its origin, and its stop. */
export interface Started {
  base: string;
  cookie: 'rail8-session' | '__Host-rail8-session';
  origin: string;
  close(): Promise<void>;
}

/**
 * Runs the gate's contract against the server `name`, which `start` starts in front of the node at `target`: every
 * refusal of the gate and the proxy, login, logout, the cleared cookie, the headers passed each way, only paths under
 * `/admin` sent, no redirect followed. `check` sees every answer the suite receives.
 */
export function gateContract(name: string, start: (target: string) => Promise<Started>, check: (answer: Asked) => void = () => undefined): void {
  describe(`the gate and the proxy of ${name}`, () => {
    const stops: (() => Promise<void>)[] = [];

    afterEach(async () => {
      await Promise.all(stops.splice(0).map((stop) => stop()));
    });

    async function node(): Promise<FakeNode> {
      const made = await fakeNode();
      stops.push(made.close);
      return made;
    }

    async function server(target: string): Promise<Started & { send: (method: string, path: string, headers?: Record<string, string>, body?: string | Buffer) => Promise<Asked> }> {
      const started = await start(target);
      stops.push(started.close);
      return {
        ...started,
        send: async (method, path, headers = {}, body) => {
          const answer = await ask(started.base, method, path, headers, body);
          check(answer);
          return answer;
        },
      };
    }

    const page = (ui: Started) => ({ 'sec-fetch-site': 'same-origin', origin: ui.origin });
    const holding = (ui: Started) => ({ ...page(ui), cookie: `${ui.cookie}=${NODE_SESSION}`, 'rail8-session': '0123456789abcdef' });
    const code = (answer: Asked) => (JSON.parse(answer.body) as { code: string }).code;

    it('logs in: the node is sent the name and the password, no credential and no device; the page gets who it is, never the secret', async () => {
      const target = await node();
      const ui = await server(target.origin);
      const answer = await ui.send('POST', '/session', { ...page(ui), 'content-type': 'application/json' }, '{"name":"anna","password":"pw"}');
      expect(answer.status).toBe(200);
      expect(JSON.parse(answer.body)).toMatchObject({ name: 'anna', session: '0123456789abcdef' });
      expect(answer.body).not.toContain('rail8s_');
      const secure = ui.cookie === '__Host-rail8-session' ? '; Secure' : '';
      expect(answer.headers['set-cookie']).toEqual([`${ui.cookie}=${NODE_SESSION}; HttpOnly; SameSite=Strict; Path=/${secure}`]);
      expect(target.seen.map((seen) => [seen.method, seen.url])).toEqual([['POST', '/admin/sessions']]);
      expect(target.seen[0]?.headers.authorization).toBeUndefined();
      expect(JSON.parse(target.seen[0]?.body ?? '')).toEqual({ name: 'anna', password: 'pw', device: '' });
    });

    it('logs out: the node is sent the session, and the cookie is cleared', async () => {
      const target = await node();
      const ui = await server(target.origin);
      const answer = await ui.send('POST', '/session/end', holding(ui));
      expect(answer.status).toBe(204);
      expect(answer.headers['set-cookie']?.[0]).toMatch(new RegExp(`^${ui.cookie}=; HttpOnly; SameSite=Strict; Path=/.*; Max-Age=0$`));
      expect(target.seen.map((seen) => [seen.method, seen.url, seen.headers.authorization])).toEqual([['POST', '/admin/me/logout', `Bearer ${NODE_SESSION}`]]);
    });

    it('refuses what the gate refuses, sending nothing', async () => {
      const target = await node();
      const ui = await server(target.origin);
      const cookie = `${ui.cookie}=${NODE_SESSION}`;
      const refused: [string, string, Record<string, string>, number, string][] = [
        ['GET', '/admin/me', { cookie }, 403, 'foreign-origin'],
        ['GET', '/admin/me', { cookie, 'sec-fetch-site': 'cross-site' }, 403, 'foreign-origin'],
        ['GET', '/admin/me', { cookie, 'sec-fetch-site': 'same-site' }, 403, 'foreign-origin'],
        ['GET', '/admin/me', { cookie, 'sec-fetch-site': 'none' }, 403, 'foreign-origin'],
        ['GET', '/admin/me', { cookie, 'sec-fetch-site': 'same-origin', origin: 'https://other.example' }, 403, 'foreign-origin'],
        ['GET', '/session', { cookie, 'sec-fetch-site': 'cross-site' }, 403, 'foreign-origin'],
        ['POST', '/session', { 'sec-fetch-site': 'same-site', 'content-type': 'application/json' }, 403, 'foreign-origin'],
        ['GET', '/admin/me', page(ui), 401, 'no-credential'],
        ['GET', '/admin/me', { ...page(ui), cookie: `${ui.cookie}=rail8s_short` }, 401, 'no-credential'],
        ['GET', '/admin/me', { ...page(ui), cookie: `${ui.cookie === 'rail8-session' ? '__Host-rail8-session' : 'rail8-session'}=${NODE_SESSION}` }, 401, 'no-credential'],
        ['POST', '/admin/users', { ...page(ui), cookie }, 409, 'session-changed'],
        ['GET', '/admin/me', { ...holding(ui), 'rail8-session': 'ffffffffffffffff' }, 409, 'session-changed'],
        ['POST', '/session/end', { ...page(ui), cookie }, 409, 'session-changed'],
      ];
      for (const [method, path, headers, status, expected] of refused) {
        const answer = await ui.send(method, path, headers);
        expect([method, path, answer.status, code(answer)]).toEqual([method, path, status, expected]);
      }
      expect(target.seen).toEqual([]);
    });

    it('refuses what the proxy refuses, sending nothing', async () => {
      const target = await node();
      const ui = await server(target.origin);
      const json = { ...holding(ui), 'content-type': 'application/json' };
      const refused: [string, string, Record<string, string>, (string | Buffer)?][] = [
        ['DELETE', '/admin/users/anna', holding(ui)],
        ['POST', '/admin/sessions', json, '{}'],
        ['POST', '/admin/%73essions', json, '{}'],
        ['POST', '/admin/Sessions/x', json, '{}'],
        ['GET', '/admin/%2e%2e/live', holding(ui)],
        ['GET', '/admin/x/../../live', holding(ui)],
        ['GET', '/admin/.%2E/session', holding(ui)],
        ['POST', '/admin/users', { ...holding(ui), 'content-type': 'text/plain' }, 'name=anna'],
        ['POST', '/admin/users', json, Buffer.alloc(PROXY_BODY_MAX_BYTES + 1, 0x20)],
      ];
      const answers = [];
      for (const [method, path, headers, body] of refused) {
        const answer = await ui.send(method, path, headers, body);
        answers.push([method, path, answer.status, code(answer)]);
      }
      expect(answers).toEqual([
        ['DELETE', '/admin/users/anna', 405, 'method-not-allowed'],
        ['POST', '/admin/sessions', 403, 'sessions-refused'],
        ['POST', '/admin/%73essions', 403, 'sessions-refused'],
        ['POST', '/admin/Sessions/x', 403, 'sessions-refused'],
        ['GET', '/admin/%2e%2e/live', 400, 'bad-path'],
        ['GET', '/admin/x/../../live', 400, 'bad-path'],
        ['GET', '/admin/.%2E/session', 400, 'bad-path'],
        ['POST', '/admin/users', 415, 'unsupported-media-type'],
        ['POST', '/admin/users', 413, 'too-large'],
      ]);
      expect(target.seen).toEqual([]);
    });

    it('passes a parameter of a segment on as it is, with the caller\'s session: the node does not read it as the login', async () => {
      const target = await node();
      const ui = await server(target.origin);
      await ui.send('POST', '/admin/sessions;x', { ...holding(ui), 'content-type': 'application/json' }, '{"name":"anna","password":"pw"}');
      expect(target.seen.map((seen) => [seen.url, seen.headers.authorization])).toEqual([['/admin/sessions;x', `Bearer ${NODE_SESSION}`]]);
    });

    it("passes the delete of a secret and the undeploy of a package on with the caller's session and no body", async () => {
      const target = await node();
      const ui = await server(target.origin);
      await ui.send('DELETE', '/admin/secrets/erp.token?confirm=erp.token', holding(ui));
      await ui.send('DELETE', '/admin/packages/orders?expect=any', holding(ui));
      expect(target.seen.map((seen) => [seen.method, seen.url, seen.headers.authorization, seen.body])).toEqual([
        ['DELETE', '/admin/secrets/erp.token?confirm=erp.token', `Bearer ${NODE_SESSION}`, ''],
        ['DELETE', '/admin/packages/orders?expect=any', `Bearer ${NODE_SESSION}`, ''],
      ]);
    });

    it('sends the node the session as the bearer, Accept and Content-Type, and nothing else the browser sent', async () => {
      const target = await node();
      target.script = () => ({
        status: 429,
        headers: { 'content-type': 'application/json', 'content-length': '43', 'retry-after': '7', 'www-authenticate': 'Bearer', 'set-cookie': 'node=1', 'x-node': 'yes', 'access-control-allow-origin': '*' },
        body: '{"error":"slow down","code":"rate-limited"}',
      });
      const ui = await server(target.origin);
      const answer = await ui.send('POST', '/admin/me/password?x=1', { ...holding(ui), accept: 'application/json', 'content-type': 'application/json', authorization: 'Bearer from-the-page', referer: `${ui.origin}/`, 'x-forwarded-host': 'other.example' }, '{}');
      expect(answer.status).toBe(429);
      expect(answer.body).toBe('{"error":"slow down","code":"rate-limited"}');
      expect(answer.headers).toMatchObject({ 'content-type': 'application/json', 'retry-after': '7', 'www-authenticate': 'Bearer', 'content-length': '43' });
      expect(answer.headers['set-cookie']).toBeUndefined();
      expect(answer.headers['x-node']).toBeUndefined();
      expect(answer.headers['access-control-allow-origin']).toBeUndefined();
      expect(target.seen).toHaveLength(1);
      const { headers } = target.seen[0]!;
      expect(target.seen[0]?.url).toBe('/admin/me/password?x=1');
      expect(headers.authorization).toBe(`Bearer ${NODE_SESSION}`);
      expect(Object.keys(headers).filter((header) => !['host', 'connection', 'content-length', 'accept-encoding', 'accept-language', 'sec-fetch-mode', 'user-agent'].includes(header)).sort()).toEqual(['accept', 'authorization', 'content-type']);
    });

    it('asks the node for no encoding, and answers an encoded answer 502 with none of its body', async () => {
      const target = await node();
      const ui = await server(target.origin);
      await ui.send('GET', '/session', holding(ui));
      await ui.send('POST', '/session', { ...page(ui), 'content-type': 'application/json' }, '{"name":"anna","password":"pw"}');
      await ui.send('GET', '/admin/messages', holding(ui));
      expect(target.seen.map((seen) => [seen.url, seen.headers['accept-encoding']])).toEqual([['/admin/me', 'identity'], ['/admin/sessions', 'identity'], ['/admin/messages', 'identity']]);
      const encoded = gzipSync(Buffer.from('{"marker":"from-the-node"}'));
      target.script = () => ({ status: 200, headers: { 'content-type': 'application/json', 'content-encoding': 'gzip', 'content-length': String(encoded.length) }, body: encoded });
      const answer = await ui.send('GET', '/admin/messages', holding(ui));
      expect([answer.status, code(answer)]).toEqual([502, 'node-unavailable']);
      expect(answer.headers['content-encoding']).toBeUndefined();
      expect(answer.body).not.toContain('from-the-node');
      expect(answer.bytes.includes(encoded.subarray(0, 4))).toBe(false);
    });

    it('passes a binary body of every byte value on byte for byte, with its length', async () => {
      const target = await node();
      const bytes = Buffer.from(Array.from({ length: 4 * 256 }, (_, index) => index % 256));
      target.script = () => ({ status: 200, headers: { 'content-type': 'application/octet-stream', 'content-length': String(bytes.length) }, body: bytes });
      const ui = await server(target.origin);
      const answer = await ui.send('GET', '/admin/messages/m-1/body', holding(ui));
      expect([answer.status, answer.headers['content-length']]).toEqual([200, String(bytes.length)]);
      expect(answer.bytes.equals(bytes)).toBe(true);
    });

    it("clears the cookie on the node's 401 session-ended, and on no other 401", async () => {
      const target = await node();
      let refusal = 'session-ended';
      target.script = () => ({ status: 401, headers: { 'content-type': 'application/json' }, body: JSON.stringify({ error: 'x', code: refusal }) });
      const ui = await server(target.origin);
      const ended = await ui.send('GET', '/admin/messages', holding(ui));
      expect([ended.status, code(ended)]).toEqual([401, 'session-ended']);
      expect(ended.headers['set-cookie']?.[0]).toMatch(new RegExp(`^${ui.cookie}=; .*Max-Age=0$`));
      refusal = 'no-credential';
      const other = await ui.send('GET', '/admin/messages', holding(ui));
      expect(other.status).toBe(401);
      expect(other.headers['set-cookie']).toBeUndefined();
    });

    it('follows no redirect of the node: 502, and the place it names is sent nothing', async () => {
      const elsewhere = await node();
      const target = await node();
      target.script = () => ({ status: 302, headers: { location: `${elsewhere.origin}/admin/me` } });
      const ui = await server(target.origin);
      const proxied = await ui.send('GET', '/admin/me', holding(ui));
      const session = await ui.send('GET', '/session', holding(ui));
      expect([proxied.status, code(proxied), session.status, code(session)]).toEqual([502, 'node-unavailable', 502, 'node-unavailable']);
      expect(target.seen).toHaveLength(2);
      expect(elsewhere.seen).toEqual([]);
    });

    it('calls the same paths of the node whether its URL closes with a slash or not', async () => {
      const target = await node();
      const ui = await server(`${target.origin}/`);
      await ui.send('GET', '/session', holding(ui));
      await ui.send('GET', '/admin/messages', holding(ui));
      await ui.send('POST', '/session', { ...page(ui), 'content-type': 'application/json' }, '{"name":"anna","password":"pw"}');
      expect(target.seen.map((seen) => seen.url)).toEqual(['/admin/me', '/admin/messages', '/admin/sessions']);
    });
  });
}
