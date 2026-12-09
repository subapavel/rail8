import { X509Certificate } from 'node:crypto';
import { closeSync, openSync, readSync } from 'node:fs';
import type { IncomingHttpHeaders, IncomingMessage, ServerResponse } from 'node:http';
import { Readable, Transform } from 'node:stream';
import type { ReadableStream as WebReadableStream } from 'node:stream/web';
import tls from 'node:tls';
import { markRefusal, refusalBody, type RefusalValues } from './refusal.ts';
import { busy, foreign, isJson, isLoopbackName, isNoPlace, isSessionRefused, nodeFor, refusedSession } from './session.ts';

export { foreign } from './session.ts';

/** Where the proxy sends the UI's admin requests, and whom it lets through. */
export interface AdminProxyOptions {
  /**
   * The node's admin API, such as `http://127.0.0.1:8081`, read for its origin alone, so a closing `/` changes nothing;
   * a request keeps its path and query.
   */
  target: string;
  /** The server's own origins (scheme, host and port); a request with any other `Origin` is refused. */
  origins: readonly string[];
  /** The node's client; `fetch` by default. The credential is the session gate's, never the proxy's. */
  send?: typeof fetch;
  /**
   * Makes the signal that ends one call to the node after {@link PROXY_CALL_MS}, its answer's body included. Unset, a
   * call has no deadline of the proxy's own.
   */
  deadline?: (ms: number) => AbortSignal;
  /**
   * When set, a 502 names neither the node's host nor why the call failed, and each call that failed is handed here
   * instead. Unset, a 502 names the node and the failure.
   */
  quiet?: (failed: unknown) => void;
}

/** How long one call to the node through the proxy may take with a `deadline`: 11 minutes, above the 10 a git fetch of the node may be given. */
export const PROXY_CALL_MS = 660_000;

/** The most bytes of the body of a POST to a route its table does not name, and of a secret's create or overwrite. */
export const PROXY_BODY_MAX_BYTES = 64 * 1024;

/** The most bytes of the body of an import of the configuration, `POST /admin/config/import`: its files, as JSON. */
export const IMPORT_BODY_MAX_BYTES = 4 * 1024 * 1024;

/**
 * The methods and routes the proxy passes on, the first row that matches deciding, and the most bytes of a POST's body
 * on each: the node's own limit of that route. A route is the path's segments, where `{name}` is any one segment and a
 * closing `**` any number of them, none included. A GET's and a DELETE's body is never passed on. Every other method
 * and route is refused.
 */
const ROUTES: readonly { method: string; route: string; max: number }[] = [
  { method: 'GET', route: '/admin/**', max: 0 },
  { method: 'POST', route: '/admin/users/**', max: 4 * 1024 },
  { method: 'POST', route: '/admin/me/**', max: 4 * 1024 },
  { method: 'POST', route: '/admin/tokens/**', max: 4 * 1024 },
  { method: 'POST', route: '/admin/deploy', max: 4 * 1024 },
  { method: 'POST', route: '/admin/dlq/{id}/cancel', max: 8 * 1024 },
  { method: 'POST', route: '/admin/messages/{id}/cancel', max: 8 * 1024 },
  { method: 'POST', route: '/admin/secrets', max: 64 * 1024 },
  { method: 'POST', route: '/admin/secrets/{name}', max: 64 * 1024 },
  { method: 'POST', route: '/admin/config/import', max: IMPORT_BODY_MAX_BYTES },
  { method: 'POST', route: '/admin/config/**', max: 128 * 1024 },
  { method: 'POST', route: '/admin/**', max: PROXY_BODY_MAX_BYTES },
  { method: 'DELETE', route: '/admin/secrets/{name}', max: 0 },
  { method: 'DELETE', route: '/admin/packages/{name}', max: 0 },
];

/** Whether the path's `segments`, each decoded, match `route` of {@link ROUTES}. */
function matches(route: string, segments: readonly string[]): boolean {
  const parts = route.split('/').filter((part) => part !== '');
  for (const [i, part] of parts.entries()) {
    if (part === '**') return true;
    if (i >= segments.length || (!part.startsWith('{') && part !== segments[i])) return false;
  }
  return parts.length === segments.length;
}

/** The row of {@link ROUTES} that passes `method` on the path's decoded `segments`, or undefined. */
function rowOf(method: string, segments: readonly string[]) {
  return ROUTES.find((row) => row.method === method && matches(row.route, segments));
}

/** The path of `url` resolved as the URL parser resolves it, split into its segments, each percent-decoded, empty ones dropped; it throws when one does not decode. */
function segmentsOf(url: string): string[] {
  return new URL(url, 'http://localhost')
    .pathname.split('/')
    .filter((segment) => segment !== '')
    .map((segment) => decodeURIComponent(segment));
}

/** The most bytes of the body of a POST to `url`, as {@link ROUTES} gives them; {@link PROXY_BODY_MAX_BYTES} for a path that does not decode. */
export function bodyMax(url: string): number {
  try {
    return rowOf('POST', segmentsOf(url))?.max ?? PROXY_BODY_MAX_BYTES;
  } catch {
    return PROXY_BODY_MAX_BYTES;
  }
}

/** The most bytes RAIL8_ADMIN_CA may hold. */
export const CA_MAX_BYTES = 64 * 1024;

type Env = Readonly<Record<string, string | undefined>>;

/**
 * The node the development server calls, from its environment: RAIL8_ADMIN_URL, by default http://127.0.0.1:8081. It
 * is read on the server and never reaches the browser; the credential is the session gate's. It throws,
 * so the development server does not start and sends nothing, when RAIL8_ADMIN_URL is no http or https URL, when
 * RAIL8_ADMIN_TLS is neither `off` nor unset (empty counts as unset), or when the URL is plain `http://` to a host other
 * than loopback without RAIL8_ADMIN_TLS=off. Loopback is the host as the URL parser writes it, never resolved:
 * `localhost`, an IPv4 address in 127.0.0.0/8, or `[::1]`.
 */
export function nodeOf(env: Env): { target: string } {
  const target = env.RAIL8_ADMIN_URL ?? 'http://127.0.0.1:8081';
  const url = adminUrl(target);
  const off = tlsOff(env);
  if (url.protocol === 'http:' && !off && !isLoopbackName(url.hostname)) {
    throw new Error(
      `RAIL8_ADMIN_URL '${target}' is plain HTTP to a host other than loopback, so the UI server does not start and sends nothing: ` +
        'use https://, or RAIL8_ADMIN_TLS=off where the network to the node is protected another way',
    );
  }
  return { target };
}

/**
 * For an `https://` RAIL8_ADMIN_URL with RAIL8_ADMIN_CA set and not empty: makes the certificates of that PEM file (at
 * most {@link CA_MAX_BYTES} bytes) the only ones this process's TLS clients trust, `fetch` among them, in place of
 * Node's default list. Without it they trust that default list; RAIL8_ADMIN_TLS=off never turns the certificate's or the
 * host name's check off. Call it once, when the development server starts. It throws when the file does not exist,
 * cannot be read, is too large or holds no PEM certificate, and on a Node older than 22.19, which cannot replace the
 * default list.
 */
export function trustAdminCa(env: Env): void {
  const ca = env.RAIL8_ADMIN_CA;
  if (!ca || adminUrl(env.RAIL8_ADMIN_URL ?? 'http://127.0.0.1:8081').protocol !== 'https:') return;
  const pem = boundedRead(ca).toString('ascii');
  const certificates = pem.match(/-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\s]+-----END CERTIFICATE-----/g) ?? [];
  try {
    for (const certificate of certificates) new X509Certificate(certificate);
  } catch {
    certificates.length = 0;
  }
  if (certificates.length === 0) throw new Error(`RAIL8_ADMIN_CA holds no PEM certificate: ${ca}`);
  // Node 22.19 brought it: the typings name it on every 22, so the check is made on the module as it runs
  if (typeof (tls as Partial<typeof tls>).setDefaultCACertificates !== 'function') {
    throw new Error(`RAIL8_ADMIN_CA needs Node 22.19 or newer to be trusted; this is Node ${process.version}`);
  }
  tls.setDefaultCACertificates(certificates);
}

/** `target` parsed; it throws unless it is an http or https URL with a host. */
function adminUrl(target: string): URL {
  let url: URL;
  try {
    url = new URL(target);
  } catch {
    throw new Error(`RAIL8_ADMIN_URL '${target}' is not an http or https URL`);
  }
  if ((url.protocol !== 'http:' && url.protocol !== 'https:') || url.hostname === '') {
    throw new Error(`RAIL8_ADMIN_URL '${target}' is not an http or https URL`);
  }
  return url;
}

/** Whether RAIL8_ADMIN_TLS is `off`; it throws for any value but `off` and empty. */
function tlsOff(env: Env): boolean {
  const value = env.RAIL8_ADMIN_TLS ?? '';
  if (value !== '' && value !== 'off') throw new Error(`RAIL8_ADMIN_TLS must be off or not set, was '${value}'`);
  return value === 'off';
}

/** At most {@link CA_MAX_BYTES} bytes of the file `path`; it throws when there are more, or the file cannot be read. */
function boundedRead(path: string): Buffer {
  const buffer = Buffer.alloc(CA_MAX_BYTES + 1);
  let length = 0;
  let fd: number;
  try {
    fd = openSync(path, 'r');
  } catch (failed) {
    const missing = (failed as NodeJS.ErrnoException).code === 'ENOENT';
    throw new Error(`RAIL8_ADMIN_CA names a file that ${missing ? 'does not exist' : 'cannot be read'}: ${path}`, { cause: failed });
  }
  try {
    for (let read = -1; read !== 0 && length < buffer.length; length += read) read = readSync(fd, buffer, length, buffer.length - length, null);
  } catch {
    throw new Error(`RAIL8_ADMIN_CA names a file that cannot be read: ${path}`);
  } finally {
    closeSync(fd);
  }
  if (length > CA_MAX_BYTES) throw new Error(`RAIL8_ADMIN_CA names a file of more than ${CA_MAX_BYTES} bytes: ${path}`);
  return buffer.subarray(0, length);
}

/** The request headers passed on to the node. Every other one, `Origin`, `Referer`, `Cookie`, `Authorization` and `Sec-Fetch-*` among them, stays behind. */
const PASSED = ['accept', 'content-type'] as const;

/** The response headers passed back to the browser. */
const RETURNED = ['content-type', 'content-length', 'www-authenticate', 'retry-after'] as const;

/**
 * What to do with a request: refuse it, saying why, or send it to this URL of the node with these headers, a POST with
 * a body of at most `max` bytes.
 */
export type Forward = { refused: { status: number; code: string; error: string } } | { url: URL; headers: Record<string, string>; max: number };

/**
 * Decides whether a browser request of `method` to `url` may reach the node at `target`, where, and with which headers. It must come
 * from a page of this server (403 as {@link foreign} refuses). The URL is parsed once against the origin of `target`,
 * and that same URL is the one sent. It must keep that origin, and its path as the parser resolves it, dot segments,
 * plain or percent-encoded, taken away, must be `/admin` or under `/admin/` (400 `bad-path`). That path, each segment percent-decoded (400 when one does
 * not decode), empty segments dropped and lower-cased, may not begin `admin`, `sessions` (403 `sessions-refused`): no
 * page script ever sees a session's secret. The method and those segments, decoded but not lower-cased, must match a
 * row of {@link ROUTES} (405 `method-not-allowed`), which gives `max`. Only `Accept` and `Content-Type` go on; the
 * credential is set by the session gate's client.
 */
export function forward(method: string, url: string, headers: IncomingHttpHeaders, options: Pick<AdminProxyOptions, 'origins' | 'target'>): Forward {
  const refused = foreign(headers, options.origins, 'the admin API');
  if (refused !== undefined) return { refused: { status: 403, code: 'foreign-origin', error: refused } };
  const origin = new URL(options.target).origin;
  const sent = new URL(url, origin);
  if (sent.origin !== origin || (sent.pathname !== '/admin' && !sent.pathname.startsWith('/admin/'))) {
    return { refused: { status: 400, code: 'bad-path', error: 'this server passes only paths under /admin on to the admin API' } };
  }
  let segments: string[];
  try {
    segments = segmentsOf(sent.pathname);
  } catch {
    return { refused: { status: 400, code: 'bad-path', error: 'a segment of the path is not well encoded' } };
  }
  if (segments[0]?.toLowerCase() === 'admin' && segments[1]?.toLowerCase() === 'sessions') {
    return { refused: { status: 403, code: 'sessions-refused', error: "the UI server passes nothing to the node's sessions: log in through /session" } };
  }
  const row = rowOf(method, segments);
  if (row === undefined) {
    return { refused: { status: 405, code: 'method-not-allowed', error: 'this server does not pass this method on this path to the admin API' } };
  }
  const passed: Record<string, string> = {};
  for (const name of PASSED) {
    const value = headers[name];
    if (typeof value === 'string') passed[name] = value;
  }
  return { url: sent, headers: passed, max: row.max };
}

function isAdmin(url: string): boolean {
  return url === '/admin' || url.startsWith('/admin/') || url.startsWith('/admin?');
}

function refuse(res: ServerResponse, status: number, code: string, error: string, values: RefusalValues = {}) {
  markRefusal(res, code);
  res.writeHead(status, { 'content-type': 'application/json' }).end(JSON.stringify(refusalBody(code, error, values)));
}

/** The body of a POST: none, or JSON of at most `max` bytes, counted while it is read. */
async function bodyOf(req: IncomingMessage, max: number): Promise<{ body: Buffer | undefined } | { status: number; code: string; error: string; values?: RefusalValues }> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of req as AsyncIterable<Buffer>) {
    size += chunk.length;
    if (size > max) return { status: 413, code: 'too-large', error: `this server passes bodies of at most ${max} bytes on to the admin API`, values: { max } };
    chunks.push(chunk);
  }
  if (size === 0) return { body: undefined };
  if (!isJson(req.headers['content-type'])) return { status: 415, code: 'unsupported-media-type', error: 'this server passes only JSON bodies on to the admin API' };
  return { body: Buffer.concat(chunks) };
}

/**
 * Passes the node's `body` on as the answer `res`. With a `declared` length, it counts the bytes: one past it is never
 * written, and a body that ends short of it, or past it, closes the connection instead of completing the answer.
 */
function passBody(body: ReadableStream<Uint8Array> | null, res: ServerResponse, declared: string | undefined): void {
  const expected = declared === undefined ? undefined : Number(declared);
  let passed = 0;
  const counted = new Transform({
    transform(chunk: Buffer, _encoding, done) {
      passed += chunk.length;
      done(expected !== undefined && passed > expected ? new Error('the body is longer than its Content-Length') : null, chunk);
    },
    flush(done) {
      done(expected !== undefined && passed !== expected ? new Error('the body is shorter than its Content-Length') : null);
    },
  });
  const source = body === null ? Readable.from([]) : Readable.fromWeb(body as WebReadableStream<Uint8Array>);
  source.on('error', () => res.destroy()).pipe(counted).on('error', () => res.destroy()).pipe(res);
}

/**
 * A middleware that sends `/admin` requests from the UI's own pages on to the node, as the node answers no browser. It
 * is mounted after the session gate, whose credential every call carries. It refuses what {@link forward} refuses, a
 * method and route its table does not name among them. A POST's body is passed on when it is JSON of at most the bytes
 * the table gives its route (415, 413 otherwise, before anything is sent), and a POST without one goes on without one;
 * a GET and a DELETE go on without one. It passes back the status,
 * `Content-Type`, `Content-Length`, `WWW-Authenticate` and `Retry-After`, and the body as {@link passBody} counts it; an
 * answer with a `Content-Encoding` other than `identity` is 502, none of its body sent. The session's refusal by the node is answered
 * as the gate answers it; a call that found no place is 503 `busy`; a call that passed its `deadline` is 504
 * `node-timeout` before its answer began, and is cut after; a node that cannot be reached, or that redirects, is 502.
 * Every other path goes to `next`.
 */
export function adminProxy(options: AdminProxyOptions) {
  return (req: IncomingMessage, res: ServerResponse, next: () => void) => {
    const url = req.url ?? '';
    if (!isAdmin(url)) {
      next();
      return;
    }
    const decided = forward(req.method ?? '', url, req.headers, options);
    if ('refused' in decided) {
      refuse(res, decided.refused.status, decided.refused.code, decided.refused.error);
      return;
    }
    const stop = new AbortController();
    res.on('close', () => stop.abort());
    const late = options.deadline?.(PROXY_CALL_MS);
    const signal = late === undefined ? stop.signal : AbortSignal.any([stop.signal, late]);
    const sent = async () => {
      const node = nodeFor(req, options.target, options.send);
      let body: Buffer | undefined;
      if (req.method === 'POST') {
        const read = await bodyOf(req, decided.max);
        if ('status' in read) return refuse(res, read.status, read.code, read.error, read.values);
        body = read.body;
      }
      const headers = { ...decided.headers };
      if (body === undefined) delete headers['content-type'];
      const answer = await node.send(decided.url, { method: req.method, headers, body: body === undefined ? undefined : new Uint8Array(body), signal });
      const encoding = answer.headers.get('content-encoding');
      if (encoding !== null && encoding.trim().toLowerCase() !== 'identity') {
        await answer.body?.cancel().catch(() => undefined);
        throw new Error(`the node answered with Content-Encoding ${encoding}, which the UI server does not pass on`);
      }
      const returned: Record<string, string> = {};
      for (const name of RETURNED) {
        const value = answer.headers.get(name);
        if (value !== null) returned[name] = value;
      }
      res.writeHead(answer.status, returned);
      passBody(answer.body, res, returned['content-length']);
    };
    sent().catch((failed: unknown) => {
      if (res.headersSent) res.destroy();
      else if (isSessionRefused(failed)) refusedSession(res, failed);
      else if (isNoPlace(failed)) busy(res);
      else if (late?.aborted) {
        options.quiet?.(failed);
        refuse(res, 504, 'node-timeout', `the node's admin API did not answer within ${PROXY_CALL_MS / 1000} s; it may still do what it was asked`, { seconds: PROXY_CALL_MS / 1000 });
      } else if (options.quiet !== undefined) {
        options.quiet(failed);
        refuse(res, 502, 'node-unavailable', "the node's admin API does not answer");
      } else refuse(res, 502, 'node-unavailable', `the node's admin API at ${options.target} does not answer: ${String(failed)}`);
    });
  };
}
