import { execFileSync } from 'node:child_process';
import { mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createServer, request, type IncomingHttpHeaders, type Server } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { connect, type AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { join, relative } from 'node:path';
import tls from 'node:tls';
import { fileURLToPath } from 'node:url';
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { adminProxy, CA_MAX_BYTES, forward, IMPORT_BODY_MAX_BYTES, nodeOf, PROXY_BODY_MAX_BYTES, trustAdminCa } from './adminProxy';
import { uiSession, type Mode } from './session';

const origins = ['http://localhost:5173'];

describe('nodeOf', () => {
  it('is the node at 127.0.0.1:8081 when nothing is set', () => {
    expect(nodeOf({})).toEqual({ target: 'http://127.0.0.1:8081' });
  });

  it('follows RAIL8_ADMIN_URL, and gives only the target: the credential is the session gate\'s', () => {
    expect(nodeOf({ RAIL8_ADMIN_URL: 'https://node:9000', RAIL8_ADMIN_TOKEN: ' t0ken ' })).toEqual({ target: 'https://node:9000' });
  });

  it.each(['http://localhost:8081', 'http://LocalHost:8081/', 'http://127.0.0.1:8081', 'http://127.31.0.9:8081', 'http://[::1]:8081',
    'https://node.example:8443', 'https://10.0.0.5:8443'])('takes %s: loopback, or HTTPS', (url) => {
    expect(nodeOf({ RAIL8_ADMIN_URL: url }).target).toBe(url);
  });

  it.each(['http://node.example:8081', 'http://0.0.0.0:8081', 'http://10.0.0.5:8081', 'http://localhost.:8081', 'http://127.0.0.1.example:8081',
    'http://[fe80::1]:8081', 'HTTP://node.example:8081'])('refuses %s, plain HTTP to another host, unless RAIL8_ADMIN_TLS=off', (url) => {
    expect(() => nodeOf({ RAIL8_ADMIN_URL: url, RAIL8_ADMIN_TOKEN: 'k3y' })).toThrow(
      new Error(`RAIL8_ADMIN_URL '${url}' is plain HTTP to a host other than loopback, so the UI server does not start and sends nothing: use https://, or RAIL8_ADMIN_TLS=off where the network to the node is protected another way`),
    );
    expect(nodeOf({ RAIL8_ADMIN_URL: url, RAIL8_ADMIN_TLS: 'off' }).target).toBe(url);
  });

  it('never names the token in a refusal', () => {
    expect(() => nodeOf({ RAIL8_ADMIN_URL: 'http://node.example', RAIL8_ADMIN_TOKEN: 'k3y-of-the-node' })).toThrow(/^(?!.*k3y-of-the-node)/);
  });

  it.each(['ftp://node.example', 'node.example:8081', 'http://', 'http://a b'])('refuses %s, which is not an http or https URL', (url) => {
    expect(() => nodeOf({ RAIL8_ADMIN_URL: url })).toThrow(`RAIL8_ADMIN_URL '${url}' is not an http or https URL`);
  });

  it('takes RAIL8_ADMIN_TLS as off or not set, empty being not set', () => {
    expect(() => nodeOf({ RAIL8_ADMIN_TLS: 'on' })).toThrow(new Error("RAIL8_ADMIN_TLS must be off or not set, was 'on'"));
    expect(() => nodeOf({ RAIL8_ADMIN_TLS: 'OFF' })).toThrow(new Error("RAIL8_ADMIN_TLS must be off or not set, was 'OFF'"));
    expect(() => nodeOf({ RAIL8_ADMIN_URL: 'http://node.example', RAIL8_ADMIN_TLS: '' })).toThrow(/is plain HTTP/);
  });

  it('is the one place of the UI server that reads RAIL8_ADMIN_URL, so every call to the node takes its refusals; the server outside development names it and takes the node from it', () => {
    const ui = fileURLToPath(new URL('..', import.meta.url));
    const reading: string[] = [];
    const walk = (dir: string) => {
      for (const entry of readdirSync(dir, { withFileTypes: true })) {
        const path = join(dir, entry.name);
        if (entry.isDirectory()) walk(path);
        else if (/\.tsx?$/.test(entry.name) && !/\.(test|spec)\.tsx?$/.test(entry.name)) {
          // the code without its comments, which may name the variable
          const code = readFileSync(path, 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|\s)\/\/.*$/gm, '$1');
          if (/\bRAIL8_ADMIN_URL\b/.test(code)) reading.push(relative(ui, path));
        }
      }
    };
    walk(join(ui, 'server'));
    walk(join(ui, 'src'));
    if (/\bRAIL8_ADMIN_URL\b/.test(readFileSync(join(ui, 'vite.config.ts'), 'utf8').replace(/\/\*[\s\S]*?\*\//g, ''))) {
      reading.push('vite.config.ts');
    }
    expect(reading.sort()).toEqual([join('server', 'adminProxy.ts'), join('server', 'serve.ts')]);
    expect(readFileSync(join(ui, 'server', 'serve.ts'), 'utf8')).toMatch(/\btarget = nodeOf\(env\)\.target;/);
  });
});

describe('trustAdminCa', () => {
  let dir: string;

  beforeAll(() => {
    dir = mkdtempSync(join(tmpdir(), 'rail8-ca-'));
  });

  afterAll(() => {
    rmSync(dir, { recursive: true, force: true });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  function refusal(ca: string): string {
    vi.spyOn(tls, 'setDefaultCACertificates').mockImplementation(() => undefined);
    try {
      trustAdminCa({ RAIL8_ADMIN_URL: 'https://localhost:8443', RAIL8_ADMIN_CA: ca });
    } catch (refused) {
      return (refused as Error).message;
    }
    return 'not refused';
  }

  it('refuses a file that does not exist, holds no certificate or is too large', () => {
    const missing = join(dir, 'missing.pem');
    const notACertificate = join(dir, 'not.pem');
    writeFileSync(notACertificate, 'not a certificate\n');
    const large = join(dir, 'large.pem');
    writeFileSync(large, Buffer.alloc(CA_MAX_BYTES + 1));
    expect(refusal(missing)).toBe(`RAIL8_ADMIN_CA names a file that does not exist: ${missing}`);
    expect(refusal(notACertificate)).toBe(`RAIL8_ADMIN_CA holds no PEM certificate: ${notACertificate}`);
    expect(refusal(large)).toBe(`RAIL8_ADMIN_CA names a file of more than 65536 bytes: ${large}`);
    expect(refusal(dir)).toBe(`RAIL8_ADMIN_CA names a file that cannot be read: ${dir}`);
  });

  it('reads nothing for plain HTTP, and installs nothing without RAIL8_ADMIN_CA', () => {
    const install = vi.spyOn(tls, 'setDefaultCACertificates').mockImplementation(() => undefined);
    trustAdminCa({ RAIL8_ADMIN_URL: 'http://localhost:8081', RAIL8_ADMIN_CA: join(dir, 'missing.pem') });
    trustAdminCa({ RAIL8_ADMIN_URL: 'https://localhost:8443', RAIL8_ADMIN_CA: '' });
    expect(install).not.toHaveBeenCalled();
  });

  it('refuses RAIL8_ADMIN_CA on a Node without tls.setDefaultCACertificates', () => {
    const ca = join(dir, 'self.crt');
    execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-keyout', join(dir, 'self.key'),
      '-out', ca, '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost', '-days', '1'], { stdio: 'ignore' });
    vi.spyOn(tls as unknown as Record<string, unknown>, 'setDefaultCACertificates', 'get').mockReturnValue(undefined);
    expect(() => trustAdminCa({ RAIL8_ADMIN_URL: 'https://localhost:8443', RAIL8_ADMIN_CA: ca })).toThrow(
      new Error(`RAIL8_ADMIN_CA needs Node 22.19 or newer to be trusted; this is Node ${process.version}`),
    );
  });
});

describe('forward', () => {
  const target = 'http://127.0.0.1:8081';
  const page = { 'sec-fetch-site': 'same-origin' };

  it('refuses a request without Sec-Fetch-Site', () => {
    expect(forward('GET', '/admin/me', {}, { origins, target })).toHaveProperty('refused');
  });

  it('refuses a request another site sent', () => {
    expect(forward('GET', '/admin/me', { 'sec-fetch-site': 'cross-site' }, { origins, target })).toHaveProperty('refused');
    expect(forward('GET', '/admin/me', { 'sec-fetch-site': 'same-site' }, { origins, target })).toHaveProperty('refused');
    expect(forward('GET', '/admin/me', { 'sec-fetch-site': 'none' }, { origins, target })).toHaveProperty('refused');
  });

  it('refuses an Origin outside the fixed list, even one that matches the Host header', () => {
    const rebound = { 'sec-fetch-site': 'same-origin', origin: 'http://evil.example:5173', host: 'evil.example:5173' };
    expect(forward('GET', '/admin/me', rebound, { origins, target })).toHaveProperty('refused');
  });

  it('passes only Accept and Content-Type on, never what the browser adds', () => {
    const headers: IncomingHttpHeaders = {
      'sec-fetch-site': 'same-origin',
      'sec-fetch-mode': 'cors',
      'sec-fetch-dest': 'empty',
      origin: 'http://localhost:5173',
      referer: 'http://localhost:5173/',
      cookie: 'session=1',
      authorization: 'Bearer from-the-browser',
      'rail8-session': '0123456789abcdef',
      accept: 'application/json',
      'content-type': 'application/json',
    };
    expect(forward('GET', '/admin/me?x=1', headers, { origins, target })).toEqual({
      url: new URL('http://127.0.0.1:8081/admin/me?x=1'),
      headers: { accept: 'application/json', 'content-type': 'application/json' },
      max: 0,
    });
  });

  it.each(['/admin/sessions', '/admin/sessions/x', '/admin/%73essions', '/admin/Sessions', '/admin/sessions?x=1'])('refuses %s: no page script reaches the node\'s sessions', (url) => {
    expect(forward('GET', url, page, { origins, target })).toEqual({ refused: expect.objectContaining({ status: 403, code: 'sessions-refused' }) });
  });

  it.each(['/admin/..', '/admin/../x', '/admin/%2e%2e/x', '/admin/%2E%2e', '/admin/.%2e/live', '/admin/x/../../x', '/admin\\..\\x', '/ADMIN/me',
    '/administration', '/x', '//node.example/admin/me'])('refuses %s, whose path is not /admin or under it, and sends nothing', (url) => {
    expect(forward('GET', url, page, { origins, target })).toEqual({ refused: expect.objectContaining({ status: 400, code: 'bad-path' }) });
  });

  it('builds the URL from the origin of the node alone, with or without a closing slash', () => {
    for (const node of ['http://127.0.0.1:8081', 'http://127.0.0.1:8081/']) {
      const decided = forward('GET', '/admin/me?x=1', page, { origins, target: node });
      expect('url' in decided && decided.url.href).toBe('http://127.0.0.1:8081/admin/me?x=1');
    }
  });

  it.each(['/admin//sessions', '/admin/./sessions', '/admin/x/../sessions', '/admin/%2e/sessions', '/admin/sessions/', '/admin/x/../config/import',
    '/admin/config%2Fimport', '/admin/secrets/a%2Fb', '/admin/x/../secrets/db', '/admin/secrets/%2E%2E/users/anna', '/admin/work/../workbench/x',
    '/admin/work/%2e%2e/workbench/x', '/admin/work/%2E%2E/workbench'])('refuses %s, which is under /admin but not of the grammar of its paths, and sends nothing', (url) => {
    for (const method of ['GET', 'POST', 'DELETE']) expect(forward(method, url, page, { origins, target })).toEqual({ refused: expect.objectContaining({ status: 400, code: 'bad-path' }) });
  });

  it('sends exactly the URL it checked', () => {
    const decided = forward('GET', '/admin/%6De', page, { origins, target });
    expect('url' in decided && decided.url.href).toBe('http://127.0.0.1:8081/admin/%6De');
    expect('url' in forward('GET', '/admin/session', page, { origins, target })).toBe(true);
  });

  const KiB = 1024;
  it.each([
    ['GET', '/admin', 0],
    ['GET', '/admin/messages?status=failed', 0],
    ['GET', '/admin/secrets/db', 0],
    ['GET', '/admin/session', 0],
    ['POST', '/admin/users', 4 * KiB],
    ['POST', '/admin/users/anna/roles', 4 * KiB],
    ['POST', '/admin/users/anna/block', 4 * KiB],
    ['POST', '/admin/me/password', 4 * KiB],
    ['POST', '/admin/me/tokens', 4 * KiB],
    ['POST', '/admin/tokens/ceiling', 4 * KiB],
    ['POST', '/admin/tokens/t-1/revoke', 4 * KiB],
    ['POST', '/admin/deploy?check=true', 4 * KiB],
    ['POST', '/admin/dlq/m-1/cancel', 8 * KiB],
    ['POST', '/admin/messages/m-1/cancel', 8 * KiB],
    ['POST', '/admin/secrets', 64 * KiB],
    ['POST', '/admin/secrets/db', 64 * KiB],
    ['POST', '/admin/config/-/mocks', 128 * KiB],
    ['POST', '/admin/config/systems/-/create', 128 * KiB],
    ['POST', '/admin/config/connections/crm/orders/-/save', 128 * KiB],
    ['POST', '/admin/config/import', 4096 * KiB],
    ['POST', '/admin/config/import?check=true', 4096 * KiB],
    ['POST', '/admin/config/%69mport', 4096 * KiB],
    ['POST', '/admin/CONFIG/import', 64 * KiB],
    ['POST', '/admin/dlq/m-1/retry', 64 * KiB],
    ['POST', '/admin/work/7/release', 64 * KiB],
    ['POST', '/admin/feed/messages/rebuild', 64 * KiB],
    ['POST', '/admin', 64 * KiB],
    ['DELETE', '/admin/secrets/db', 0],
    ['DELETE', '/admin/secrets/db?confirm=db', 0],
    ['DELETE', '/admin/packages/demo?expect=any', 0],
    ['DELETE', '/admin/packages/demo', 0],
  ] as const)('passes %s %s, a POST with a body of at most the node\'s limit of its route: %i bytes', (method, url, max) => {
    expect(forward(method, url, page, { origins, target })).toMatchObject({ max });
  });

  it.each([
    ['DELETE', '/admin/packages'],
    ['DELETE', '/admin/packages/demo/flows'],
    ['DELETE', '/admin/secrets'],
    ['DELETE', '/admin/secrets/a/b'],
    ['DELETE', '/admin/Secrets/db'],
    ['PUT', '/admin/secrets/db'],
    ['PATCH', '/admin/users/anna'],
    ['HEAD', '/admin/me'],
    ['OPTIONS', '/admin/me'],
  ])('refuses %s %s, which the table does not name, with 405', (method, url) => {
    expect(forward(method, url, page, { origins, target })).toEqual({ refused: expect.objectContaining({ status: 405, code: 'method-not-allowed' }) });
  });

  // Paths near /admin/workbench go to the node, as every other path under /admin does
  it.each([
    ['/admin/workbenchx', 'http://127.0.0.1:8081/admin/workbenchx'],
    ['/admin/workbench%78', 'http://127.0.0.1:8081/admin/workbench%78'],
    ['/admin/%77orkbench/x', 'http://127.0.0.1:8081/admin/%77orkbench/x'],
  ])('sends GET and POST of %s to the node at %s', (url, sent) => {
    for (const method of ['GET', 'POST']) expect(forward(method, url, page, { origins, target })).toMatchObject({ url: new URL(sent), max: method === 'GET' ? 0 : 64 * KiB });
  });

  it('refuses a segment that does not decode', () => {
    expect(forward('GET', '/admin/%E0%A4%A', page, { origins, target })).toEqual({ refused: expect.objectContaining({ status: 400 }) });
  });
});

describe('adminProxy', () => {
  const servers: Server[] = [];

  afterEach(async () => {
    await Promise.all(servers.splice(0).map((s) => new Promise((done) => s.close(done))));
  });

  async function listen(server: Server): Promise<string> {
    servers.push(server);
    await new Promise<void>((done) => server.listen(0, '127.0.0.1', done));
    return `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  }

  /** A node that records what it was sent and answers 202 with a JSON body. */
  async function node(): Promise<{ url: string; seen: { method?: string; url?: string; headers?: IncomingHttpHeaders }[] }> {
    const seen: { method?: string; url?: string; headers?: IncomingHttpHeaders }[] = [];
    const url = await listen(
      createServer((req, res) => {
        seen.push({ method: req.method, url: req.url, headers: req.headers });
        res.writeHead(202, { 'content-type': 'application/json', 'set-cookie': 'node=1' }).end('{"id":"m-1","attempt":2}');
      }),
    );
    return { url, seen };
  }

  const tokenMode = (token: string): Mode => ({ kind: 'token', token, variable: 'RAIL8_ADMIN_TOKEN' });

  /** The session gate in `mode`, then the proxy, as the development server mounts them; `send` is the node's client. */
  async function proxy(target: string, mode: Mode = tokenMode('node-token'), send?: typeof fetch): Promise<string> {
    const gate = uiSession({ mode, origins, target });
    const middleware = adminProxy({ target, origins, send });
    return listen(createServer((req, res) => gate(req, res, () => middleware(req, res, () => res.writeHead(404).end('next')))));
  }

  function send(base: string, method: string, path: string, headers: Record<string, string>, body?: Buffer | string) {
    return new Promise<{ status: number; headers: IncomingHttpHeaders; body: string }>((done, fail) => {
      const req = request(base + path, { method, headers }, (res) => {
        let text = '';
        res.setEncoding('utf8').on('data', (chunk: string) => (text += chunk));
        res.on('end', () => done({ status: res.statusCode ?? 0, headers: res.headers, body: text }));
      });
      req.on('error', fail).end(body);
    });
  }

  const browser = { 'sec-fetch-site': 'same-origin', origin: 'http://localhost:5173', cookie: 'session=1' };

  it('sends an admin request on to the node with its path and query, and gives back its answer', async () => {
    const target = await node();
    const base = await proxy(target.url);
    const answer = await send(base, 'POST', '/admin/dlq/m-1/retry?x=1', browser);
    expect(answer.status).toBe(202);
    expect(answer.body).toBe('{"id":"m-1","attempt":2}');
    expect(answer.headers['content-type']).toBe('application/json');
    expect(answer.headers['set-cookie']).toBeUndefined();
    expect(target.seen).toHaveLength(1);
    expect(target.seen[0]?.method).toBe('POST');
    expect(target.seen[0]?.url).toBe('/admin/dlq/m-1/retry?x=1');
    expect(target.seen[0]?.headers?.authorization).toBe('Bearer node-token');
    expect(target.seen[0]?.headers?.origin).toBeUndefined();
    expect(target.seen[0]?.headers?.cookie).toBeUndefined();
    expect(target.seen[0]?.headers?.['sec-fetch-site']).toBeUndefined();
  });

  it('answers 403 itself to a request from another site, and the node never sees it', async () => {
    const target = await node();
    const base = await proxy(target.url);
    const answer = await send(base, 'GET', '/admin/messages/m-1', { 'sec-fetch-site': 'cross-site', origin: 'http://evil.example' });
    expect(answer.status).toBe(403);
    expect(JSON.parse(answer.body)).toHaveProperty('error');
    expect(target.seen).toHaveLength(0);
  });

  it('answers 405 to a method and route its table does not name, and passes DELETE of a secret without a body', async () => {
    const target = await node();
    const base = await proxy(target.url);
    const refused = await send(base, 'DELETE', '/admin/users/anna', browser);
    expect(refused.status).toBe(405);
    expect(JSON.parse(refused.body)).toEqual({ error: expect.any(String), code: 'method-not-allowed', values: {} });
    expect(target.seen).toHaveLength(0);
    const deleted = await send(base, 'DELETE', '/admin/secrets/db?confirm=db', { ...browser, 'content-type': 'application/json', 'content-length': '7' }, '{"x":1}');
    expect(deleted.status).toBe(202);
    expect(target.seen.map(({ method, url, headers }) => [method, url, headers?.['content-length'], headers?.['content-type']])).toEqual([
      ['DELETE', '/admin/secrets/db?confirm=db', undefined, undefined],
    ]);
  });

  describe('over HTTPS', () => {
    let dir: string;
    let ca: string;
    let defaults: string[];

    beforeAll(() => {
      dir = mkdtempSync(join(tmpdir(), 'rail8-https-'));
      ca = join(dir, 'node.crt');
      execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-keyout', join(dir, 'node.key'),
        '-out', ca, '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost', '-days', '1'], { stdio: 'ignore' });
      defaults = tls.getCACertificates('default');
    });

    afterEach(() => {
      tls.setDefaultCACertificates(defaults);
    });

    afterAll(() => {
      rmSync(dir, { recursive: true, force: true });
    });

    /** A node on HTTPS whose certificate, for localhost only, is its own CA: what it is sent, and its port. */
    async function secureNode(): Promise<{ port: number; seen: IncomingHttpHeaders[] }> {
      const seen: IncomingHttpHeaders[] = [];
      const server = createHttpsServer({ cert: readFileSync(ca), key: readFileSync(join(dir, 'node.key')) }, (req, res) => {
        seen.push(req.headers);
        res.writeHead(200, { 'content-type': 'application/json' }).end('{"ok":true}');
      });
      await listen(server as unknown as Server);
      return { port: (server.address() as AddressInfo).port, seen };
    }

    it('trusts the certificate of RAIL8_ADMIN_CA, and the token goes', async () => {
      const target = await secureNode();
      const env = { RAIL8_ADMIN_URL: `https://localhost:${target.port}`, RAIL8_ADMIN_CA: ca, RAIL8_ADMIN_TOKEN: 'node-token' };
      trustAdminCa(env);
      const answer = await send(await proxy(nodeOf(env).target, tokenMode('node-token')), 'GET', '/admin/me', browser);
      expect(answer.status).toBe(200);
      expect(target.seen[0]?.authorization).toBe('Bearer node-token');
    });

    it('refuses a certificate it does not trust: 502, and the node is sent nothing', async () => {
      const target = await secureNode();
      const answer = await send(await proxy(`https://localhost:${target.port}`), 'GET', '/admin/me', browser);
      expect(answer.status).toBe(502);
      expect(target.seen).toHaveLength(0);
    });

    it('refuses a certificate for another host, even with RAIL8_ADMIN_TLS=off', async () => {
      const target = await secureNode();
      const env = { RAIL8_ADMIN_URL: `https://127.0.0.1:${target.port}`, RAIL8_ADMIN_CA: ca, RAIL8_ADMIN_TLS: 'off' };
      trustAdminCa(env);
      const answer = await send(await proxy(nodeOf(env).target), 'GET', '/admin/me', browser);
      expect(answer.status).toBe(502);
      expect(target.seen).toHaveLength(0);
    });
  });

  it.each([
    ['more bytes than it declares', '3', 'abc'],
    ['fewer bytes than it declares', '10', 'abcdef'],
  ])('writes no byte past the declared length and closes the connection when the node sends %s', async (_, declared, passed) => {
    // a client that, unlike fetch, does not hold the node's body to the length its head declares; the body comes in two parts
    const loose: typeof fetch = async () => {
      const parts = ['abc', 'def'];
      const body = new ReadableStream<Uint8Array>({
        async pull(controller) {
          await new Promise((next) => setImmediate(next));
          const part = parts.shift();
          if (part === undefined) controller.close();
          else controller.enqueue(new TextEncoder().encode(part));
        },
      });
      return new Response(body, { status: 200, headers: { 'content-type': 'application/octet-stream', 'content-length': declared } });
    };
    const base = new URL(await proxy('http://127.0.0.1:1', tokenMode('node-token'), loose));
    // a kept-alive connection, which only the server's closing ends; what it carries, byte for byte
    const socket = connect(Number(base.port), base.hostname);
    let raw = '';
    socket.setEncoding('latin1').on('data', (chunk: string) => (raw += chunk));
    const closed = new Promise<void>((done) => socket.on('close', () => done()));
    socket.write(`GET /admin/messages/m-1/body HTTP/1.1\r\nHost: ${base.host}\r\n${Object.entries(browser).map(([name, value]) => `${name}: ${value}\r\n`).join('')}\r\n`);
    await closed;
    expect(raw).toMatch(/^HTTP\/1\.1 200 /);
    expect(raw.slice(raw.indexOf('\r\n\r\n') + 4)).toBe(passed);
  });

  it('answers 502 when the node does not answer', async () => {
    const base = await proxy('http://127.0.0.1:1');
    const answer = await send(base, 'GET', '/admin/messages/m-1', browser);
    expect(answer.status).toBe(502);
    expect(JSON.parse(answer.body).error).toContain('http://127.0.0.1:1');
    expect(JSON.parse(answer.body)).toMatchObject({ code: 'node-unavailable', values: {} });
  });

  it('leaves every other path to the next handler', async () => {
    const target = await node();
    const base = await proxy(target.url);
    expect((await send(base, 'GET', '/administration', browser)).body).toBe('next');
    expect((await send(base, 'GET', '/src/main.tsx', browser)).body).toBe('next');
    expect(target.seen).toHaveLength(0);
  });
  it('passes a JSON body of a POST on, up to the node\'s limit of its route, and a POST without a body without a Content-Type', async () => {
    const bodies: { type?: string; body: string }[] = [];
    const url = await listen(
      createServer((req, res) => {
        let body = '';
        req.setEncoding('utf8').on('data', (chunk: string) => (body += chunk));
        req.on('end', () => {
          bodies.push({ type: req.headers['content-type'], body });
          res.writeHead(200, { 'content-type': 'application/json' }).end('{}');
        });
      }),
    );
    const base = await proxy(url);
    const json = { ...browser, 'content-type': 'application/json' };
    expect((await send(base, 'POST', '/admin/users', json, '{"name":"anna"}')).status).toBe(200);
    expect((await send(base, 'POST', '/admin/dlq/m-1/retry', browser)).status).toBe(200);
    expect((await send(base, 'POST', '/admin/secrets', json, Buffer.alloc(PROXY_BODY_MAX_BYTES, 0x20))).status).toBe(200);
    expect(bodies.slice(0, 2)).toEqual([{ type: 'application/json', body: '{"name":"anna"}' }, { type: undefined, body: '' }]);
    const tooLarge = await send(base, 'POST', '/admin/secrets', json, Buffer.alloc(PROXY_BODY_MAX_BYTES + 1, 0x20));
    expect(tooLarge.status).toBe(413);
    expect(JSON.parse(tooLarge.body)).toMatchObject({ code: 'too-large', values: { max: PROXY_BODY_MAX_BYTES } });
    expect((await send(base, 'POST', '/admin/users', json, Buffer.alloc(4096, 0x20))).status).toBe(200);
    const usersTooLarge = await send(base, 'POST', '/admin/users', json, Buffer.alloc(4097, 0x20));
    expect(usersTooLarge.status).toBe(413);
    expect(JSON.parse(usersTooLarge.body)).toMatchObject({ code: 'too-large', values: { max: 4096 } });
    const text = await send(base, 'POST', '/admin/users', { ...browser, 'content-type': 'text/plain' }, 'name=anna');
    expect(text.status).toBe(415);
    expect(JSON.parse(text.body)).toMatchObject({ code: 'unsupported-media-type', values: {} });
    expect(bodies).toHaveLength(4);
    expect((await send(base, 'POST', '/admin/config/import?check=true', json, Buffer.alloc(IMPORT_BODY_MAX_BYTES, 0x20))).status).toBe(200);
    const importTooLarge = await send(base, 'POST', '/admin/config/import', json, Buffer.alloc(IMPORT_BODY_MAX_BYTES + 1, 0x20));
    expect(importTooLarge.status).toBe(413);
    expect(JSON.parse(importTooLarge.body)).toMatchObject({ code: 'too-large', values: { max: IMPORT_BODY_MAX_BYTES } });
    expect(bodies).toHaveLength(5);
  });

  it('passes Retry-After and WWW-Authenticate back', async () => {
    const url = await listen(createServer((_req, res) => res.writeHead(429, { 'retry-after': '7', 'www-authenticate': 'Bearer', 'content-type': 'application/json' }).end('{}')));
    const answer = await send(await proxy(url), 'POST', '/admin/me/password', browser);
    expect(answer.status).toBe(429);
    expect(answer.headers['retry-after']).toBe('7');
    expect(answer.headers['www-authenticate']).toBe('Bearer');
  });

  it('refuses the node\'s sessions before anything is sent', async () => {
    const target = await node();
    const base = await proxy(target.url);
    for (const path of ['/admin/sessions', '/admin/%73essions', '/admin/Sessions']) expect((await send(base, 'POST', path, browser)).status).toBe(403);
    expect((await send(base, 'POST', '/admin//Sessions', browser)).status).toBe(400);
    expect(target.seen).toHaveLength(0);
  });

  describe('in session mode', () => {
    const mode: Mode = { kind: 'session', cookie: 'rail8-session', secure: false };
    const secret = `rail8s_0123456789abcdef_${'a'.repeat(43)}`;
    const holding = { 'sec-fetch-site': 'same-origin', cookie: `rail8-session=${secret}` };

    it('sends the cookie\'s session as the bearer, and refuses a request without one itself', async () => {
      const target = await node();
      const base = await proxy(target.url, mode);
      expect((await send(base, 'GET', '/admin/messages', holding)).status).toBe(202);
      expect(target.seen[0]?.headers?.authorization).toBe(`Bearer ${secret}`);
      expect(target.seen[0]?.headers?.cookie).toBeUndefined();
      const none = await send(base, 'GET', '/admin/messages', { 'sec-fetch-site': 'same-origin' });
      expect(none.status).toBe(401);
      expect(JSON.parse(none.body)).toMatchObject({ code: 'no-credential' });
      expect(target.seen).toHaveLength(1);
    });

    it('clears the cookie on the node\'s 401 session-ended, and on no other 401', async () => {
      let code = 'session-ended';
      const url = await listen(createServer((_req, res) => res.writeHead(401, { 'content-type': 'application/json' }).end(JSON.stringify({ error: 'x', code }))));
      const base = await proxy(url, mode);
      const ended = await send(base, 'GET', '/admin/messages', holding);
      expect(ended.status).toBe(401);
      expect(JSON.parse(ended.body)).toMatchObject({ code: 'session-ended' });
      expect(ended.headers['set-cookie']).toEqual(['rail8-session=; HttpOnly; SameSite=Strict; Path=/; Max-Age=0']);
      code = 'no-credential';
      const other = await send(base, 'GET', '/admin/messages', holding);
      expect(other.status).toBe(401);
      expect(other.headers['set-cookie']).toBeUndefined();
    });
  });
});
