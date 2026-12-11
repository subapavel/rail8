import { execFileSync, spawn, type ChildProcess } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import { copyFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync } from 'node:fs';
import { createServer, get } from 'node:https';
import { connect, type AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import tls from 'node:tls';
import { fileURLToPath } from 'node:url';
import { brotliDecompressSync, gunzipSync } from 'node:zlib';
import { afterAll, afterEach, beforeAll, describe, expect, it } from 'vitest';
import { ask, fakeNode, NODE_SESSION, type FakeNode } from './fakeNode';
import { configOf, LIMITS, listenerOf, PEM_MAX_BYTES, READ, redirectListenerOf, SCREENS_DIR, SCREENS_MAX_FILES, screensOf, serve, SERVER_DIR, StartRefused, type Permission } from './serve';

const ui = fileURLToPath(new URL('..', import.meta.url));
const repository = join(ui, '..');

let dir: string;
let cert: string;
let key: string;
let otherKey: string;

beforeAll(() => {
  dir = realpathSync(mkdtempSync(join(tmpdir(), 'rail8-serve-')));
  cert = join(dir, 'ui.crt');
  key = join(dir, 'ui.key');
  otherKey = join(dir, 'other.key');
  const make = (keyOut: string, certOut: string) =>
    execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-keyout', keyOut, '-out', certOut,
      '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost', '-days', '30'], { stdio: 'ignore' });
  make(key, cert);
  make(otherKey, join(dir, 'other.crt'));
});

afterAll(() => {
  rmSync(dir, { recursive: true, force: true });
});

/** The permission model as the launcher sets it: reads of some paths only. */
const reads: Permission = { has: (scope, reference) => scope === 'fs.read' && reference !== undefined };
/** The flags the launcher starts Node with: `--permission`, then reads of the server's folder, the screens' and each of `files`. */
const granting = (...files: string[]) => ['--permission', ...[SERVER_DIR, SCREENS_DIR, ...files].map((path) => `--allow-fs-read=${path}`)];
const flags = granting();
const origin = { RAIL8_UI_ORIGIN: 'https://ui.example' };

/** The refusal of flags other than the launcher's. */
const NOT_EXACT = 'Node was started with flags other than exactly --permission and the reads of its folders and files';

function refusal(env: Record<string, string>, ...given: [permission?: Permission | undefined, execArgv?: readonly string[], version?: string]): string {
  const permission = given.length > 0 ? given[0] : reads;
  const [, execArgv = flags, version = '22.19.0'] = given;
  try {
    configOf(env, permission, execArgv, version);
  } catch (refused) {
    expect(refused).toBeInstanceOf(StartRefused);
    return (refused as Error).message;
  }
  return 'not refused';
}

describe('configOf', () => {
  it('starts on loopback by default: 127.0.0.1:8443, the node at 127.0.0.1:8081', () => {
    expect(configOf(origin, reads, flags, '22.19.0')).toEqual({
      origin: 'https://ui.example', host: '127.0.0.1', port: 8443, https: { kind: 'loopback' }, node: 'http://127.0.0.1:8081', nodeTlsOff: false,
    });
  });

  it('takes a certificate and its key, off behind a proxy, HSTS on, and the node with a closing slash', () => {
    const own = configOf({ ...origin, RAIL8_UI_HOST: '0.0.0.0', RAIL8_UI_PORT: '9443', RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key, RAIL8_UI_HSTS: 'on' }, reads, granting(cert, key), '22.19.0');
    expect([own.host, own.port, own.https.kind, own.hsts]).toEqual(['0.0.0.0', 9443, 'certificate', 'max-age=31536000']);
    const off = configOf({ ...origin, RAIL8_UI_HOST: '::', RAIL8_UI_TLS: 'off', RAIL8_ADMIN_URL: 'https://node.example:8443/' }, reads, flags, '22.19.0');
    expect([off.https.kind, off.node]).toEqual(['off', 'https://node.example:8443']);
    expect(configOf({ ...origin, RAIL8_UI_HOST: '::1', NODE_ENV: 'production', NODE_VERSION: '22', RAIL8_TOKEN: ' ' }, reads, flags, '23.0.0').https.kind).toBe('loopback');
  });

  it('takes RAIL8_UI_HSTS=retire as a Strict-Transport-Security of max-age=0, and a blank one as none', () => {
    expect(configOf({ ...origin, RAIL8_UI_HSTS: 'retire' }, reads, flags, '22.19.0').hsts).toBe('max-age=0');
    expect(configOf({ ...origin, RAIL8_UI_HSTS: ' retire ' }, reads, flags, '22.19.0').hsts).toBe('max-age=0');
    expect(configOf({ ...origin, RAIL8_UI_HSTS: ' ' }, reads, flags, '22.19.0').hsts).toBeUndefined();
  });

  it('takes a port for the redirect from plain HTTP beside its own certificate, and none by default', () => {
    expect(configOf(origin, reads, flags, '22.19.0').redirectPort).toBeUndefined();
    const own = { ...origin, RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key };
    expect(configOf({ ...own, RAIL8_UI_REDIRECT_PORT: '80' }, reads, granting(cert, key), '22.19.0').redirectPort).toBe(80);
    expect(configOf({ ...own, RAIL8_UI_REDIRECT_PORT: ' ' }, reads, granting(cert, key), '22.19.0').redirectPort).toBeUndefined();
  });

  it.each<[string, Record<string, string>, string]>([
    ['a token', { RAIL8_TOKEN: 's3cret-token' }, 'RAIL8_TOKEN is set'],
    ['the shared token', { RAIL8_ADMIN_TOKEN: 's3cret-token' }, 'RAIL8_ADMIN_TOKEN is set'],
    ['a working folder', { RAIL8_WORKSPACE: '/s3cret/folder' }, 'RAIL8_WORKSPACE is set'],
    ['no origin', { RAIL8_UI_ORIGIN: '' }, 'RAIL8_UI_ORIGIN is not set'],
    ['a plain HTTP origin', { RAIL8_UI_ORIGIN: 'http://s3cret.example' }, 'RAIL8_UI_ORIGIN is not an https: origin'],
    ['an origin with a slash', { RAIL8_UI_ORIGIN: 'https://s3cret.example/' }, 'RAIL8_UI_ORIGIN is not an https: origin'],
    ['an origin with a path', { RAIL8_UI_ORIGIN: 'https://s3cret.example/ui' }, 'RAIL8_UI_ORIGIN is not an https: origin'],
    ['an origin in capitals', { RAIL8_UI_ORIGIN: 'https://S3CRET.example' }, 'RAIL8_UI_ORIGIN is not an https: origin'],
    ['an origin with its default port', { RAIL8_UI_ORIGIN: 'https://s3cret.example:443' }, 'RAIL8_UI_ORIGIN is not an https: origin'],
    ['an origin that is no URL', { RAIL8_UI_ORIGIN: 's3cret' }, 'RAIL8_UI_ORIGIN is not an https: origin'],
    ['RAIL8_UI_TLS other than off', { RAIL8_UI_TLS: 'on' }, 'RAIL8_UI_TLS must be off or not set'],
    ['a certificate without its key', { RAIL8_UI_TLS_CERT: '/s3cret/ui.crt' }, 'RAIL8_UI_TLS_CERT and RAIL8_UI_TLS_KEY are set together'],
    ['a key without its certificate', { RAIL8_UI_TLS_KEY: '/s3cret/ui.key' }, 'RAIL8_UI_TLS_CERT and RAIL8_UI_TLS_KEY are set together'],
    ['a certificate with off', { RAIL8_UI_TLS: 'off', RAIL8_UI_TLS_CERT: '/s3cret/ui.crt', RAIL8_UI_TLS_KEY: '/s3cret/ui.key' }, 'RAIL8_UI_TLS=off is set with RAIL8_UI_TLS_CERT'],
    ['a certificate that cannot be read', { RAIL8_UI_TLS_CERT: '/s3cret/ui.crt', RAIL8_UI_TLS_KEY: '/s3cret/ui.key' }, 'RAIL8_UI_TLS_CERT names a file that cannot be read'],
    ['another host without a certificate', { RAIL8_UI_HOST: '0.0.0.0' }, 'RAIL8_UI_HOST is not loopback'],
    ['a host that is a name', { RAIL8_UI_HOST: 's3cret.example' }, 'RAIL8_UI_HOST is no IP literal'],
    ['a port that is none', { RAIL8_UI_PORT: 's3cret' }, 'RAIL8_UI_PORT must be an integer'],
    ['HSTS other than on or retire', { RAIL8_UI_HSTS: 's3cret' }, 'RAIL8_UI_HSTS must be on, retire or not set'],
    ['HSTS off', { RAIL8_UI_HSTS: 'off' }, 'RAIL8_UI_HSTS must be on, retire or not set'],
    ['HSTS in capitals', { RAIL8_UI_HSTS: 'RETIRE' }, 'RAIL8_UI_HSTS must be on, retire or not set'],
    ['HSTS that names what every object has', { RAIL8_UI_HSTS: 'toString' }, 'RAIL8_UI_HSTS must be on, retire or not set'],
    ['plain HTTP to another node', { RAIL8_ADMIN_URL: 'http://s3cret.example:8081' }, 'RAIL8_ADMIN_URL and RAIL8_ADMIN_TLS name no node'],
    ['a node with a path', { RAIL8_ADMIN_URL: 'http://127.0.0.1:8081/s3cret' }, 'RAIL8_ADMIN_URL carries a path, a query or a user'],
    ['a node with a query', { RAIL8_ADMIN_URL: 'http://127.0.0.1:8081/?s3cret' }, 'RAIL8_ADMIN_URL carries a path, a query or a user'],
    ['a node with a user', { RAIL8_ADMIN_URL: 'http://s3cret:pw@127.0.0.1:8081' }, 'RAIL8_ADMIN_URL carries a path, a query or a user'],
    ['a CA that cannot be read', { RAIL8_ADMIN_URL: 'https://127.0.0.1:8443', RAIL8_ADMIN_CA: '/s3cret/ca.pem' }, 'RAIL8_ADMIN_CA cannot be trusted'],
    ['a redirect port behind a proxy on the same machine', { RAIL8_UI_REDIRECT_PORT: '80' }, 'RAIL8_UI_REDIRECT_PORT is set without RAIL8_UI_TLS_CERT'],
    ['a redirect port behind a proxy elsewhere', { RAIL8_UI_HOST: '0.0.0.0', RAIL8_UI_TLS: 'off', RAIL8_UI_REDIRECT_PORT: '80' }, 'RAIL8_UI_REDIRECT_PORT is set without RAIL8_UI_TLS_CERT'],
    ['a NODE_ variable', { NODE_OPTIONS: '--s3cret' }, 'NODE_OPTIONS is set'],
    ['another NODE_ variable', { NODE_EXTRA_CA_CERTS: '/s3cret.pem' }, 'NODE_EXTRA_CA_CERTS is set'],
  ])('refuses %s, naming the variable and never a value', (_, env, refused) => {
    const message = refusal({ ...origin, ...env });
    expect(message).toContain(refused);
    expect(message.toLowerCase()).not.toContain('s3cret');
  });

  it('refuses a certificate file that is too large, holds no PEM, or whose key is another', () => {
    const large = join(dir, 'large.pem');
    writeFileSync(large, Buffer.alloc(PEM_MAX_BYTES + 1, 0x41));
    const none = join(dir, 'none.pem');
    writeFileSync(none, 'no certificate\n');
    expect(refusal({ ...origin, RAIL8_UI_TLS_CERT: large, RAIL8_UI_TLS_KEY: key })).toBe(`RAIL8_UI_TLS_CERT names a file of more than ${PEM_MAX_BYTES} bytes`);
    expect(refusal({ ...origin, RAIL8_UI_TLS_CERT: none, RAIL8_UI_TLS_KEY: key })).toBe('RAIL8_UI_TLS_CERT holds no PEM certificate');
    expect(refusal({ ...origin, RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: none })).toBe('RAIL8_UI_TLS_KEY holds no PEM private key');
    expect(refusal({ ...origin, RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: otherKey })).toBe("RAIL8_UI_TLS_KEY is not the key of RAIL8_UI_TLS_CERT's first certificate");
  });

  it('refuses a redirect port that is no port, or is the port of the listener', () => {
    const own = { ...origin, RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key };
    for (const port of ['s3cret', '0', '65536', '8.5']) expect(refusal({ ...own, RAIL8_UI_REDIRECT_PORT: port })).toBe('RAIL8_UI_REDIRECT_PORT must be an integer from 1 to 65535');
    expect(refusal({ ...own, RAIL8_UI_REDIRECT_PORT: '8443' })).toBe('RAIL8_UI_REDIRECT_PORT is the port of RAIL8_UI_PORT: the redirect listens on a port of its own');
    expect(refusal({ ...own, RAIL8_UI_PORT: '9443', RAIL8_UI_REDIRECT_PORT: '9443' })).toContain('RAIL8_UI_REDIRECT_PORT is the port of RAIL8_UI_PORT');
  });

  it('refuses an old Node, the permission model off, a process, a worker, a write, reads of every file, and a flag off its list', () => {
    expect(refusal(origin, reads, flags, '22.18.9')).toBe('Node 22.19 or newer is needed');
    expect(refusal(origin, undefined)).toContain("Node's permission model is off");
    const grants = (granted: (scope: string, reference?: string) => boolean): Permission => ({ has: (scope, reference) => granted(scope, reference) || reads.has(scope, reference) });
    expect(refusal(origin, grants((scope) => scope === 'child'))).toContain('start a process or a worker');
    expect(refusal(origin, grants((scope) => scope === 'worker'))).toContain('start a process or a worker');
    expect(refusal(origin, grants((scope, reference) => scope === 'fs.write' && reference === SERVER_DIR))).toContain('write its own files');
    expect(refusal(origin, grants((scope, reference) => scope === 'fs.write' && reference === SCREENS_DIR))).toContain('write its own files');
    expect(refusal(origin, grants((scope, reference) => scope === 'fs.read' && reference === undefined))).toContain('read every file');
    for (const flag of ['--allow-child-process', '--allow-fs-write=/tmp', '--no-warnings', '--experimental-permission', '--inspect', '--require=x']) {
      expect(refusal(origin, reads, [...flags, flag])).toContain(NOT_EXACT);
    }
  });

  it('refuses flags other than exactly --permission and the reads of its folders and of each file a variable names', () => {
    const own = { ...origin, RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key };
    expect(configOf(own, reads, granting(cert, key), '22.19.0').https.kind).toBe('certificate');
    for (const given of [
      [...flags, '--allow-fs-read=/etc'],
      [...flags, `--allow-fs-read=${SERVER_DIR}`],
      ['--permission', `--allow-fs-read=${SERVER_DIR}`],
      [`--allow-fs-read=${SERVER_DIR}`, `--allow-fs-read=${SCREENS_DIR}`],
      ['--permission', '--permission', `--allow-fs-read=${SERVER_DIR}`, `--allow-fs-read=${SCREENS_DIR}`],
      ['--permission', `--allow-fs-read=${SERVER_DIR}/`, `--allow-fs-read=${SCREENS_DIR}`],
      ['--permission', `--allow-fs-read=${join(SERVER_DIR, '..')}`, `--allow-fs-read=${SCREENS_DIR}`],
      ['--permission', `--allow-fs-read=${SERVER_DIR}`, `--allow-fs-read=${SCREENS_DIR}`, '--allow-fs-read=*'],
    ]) {
      expect(refusal(origin, reads, given), given.join(' ')).toContain(NOT_EXACT);
    }
    expect(refusal(own, reads, flags)).toContain(NOT_EXACT);
    expect(refusal(own, reads, granting(cert))).toContain(NOT_EXACT);
    expect(refusal(own, reads, granting(key, cert))).toContain(NOT_EXACT);
    expect(refusal(own, reads, granting(cert, key, otherKey))).toContain(NOT_EXACT);
  });

  it('refuses a file variable that is not the canonical path of a file, and takes none it does not name', () => {
    const linked = join(dir, 'linked.crt');
    symlinkSync(cert, linked);
    const starred = join(dir, '*');
    writeFileSync(starred, readFileSync(join(dir, 'other.crt')));
    for (const [env, files, name] of [
      [{ ...origin, RAIL8_UI_TLS_CERT: linked, RAIL8_UI_TLS_KEY: key }, [linked, key], 'RAIL8_UI_TLS_CERT'],
      [{ ...origin, RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: `${dir}/./ui.key` }, [cert, `${dir}/./ui.key`], 'RAIL8_UI_TLS_KEY'],
      [{ ...origin, RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: `${dir}//ui.key` }, [cert, `${dir}//ui.key`], 'RAIL8_UI_TLS_KEY'],
      [{ ...origin, RAIL8_ADMIN_CA: starred }, [starred], 'RAIL8_ADMIN_CA'],
      [{ ...origin, RAIL8_ADMIN_CA: dir }, [dir], 'RAIL8_ADMIN_CA'],
      [{ ...origin, RAIL8_ADMIN_CA: '/' }, ['/'], 'RAIL8_ADMIN_CA'],
    ] as const) {
      expect(refusal(env, reads, granting(...files))).toBe(`${name} is not the canonical path of a file: start this server through bin/rail8-ui, which resolves it`);
    }
    expect(refusal({ ...origin, RAIL8_ADMIN_CA: '/s3cret/ca.pem' }, reads, granting('/s3cret/ca.pem'))).toBe('RAIL8_ADMIN_CA names a file that cannot be read');
    expect(configOf({ ...origin, RAIL8_ADMIN_CA: cert }, reads, granting(cert), '22.19.0').node).toBe('http://127.0.0.1:8081');
    expect(configOf({ ...origin, RAIL8_UI_TLS_CERT: ' ', RAIL8_UI_TLS_KEY: ' ', RAIL8_ADMIN_CA: ' ' }, reads, flags, '22.19.0').https.kind).toBe('loopback');
  });

  it('reads no variable off its list', () => {
    const env = new Proxy({ ...origin, OTHER: 'x', npm_config_x: 'y' } as Record<string, string>, {
      get(target, name) {
        if (typeof name === 'string' && !(READ as readonly string[]).includes(name)) throw new Error(`read ${name}`);
        return target[name as string];
      },
    });
    expect(configOf(env, reads, flags, '22.19.0').origin).toBe('https://ui.example');
  });
});

describe('screensOf', () => {
  function folder(files: Record<string, string>): string {
    const made = mkdtempSync(join(dir, 'dist-'));
    for (const [name, text] of Object.entries(files)) {
      mkdirSync(dirname(join(made, name)), { recursive: true });
      writeFileSync(join(made, name), text);
    }
    return made;
  }

  it('reads every file once, by its path, with its type, ETag and whether it never changes', () => {
    const screens = screensOf(folder({ 'index.html': '<!doctype html>', 'assets/index-a1.js': 'x', 'assets/font a.woff2': 'f', 'rail8.svg': '<svg/>' }));
    expect([...screens.keys()].sort()).toEqual(['/assets/font%20a.woff2', '/assets/index-a1.js', '/index.html', '/rail8.svg']);
    const etag = `"${createHash('sha256').update('x').digest('base64url')}"`;
    expect(screens.get('/assets/index-a1.js')).toEqual({ type: 'text/javascript; charset=utf-8', bytes: Buffer.from('x'), etag, immutable: true, encoded: [] });
    expect(screens.get('/index.html')?.immutable).toBe(false);
  });

  it('holds each text file of at least 512 bytes in Brotli and gzip beside its bytes, each with its own ETag, when the coding makes it smaller', () => {
    const script = 'export const answer = 42;\n'.repeat(40);
    const noise = randomBytes(2048).toString('base64');
    const screens = screensOf(
      folder({ 'index.html': `<!doctype html>${'<p>Rail8</p>'.repeat(50)}`, 'assets/a.js': script, 'assets/b.css': 'p{color:red}'.repeat(40), 'a.svg': '<svg/>'.repeat(100), 'b.txt': noise, 'assets/c.woff2': 'f'.repeat(4096) }),
    );
    const tagOf = (bytes: Buffer) => `"${createHash('sha256').update(bytes).digest('base64url')}"`;
    const held = screens.get('/assets/a.js')!;
    expect(held.encoded.map((form) => form.coding)).toEqual(['br', 'gzip']);
    const [br, gzip] = held.encoded;
    expect([brotliDecompressSync(br!.bytes).toString(), gunzipSync(gzip!.bytes).toString()]).toEqual([script, script]);
    expect([br!.etag, gzip!.etag]).toEqual([tagOf(br!.bytes), tagOf(gzip!.bytes)]);
    expect(new Set([held.etag, br!.etag, gzip!.etag]).size).toBe(3);
    expect(br!.bytes.length).toBeLessThan(script.length);
    expect(screens.get('/index.html')!.encoded.map((form) => form.coding)).toEqual(['br', 'gzip']);
    expect(screens.get('/a.svg')!.encoded.map((form) => form.coding)).toEqual(['br', 'gzip']);
    expect(screens.get('/assets/b.css')!.encoded).toEqual([]);
    expect(screens.get('/assets/c.woff2')!.encoded).toEqual([]);
    expect(screens.get('/b.txt')!.encoded.every((form) => form.bytes.length < noise.length)).toBe(true);
    const random = folder({ 'index.html': 'x', 'r.txt': '' });
    writeFileSync(join(random, 'r.txt'), randomBytes(4096));
    expect(screensOf(random).get('/r.txt')!.encoded).toEqual([]);
  });

  it('counts the compressed forms in the screens\' bytes, and holds each in a buffer of its own length', () => {
    const made = folder({ 'index.html': 'x', 'assets/a.js': randomBytes(6000).toString('hex') });
    const all = [...screensOf(made).values()];
    for (const form of all.flatMap((file) => file.encoded)) expect([form.coding, form.bytes.buffer.byteLength]).toEqual([form.coding, form.bytes.length]);
    const plain = all.reduce((sum, file) => sum + file.bytes.length, 0);
    const held = all.reduce((sum, file) => sum + file.bytes.length + file.encoded.reduce((forms, form) => forms + form.bytes.length, 0), 0);
    expect(held).toBeGreaterThan(plain);
    expect(screensOf(made, held).size).toBe(2);
    expect(() => screensOf(made, held - 1)).toThrow(new StartRefused(`the screens pass ${held - 1} bytes`));
  });

  it('refuses screens without index.html, with a symbolic link, with a file of another type, or past its limits', () => {
    const refused = (path: string) => {
      try {
        screensOf(path);
      } catch (failed) {
        expect(failed).toBeInstanceOf(StartRefused);
        return (failed as Error).message;
      }
      return 'not refused';
    };
    expect(refused(folder({ 'other.html': 'x' }))).toContain('no index.html');
    expect(refused(join(dir, 'missing'))).toContain('cannot be read');
    const linked = folder({ 'index.html': 'x' });
    symlinkSync('/etc/hostname', join(linked, 'host.txt'));
    expect(refused(linked)).toBe('the screens hold a symbolic link');
    const linkedFolder = folder({ 'index.html': 'x' });
    symlinkSync('/etc', join(linkedFolder, 'etc'));
    expect(refused(linkedFolder)).toBe('the screens hold a symbolic link');
    expect(refused(folder({ 'index.html': 'x', 'assets/index.js.map': '{}' }))).toBe('the screens hold a file of a type this server does not serve');
    expect(refused(folder({ 'index.html': 'x', 'run.sh': 'x' }))).toBe('the screens hold a file of a type this server does not serve');
    const many: Record<string, string> = { 'index.html': 'x' };
    for (let n = 0; n < SCREENS_MAX_FILES; n++) many[`assets/${n}.js`] = '';
    expect(refused(folder(many))).toBe(`the screens pass ${SCREENS_MAX_FILES} files`);
    const large = folder({ 'index.html': 'x' });
    writeFileSync(join(large, 'large.js'), Buffer.alloc(64 * 1024 * 1024));
    expect(refused(large)).toBe('the screens pass 67108864 bytes');
  });

  it('answers every screen from memory once its folder is gone', async () => {
    const node = await fakeNode();
    const gone = folder({ 'index.html': '<!doctype html>', 'assets/a.js': 'x' });
    const running = await serve(
      { origin: 'https://ui.example', host: '127.0.0.1', port: 0, https: { kind: 'loopback' }, node: node.origin, nodeTlsOff: false, screens: screensOf(gone) },
      { send: fetch, deadline: () => new AbortController().signal, timer: { after: () => () => undefined }, now: () => new Date(), log: () => undefined },
    );
    rmSync(gone, { recursive: true });
    const base = `http://127.0.0.1:${running.port}`;
    expect([(await ask(base, 'GET', '/')).body, (await ask(base, 'GET', '/assets/a.js')).body]).toEqual(['<!doctype html>', 'x']);
    await running.close();
    await node.close();
  });
});

describe('the listener', () => {
  it("sets Node's parser limits, the connections, and needs no Host header", () => {
    const server = listenerOf({ kind: 'loopback' }, () => undefined);
    expect([(server as unknown as { maxHeaderSize: number }).maxHeaderSize, server.headersTimeout, server.requestTimeout, server.keepAliveTimeout, server.maxConnections]).toEqual([16 * 1024, 10_000, 30_000, 65_000, 1_024]);
    expect((server as unknown as { requireHostHeader: boolean }).requireHostHeader).toBe(false);
    expect(LIMITS.stopMs).toBe(10_000);
  });

  it("gives the redirect's listener the same limits, over plain HTTP", () => {
    const server = redirectListenerOf('https://ui.example');
    expect([(server as unknown as { maxHeaderSize: number }).maxHeaderSize, server.headersTimeout, server.requestTimeout, server.keepAliveTimeout, server.maxConnections]).toEqual([16 * 1024, 10_000, 30_000, 65_000, 1_024]);
    expect(server).not.toBeInstanceOf(tls.Server);
  });

  it('does not start when the redirect\'s port cannot be bound, and leaves the port of its listener free', async () => {
    const node = await fakeNode();
    const taken = createServer();
    await new Promise<void>((done) => taken.listen(0, '127.0.0.1', done));
    const takenPort = (taken.address() as AddressInfo).port;
    const free = createServer();
    await new Promise<void>((done) => free.listen(0, '127.0.0.1', done));
    const port = (free.address() as AddressInfo).port;
    await new Promise((done) => free.close(done));
    const log: string[] = [];
    await expect(
      serve(
        { origin: 'https://ui.example', host: '127.0.0.1', port, https: { kind: 'loopback' }, node: node.origin, nodeTlsOff: false, redirectPort: takenPort, screens: new Map() },
        { send: fetch, deadline: () => new AbortController().signal, timer: { after: () => () => undefined }, now: () => new Date(), log: (line) => log.push(line) },
      ),
    ).rejects.toThrow(new StartRefused('RAIL8_UI_REDIRECT_PORT is in use'));
    expect(log).toEqual([]);
    const again = createServer();
    await new Promise<void>((done, fail) => again.once('error', fail).listen(port, '127.0.0.1', done));
    await new Promise((done) => again.close(done));
    await new Promise((done) => taken.close(done));
    await node.close();
  });

  it('serves HTTPS only with its certificate, TLS 1.2 at least, with a handshake of at most 10 s, and logs when the certificate ends', async () => {
    const config = configOf({ RAIL8_UI_ORIGIN: 'https://localhost:9443', RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key }, reads, granting(cert, key), '22.19.0');
    const server = listenerOf(config.https, () => undefined);
    const symbols = Object.getOwnPropertySymbols(server);
    const handshake = symbols.find((symbol) => symbol.description === 'handshake-timeout');
    expect(handshake === undefined ? undefined : (server as unknown as Record<symbol, unknown>)[handshake]).toBe(10_000);
    expect(server).toBeInstanceOf(tls.Server);
    expect(server).toBeInstanceOf(createServer().constructor);
    const node = await fakeNode();
    const log: string[] = [];
    const running = await serve(
      { ...config, port: 0, node: node.origin, screens: new Map() },
      { send: fetch, deadline: () => new AbortController().signal, timer: { after: () => () => undefined }, now: () => new Date(Date.now() + 20 * 86_400_000), log: (line) => log.push(line) },
    );
    const answer = await new Promise<{ status: number; protocol: string }>((done, fail) =>
      get({ host: 'localhost', port: running.port, path: '/live', ca: readFileSync(cert), minVersion: 'TLSv1.2' }, (res) => {
        done({ status: res.statusCode ?? 0, protocol: (res.socket as tls.TLSSocket).getProtocol() ?? '' });
        res.resume();
      }).on('error', fail),
    );
    expect(answer.status).toBe(200);
    expect(['TLSv1.2', 'TLSv1.3']).toContain(answer.protocol);
    await expect(ask(`http://127.0.0.1:${running.port}`, 'GET', '/live')).rejects.toThrow();
    expect(log.map((line) => (JSON.parse(line) as { event: string }).event)).toEqual(['started', 'certificate-ends']);
    expect(JSON.parse(log[0]!)).toMatchObject({ https: 'certificate', origin: 'https://localhost:9443', node: new URL(node.origin).host });
    await running.close();
    await node.close();
  });

  it("logs a WARNING at the start for each off and for a certificate that does not name the origin's host, and none else", async () => {
    const node = await fakeNode();
    const events = async (env: Record<string, string>) => {
      const log: string[] = [];
      const running = await serve(
        { ...configOf(env, reads, env.RAIL8_UI_TLS_CERT === undefined ? flags : granting(cert, key), '22.19.0'), port: 0, node: node.origin, screens: new Map() },
        { send: fetch, deadline: () => new AbortController().signal, timer: { after: () => () => undefined }, now: () => new Date(), log: (line) => log.push(line) },
      );
      await running.close();
      return log.map((line) => JSON.parse(line) as { level: string; event: string }).map(({ level, event }) => `${level} ${event}`);
    };
    expect(await events({ RAIL8_UI_ORIGIN: 'https://localhost:9443' })).toEqual(['INFO started']);
    expect(await events({ RAIL8_UI_ORIGIN: 'https://ui.example', RAIL8_UI_HOST: '0.0.0.0', RAIL8_UI_TLS: 'off' })).toEqual(['INFO started', 'WARNING tls-off']);
    expect(await events({ RAIL8_UI_ORIGIN: 'https://localhost:9443', RAIL8_ADMIN_URL: 'http://node.example:8081', RAIL8_ADMIN_TLS: 'off' })).toEqual(['INFO started', 'WARNING admin-tls-off']);
    expect(await events({ RAIL8_UI_ORIGIN: 'https://ui.example', RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key })).toEqual(['INFO started', 'WARNING certificate-host']);
    await node.close();
  });
});

describe('a kept-alive connection', () => {
  /** Sends `first`, waits for its answer, then sends `second` on the same connection, and gives the text of all it got back. */
  async function twice(port: number, first: string, second: string): Promise<string> {
    const socket = connect(port, '127.0.0.1');
    let got = '';
    socket.on('data', (chunk: Buffer) => (got += chunk.toString('latin1')));
    const ended = new Promise<void>((done) => socket.on('close', () => done()));
    socket.write(first);
    while (!got.includes('{"status":"UP"}')) await new Promise((done) => socket.once('data', done));
    socket.write(second);
    await ended;
    return got;
  }

  it('answers a malformed or oversized request after a good one with its refusal, then closes', async () => {
    const node = await fakeNode();
    const log: string[] = [];
    const running = await serve(
      { ...configOf({ RAIL8_UI_ORIGIN: 'https://localhost:9443' }, reads, flags, '22.19.0'), port: 0, node: node.origin, screens: new Map() },
      { send: fetch, deadline: () => new AbortController().signal, timer: { after: () => () => undefined }, now: () => new Date(), log: (line) => log.push(line) },
    );
    const live = 'GET /live HTTP/1.1\r\nHost: localhost\r\n\r\n';
    const statuses = (text: string) => [...text.matchAll(/^HTTP\/1\.1 (\d{3})/gm)].map((found) => found[1]);
    expect(statuses(await twice(running.port, live, 'NOT HTTP\r\n\r\n'))).toEqual(['200', '400']);
    expect(statuses(await twice(running.port, live, `GET /live HTTP/1.1\r\nHost: localhost\r\nX-Long: ${'a'.repeat(17 * 1024)}\r\n\r\n`))).toEqual(['200', '431']);
    await running.close();
    await node.close();
  });
});

/** The files that `npm run build` compiles from ui/server and serve.js reaches: a literal list. */
const REACHED = ['adminProxy.js', 'paths.js', 'places.js', 'refusal.js', 'serve.js', 'served.js', 'session.js', 'uiPort.js'];

/** The built-ins of Node they may import. */
const BUILT_INS = ['node:crypto', 'node:fs', 'node:http', 'node:https', 'node:net', 'node:path', 'node:stream', 'node:stream/web', 'node:tls', 'node:url', 'node:zlib'];

let compiled: string | undefined;

/** Compiles the server as `npm run build` does, once, into a folder of its own, and gives that folder. */
function emitted(): string {
  if (compiled === undefined) {
    compiled = mkdtempSync(join(tmpdir(), 'rail8-server-build-'));
    execFileSync(process.execPath, [join(ui, 'node_modules', 'typescript', 'bin', 'tsc'), '-p', join(ui, 'tsconfig.server.json'), '--outDir', compiled]);
  }
  return compiled;
}

afterAll(() => {
  if (compiled !== undefined) rmSync(compiled, { recursive: true, force: true });
});

/** The code of an emitted file without its comments. */
function codeOf(name: string): string {
  return readFileSync(join(emitted(), name), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|\s)\/\/.*$/gm, '$1');
}

describe('what serve.js reaches', () => {
  it('is a literal list of files compiled from ui/server and of built-ins of Node, never a process, a worker or a package', () => {
    const files = new Set<string>();
    const builtIns = new Set<string>();
    const walk = (name: string) => {
      if (files.has(name)) return;
      files.add(name);
      const code = codeOf(name);
      for (const [, imported] of [...code.matchAll(/^\s*(?:import|export)\b[^'"]*?\bfrom\s+['"]([^'"]+)['"]|^\s*import\s+['"]([^'"]+)['"]/gm)].map((m) => [m[0], m[1] ?? m[2]])) {
        if (imported === undefined) continue;
        if (imported.startsWith('node:')) builtIns.add(imported);
        else if (imported.startsWith('./') && !imported.slice(2).includes('/')) walk(imported.slice(2));
        else throw new Error(`${name} imports ${imported}`);
      }
      expect(code, name).not.toMatch(/\brequire\s*\(|\bimport\s*\(/);
    };
    walk('serve.js');
    expect([...files].sort()).toEqual(REACHED);
    expect(readdirSync(emitted()).sort()).toEqual(REACHED);
    expect([...builtIns].sort().filter((builtIn) => !BUILT_INS.includes(builtIn))).toEqual([]);
    expect(BUILT_INS).not.toContain('node:child_process');
    expect(BUILT_INS).not.toContain('node:worker_threads');
  }, 60_000);

  it('keeps the handler free of the file system, the process, fetch and a listener', () => {
    expect(codeOf('served.js')).not.toMatch(/node:fs|\bprocess\b|\bfetch\b|createServer|\.listen\(/);
  }, 60_000);

  it('names the global fetch once, in its start; the shared files name it only as the default of a send that the start gives', () => {
    const named = REACHED.flatMap((name) => [...codeOf(name).matchAll(/(?<![.\w'-])fetch\b.{0,12}/g)].map((found) => `${name}: ${found[0]}`));
    expect(named).toEqual(['serve.js: fetch,', 'session.js: fetch) {', 'session.js: fetch;']);
  }, 60_000);
});

describe('bin/rail8-ui', () => {
  let tree: string;
  const children: ChildProcess[] = [];
  let node: FakeNode;

  beforeAll(() => {
    // the launcher, the files of the list and a page, laid out as in the repository
    tree = mkdtempSync(join(tmpdir(), 'rail8-launcher-'));
    mkdirSync(join(tree, 'bin'));
    mkdirSync(join(tree, 'ui', 'server-build'), { recursive: true });
    mkdirSync(join(tree, 'ui', 'dist'));
    copyFileSync(join(repository, 'bin', 'rail8-ui'), join(tree, 'bin', 'rail8-ui'));
    for (const name of REACHED) copyFileSync(join(emitted(), name), join(tree, 'ui', 'server-build', name));
    copyFileSync(join(ui, 'package.json'), join(tree, 'ui', 'package.json'));
    writeFileSync(join(tree, 'ui', 'dist', 'index.html'), '<!doctype html><title>Rail8</title>');
  });

  afterAll(() => {
    rmSync(tree, { recursive: true, force: true });
  });

  afterEach(async () => {
    for (const child of children.splice(0)) child.kill('SIGKILL');
    await node?.close();
  });

  /** A port free now. */
  async function freePort(): Promise<number> {
    const server = createServer();
    await new Promise<void>((done) => server.listen(0, '127.0.0.1', done));
    const { port } = server.address() as AddressInfo;
    await new Promise((done) => server.close(done));
    return port;
  }

  /** Runs `command` with `args` and the environment `env` only, and gives its first line on stdout, or its exit and stderr. */
  function run(command: string, args: string[], env: Record<string, string>): Promise<{ started: string } | { exit: number | null; stderr: string }> {
    const child = spawn(command, args, { env: { PATH: process.env.PATH ?? '', ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
    children.push(child);
    let stdout = '';
    let stderr = '';
    return new Promise((done) => {
      child.stdout?.on('data', (chunk: Buffer) => {
        stdout += chunk.toString('utf8');
        if (stdout.includes('\n')) done({ started: stdout.split('\n')[0]! });
      });
      child.stderr?.on('data', (chunk: Buffer) => (stderr += chunk.toString('utf8')));
      child.on('exit', (exit) => done({ exit, stderr }));
    });
  }

  it('starts the server under the permission model with its exact flags; the node sees the session and nothing else; SIGTERM stops it', async () => {
    node = await fakeNode();
    const port = await freePort();
    const started = await run(join(tree, 'bin', 'rail8-ui'), [], { RAIL8_UI_ORIGIN: 'https://ui.example', RAIL8_UI_PORT: String(port), RAIL8_ADMIN_URL: node.origin });
    expect(started).toEqual({ started: expect.stringContaining('"event":"started"') });
    const base = `http://127.0.0.1:${port}`;
    expect((await ask(base, 'GET', '/live')).body).toBe('{"status":"UP"}');
    expect((await ask(base, 'GET', '/')).body).toBe('<!doctype html><title>Rail8</title>');
    const me = await ask(base, 'GET', '/admin/me', { 'sec-fetch-site': 'same-origin', cookie: `__Host-rail8-session=${NODE_SESSION}` });
    expect(me.status).toBe(200);
    await ask(base, 'POST', '/session', { 'sec-fetch-site': 'same-origin', 'content-type': 'application/json' }, '{"name":"anna","password":"pw"}');
    expect(node.seen.map((seen) => [seen.url, seen.headers.authorization])).toEqual([['/admin/me', `Bearer ${NODE_SESSION}`], ['/admin/sessions', undefined]]);
    const child = children[0]!;
    const stopped = new Promise<number | null>((done) => child.on('exit', done));
    child.kill('SIGTERM');
    expect(await stopped).toBe(0);
  }, 30_000);

  it('starts the redirect from plain HTTP beside its own certificate, sending the browser to the origin', async () => {
    node = await fakeNode();
    const [port, redirectPort] = [await freePort(), await freePort()];
    const started = await run(join(tree, 'bin', 'rail8-ui'), [], {
      RAIL8_UI_ORIGIN: `https://localhost:${port}`, RAIL8_UI_PORT: String(port), RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key, RAIL8_UI_REDIRECT_PORT: String(redirectPort), RAIL8_ADMIN_URL: node.origin,
    });
    expect(started).toEqual({ started: expect.stringContaining(`"redirect":"127.0.0.1:${redirectPort}"`) });
    const answer = await ask(`http://127.0.0.1:${redirectPort}`, 'GET', '/admin/me?x=1', { cookie: `__Host-rail8-session=${NODE_SESSION}` });
    expect([answer.status, answer.headers.location]).toEqual([308, `https://localhost:${port}/admin/me?x=1`]);
    expect(node.seen).toEqual([]);
  }, 30_000);

  it('starts through a symbolic link to the installation, granting the real paths', async () => {
    node = await fakeNode();
    const port = await freePort();
    const linked = join(mkdtempSync(join(tmpdir(), 'rail8-linked-')), 'rail8');
    symlinkSync(tree, linked);
    try {
      const started = await run(join(linked, 'bin', 'rail8-ui'), [], { RAIL8_UI_ORIGIN: 'https://ui.example', RAIL8_UI_PORT: String(port), RAIL8_ADMIN_URL: node.origin });
      expect(started).toEqual({ started: expect.stringContaining('"event":"started"') });
      expect((await ask(`http://127.0.0.1:${port}`, 'GET', '/')).body).toBe('<!doctype html><title>Rail8</title>');
    } finally {
      rmSync(dirname(linked), { recursive: true, force: true });
    }
  }, 30_000);

  it('passes on only the variables the server reads and NODE_ENV, each file by its canonical path, which it alone grants', async () => {
    node = await fakeNode();
    const port = await freePort();
    // a node on PATH that writes down its environment and flags when it starts the server, then runs the real one; its
    // shell adds PWD of its own, which it leaves out
    const bin = mkdtempSync(join(tmpdir(), 'rail8-fake-node-'));
    const seen = join(bin, 'seen');
    writeFileSync(join(bin, 'node'), `#!/bin/sh\ncase $* in *serve.js) /usr/bin/env -u PWD > '${seen}.env'; printf '%s\\n' "$@" > '${seen}.args' ;; esac\nexec '${process.execPath}' "$@"\n`, { mode: 0o755 });
    const linked = join(bin, 'certificate.pem');
    symlinkSync(cert, linked);
    try {
      const started = await run(join(tree, 'bin', 'rail8-ui'), [], {
        PATH: `${bin}:${process.env.PATH ?? ''}`, RAIL8_UI_ORIGIN: `https://localhost:${port}`, RAIL8_UI_PORT: String(port), RAIL8_UI_TLS_CERT: linked, RAIL8_UI_TLS_KEY: key,
        RAIL8_UI_HSTS: '', RAIL8_ADMIN_URL: node.origin, NODE_ENV: 'production', NODE_OPTIONS: '--max-old-space-size=200', RAIL8_OTHER: 'x', HOME: '/home/someone', LANG: 'C.UTF-8',
      });
      expect(started).toEqual({ started: expect.stringContaining('"https":"certificate"') });
      const real = realpathSync(tree);
      expect(readFileSync(`${seen}.env`, 'utf8').split('\n').filter(Boolean).sort()).toEqual([
        'NODE_ENV=production', `RAIL8_ADMIN_URL=${node.origin}`, 'RAIL8_UI_HSTS=', `RAIL8_UI_ORIGIN=https://localhost:${port}`, `RAIL8_UI_PORT=${port}`, `RAIL8_UI_TLS_CERT=${cert}`, `RAIL8_UI_TLS_KEY=${key}`,
      ]);
      expect(readFileSync(`${seen}.args`, 'utf8').split('\n').filter(Boolean)).toEqual([
        '--permission', `--allow-fs-read=${real}/ui/server-build`, `--allow-fs-read=${real}/ui/dist`, `--allow-fs-read=${cert}`, `--allow-fs-read=${key}`, `${real}/ui/server-build/serve.js`,
      ]);
    } finally {
      rmSync(bin, { recursive: true, force: true });
    }
  }, 30_000);

  it.each<[string, string[], Record<string, string>, string]>([
    ['without the permission model', [], {}, "Node's permission model is off"],
    ['with a process allowed', ['--permission', '--allow-fs-read=SERVER', '--allow-fs-read=SCREENS', '--allow-child-process'], {}, 'start a process or a worker'],
    ['with a flag off the list', ['--permission', '--allow-fs-read=SERVER', '--allow-fs-read=SCREENS', '--no-warnings'], {}, NOT_EXACT],
    ['with a read off the set', ['--permission', '--allow-fs-read=SERVER', '--allow-fs-read=SCREENS', '--allow-fs-read=/etc'], {}, NOT_EXACT],
    ['without the read of the screens', ['--permission', '--allow-fs-read=SERVER'], {}, NOT_EXACT],
    ['with reads of every file', ['--permission', '--allow-fs-read=*'], {}, "Node's permission model lets this server read every file"],
    ['with a NODE_ variable off the list', ['--permission', '--allow-fs-read=SERVER', '--allow-fs-read=SCREENS'], { NODE_OPTIONS: '--max-old-space-size=200' }, 'NODE_OPTIONS is set'],
    ['with a file by a path that is not its own', ['--permission', '--allow-fs-read=SERVER', '--allow-fs-read=SCREENS', '--allow-fs-read=LINKED'], { RAIL8_ADMIN_CA: 'LINKED' }, 'RAIL8_ADMIN_CA is not the canonical path of a file'],
    ['with a file it may not read', ['--permission', '--allow-fs-read=SERVER', '--allow-fs-read=SCREENS', '--allow-fs-read=LINKED'], { RAIL8_ADMIN_CA: 'CERT' }, 'RAIL8_ADMIN_CA names a file that cannot be read'],
  ])('refuses to start %s: one line on stderr, exit 1', async (_, flagsGiven, env, refused) => {
    const server = realpathSync(join(tree, 'ui', 'server-build'));
    const linked = join(tree, 'linked.pem');
    if (!existsSync(linked)) symlinkSync(cert, linked);
    const named = (text: string) => text.replace('SERVER', server).replace('SCREENS', join(server, '..', 'dist')).replace('LINKED', linked).replace('CERT', cert);
    env = Object.fromEntries(Object.entries(env).map(([name, value]) => [name, named(value)]));
    const args = [...flagsGiven.map(named), join(server, 'serve.js')];
    const ended = await run(process.execPath, args, { RAIL8_UI_ORIGIN: 'https://ui.example', RAIL8_UI_PORT: String(await freePort()), ...env });
    // Node may warn about a flag first; the server's refusal is one line of its own
    expect(ended).toEqual({ exit: 1, stderr: expect.stringContaining(refused) });
    expect((ended as { stderr: string }).stderr.split('\n').filter((line) => line.startsWith('rail8-ui does not start: '))).toHaveLength(1);
  }, 30_000);
});
