import { createHash, createPrivateKey, X509Certificate } from 'node:crypto';
import { closeSync, lstatSync, openSync, readdirSync, readFileSync, readSync, realpathSync, statSync } from 'node:fs';
import { createServer as createHttpServer, type IncomingMessage, type Server, type ServerOptions, type ServerResponse } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { isIP, type Socket } from 'node:net';
import { dirname, extname, join, relative, sep } from 'node:path';
import { fileURLToPath } from 'node:url';
import { brotliCompressSync, constants, gzipSync } from 'node:zlib';
import { adminProxy, nodeOf, trustAdminCa } from './adminProxy.ts';
import { placesOf, type Timer } from './places.ts';
import { refusalBody } from './refusal.ts';
import { FIXED_HEADERS, redirected, refusalCounter, served, type Encoded, type Screen } from './served.ts';
import { loopbackHost, uiSession, type Mode } from './session.ts';
import { uiPort } from './uiPort.ts';

// The entry of the UI's server outside development: it reads its environment and its files once, makes its listener
// and its one client of the node, and serves the built screens, the session's routes and the `/admin` proxy. It is
// started by bin/rail8-ui, under Node's permission model with reads only.

type Env = Readonly<Record<string, string | undefined>>;

/** What the server starts with: the one origin browsers open, its listener, how HTTPS comes to be, and the node. */
export interface Config {
  /** The origin browsers open: `https://host[:port]`. */
  origin: string;
  /** The listener's host, an IP literal or `localhost`, and its port. */
  host: string;
  port: number;
  /** How HTTPS comes to be: this server's own certificate, a proxy on the same machine, or a proxy the operator vouches for. */
  https: { kind: 'certificate'; cert: Buffer; key: Buffer; certificate: X509Certificate } | { kind: 'loopback' } | { kind: 'off' };
  /** The value of the `Strict-Transport-Security` every answer of the listener carries; none when undefined. */
  hsts?: string;
  /** The port of the redirect from plain HTTP to the origin, on the listener's host; undefined when there is none. */
  redirectPort?: number;
  /** The node's admin API, its origin alone. */
  node: string;
  /** Whether RAIL8_ADMIN_TLS=off. */
  nodeTlsOff: boolean;
}

/** Node's permission model as `process.permission` gives it; undefined when it is off. */
export interface Permission {
  has(scope: string, reference?: string): boolean;
}

/** Why the server does not start; its message names the variable, never a value. */
export class StartRefused extends Error {}

/** The session mode of this server: the cookie of an HTTPS origin, always. */
const MODE: Mode = { kind: 'session', cookie: '__Host-rail8-session', secure: true };

/** The most bytes of RAIL8_UI_TLS_CERT and RAIL8_UI_TLS_KEY each. */
export const PEM_MAX_BYTES = 64 * 1024;

/** The most files of the screens, and the most bytes of them together, each file's compressed forms counted with it. */
export const SCREENS_MAX_FILES = 2_000;
export const SCREENS_MAX_BYTES = 64 * 1024 * 1024;

/** The fewest bytes of a text file of the screens that is held compressed: below it the saving is a fraction of one packet. */
export const COMPRESSED_MIN_BYTES = 512;

/** The listener's limits. */
export const LIMITS = {
  connections: 1_024,
  headerBytes: 16 * 1024,
  headersMs: 10_000,
  requestMs: 30_000,
  idleMs: 65_000,
  handshakeMs: 10_000,
  stopMs: 10_000,
} as const;

/** The variables of the environment this server reads; every other is left unread, but for the names of `NODE_` ones. */
export const READ = [
  'RAIL8_UI_ORIGIN',
  'RAIL8_UI_HOST',
  'RAIL8_UI_PORT',
  'RAIL8_UI_TLS_CERT',
  'RAIL8_UI_TLS_KEY',
  'RAIL8_UI_TLS',
  'RAIL8_UI_HSTS',
  'RAIL8_UI_REDIRECT_PORT',
  'RAIL8_ADMIN_URL',
  'RAIL8_ADMIN_TLS',
  'RAIL8_ADMIN_CA',
  'RAIL8_TOKEN',
  'RAIL8_ADMIN_TOKEN',
  'RAIL8_WORKSPACE',
] as const;

/** The `Strict-Transport-Security` of each value of RAIL8_UI_HSTS: a year, or zero, which makes a browser drop the policy. */
const HSTS: Readonly<Record<string, string>> = { on: 'max-age=31536000', retire: 'max-age=0' };

/** The `NODE_` variables the process may start with. */
const NODE_VARIABLES = new Set(['NODE_ENV', 'NODE_VERSION']);

/** The oldest Node this server starts on: the first that can replace the default list of trusted certificates. */
const OLDEST_NODE = [22, 19] as const;

/** The types of the screens' files, by extension: a closed table. */
export const TYPES: Readonly<Record<string, string>> = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.txt': 'text/plain; charset=utf-8',
};

/** The extensions of the screens' text files, which are held compressed; the others are compressed already or tiny. */
const TEXT = new Set(['.html', '.js', '.css', '.json', '.svg', '.txt']);

/** The `ETag` of `bytes`: their SHA-256. */
const etagOf = (bytes: Buffer) => `"${createHash('sha256').update(bytes).digest('base64url')}"`;

/**
 * A file of extension `extension` in Brotli and in gzip, Brotli first, each kept only when it is smaller: nothing for a
 * file that is not text or has fewer than {@link COMPRESSED_MIN_BYTES} bytes. Brotli runs at quality 9, since 11 takes
 * several times longer for files a few percent smaller; gzip at level 9. Each form is copied to its own length: zlib
 * hands back a view of a larger buffer.
 */
function encodedOf(extension: string, content: Buffer): Encoded[] {
  if (!TEXT.has(extension) || content.length < COMPRESSED_MIN_BYTES) return [];
  const br = brotliCompressSync(content, {
    params: { [constants.BROTLI_PARAM_QUALITY]: 9, [constants.BROTLI_PARAM_MODE]: constants.BROTLI_MODE_TEXT, [constants.BROTLI_PARAM_SIZE_HINT]: content.length },
  });
  const gzip = gzipSync(content, { level: 9 });
  return [
    { coding: 'br' as const, bytes: br },
    { coding: 'gzip' as const, bytes: gzip },
  ]
    .filter((form) => form.bytes.length < content.length)
    .map((form) => ({ ...form, bytes: Buffer.from(form.bytes), etag: etagOf(form.bytes) }));
}

/** The running file's folder (`ui/server-build` when started by bin/rail8-ui, `ui/server` in tests) and the built screens, `ui/dist`. */
export const SERVER_DIR = dirname(fileURLToPath(import.meta.url));
export const SCREENS_DIR = join(SERVER_DIR, '..', 'dist');

/** A variable's value, trimmed; undefined when it is unset or blank. */
const valueOf = (env: Env, name: (typeof READ)[number]) => {
  const value = env[name]?.trim();
  return value === undefined || value === '' ? undefined : value;
};

/** At most `max` bytes of the file `path`, which `variable` names; it throws when there are more or it cannot be read. */
function boundedRead(path: string, max: number, variable: string): Buffer {
  const buffer = Buffer.alloc(max + 1);
  let length = 0;
  let fd: number;
  try {
    fd = openSync(path, 'r');
  } catch {
    throw new StartRefused(`${variable} names a file that cannot be read`);
  }
  try {
    for (let read = -1; read !== 0 && length < buffer.length; length += read) read = readSync(fd, buffer, length, buffer.length - length, null);
  } catch {
    throw new StartRefused(`${variable} names a file that cannot be read`);
  } finally {
    closeSync(fd);
  }
  if (length > max) throw new StartRefused(`${variable} names a file of more than ${max} bytes`);
  return buffer.subarray(0, length);
}

/** The certificate and key of RAIL8_UI_TLS_CERT and RAIL8_UI_TLS_KEY; it throws unless the key is the first certificate's. */
function certificateOf(certPath: string, keyPath: string): { cert: Buffer; key: Buffer; certificate: X509Certificate } {
  const cert = boundedRead(certPath, PEM_MAX_BYTES, 'RAIL8_UI_TLS_CERT');
  const key = boundedRead(keyPath, PEM_MAX_BYTES, 'RAIL8_UI_TLS_KEY');
  let certificate: X509Certificate;
  try {
    certificate = new X509Certificate(cert);
  } catch {
    throw new StartRefused('RAIL8_UI_TLS_CERT holds no PEM certificate');
  }
  let matches: boolean;
  try {
    matches = certificate.checkPrivateKey(createPrivateKey(key));
  } catch {
    throw new StartRefused('RAIL8_UI_TLS_KEY holds no PEM private key');
  }
  if (!matches) throw new StartRefused("RAIL8_UI_TLS_KEY is not the key of RAIL8_UI_TLS_CERT's first certificate");
  return { cert, key, certificate };
}

/**
 * `path`, which the file variable `variable` names, when it is the canonical path of a regular file: absolute, with no
 * symbolic link, no `.` or `..` segment and no `//`, and without `*`, which Node's permission model reads as a wildcard.
 * Under that model it is resolved only when it is granted. It throws a {@link StartRefused} otherwise.
 */
function canonicalFile(path: string, variable: string): string {
  let resolved: string;
  let file: boolean;
  try {
    resolved = realpathSync.native(path);
    file = statSync(path).isFile();
  } catch {
    throw new StartRefused(`${variable} names a file that cannot be read`);
  }
  if (resolved !== path || !file || path.includes('*')) throw new StartRefused(`${variable} is not the canonical path of a file: start this server through bin/rail8-ui, which resolves it`);
  return path;
}

/** Whether the running Node is at least {@link OLDEST_NODE}. */
function recentEnough(version: string): boolean {
  const [major = 0, minor = 0] = version.split('.').map(Number);
  return major > OLDEST_NODE[0] || (major === OLDEST_NODE[0] && minor >= OLDEST_NODE[1]);
}

/**
 * The server's configuration, from its environment, Node's permission model and the flags Node was started with. It
 * reads only the variables of {@link READ}, and the names of the others. It throws a {@link StartRefused}, which names
 * the variable and never a value, so nothing listens and nothing was sent, when:
 *
 * 1. RAIL8_TOKEN, RAIL8_ADMIN_TOKEN or RAIL8_WORKSPACE is set and not blank;
 * 2. RAIL8_UI_ORIGIN is unset, not `https:`, or not exactly an origin as the URL parser writes one;
 * 3. RAIL8_UI_TLS is neither `off` nor unset, or `off` with a certificate; one of RAIL8_UI_TLS_CERT and RAIL8_UI_TLS_KEY
 *    lacks the other; a file cannot be read, passes {@link PEM_MAX_BYTES}, holds no PEM, or the key is not the first
 *    certificate's; without a certificate and without `off` the host is not loopback; RAIL8_UI_HSTS is neither `on`,
 *    `retire` nor unset; RAIL8_UI_HOST is no IP literal and not `localhost`; RAIL8_UI_PORT is no port;
 *    RAIL8_UI_REDIRECT_PORT is set without a certificate, is no port, or is RAIL8_UI_PORT;
 * 4. `nodeOf` or `trustAdminCa` refuses; RAIL8_ADMIN_URL carries a path other than `/`, a query or a user;
 * 5. Node is older than 22.19; the permission model is off, or grants starting a process or a worker, a write to the
 *    server's or the screens' files, or reads of every file; a variable whose name begins `NODE_` other than `NODE_ENV`
 *    and `NODE_VERSION` is set;
 * 6. RAIL8_UI_TLS_CERT, RAIL8_UI_TLS_KEY or RAIL8_ADMIN_CA is not the canonical path of a regular file, without `*`;
 *    Node's flags are not exactly `--permission` followed by `--allow-fs-read=<path>` of the server's folder, the
 *    screens' folder and each file of those three that is set, in that order.
 *
 * With RAIL8_ADMIN_CA it makes that file's certificates the only ones the process's calls to the node trust.
 */
export function configOf(env: Env, permission: Permission | undefined, execArgv: readonly string[], version = process.versions.node): Config {
  for (const name of ['RAIL8_TOKEN', 'RAIL8_ADMIN_TOKEN', 'RAIL8_WORKSPACE'] as const) {
    if (valueOf(env, name) !== undefined) throw new StartRefused(`${name} is set: this server holds no token and no working folder`);
  }
  if (!recentEnough(version)) throw new StartRefused(`Node ${OLDEST_NODE.join('.')} or newer is needed`);
  if (permission === undefined) throw new StartRefused("Node's permission model is off: start this server through bin/rail8-ui");
  if (permission.has('child') || permission.has('worker')) throw new StartRefused("Node's permission model lets this server start a process or a worker");
  if (permission.has('fs.write', SERVER_DIR) || permission.has('fs.write', SCREENS_DIR)) throw new StartRefused("Node's permission model lets this server write its own files");
  if (permission.has('fs.read')) throw new StartRefused("Node's permission model lets this server read every file");
  for (const name of Object.keys(env)) {
    if (name.startsWith('NODE_') && !NODE_VARIABLES.has(name)) throw new StartRefused(`${name} is set: this server starts with no NODE_ variable but NODE_ENV and NODE_VERSION`);
  }

  const origin = valueOf(env, 'RAIL8_UI_ORIGIN');
  if (origin === undefined) throw new StartRefused('RAIL8_UI_ORIGIN is not set: it names the one origin browsers open, https://host[:port]');
  let originUrl: URL | undefined;
  try {
    originUrl = new URL(origin);
  } catch {
    originUrl = undefined;
  }
  if (originUrl === undefined || originUrl.protocol !== 'https:' || originUrl.origin !== origin) {
    throw new StartRefused('RAIL8_UI_ORIGIN is not an https: origin written as the URL parser writes one, https://host[:port]');
  }

  const host = valueOf(env, 'RAIL8_UI_HOST') ?? '127.0.0.1';
  if (host !== 'localhost' && isIP(host) === 0) throw new StartRefused('RAIL8_UI_HOST is no IP literal and not localhost');
  let port: number;
  try {
    port = uiPort(env.RAIL8_UI_PORT ?? '8443');
  } catch {
    throw new StartRefused('RAIL8_UI_PORT must be an integer from 1 to 65535');
  }

  const tls = valueOf(env, 'RAIL8_UI_TLS');
  if (tls !== undefined && tls !== 'off') throw new StartRefused('RAIL8_UI_TLS must be off or not set');
  const certPath = valueOf(env, 'RAIL8_UI_TLS_CERT');
  const keyPath = valueOf(env, 'RAIL8_UI_TLS_KEY');
  if ((certPath === undefined) !== (keyPath === undefined)) throw new StartRefused('RAIL8_UI_TLS_CERT and RAIL8_UI_TLS_KEY are set together or not at all');
  if (tls === 'off' && certPath !== undefined) throw new StartRefused('RAIL8_UI_TLS=off is set with RAIL8_UI_TLS_CERT: choose one');
  let https: Config['https'];
  if (certPath !== undefined && keyPath !== undefined) https = { kind: 'certificate', ...certificateOf(certPath, keyPath) };
  else if (tls === 'off') https = { kind: 'off' };
  else if (loopbackHost(host)) https = { kind: 'loopback' };
  else throw new StartRefused('RAIL8_UI_HOST is not loopback, and there is neither RAIL8_UI_TLS_CERT nor RAIL8_UI_TLS=off');
  const hsts = valueOf(env, 'RAIL8_UI_HSTS');
  if (hsts !== undefined && !Object.hasOwn(HSTS, hsts)) throw new StartRefused('RAIL8_UI_HSTS must be on, retire or not set');
  const redirect = valueOf(env, 'RAIL8_UI_REDIRECT_PORT');
  let redirectPort: number | undefined;
  if (redirect !== undefined) {
    if (https.kind !== 'certificate') throw new StartRefused('RAIL8_UI_REDIRECT_PORT is set without RAIL8_UI_TLS_CERT: behind a proxy, the proxy answers plain HTTP');
    try {
      redirectPort = uiPort(redirect);
    } catch {
      throw new StartRefused('RAIL8_UI_REDIRECT_PORT must be an integer from 1 to 65535');
    }
    if (redirectPort === port) throw new StartRefused('RAIL8_UI_REDIRECT_PORT is the port of RAIL8_UI_PORT: the redirect listens on a port of its own');
  }

  let target: string;
  try {
    target = nodeOf(env).target;
  } catch {
    throw new StartRefused('RAIL8_ADMIN_URL and RAIL8_ADMIN_TLS name no node this server may call: an http or https URL, plain HTTP on loopback only unless RAIL8_ADMIN_TLS=off');
  }
  const node = new URL(target);
  if (node.pathname !== '/' || node.search !== '' || node.username !== '' || node.password !== '') {
    throw new StartRefused('RAIL8_ADMIN_URL carries a path, a query or a user: it is the node\'s origin alone');
  }
  try {
    trustAdminCa(env);
  } catch {
    throw new StartRefused('RAIL8_ADMIN_CA cannot be trusted: a readable file of at most 65536 bytes that holds a PEM certificate, on Node 22.19 or newer');
  }
  const files = (['RAIL8_UI_TLS_CERT', 'RAIL8_UI_TLS_KEY', 'RAIL8_ADMIN_CA'] as const).flatMap((name) => {
    const path = valueOf(env, name);
    return path === undefined ? [] : [canonicalFile(path, name)];
  });
  const grants = ['--permission', ...[SERVER_DIR, SCREENS_DIR, ...files].map((path) => `--allow-fs-read=${path}`)];
  if (execArgv.length !== grants.length || execArgv.some((flag, at) => flag !== grants[at])) {
    throw new StartRefused('Node was started with flags other than exactly --permission and the reads of its folders and files: start this server through bin/rail8-ui');
  }
  return {
    origin,
    host,
    port,
    https,
    ...(hsts === undefined ? {} : { hsts: HSTS[hsts] }),
    ...(redirectPort === undefined ? {} : { redirectPort }),
    node: node.origin,
    nodeTlsOff: valueOf(env, 'RAIL8_ADMIN_TLS') === 'off',
  };
}

/**
 * The built screens in `dir`, read once: each file by its path as the URL parser writes it, `/index.html` among them,
 * with its type from {@link TYPES}, its bytes, the SHA-256 of them as its `ETag`, whether it is under `/assets/`,
 * whose names change with their contents, and its compressed forms. It throws a {@link StartRefused} when `dir` has no
 * `index.html`, holds a symbolic link or a file of another type, or passes {@link SCREENS_MAX_FILES} files or
 * `maxBytes` bytes, the compressed forms counted.
 */
export function screensOf(dir: string, maxBytes = SCREENS_MAX_BYTES): ReadonlyMap<string, Screen> {
  const screens = new Map<string, Screen>();
  let bytes = 0;
  const walk = (folder: string) => {
    let entries;
    try {
      if (lstatSync(folder).isSymbolicLink()) throw new StartRefused('the screens hold a symbolic link');
      entries = readdirSync(folder, { withFileTypes: true });
    } catch (failed) {
      if (failed instanceof StartRefused) throw failed;
      throw new StartRefused('the screens cannot be read: build them with npm run build');
    }
    for (const entry of entries) {
      const path = join(folder, entry.name);
      if (entry.isSymbolicLink()) throw new StartRefused('the screens hold a symbolic link');
      if (entry.isDirectory()) {
        walk(path);
        continue;
      }
      const type = TYPES[extname(entry.name).toLowerCase()];
      if (!entry.isFile() || type === undefined) throw new StartRefused('the screens hold a file of a type this server does not serve');
      if (screens.size + 1 > SCREENS_MAX_FILES) throw new StartRefused(`the screens pass ${SCREENS_MAX_FILES} files`);
      const content = readFileSync(path);
      const count = (length: number) => {
        bytes += length;
        if (bytes > maxBytes) throw new StartRefused(`the screens pass ${maxBytes} bytes`);
      };
      count(content.length);
      const encoded = encodedOf(extname(entry.name).toLowerCase(), content);
      for (const form of encoded) count(form.bytes.length);
      const name = new URL(`/${relative(dir, path).split(sep).join('/')}`, 'https://screens.invalid').pathname;
      screens.set(name, { type, bytes: content, etag: etagOf(content), immutable: name.startsWith('/assets/'), encoded });
    }
  };
  walk(dir);
  if (!screens.has('/index.html')) throw new StartRefused('the screens have no index.html: build them with npm run build');
  return screens;
}

/** What {@link serve} takes from outside: the node's client, the deadlines and waits, the clock, and the log. */
export interface ServeDeps {
  send: typeof fetch;
  deadline: (ms: number) => AbortSignal;
  timer: Timer;
  now: () => Date;
  log: (line: string) => void;
}

/** The answer to a request Node's parser refused, written on the socket as it is. */
function parserAnswer(error: NodeJS.ErrnoException, hsts: string | undefined): string {
  const [status, reason, code, text] =
    error.code === 'HPE_HEADER_OVERFLOW'
      ? [431, 'Request Header Fields Too Large', 'headers-too-large', `the request's head passes ${LIMITS.headerBytes} bytes`]
      : error.code === 'ERR_HTTP_REQUEST_TIMEOUT'
        ? [408, 'Request Timeout', 'request-timeout', 'the request did not arrive in time']
        : [400, 'Bad Request', 'bad-request', 'the request is not well-formed HTTP'];
  const body = JSON.stringify(refusalBody(code, text));
  const headers = { ...FIXED_HEADERS, ...(hsts === undefined ? {} : { 'strict-transport-security': hsts }) };
  const lines = [`HTTP/1.1 ${status} ${reason}`, 'content-type: application/json', `content-length: ${Buffer.byteLength(body)}`, 'connection: close'];
  for (const [name, value] of Object.entries(headers)) lines.push(`${name}: ${value}`);
  return `${lines.join('\r\n')}\r\n\r\n${body}`;
}

/**
 * The listener of `https`, not yet listening, with the limits of {@link LIMITS}: HTTPS only, TLS 1.2 at least, with a
 * certificate; plain HTTP otherwise. It never needs a `Host` header.
 */
export function listenerOf(https: Config['https'], answer: (req: IncomingMessage, res: ServerResponse) => void): Server {
  const options: ServerOptions = {
    maxHeaderSize: LIMITS.headerBytes,
    headersTimeout: LIMITS.headersMs,
    requestTimeout: LIMITS.requestMs,
    keepAliveTimeout: LIMITS.idleMs,
    connectionsCheckingInterval: 1_000,
    requireHostHeader: false,
  };
  const server: Server =
    https.kind === 'certificate'
      ? (createHttpsServer({ ...options, cert: https.cert, key: https.key, minVersion: 'TLSv1.2', handshakeTimeout: LIMITS.handshakeMs }, answer) as unknown as Server)
      : createHttpServer(options, answer);
  server.maxConnections = LIMITS.connections;
  return server;
}

/** The listener of the redirect from plain HTTP to `origin`, not yet listening: plain HTTP, with the limits of {@link LIMITS}. */
export function redirectListenerOf(origin: string): Server {
  return listenerOf({ kind: 'loopback' }, redirected(origin));
}

/** Binds `server` to `port` on `host`; it rejects with Node's error when the port cannot be bound. */
function listen(server: Server, port: number, host: string): Promise<void> {
  return new Promise<void>((bound, failed) => {
    server.once('error', failed);
    server.listen(port, host, () => {
      server.off('error', failed);
      bound();
    });
  });
}

/** The port `server` listens on, or `port` when it has no address. */
function portOf(server: Server, port: number): number {
  const address = server.address();
  return typeof address === 'object' && address !== null ? address.port : port;
}

/** The code and name of a failed call to the node, never its text. */
function causeOf(failed: unknown): { code?: string; name: string } {
  const error = failed instanceof Error ? failed : new Error('not an error');
  const cause = error.cause instanceof Error ? (error.cause as NodeJS.ErrnoException) : undefined;
  const code = cause?.code ?? (error as NodeJS.ErrnoException).code;
  return { ...(typeof code === 'string' ? { code } : {}), name: cause?.name ?? error.name };
}

/**
 * Starts the server of `config` over `screens`: its one client of the node, which calls only the node's origin and
 * follows no redirect, the admission of the places, the session's routes, the proxy and the handler, on a listener with
 * the limits of {@link LIMITS}. It logs `started`, a WARNING for each `off` and for a certificate that ends within 14
 * days or does not name the origin's host, and for each failed call to the node its host and the failure's code and
 * name. With a `redirectPort` it also listens there, on the same host, for the redirect from plain HTTP to the origin,
 * which reads no header and calls nothing. `close` stops taking connections on both, closes the idle ones, gives the
 * requests in flight {@link LIMITS.stopMs}, then closes every connection. It rejects when the port cannot be bound, and
 * with a {@link StartRefused} when the redirect's port cannot, then leaving no listener bound.
 */
export async function serve(
  config: Config & { screens: ReadonlyMap<string, Screen> },
  deps: ServeDeps,
): Promise<{ port: number; redirectPort?: number; close(): Promise<void> }> {
  const nodeHost = new URL(config.node).host;
  const send: typeof fetch = (input, init) => {
    const url = input instanceof URL || typeof input === 'string' ? new URL(input) : undefined;
    if (url === undefined || url.origin !== config.node) return Promise.reject(new Error('this server calls only the node'));
    return deps.send(url, { ...init, redirect: 'manual' });
  };
  const quiet = (failed: unknown) => deps.log(JSON.stringify({ level: 'WARNING', event: 'node-failed', node: nodeHost, ...causeOf(failed) }));
  const places = placesOf({ send, target: config.node, timer: deps.timer, deadline: deps.deadline, quiet });
  const origins = [config.origin];
  const session = uiSession({ mode: MODE, origins, target: config.node, send: places.send, deadline: deps.deadline, quiet });
  const proxy = adminProxy({ target: config.node, origins, send: places.send, deadline: deps.deadline, quiet });
  const handler = served({ origin: config.origin, screens: config.screens, session, proxy, places, log: deps.log });
  const answering = new WeakMap<Socket, ServerResponse>();
  const answer = (req: IncomingMessage, res: ServerResponse) => {
    answering.set(req.socket, res);
    if (config.hsts !== undefined) res.setHeader('strict-transport-security', config.hsts);
    handler(req, res);
  };

  const server = listenerOf(config.https, answer);
  const redirect = config.redirectPort === undefined ? undefined : redirectListenerOf(config.origin);
  const counted = refusalCounter(deps.log);
  const parserRefusal = (hsts: string | undefined) => (error: NodeJS.ErrnoException, socket: Socket) => {
    // a refusal follows a finished answer on a connection kept open; an answer on its way, or a connection that its
    // answer or its request closes, ends without one
    const last = answering.get(socket);
    const onItsWay = last !== undefined && last.headersSent && !last.writableEnded;
    if (error.code === 'ECONNRESET' || error.code === 'HPE_CLOSED_CONNECTION' || !socket.writable || onItsWay) {
      socket.destroy();
      return;
    }
    const raw = parserAnswer(error, hsts);
    const code = error.code === 'HPE_HEADER_OVERFLOW' ? 'headers-too-large' : error.code === 'ERR_HTTP_REQUEST_TIMEOUT' ? 'request-timeout' : 'bad-request';
    counted(code, code === 'headers-too-large' ? 431 : code === 'request-timeout' ? 408 : 400, '', '');
    socket.end(raw);
  };
  server.on('clientError', parserRefusal(config.hsts));
  redirect?.on('clientError', parserRefusal(undefined));

  await listen(server, config.port, config.host);
  const port = portOf(server, config.port);
  let redirectPort: number | undefined;
  if (redirect !== undefined && config.redirectPort !== undefined) {
    try {
      await listen(redirect, config.redirectPort, config.host);
    } catch (failed) {
      await new Promise((closed) => server.close(closed));
      const code = (failed as NodeJS.ErrnoException).code;
      throw new StartRefused(
        code === 'EADDRINUSE' ? 'RAIL8_UI_REDIRECT_PORT is in use' : code === 'EACCES' ? 'RAIL8_UI_REDIRECT_PORT cannot be bound: a port below 1024 needs the right to bind it' : 'RAIL8_UI_REDIRECT_PORT cannot be bound',
      );
    }
    redirectPort = portOf(redirect, config.redirectPort);
  }

  const warn = (event: string, message: string) => deps.log(JSON.stringify({ level: 'WARNING', event, message }));
  const certificate = config.https.kind === 'certificate' ? config.https.certificate : undefined;
  deps.log(
    JSON.stringify({
      level: 'INFO',
      event: 'started',
      origin: config.origin,
      listener: `${config.host}:${port}`,
      https: config.https.kind,
      ...(redirectPort === undefined ? {} : { redirect: `${config.host}:${redirectPort}` }),
      node: nodeHost,
      ...(certificate === undefined ? {} : { certificateEnds: new Date(certificate.validTo).toISOString() }),
    }),
  );
  if (config.https.kind === 'off') warn('tls-off', 'RAIL8_UI_TLS=off: what stands in front serves the origin\'s HTTPS, and the network from it to this listener is protected another way');
  if (config.nodeTlsOff) warn('admin-tls-off', 'RAIL8_ADMIN_TLS=off: the network to the node is protected another way');
  if (certificate !== undefined) {
    if (new Date(certificate.validTo).getTime() - deps.now().getTime() < 14 * 24 * 3_600_000) warn('certificate-ends', 'the certificate of RAIL8_UI_TLS_CERT ends within 14 days');
    const originHost = new URL(config.origin).hostname;
    const named = isIP(originHost.replace(/^\[|\]$/g, '')) === 0 ? certificate.checkHost(originHost) : certificate.checkIP(originHost.replace(/^\[|\]$/g, ''));
    if (named === undefined) warn('certificate-host', "the certificate of RAIL8_UI_TLS_CERT does not name the origin's host");
  }

  const listeners = redirect === undefined ? [server] : [server, redirect];
  return {
    port,
    ...(redirectPort === undefined ? {} : { redirectPort }),
    close: () =>
      new Promise<void>((closed) => {
        const cancel = deps.timer.after(LIMITS.stopMs, () => {
          for (const listener of listeners) listener.closeAllConnections();
        });
        let open = listeners.length;
        for (const listener of listeners) {
          listener.close(() => {
            open -= 1;
            if (open > 0) return;
            cancel();
            closed();
          });
          listener.closeIdleConnections();
        }
      }),
  };
}

/** Starts the server from this process: its refusal is one line on stderr and exit 1; `SIGTERM` stops it, exit 0. */
async function main(): Promise<void> {
  const log = (line: string) => process.stdout.write(`${line}\n`);
  let running: { port: number; close(): Promise<void> };
  try {
    const config = configOf(process.env, process.permission, process.execArgv);
    running = await serve(
      { ...config, screens: screensOf(SCREENS_DIR) },
      {
        send: fetch,
        deadline: (ms) => AbortSignal.timeout(ms),
        timer: {
          after: (ms, run) => {
            const timeout = setTimeout(run, ms);
            return () => clearTimeout(timeout);
          },
        },
        now: () => new Date(),
        log,
      },
    );
  } catch (failed) {
    const why = failed instanceof StartRefused ? failed.message : (failed as NodeJS.ErrnoException).code === 'EADDRINUSE' ? 'the port is in use' : 'the listener cannot be bound';
    process.stderr.write(`rail8-ui does not start: ${why}\n`);
    process.exit(1);
  }
  process.once('SIGTERM', () => {
    log(JSON.stringify({ level: 'INFO', event: 'stopping' }));
    void running.close().then(() => {
      log(JSON.stringify({ level: 'INFO', event: 'stopped' }));
      process.exit(0);
    });
  });
}

if (process.argv[1] !== undefined && fileURLToPath(import.meta.url) === process.argv[1]) void main();
