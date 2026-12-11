import { createHash } from 'node:crypto';
import { connect } from 'node:net';
import { brotliCompressSync, brotliDecompressSync, gunzipSync, gzipSync } from 'node:zlib';
import { afterEach, describe, expect, it } from 'vitest';
import { IMPORT_BODY_MAX_BYTES, PROXY_CALL_MS } from './adminProxy';
import { ask, fakeNode, latch, NODE_SESSION, playNode, type Asked, type FakeNode } from './fakeNode';
import { gateContract } from './gateContract';
import { CALL_PLACES, LARGE_BODIES_MAX_BYTES, LOGIN_PLACES, PLACE_WAIT_MS, type Timer } from './places';
import { serve, type Config } from './serve';
import { FIXED_HEADERS, PAGE_POLICY, redirected, type Screen } from './served';
import { SESSION_CALL_MS } from './session';

const origin = 'https://ui.example';

const etagOf = (bytes: Buffer) => `"${createHash('sha256').update(bytes).digest('base64url')}"`;

const screen = (type: string, text: string, immutable = false): Screen => {
  const bytes = Buffer.from(text);
  return { type, bytes, etag: etagOf(bytes), immutable, encoded: [] };
};

/** A text file of the screens held in Brotli and gzip beside its bytes. */
const compressed = (type: string, text: string): Screen => {
  const bytes = Buffer.from(text);
  const br = brotliCompressSync(bytes);
  const gzip = gzipSync(bytes);
  return {
    type,
    bytes,
    etag: etagOf(bytes),
    immutable: true,
    encoded: [
      { coding: 'br', bytes: br, etag: etagOf(br) },
      { coding: 'gzip', bytes: gzip, etag: etagOf(gzip) },
    ],
  };
};

const LARGE_SCRIPT = 'export const answer = 42;\n'.repeat(100);

const screens = new Map<string, Screen>([
  ['/index.html', screen('text/html; charset=utf-8', '<!doctype html><title>Rail8</title>')],
  ['/assets/index-abc.js', screen('text/javascript; charset=utf-8', 'console.log(1)', true)],
  ['/rail8.svg', screen('image/svg+xml', '<svg xmlns="http://www.w3.org/2000/svg"/>')],
  ['/assets/large-abc.js', compressed('text/javascript; charset=utf-8', LARGE_SCRIPT)],
]);

/** A timer whose waits run when the test says so. */
function fakeTimer(): Timer & { run(ms: number): void; waiting(): number } {
  const waits: { ms: number; run: () => void }[] = [];
  return {
    after(ms, run) {
      const wait = { ms, run };
      waits.push(wait);
      return () => void waits.splice(waits.indexOf(wait), 1);
    },
    run(ms) {
      for (const wait of waits.filter((w) => w.ms === ms)) {
        waits.splice(waits.indexOf(wait), 1);
        wait.run();
      }
    },
    waiting: () => waits.length,
  };
}

/** Deadlines that end when the test says so, by their length. */
function fakeDeadlines(): { deadline: (ms: number) => AbortSignal; end(ms: number): void } {
  const made: { ms: number; stop: AbortController }[] = [];
  return {
    deadline(ms) {
      const stop = new AbortController();
      made.push({ ms, stop });
      return stop.signal;
    },
    end(ms) {
      for (const { stop } of made.filter((m) => m.ms === ms)) stop.abort(new DOMException('the deadline passed', 'TimeoutError'));
    },
  };
}

/** Every answer of this server carries the fixed headers, or the page's, and no header of CORS. */
function carriesHeaders(answer: Asked): void {
  for (const [name, value] of Object.entries(FIXED_HEADERS)) {
    if (name === 'cache-control') continue;
    if (name === 'content-security-policy') expect([value, PAGE_POLICY]).toContain(answer.headers[name]);
    else expect(answer.headers[name], name).toBe(value);
  }
  expect(Object.keys(answer.headers).filter((name) => name.startsWith('access-control-'))).toEqual([]);
}

interface Running {
  base: string;
  /** The redirect's listener, or '' when it was not started. */
  redirect: string;
  log: string[];
  timer: ReturnType<typeof fakeTimer>;
  deadlines: ReturnType<typeof fakeDeadlines>;
  close(): Promise<void>;
  send(method: string, path: string, headers?: Record<string, string>, body?: string | Buffer): Promise<Asked>;
}

const stops: (() => Promise<void>)[] = [];

afterEach(async () => {
  await Promise.all(stops.splice(0).map((stop) => stop()));
});

/** This server in front of the node at `target`, on loopback, with a fake timer and fake deadlines. */
async function start(target: string, change: Partial<Config> = {}): Promise<Running> {
  const log: string[] = [];
  const timer = fakeTimer();
  const deadlines = fakeDeadlines();
  const config: Config = { origin, host: '127.0.0.1', port: 0, https: { kind: 'loopback' }, node: new URL(target).origin, nodeTlsOff: false, ...change };
  const running = await serve({ ...config, screens }, { send: fetch, deadline: deadlines.deadline, timer, now: () => new Date('2026-01-01T00:00:00Z'), log: (line) => log.push(line) });
  const base = `http://127.0.0.1:${running.port}`;
  const redirect = running.redirectPort === undefined ? '' : `http://127.0.0.1:${running.redirectPort}`;
  let closed = false;
  const close = async () => {
    if (closed) return;
    closed = true;
    const stopping = running.close();
    timer.run(10_000);
    await stopping;
  };
  stops.push(close);
  return {
    base,
    redirect,
    log,
    timer,
    deadlines,
    close,
    send: async (method, path, headers = {}, body) => {
      const answer = await ask(base, method, path, headers, body);
      carriesHeaders(answer);
      return answer;
    },
  };
}

async function node(): Promise<FakeNode> {
  const made = await fakeNode();
  stops.push(made.close);
  return made;
}

gateContract(
  "the UI's server outside development",
  async (target) => {
    const running = await start(target);
    return { base: running.base, cookie: '__Host-rail8-session', origin, close: running.close };
  },
  carriesHeaders,
);

const page = { 'sec-fetch-site': 'same-origin', origin };
const holding = { ...page, cookie: `__Host-rail8-session=${NODE_SESSION}`, 'rail8-session': '0123456789abcdef' };
const code = (answer: Asked) => (JSON.parse(answer.body) as { code: string }).code;
const METHODS = ['GET', 'HEAD', 'POST', 'PUT', 'DELETE', 'PATCH', 'OPTIONS'];

describe('what it serves', () => {
  it('answers /live to GET and HEAD, calling nothing', async () => {
    const target = await node();
    const ui = await start(target.origin);
    for (const method of METHODS) {
      const answer = await ui.send(method, '/live');
      if (method === 'GET') expect([answer.status, answer.body]).toEqual([200, '{"status":"UP"}']);
      else if (method === 'HEAD') expect([answer.status, answer.body]).toEqual([200, '']);
      else expect([method, answer.status, code(answer)]).toEqual([method, 405, 'method-not-allowed']);
    }
    expect([(await ui.send('GET', '/live/x')).status, (await ui.send('GET', '/live?x=1')).status]).toEqual([404, 200]);
    expect(target.seen).toEqual([]);
  });

  it("answers every method and path of a working folder's half with the one 404, reading nothing and calling nothing", async () => {
    const target = await node();
    const ui = await start(target.origin);
    const paths = ['/git', '/git/packages', '/git/packages/demo/deploy', '/files', '/files/endpoints', '/files/flows/x.yaml?v=1', '/api', '/api/mappings', '/api/mappings/m-1/test'];
    for (const path of paths) {
      for (const method of METHODS) {
        const answer = await ui.send(method, path, { ...holding, 'content-type': 'application/json' }, method === 'GET' || method === 'HEAD' ? undefined : '{"a":1}');
        expect([method, path, answer.status]).toEqual([method, path, 404]);
        if (method === 'HEAD') continue;
        const body = JSON.parse(answer.body) as Record<string, unknown>;
        if (path.startsWith('/api')) {
          expect(answer.headers['content-type']).toBe('application/problem+json');
          expect(body).toEqual({ type: 'urn:rail8:ui:problem:no-working-folder', title: 'Not Found', status: 404, detail: 'this server has no working folder', code: 'no-working-folder', values: {} });
        } else expect(body).toEqual({ error: 'this server has no working folder', code: 'no-working-folder', values: {} });
        if (method !== 'GET') expect(answer.headers.connection).toBe('close');
      }
    }
    expect(target.seen).toEqual([]);
  });

  it('serves the session routes, and nothing else under /session', async () => {
    const target = await node();
    const ui = await start(target.origin);
    expect((await ui.send('GET', '/session', holding)).status).toBe(200);
    for (const path of ['/session/x', '/session/end/x', '/sessions']) {
      const answer = await ui.send('POST', path, holding);
      expect([path, answer.status]).toEqual([path, path === '/sessions' ? 405 : 404]);
    }
    expect(target.seen.map((seen) => seen.url)).toEqual(['/admin/me']);
  });

  it('sends the fixed headers as written, and a page policy that runs scripts and sends requests to its own origin alone', () => {
    expect(FIXED_HEADERS).toEqual({
      'x-content-type-options': 'nosniff',
      'referrer-policy': 'no-referrer',
      'cross-origin-resource-policy': 'same-origin',
      'content-security-policy': "default-src 'none'; frame-ancestors 'none'; sandbox",
      'cache-control': 'no-store',
    });
    const directives = new Map(PAGE_POLICY.split(';').map((part) => part.trim().split(/\s+/)).map(([name, ...sources]) => [name!, sources]));
    expect(Object.fromEntries(['default-src', 'script-src', 'connect-src', 'frame-ancestors', 'base-uri', 'form-action'].map((name) => [name, directives.get(name)]))).toEqual({
      'default-src': ["'none'"],
      'script-src': ["'self'"],
      'connect-src': ["'self'"],
      'frame-ancestors': ["'none'"],
      'base-uri': ["'none'"],
      'form-action': ["'none'"],
    });
    const allowed = ["'self'", 'data:', 'blob:', "'unsafe-inline'"];
    expect([...directives.values()].flat().filter((source) => !allowed.includes(source) && source !== "'none'")).toEqual([]);
  });

  it("serves a screen's file by its exact path, the page alone with its policy, and never the page for an unknown path", async () => {
    const target = await node();
    const ui = await start(target.origin);
    const root = await ui.send('GET', '/');
    expect([root.status, root.body, root.headers['content-type']]).toEqual([200, '<!doctype html><title>Rail8</title>', 'text/html; charset=utf-8']);
    expect(root.headers['content-security-policy']).toBe(PAGE_POLICY);
    expect(root.headers['cross-origin-opener-policy']).toBe('same-origin');
    expect(root.headers['cache-control']).toBe('no-cache');
    expect((await ui.send('GET', '/index.html')).headers['content-security-policy']).toBe(PAGE_POLICY);
    const script = await ui.send('GET', '/assets/index-abc.js');
    expect([script.status, script.headers['cache-control'], script.headers['content-security-policy']]).toEqual([200, 'public, max-age=31536000, immutable', FIXED_HEADERS['content-security-policy']]);
    expect(script.headers['cross-origin-opener-policy']).toBeUndefined();
    const svg = await ui.send('GET', '/rail8.svg');
    expect([svg.headers['content-type'], svg.headers['content-security-policy'], svg.headers['cache-control']]).toEqual(['image/svg+xml', FIXED_HEADERS['content-security-policy'], 'no-cache']);
    const head = await ui.send('HEAD', '/rail8.svg');
    expect([head.status, head.body, head.headers['content-length']]).toEqual([200, '', String(screens.get('/rail8.svg')?.bytes.length)]);
    for (const path of ['/users', '/assets/', '/assets/other.js', '/index.htm', '/Rail8.svg', '/rail8.svg/x']) {
      const answer = await ui.send('GET', path);
      expect([path, answer.status, code(answer)]).toEqual([path, 404, 'no-route']);
    }
    for (const method of ['POST', 'PUT', 'DELETE', 'OPTIONS']) expect((await ui.send(method, '/')).status).toBe(405);
    expect(target.seen).toEqual([]);
  });

  it('answers 304 to an If-None-Match that names the ETag', async () => {
    const target = await node();
    const ui = await start(target.origin);
    const etag = screens.get('/assets/index-abc.js')!.etag;
    expect((await ui.send('GET', '/assets/index-abc.js')).headers.etag).toBe(etag);
    expect((await ui.send('GET', '/assets/index-abc.js', { 'if-none-match': `"other", ${etag}` })).status).toBe(304);
    expect((await ui.send('GET', '/assets/index-abc.js', { 'if-none-match': '"other"' })).status).toBe(200);
  });

  it('sends a text file in the coding the request names best, with Content-Encoding, Vary and its own ETag', async () => {
    const target = await node();
    const ui = await start(target.origin);
    const file = screens.get('/assets/large-abc.js')!;
    const [br, gzip] = file.encoded;
    const asking = (accept: string) => ui.send('GET', '/assets/large-abc.js', { 'accept-encoding': accept });
    for (const accept of ['gzip, deflate, br, zstd', 'br', 'br;q=1.0, gzip;q=0.5', '*']) {
      const answer = await asking(accept);
      expect([accept, answer.status, answer.headers['content-encoding'], answer.headers.vary, answer.headers.etag]).toEqual([accept, 200, 'br', 'Accept-Encoding', br!.etag]);
      expect([answer.headers['content-length'], answer.headers['content-type'], answer.headers['cache-control']]).toEqual([String(br!.bytes.length), file.type, 'public, max-age=31536000, immutable']);
      expect(brotliDecompressSync(answer.bytes).toString()).toBe(LARGE_SCRIPT);
    }
    for (const accept of ['gzip', 'br;q=0.5, gzip', 'gzip, br;q=0', '*, br;q=0']) {
      const answer = await asking(accept);
      expect([accept, answer.headers['content-encoding'], answer.headers.vary, answer.headers.etag]).toEqual([accept, 'gzip', 'Accept-Encoding', gzip!.etag]);
      expect(gunzipSync(answer.bytes).toString()).toBe(LARGE_SCRIPT);
    }
    const head = await ui.send('HEAD', '/assets/large-abc.js', { 'accept-encoding': 'br' });
    expect([head.status, head.body, head.headers['content-encoding'], head.headers['content-length'], head.headers.etag]).toEqual([200, '', 'br', String(br!.bytes.length), br!.etag]);
    expect(target.seen).toEqual([]);
  });

  it('sends the plain bytes to a request that names no coding the file is held in, and a file held in none without Vary', async () => {
    const target = await node();
    const ui = await start(target.origin);
    const file = screens.get('/assets/large-abc.js')!;
    for (const accept of [undefined, '', 'identity', 'deflate, zstd', 'br;q=0, gzip;q=0', '*;q=0', 'br;q=x, gzip;q=2']) {
      const answer = await ui.send('GET', '/assets/large-abc.js', accept === undefined ? {} : { 'accept-encoding': accept });
      expect([accept, answer.status, answer.headers['content-encoding'], answer.headers.vary, answer.headers.etag]).toEqual([accept, 200, undefined, 'Accept-Encoding', file.etag]);
      expect([answer.body, answer.headers['content-length']]).toEqual([LARGE_SCRIPT, String(file.bytes.length)]);
    }
    const svg = await ui.send('GET', '/rail8.svg', { 'accept-encoding': 'br, gzip' });
    expect([svg.status, svg.headers['content-encoding'], svg.headers.vary, svg.body]).toEqual([200, undefined, undefined, screens.get('/rail8.svg')!.bytes.toString()]);
  });

  it('answers 304 to an If-None-Match that names the ETag of the form the request would get, and 200 for another form', async () => {
    const target = await node();
    const ui = await start(target.origin);
    const file = screens.get('/assets/large-abc.js')!;
    const [br, gzip] = file.encoded;
    const asking = (accept: string | undefined, tag: string) => ui.send('GET', '/assets/large-abc.js', { 'if-none-match': tag, ...(accept === undefined ? {} : { 'accept-encoding': accept }) });
    for (const [accept, tag] of [['br, gzip', br!.etag], ['gzip', `W/${gzip!.etag}`], [undefined, file.etag]] as const) {
      const answer = await asking(accept, tag);
      expect([accept, answer.status, answer.headers.etag, answer.headers.vary, answer.headers['content-encoding'], answer.body]).toEqual([accept, 304, tag.replace('W/', ''), 'Accept-Encoding', undefined, '']);
    }
    for (const [accept, tag, coding] of [['br, gzip', file.etag, 'br'], ['gzip', br!.etag, 'gzip'], [undefined, br!.etag, undefined]] as const) {
      const answer = await asking(accept, tag);
      expect([accept, answer.status, answer.headers['content-encoding']]).toEqual([accept, 200, coding]);
    }
  });

  it('never compresses an answer of the node, of the session routes or of its own', async () => {
    const large = { items: Array.from({ length: 100 }, (_, n) => ({ name: `user-${n}`, kind: 'person' })) };
    const target = await node();
    target.script = (seen) => (seen.url === '/admin/users' ? { status: 200, headers: { 'content-type': 'application/json' }, body: JSON.stringify(large) } : playNode(seen));
    const ui = await start(target.origin);
    const accept = { 'accept-encoding': 'br, gzip, deflate, zstd, *' };
    const users = await ui.send('GET', '/admin/users', { ...holding, ...accept });
    expect([users.status, users.headers['content-encoding'], users.headers.vary, users.body]).toEqual([200, undefined, undefined, JSON.stringify(large)]);
    expect(target.seen.at(-1)?.headers['accept-encoding']).toBe('identity');
    for (const answer of [await ui.send('GET', '/session', { ...holding, ...accept }), await ui.send('GET', '/live', accept), await ui.send('GET', '/users', accept), await ui.send('GET', '/api/x', accept)]) {
      expect([answer.headers['content-encoding'], answer.headers.vary]).toEqual([undefined, undefined]);
      expect(() => JSON.parse(answer.body) as unknown).not.toThrow();
    }
  });

  it('refuses a target that is not the URL parser\'s own writing of itself, and sends nothing', async () => {
    const elsewhere = await node();
    const target = await node();
    const ui = await start(target.origin);
    const host = new URL(elsewhere.origin).host;
    const targets = ['/admin/../live', '/admin/%2e%2e/x', '/admin/%2E%2E/x', '/./live', '/admin/./me', '//admin/me', `//${host}/admin/me`, '/admin//me', '/admin\\me',
      '/admin/me?x\\y', '/live?', '/x#y', '/admin/m e', `http://${host}/admin/me`, '*'];
    for (const path of targets) {
      const answer = await rawAsk(ui.base, `GET ${path} HTTP/1.1\r\nhost: ui.example\r\ncookie: __Host-rail8-session=${NODE_SESSION}\r\nsec-fetch-site: same-origin\r\nconnection: close\r\n\r\n`);
      expect([path, answer.split('\r\n')[0]]).toEqual([path, 'HTTP/1.1 400 Bad Request']);
      expect([path, /"code":"([a-z-]+)"/.exec(answer)?.[1]]).toEqual([path, path === '/admin/m e' ? 'bad-request' : 'bad-path']);
    }
    expect(target.seen).toEqual([]);
    expect(elsewhere.seen).toEqual([]);
  });

  it('calls only the node, whatever Host or X-Forwarded-Host a request names', async () => {
    const elsewhere = await node();
    const target = await node();
    const ui = await start(target.origin);
    const host = new URL(elsewhere.origin).host;
    expect((await ui.send('GET', '/admin/me', { ...holding, host, 'x-forwarded-host': host, forwarded: `host=${host}` })).status).toBe(200);
    expect(target.seen).toHaveLength(1);
    expect(elsewhere.seen).toEqual([]);
  });

  it('refuses another site on every route that reaches the node, and the node is sent nothing', async () => {
    const target = await node();
    const ui = await start(target.origin);
    const routes: [string, string][] = [['GET', '/session'], ['POST', '/session'], ['POST', '/session/end'], ['GET', '/admin/me'], ['POST', '/admin/users'], ['POST', '/admin/config/import']];
    for (const site of ['cross-site', 'same-site', 'none', undefined]) {
      for (const [method, path] of routes) {
        const headers: Record<string, string> = { cookie: `__Host-rail8-session=${NODE_SESSION}`, 'rail8-session': '0123456789abcdef', 'content-type': 'application/json' };
        if (site !== undefined) headers['sec-fetch-site'] = site;
        const answer = await ui.send(method, path, headers, method === 'POST' ? '{}' : undefined);
        expect([site, method, path, answer.status, code(answer)]).toEqual([site, method, path, 403, 'foreign-origin']);
      }
    }
    expect(target.seen).toEqual([]);
  });

  it('sends the Strict-Transport-Security it is given on every answer, and none without one', async () => {
    const target = await node();
    const paths = ['/', '/live', '/git/packages', '/admin/me', '/nothing'];
    for (const hsts of ['max-age=31536000', 'max-age=0']) {
      const ui = await start(target.origin, { hsts });
      for (const path of paths) {
        for (const method of ['GET', 'HEAD', 'POST', 'OPTIONS']) expect([hsts, method, path, (await ui.send(method, path)).headers['strict-transport-security']]).toEqual([hsts, method, path, hsts]);
      }
    }
    const none = await start(target.origin);
    for (const path of paths) expect([path, (await none.send('GET', path)).headers['strict-transport-security']]).toEqual([path, undefined]);
  });
});

/** Sends `raw` on a socket to `base` and gives everything that comes back until the server closes. */
function rawAsk(base: string, raw: string): Promise<string> {
  return new Promise((done, fail) => {
    const url = new URL(base);
    const socket = connect(Number(url.port), url.hostname, () => socket.end(raw));
    const chunks: Buffer[] = [];
    socket.on('data', (chunk: Buffer) => chunks.push(chunk));
    socket.on('end', () => done(Buffer.concat(chunks).toString('utf8')));
    socket.on('error', fail);
  });
}

describe("Node's parser", () => {
  it('answers a malformed request 400 and a head over 16 KiB 431, each with the fixed headers', async () => {
    const target = await node();
    const ui = await start(target.origin, { hsts: 'max-age=31536000' });
    const malformed = await rawAsk(ui.base, 'NOT HTTP AT ALL\r\n\r\n');
    expect(malformed.split('\r\n')[0]).toBe('HTTP/1.1 400 Bad Request');
    expect(malformed).toContain('{"error":"the request is not well-formed HTTP","code":"bad-request","values":{}}');
    const large = await rawAsk(ui.base, `GET /live HTTP/1.1\r\nhost: ui.example\r\nx-large: ${'x'.repeat(17 * 1024)}\r\n\r\n`);
    expect(large.split('\r\n')[0]).toBe('HTTP/1.1 431 Request Header Fields Too Large');
    expect(large).toContain('"code":"headers-too-large"');
    for (const answer of [malformed, large]) {
      for (const [name, value] of Object.entries(FIXED_HEADERS)) expect(answer).toContain(`${name}: ${value}\r\n`);
      expect(answer).toContain('strict-transport-security: max-age=31536000\r\n');
      expect(answer).toContain('connection: close\r\n');
    }
    expect(ui.log.filter((line) => line.includes('"event":"refused"')).map((line) => (JSON.parse(line) as { code: string }).code)).toEqual(['headers-too-large']);
    expect(target.seen).toEqual([]);
  });

  it('answers a malformed request with the Strict-Transport-Security it is given, and none without one', async () => {
    const target = await node();
    const retiring = await rawAsk((await start(target.origin, { hsts: 'max-age=0' })).base, 'NOT HTTP AT ALL\r\n\r\n');
    expect(retiring.split('\r\n')[0]).toBe('HTTP/1.1 400 Bad Request');
    expect(retiring.match(/^strict-transport-security: [^\r\n]*/gim)).toEqual(['strict-transport-security: max-age=0']);
    const none = await rawAsk((await start(target.origin)).base, 'NOT HTTP AT ALL\r\n\r\n');
    expect(none.split('\r\n')[0]).toBe('HTTP/1.1 400 Bad Request');
    expect(none).not.toContain('strict-transport-security');
  });
});

describe('the calls to the node', () => {
  it('answers 504 node-timeout once the call to the node passed its deadline, saying the node may still do it', async () => {
    const target = await node();
    const held = latch();
    target.script = () => held.promise.then(() => ({ status: 200 }));
    const ui = await start(target.origin);
    const answer = ui.send('POST', '/admin/packages/demo/deploy', holding);
    await until(() => target.seen.length === 1);
    ui.deadlines.end(PROXY_CALL_MS);
    const timedOut = await answer;
    expect([timedOut.status, JSON.parse(timedOut.body)]).toEqual([504, { error: `the node's admin API did not answer within 660 s; it may still do what it was asked`, code: 'node-timeout', values: { seconds: 660 } }]);
    held.open();
  });

  it('cuts an answer of the node that has begun when the deadline passes', async () => {
    const target = await node();
    const held = latch();
    target.script = () => ({ status: 200, headers: { 'content-type': 'application/json' }, body: '{"begun":', after: held.promise });
    const ui = await start(target.origin);
    const answer = ask(ui.base, 'GET', '/admin/messages', holding);
    await until(() => target.seen.length === 1);
    await new Promise((done) => setImmediate(done));
    ui.deadlines.end(PROXY_CALL_MS);
    await expect(answer).rejects.toThrow();
    held.open();
  });

  it('names neither the node nor the failure in a 502, and logs its host, code and name', async () => {
    const target = await node();
    const gone = target.origin;
    await target.close();
    const ui = await start(gone);
    for (const [method, path] of [['GET', '/admin/messages'], ['GET', '/session'], ['POST', '/session']] as const) {
      const answer = await ui.send(method, path, { ...holding, 'content-type': 'application/json' }, method === 'POST' ? '{"name":"anna","password":"pw"}' : undefined);
      expect([path, answer.status, code(answer)]).toEqual([path, 502, 'node-unavailable']);
      expect(answer.body).not.toContain(new URL(gone).host);
      expect(answer.body).not.toContain('127.0.0.1');
      expect(answer.body).not.toMatch(/ECONNREFUSED|fetch failed/);
    }
    const failures = ui.log.filter((line) => line.includes('"event":"node-failed"')).map((line) => JSON.parse(line) as Record<string, unknown>);
    expect(failures).toHaveLength(3);
    for (const failure of failures) expect(failure).toEqual({ level: 'WARNING', event: 'node-failed', node: new URL(gone).host, code: 'ECONNREFUSED', name: 'Error' });
    expect(ui.log.filter((line) => line.includes('"event":"refused"')).map((line) => JSON.parse(line) as Record<string, unknown>)).toEqual([
      { level: 'WARNING', event: 'refused', code: 'node-unavailable', status: 502, method: 'GET', segment: 'admin', count: 1 },
    ]);
  });
});

/** Waits, turn by turn, until `ready` holds; it never sleeps. */
async function until(ready: () => boolean): Promise<void> {
  for (let turn = 0; !ready(); turn++) {
    if (turn > 10_000) throw new Error('never ready');
    await new Promise((done) => setImmediate(done));
  }
}

describe('the places', () => {
  /** A node that holds every call until `open`, and records the order calls arrive in. */
  async function heldNode() {
    const target = await node();
    const held = latch();
    target.script = async (seen) => {
      if (seen.url !== '/admin/me' || seen.headers.authorization !== undefined) await held.promise;
      return { status: seen.url === '/admin/sessions' ? 401 : 200, headers: { 'content-type': 'application/json' }, body: seen.url === '/admin/sessions' ? '{"error":"no","code":"login-refused"}' : '{}' };
    };
    return { target, open: held.open };
  }

  const login = { ...page, 'content-type': 'application/json' };
  const loginBody = '{"name":"anna","password":"pw"}';

  it('gives logins and other calls pools of their own: a full pool of logins leaves every place of the other', async () => {
    const { target, open } = await heldNode();
    const ui = await start(target.origin);
    const logins = Array.from({ length: LOGIN_PLACES }, () => ui.send('POST', '/session', login, loginBody));
    await until(() => target.seen.length === LOGIN_PLACES);
    const waiting = ui.send('POST', '/session', login, loginBody);
    const calls = Array.from({ length: CALL_PLACES }, (_, n) => ui.send('GET', `/admin/messages/${n}`, holding));
    await until(() => target.seen.length === LOGIN_PLACES + CALL_PLACES);
    ui.timer.run(PLACE_WAIT_MS);
    const busy = await waiting;
    expect([busy.status, code(busy), busy.headers['retry-after']]).toEqual([503, 'busy', '1']);
    open();
    expect((await Promise.all(calls)).map((answer) => answer.status)).toEqual(Array(CALL_PLACES).fill(200));
    expect((await Promise.all(logins)).map((answer) => answer.status)).toEqual(Array(LOGIN_PLACES).fill(401));
    expect(target.seen).toHaveLength(LOGIN_PLACES + CALL_PLACES);
  });

  it('serves calls that wait in the order they arrived, and a call whose connection closed is never sent', async () => {
    const target = await node();
    const gates: (() => void)[] = [];
    target.script = (seen) => new Promise((done) => gates.push(() => done({ status: 200, headers: { 'content-type': 'application/json' }, body: JSON.stringify({ path: seen.url }) })));
    const ui = await start(target.origin);
    const first = Array.from({ length: CALL_PLACES }, (_, n) => ui.send('GET', `/admin/first/${n}`, holding));
    await until(() => target.seen.length === CALL_PLACES);
    const second = ui.send('GET', '/admin/second', holding);
    await until(() => ui.timer.waiting() === 1);
    const left = new AbortController();
    const leaving = fetch(`${ui.base}/admin/left`, { headers: holding, signal: left.signal }).catch(() => 'left');
    await until(() => ui.timer.waiting() === 2);
    const third = ui.send('GET', '/admin/third', holding);
    await until(() => ui.timer.waiting() === 3);
    left.abort();
    await leaving;
    await until(() => ui.timer.waiting() === 2);
    gates.shift()!();
    await until(() => target.seen.length === CALL_PLACES + 1);
    gates.shift()!();
    await until(() => target.seen.length === CALL_PLACES + 2);
    expect(target.seen.slice(CALL_PLACES).map((seen) => seen.url)).toEqual(['/admin/second', '/admin/third']);
    while (gates.length > 0) gates.shift()!();
    await Promise.all([...first, second, third]);
    expect(target.seen.map((seen) => seen.url)).not.toContain('/admin/left');
  });

  it('reads a large body only after the node confirmed the session, holding its length of the budget', async () => {
    const target = await node();
    const confirmed = latch();
    target.script = async (seen) => {
      if (seen.url === '/admin/me') await confirmed.promise;
      return { status: 200, headers: { 'content-type': 'application/json' }, body: '{}' };
    };
    const ui = await start(target.origin);
    const body = Buffer.alloc(PROXY_BODY_MAX_BYTES_PLUS, 0x20);
    const answer = ui.send('POST', '/admin/config/import', { ...holding, 'content-type': 'application/json' }, body);
    await until(() => target.seen.length === 1);
    expect(target.seen.map((seen) => [seen.method, seen.url, seen.headers.authorization])).toEqual([['GET', '/admin/me', `Bearer ${NODE_SESSION}`]]);
    confirmed.open();
    expect((await answer).status).toBe(200);
    expect(target.seen.map((seen) => [seen.url, seen.body.length])).toEqual([['/admin/me', 0], ['/admin/config/import', PROXY_BODY_MAX_BYTES_PLUS]]);
  });

  it("answers the confirmation's refusal as the gate does, and sends the body nowhere", async () => {
    const target = await node();
    target.script = () => ({ status: 401, headers: { 'content-type': 'application/json' }, body: '{"error":"x","code":"session-ended"}' });
    const ui = await start(target.origin);
    const answer = await ui.send('POST', '/admin/config/import', { ...holding, 'content-type': 'application/json' }, Buffer.alloc(PROXY_BODY_MAX_BYTES_PLUS, 0x20));
    expect([answer.status, code(answer), answer.headers.connection]).toEqual([401, 'session-ended', 'close']);
    expect(answer.headers['set-cookie']?.[0]).toMatch(/^__Host-rail8-session=; .*Max-Age=0$/);
    expect(target.seen.map((seen) => seen.url)).toEqual(['/admin/me']);
  });

  it('refuses a Content-Length over the route\'s most before a byte is read, and a large body past the budget with 503', async () => {
    const target = await node();
    const confirmed = latch();
    target.script = async (seen) => {
      if (seen.url === '/admin/me') await confirmed.promise;
      return { status: 200, headers: { 'content-type': 'application/json' }, body: '{}' };
    };
    const ui = await start(target.origin);
    const over = await rawAsk(ui.base, `POST /admin/config/import HTTP/1.1\r\nhost: ui.example\r\ncookie: __Host-rail8-session=${NODE_SESSION}\r\nrail8-session: 0123456789abcdef\r\nsec-fetch-site: same-origin\r\ncontent-type: application/json\r\ncontent-length: ${IMPORT_BODY_MAX_BYTES + 1}\r\n\r\n`);
    expect(over.split('\r\n')[0]).toBe('HTTP/1.1 413 Payload Too Large');
    expect(over).toContain(`"code":"too-large","values":{"max":${IMPORT_BODY_MAX_BYTES}}`);
    // the budget is held by the declared length, else by the route's most: four imports without a length fill it
    const held = Array.from({ length: LARGE_BODIES_MAX_BYTES / IMPORT_BODY_MAX_BYTES }, () => ui.send('POST', '/admin/config/import', { ...holding, 'content-type': 'application/json', 'transfer-encoding': 'chunked' }, '{}'));
    await until(() => target.seen.length === held.length);
    const past = await ui.send('POST', '/admin/config/import', { ...holding, 'content-type': 'application/json', 'content-length': String(PROXY_BODY_MAX_BYTES_PLUS) }, Buffer.alloc(PROXY_BODY_MAX_BYTES_PLUS, 0x20));
    expect([past.status, code(past), past.headers['retry-after'], past.headers.connection]).toEqual([503, 'busy', '1', 'close']);
    const small = await ui.send('POST', '/admin/config/import', { ...holding, 'content-type': 'application/json' }, '{"files":[]}');
    expect(small.status).toBe(200);
    confirmed.open();
    expect((await Promise.all(held)).map((answer) => answer.status)).toEqual(Array(held.length).fill(200));
  });

  it('gives the session routes 10 s: then 502', async () => {
    const target = await node();
    const held = latch();
    target.script = () => held.promise.then(() => ({ status: 200 }));
    const ui = await start(target.origin);
    const answer = ui.send('GET', '/session', holding);
    await until(() => target.seen.length === 1);
    ui.deadlines.end(SESSION_CALL_MS);
    expect([(await answer).status]).toEqual([502]);
    held.open();
  });
});

const PROXY_BODY_MAX_BYTES_PLUS = 64 * 1024 + 1;

describe('the redirect from plain HTTP', () => {
  it('answers GET and HEAD with 308 to the same path and query on the origin, every other method 405, each with the fixed headers', async () => {
    const target = await node();
    for (const hsts of [undefined, 'max-age=31536000', 'max-age=0']) {
      const ui = await start(target.origin, { redirectPort: 0, ...(hsts === undefined ? {} : { hsts }) });
      for (const path of ['/', '/live', '/admin/me', '/session', '/git/packages', '/assets/index-abc.js?v=1', '/nothing?a=1&b=%20']) {
        for (const method of METHODS) {
          const answer = await ask(ui.redirect, method, path);
          carriesHeaders(answer);
          expect([hsts, path, method, answer.headers['cache-control'], answer.headers.connection, answer.headers['strict-transport-security']]).toEqual([hsts, path, method, 'no-store', 'close', undefined]);
          if (method === 'GET' || method === 'HEAD') {
            expect([path, method, answer.status, answer.headers.location, answer.body]).toEqual([path, method, 308, `${origin}${path}`, '']);
          } else {
            expect([path, method, answer.status, code(answer), answer.headers.allow, answer.headers.location]).toEqual([path, method, 405, 'method-not-allowed', 'GET, HEAD', undefined]);
          }
        }
      }
    }
    expect(target.seen).toEqual([]);
  });

  it("refuses a target that is not the URL parser's own writing of itself, and never redirects off the origin", async () => {
    const target = await node();
    const ui = await start(target.origin, { redirectPort: 0 });
    const targets = ['//elsewhere.example/x', '/\\elsewhere.example/x', '/admin/../live', '/./x', '/a//b', '/x?y\\z', '/live?', 'http://elsewhere.example/x', '*',
      '/admin/a%2Fb', '/admin/a%5Cb', '/admin/a%25b', '/admin/a%00b', '/admin/me/', '/admin/a;b'];
    for (const path of targets) {
      const answer = await rawAsk(ui.redirect, `GET ${path} HTTP/1.1\r\nhost: ui.example\r\n\r\n`);
      expect([path, answer.split('\r\n')[0], /"code":"([a-z-]+)"/.exec(answer)?.[1], /^location:/im.test(answer)]).toEqual([path, 'HTTP/1.1 400 Bad Request', 'bad-path', false]);
    }
    expect(target.seen).toEqual([]);
  });

  it('redirects to the origin of its configuration whatever Host, forwarded header or cookie a request names, and calls nothing', async () => {
    const target = await node();
    const ui = await start(target.origin, { redirectPort: 0 });
    const answer = await ask(ui.redirect, 'GET', '/admin/me', {
      host: 'elsewhere.example', 'x-forwarded-host': 'elsewhere.example', 'x-forwarded-proto': 'http', forwarded: 'host=elsewhere.example',
      cookie: `__Host-rail8-session=${NODE_SESSION}`, authorization: `Bearer ${NODE_SESSION}`, 'sec-fetch-site': 'same-origin', origin,
    });
    expect([answer.status, answer.headers.location, answer.headers['set-cookie']]).toEqual([308, `${origin}/admin/me`, undefined]);
    expect(target.seen).toEqual([]);
  });

  it('reads the method and the target of a request and nothing else', () => {
    const read: string[] = [];
    const req = new Proxy({ method: 'GET', url: '/admin/me?x=1', headers: new Proxy({}, { get: (_, name) => { throw new Error(`read the header ${String(name)}`); } }) }, {
      get(given, name: string) {
        read.push(name);
        return (given as Record<string, unknown>)[name];
      },
    });
    const sent: { status?: number; headers: Record<string, string>; ended: boolean } = { headers: {}, ended: false };
    const res = {
      setHeader: (name: string, value: string) => void (sent.headers[name] = value),
      writeHead(status: number, headers: Record<string, string> = {}) {
        sent.status = status;
        Object.assign(sent.headers, headers);
        return res;
      },
      end: () => void (sent.ended = true),
    };
    redirected(origin)(req as never, res as never);
    expect([...new Set(read)].sort()).toEqual(['method', 'url']);
    expect([sent.status, sent.headers.location, sent.headers.connection, sent.ended]).toEqual([308, `${origin}/admin/me?x=1`, 'close', true]);
  });

  it("answers a head over 16 KiB 431 on its own listener, with the fixed headers and without Strict-Transport-Security, and counts it", async () => {
    const target = await node();
    for (const hsts of ['max-age=31536000', 'max-age=0']) {
      const ui = await start(target.origin, { redirectPort: 0, hsts });
      const large = await rawAsk(ui.redirect, `GET / HTTP/1.1\r\nhost: ui.example\r\nx-large: ${'x'.repeat(17 * 1024)}\r\n\r\n`);
      expect(large.split('\r\n')[0]).toBe('HTTP/1.1 431 Request Header Fields Too Large');
      for (const [name, value] of Object.entries(FIXED_HEADERS)) expect(large).toContain(`${name}: ${value}\r\n`);
      expect([hsts, large.includes('strict-transport-security')]).toEqual([hsts, false]);
      expect(ui.log.filter((line) => line.includes('"event":"refused"')).map((line) => (JSON.parse(line) as { code: string }).code)).toEqual(['headers-too-large']);
    }
    expect(target.seen).toEqual([]);
  });

  it('names its listener in the start, stops with the server, and is not started without its port', async () => {
    const target = await node();
    const ui = await start(target.origin, { redirectPort: 0 });
    const port = Number(new URL(ui.redirect).port);
    expect(JSON.parse(ui.log[0]!)).toMatchObject({ event: 'started', redirect: `127.0.0.1:${port}` });
    await ui.close();
    await expect(ask(ui.redirect, 'GET', '/')).rejects.toThrow();
    const without = await start(target.origin);
    expect(without.redirect).toBe('');
    expect(JSON.parse(without.log[0]!)).not.toHaveProperty('redirect');
  });
});

describe('the stop', () => {
  it('closes idle connections at once, gives a request in flight until the timer, then closes it', async () => {
    const target = await node();
    const held = latch();
    target.script = () => held.promise.then(() => ({ status: 200 }));
    const log: string[] = [];
    const timer = fakeTimer();
    const running = await serve(
      { origin, host: '127.0.0.1', port: 0, https: { kind: 'loopback' }, node: target.origin, nodeTlsOff: false, screens },
      { send: fetch, deadline: () => new AbortController().signal, timer, now: () => new Date(), log: (line) => log.push(line) },
    );
    const base = `http://127.0.0.1:${running.port}`;
    const inFlight = ask(base, 'GET', '/admin/me', holding).catch(() => 'cut');
    await until(() => target.seen.length === 1);
    let stopped = false;
    const stopping = running.close().then(() => (stopped = true));
    await until(() => timer.waiting() === 1);
    await expect(ask(base, 'GET', '/live')).rejects.toThrow();
    expect(stopped).toBe(false);
    timer.run(10_000);
    await stopping;
    expect(await inFlight).toBe('cut');
    held.open();
  });
});
