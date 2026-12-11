import type { IncomingMessage, ServerResponse } from 'node:http';
import { bodyMax, PROXY_BODY_MAX_BYTES } from './adminProxy.ts';
import { NotConfirmed, type Places } from './places.ts';
import { markRefusal, refusalBody, refusalOf } from './refusal.ts';
import { busy, isNoPlace, isSessionRefused, refusedSession } from './session.ts';

// What the UI's server outside development answers: the built screens from memory, the session's routes and the
// `/admin` proxy. Every other path is a refusal from a closed table. It holds a map of files and opens none.

/** A content coding the screens' files are held in. */
export type Coding = 'br' | 'gzip';

/** A file's bytes in one content coding, and the `ETag` of those bytes. */
export interface Encoded {
  coding: Coding;
  bytes: Buffer;
  etag: string;
}

/**
 * A file of the built screens, read at the start: its type, its bytes, its `ETag`, whether it never changes, and the
 * same file in each content coding it is held in, the coding to prefer first.
 */
export interface Screen {
  type: string;
  bytes: Buffer;
  etag: string;
  immutable: boolean;
  encoded: readonly Encoded[];
}

/** A handler of the development server's form: it answers, or hands the request to `next`. */
export type Handler = (req: IncomingMessage, res: ServerResponse, next: () => void) => void;

/** The headers of every answer, set before a request is routed. */
export const FIXED_HEADERS: Readonly<Record<string, string>> = {
  'x-content-type-options': 'nosniff',
  'referrer-policy': 'no-referrer',
  'cross-origin-resource-policy': 'same-origin',
  'content-security-policy': "default-src 'none'; frame-ancestors 'none'; sandbox",
  'cache-control': 'no-store',
};

/**
 * The policy of the page, `index.html`, in place of the policy of {@link FIXED_HEADERS}. Scripts and requests are of
 * its own origin alone; the build inlines its small fonts and images as `data:` URLs, and Ant Design writes inline styles.
 */
export const PAGE_POLICY =
  "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; " +
  "connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

/** The codes of refusals that are limits, which the log counts beside every 5xx of the server's own. */
const LIMITS = new Set(['too-large', 'busy', 'headers-too-large', 'request-timeout']);

/** The first segments the log names; any other is a screen's, written `*`. */
const NAMED = new Set(['live', 'git', 'files', 'api', 'session', 'admin']);

/**
 * A count of the server's own 5xx answers and refusals at a limit, by code: it hands `log` a JSON line for the 1st,
 * 10th, 100th and so on of each code, naming the code, the status, the method and the first segment of the path.
 */
export function refusalCounter(log: (line: string) => void): (code: string, status: number, method: string, segment: string) => void {
  const counts = new Map<string, number>();
  return (code, status, method, segment) => {
    if (status < 500 && !LIMITS.has(code)) return;
    const count = (counts.get(code) ?? 0) + 1;
    counts.set(code, count);
    if (String(count).replace(/^10*$/, '') !== '') return;
    log(JSON.stringify({ level: status >= 500 ? 'WARNING' : 'INFO', event: 'refused', code, status, method, segment: NAMED.has(segment) ? segment : '*', count }));
  };
}

function refuse(res: ServerResponse, status: number, code: string, error: string, headers: Record<string, string> = {}) {
  markRefusal(res, code);
  res.writeHead(status, { 'content-type': 'application/json', ...headers }).end(JSON.stringify(refusalBody(code, error)));
}

/** The request's target, when it begins with `/` and is the URL parser's own writing of itself against `origin`. */
function canonical(target: string, origin: string): URL | undefined {
  if (!target.startsWith('/') || target.startsWith('//') || target.includes('\\')) return undefined;
  let url: URL;
  try {
    url = new URL(target, origin);
  } catch {
    return undefined;
  }
  if (url.origin !== origin || `${url.pathname}${url.search}` !== target || url.pathname.includes('//')) return undefined;
  return url;
}

/**
 * The handler of the redirect from plain HTTP to the one `origin` browsers open. It reads the request's method and
 * target and nothing else: no header, no cookie and no body, and it calls nothing. `GET` and `HEAD` are 308 to the same
 * path and query on `origin`; a target that is not the URL parser's own writing of itself is 400 `bad-path`, so the
 * answer never leads off `origin`; every other method is 405 `method-not-allowed`, with `Allow: GET, HEAD`. Every answer
 * carries {@link FIXED_HEADERS} and `Connection: close`, and no `Strict-Transport-Security`, which a browser ignores
 * over plain HTTP.
 */
export function redirected(origin: string): (req: IncomingMessage, res: ServerResponse) => void {
  return (req, res) => {
    for (const [name, value] of Object.entries(FIXED_HEADERS)) res.setHeader(name, value);
    res.setHeader('connection', 'close');
    if (req.method !== 'GET' && req.method !== 'HEAD') return refuse(res, 405, 'method-not-allowed', 'this port takes GET and HEAD, and sends them to the origin', { allow: 'GET, HEAD' });
    const url = canonical(req.url ?? '', origin);
    if (url === undefined) return refuse(res, 400, 'bad-path', 'this server takes only a path as the URL parser writes it');
    res.writeHead(308, { location: url.href, 'content-length': '0' }).end();
  };
}

/** Whether the request carries a body: a `Transfer-Encoding`, or a `Content-Length` other than 0. */
const hasBody = (req: IncomingMessage) => req.headers['transfer-encoding'] !== undefined || (req.headers['content-length'] ?? '0') !== '0';

/** The declared `Content-Length`, or undefined when there is none or it is not a number of digits. */
function declared(req: IncomingMessage): number | undefined {
  const length = req.headers['content-length'];
  return length !== undefined && /^\d{1,16}$/.test(length) ? Number(length) : undefined;
}

/** Whether the request's `If-None-Match` names `etag`. */
function unchanged(req: IncomingMessage, etag: string): boolean {
  const header = req.headers['if-none-match'];
  return header !== undefined && header.split(',').some((tag) => ['*', etag, `W/${etag}`].includes(tag.trim()));
}

/**
 * The quality `accept` gives `coding`: the `q` of its own entry, else of `*`, else 0. An entry without `q` is 1; a `q`
 * outside the header's grammar counts as 0.
 */
function quality(accept: string, coding: Coding): number {
  let own: number | undefined;
  let any: number | undefined;
  for (const entry of accept.split(',')) {
    const [name, ...params] = entry.split(';').map((part) => part.trim().toLowerCase());
    const q = params.find((param) => param.startsWith('q='));
    const value = q === undefined ? 1 : /^q=(0(\.\d{0,3})?|1(\.0{0,3})?)$/.test(q) ? Number(q.slice(2)) : 0;
    if (name === coding) own = value;
    else if (name === '*') any = value;
  }
  return own ?? any ?? 0;
}

/** The form of `file` to send: the coding the request's `Accept-Encoding` gives the highest quality above 0, the first on a tie; undefined for the plain bytes. */
function formOf(req: IncomingMessage, file: Screen): Encoded | undefined {
  const accept = req.headers['accept-encoding'];
  if (accept === undefined || file.encoded.length === 0) return undefined;
  let best: Encoded | undefined;
  let bestQuality = 0;
  for (const form of file.encoded) {
    const q = quality(accept, form.coding);
    if (q > bestQuality) [best, bestQuality] = [form, q];
  }
  return best;
}

/**
 * The handler of the UI's server outside development, for the one `origin` browsers open. Every answer carries
 * {@link FIXED_HEADERS}; an answer given without reading a body the request carries carries `Connection: close`. It
 * reads the request's target once, and refuses one that is not the URL parser's own writing of itself (400 `bad-path`).
 * Then, by the first segment of the path:
 *
 * - `live`: `GET` and `HEAD` of `/live` answer 200 `{"status":"UP"}`, calling nothing.
 * - `git`, `files`, `api`: 404 `no-working-folder` for every method and path, problem+json under `/api`; no body is
 *   read and the node is not called.
 * - `session`: `/session` and `/session/end` go to `session`; anything else under it is 404 `no-route`.
 * - `admin`: `session`, the gate; then a POST whose `Content-Length` passes its route's most is 413 `too-large` before a
 *   byte is read, and a POST to a route whose most passes the proxy's usual 64 KiB, without a `Content-Length` of at most
 *   that, holds its length, or else its route's most, of the places' budget of large bodies (503 `busy` when it does not
 *   fit) and goes on only once the node has confirmed the caller's session; then `proxy`.
 * - any other: `GET` and `HEAD` of a screen's file by its exact path, `/` being `index.html` (405 for another method;
 *   404 `no-route` for a path that is no file). The page alone carries {@link PAGE_POLICY} and
 *   `Cross-Origin-Opener-Policy`. A file held in a content coding the request's `Accept-Encoding` names goes in that
 *   coding, with `Content-Encoding`; every answer for a file held in a coding carries `Vary: Accept-Encoding`. The form
 *   sent has its own `ETag`, 304 for an `If-None-Match` that names it, and `Cache-Control`
 *   `public, max-age=31536000, immutable` when the file never changes, else `no-cache`. No other answer is compressed.
 *
 * A handler that throws is 500 `failed`. Its own 5xx answers and refusals at a limit are counted to `log`.
 */
export function served(parts: {
  origin: string;
  screens: ReadonlyMap<string, Screen>;
  session: Handler;
  proxy: Handler;
  places: Places;
  log: (line: string) => void;
}): (req: IncomingMessage, res: ServerResponse) => void {
  const { origin, screens, session, proxy, places } = parts;
  const counted = refusalCounter(parts.log);

  const noRoute = (res: ServerResponse) => refuse(res, 404, 'no-route', 'this server has no page and no file at this path');

  const noFolder = (res: ServerResponse, problem: boolean) => {
    const error = 'this server has no working folder';
    markRefusal(res, 'no-working-folder');
    if (!problem) return void res.writeHead(404, { 'content-type': 'application/json' }).end(JSON.stringify(refusalBody('no-working-folder', error)));
    const body = { type: 'urn:rail8:ui:problem:no-working-folder', title: 'Not Found', status: 404, detail: error, code: 'no-working-folder', values: {} };
    res.writeHead(404, { 'content-type': 'application/problem+json' }).end(JSON.stringify(body));
  };

  const screen = (req: IncomingMessage, res: ServerResponse, path: string) => {
    if (req.method !== 'GET' && req.method !== 'HEAD') return refuse(res, 405, 'method-not-allowed', 'the screens take GET and HEAD');
    const name = path === '/' ? '/index.html' : path;
    const file = screens.get(name);
    if (file === undefined) return noRoute(res);
    const form = formOf(req, file);
    const { bytes, etag } = form ?? file;
    res.setHeader('cache-control', file.immutable ? 'public, max-age=31536000, immutable' : 'no-cache');
    res.setHeader('etag', etag);
    if (file.encoded.length > 0) res.setHeader('vary', 'Accept-Encoding');
    if (name === '/index.html') {
      res.setHeader('content-security-policy', PAGE_POLICY);
      res.setHeader('cross-origin-opener-policy', 'same-origin');
    }
    if (unchanged(req, etag)) return void res.writeHead(304).end();
    res.writeHead(200, { 'content-type': file.type, 'content-length': String(bytes.length), ...(form === undefined ? {} : { 'content-encoding': form.coding }) });
    res.end(req.method === 'HEAD' ? undefined : bytes);
  };

  /** The rule of bodies for a request the gate admitted under `/admin`, then `next`. */
  const bodies = async (req: IncomingMessage, res: ServerResponse, path: string, next: () => void) => {
    if (req.method !== 'POST') return next();
    const max = bodyMax(path);
    const length = declared(req);
    if (length !== undefined && length > max) {
      markRefusal(res, 'too-large');
      return void res.writeHead(413, { 'content-type': 'application/json' }).end(JSON.stringify(refusalBody('too-large', `this server passes bodies of at most ${max} bytes on to the admin API`, { max })));
    }
    if (max <= PROXY_BODY_MAX_BYTES || (length !== undefined && length <= PROXY_BODY_MAX_BYTES)) return next();
    const release = places.hold(length ?? max);
    if (release === undefined) return busy(res);
    const closed = new AbortController();
    res.once('close', () => {
      release();
      closed.abort();
    });
    try {
      await places.confirm(req, closed.signal);
    } catch (failed) {
      if (res.headersSent || closed.signal.aborted) return;
      if (isSessionRefused(failed)) return refusedSession(res, failed);
      if (isNoPlace(failed)) return busy(res);
      return refuse(res, 502, 'node-unavailable', failed instanceof NotConfirmed ? `the node's admin API answered ${failed.status}` : "the node's admin API does not answer");
    }
    next();
  };

  const route = (req: IncomingMessage, res: ServerResponse): void | Promise<void> => {
    const url = canonical(req.url ?? '', origin);
    if (url === undefined) return refuse(res, 400, 'bad-path', 'this server takes only a path as the URL parser writes it');
    const path = url.pathname;
    const segment = path.split('/')[1] ?? '';
    switch (segment) {
      case 'live':
        if (path !== '/live') return noRoute(res);
        if (req.method !== 'GET' && req.method !== 'HEAD') return refuse(res, 405, 'method-not-allowed', '/live takes GET and HEAD');
        return void res.writeHead(200, { 'content-type': 'application/json' }).end(req.method === 'HEAD' ? undefined : '{"status":"UP"}');
      case 'git':
      case 'files':
      case 'api':
        return noFolder(res, segment === 'api');
      case 'session':
        if (path !== '/session' && path !== '/session/end') return noRoute(res);
        return session(req, res, () => noRoute(res));
      case 'admin': {
        let rule: Promise<void> | undefined;
        session(req, res, () => {
          rule = bodies(req, res, path, () => proxy(req, res, () => noRoute(res)));
        });
        return rule;
      }
      default:
        return screen(req, res, path);
    }
  };

  return (req, res) => {
    for (const [name, value] of Object.entries(FIXED_HEADERS)) res.setHeader(name, value);
    if (hasBody(req)) {
      res.setHeader('connection', 'close');
      req.once('end', () => {
        if (!res.headersSent) res.removeHeader('connection');
      });
    }
    res.once('finish', () => {
      const code = refusalOf(res);
      if (code !== undefined) counted(code, res.statusCode, req.method ?? '', (req.url ?? '').split(/[/?]/)[1] ?? '');
    });
    const failed = () => {
      if (res.headersSent) res.destroy();
      else refuse(res, 500, 'failed', 'the UI server failed to answer');
    };
    try {
      route(req, res)?.catch(failed);
    } catch {
      failed();
    }
  };
}
