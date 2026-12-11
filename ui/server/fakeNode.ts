import { createServer, request, type IncomingHttpHeaders, type OutgoingHttpHeaders } from 'node:http';
import { request as httpsRequest } from 'node:https';
import type { AddressInfo } from 'node:net';

// For tests: a node's admin API that plays scripted answers on loopback and records every request, and a client that
// sends a request exactly as it is written. Nothing here sleeps; a test holds an answer on a promise it settles.

/** A request the fake node received. */
export interface Seen {
  method: string;
  url: string;
  headers: IncomingHttpHeaders;
  body: string;
}

/** An answer of the fake node; with `after`, its head and body are sent, and it ends only once `after` settles. */
export interface Scripted {
  status: number;
  headers?: OutgoingHttpHeaders;
  body?: string | Buffer;
  after?: Promise<void>;
}

export type Script = (seen: Seen) => Scripted | Promise<Scripted>;

/** The session the fake node hands out at a login; its id is `0123456789abcdef`. */
export const NODE_SESSION = `rail8s_0123456789abcdef_${'n'.repeat(43)}`;

/** Who the fake node says the caller is. */
export const ME = { name: 'anna', kind: 'person', roles: ['operator'], actions: ['self.read'], via: 'session', firstPassword: false, expiresAt: '2026-01-01T12:00:00Z', emergencyKey: false };

const json = (status: number, value: unknown, headers: OutgoingHttpHeaders = {}): Scripted => ({
  status,
  headers: { 'content-type': 'application/json', ...headers },
  body: JSON.stringify(value),
});

/**
 * The node's answers by default: a login is 201 with {@link NODE_SESSION}; `GET /admin/me` with a bearer is 200 with
 * {@link ME}, without one 401; a logout is 204; any other request is 200 with its path.
 */
export const playNode: Script = (seen) => {
  if (seen.method === 'POST' && seen.url === '/admin/sessions') return json(201, { session: NODE_SESSION, expiresAt: ME.expiresAt, me: ME });
  if (seen.url === '/admin/me') return seen.headers.authorization === undefined ? json(401, { error: 'no credential', code: 'no-credential' }) : json(200, ME);
  if (seen.url === '/admin/me/logout') return { status: 204 };
  return json(200, { path: seen.url });
};

/** A fake node: its origin, what it was sent, its script, which a test may replace, and its stop. */
export interface FakeNode {
  origin: string;
  seen: Seen[];
  script: Script;
  close(): Promise<void>;
}

/**
 * A fake node on loopback that plays `script`. Like the node, it refuses (403) any request that carries `Origin`,
 * `Referer` or `Sec-Fetch-Site`, which only a browser sends.
 */
export async function fakeNode(script: Script = playNode): Promise<FakeNode> {
  const node: FakeNode = { origin: '', seen: [], script, close: async () => undefined };
  const server = createServer((req, res) => {
    const chunks: Buffer[] = [];
    req.on('data', (chunk: Buffer) => chunks.push(chunk));
    req.on('end', () => {
      const seen = { method: req.method ?? '', url: req.url ?? '', headers: req.headers, body: Buffer.concat(chunks).toString('utf8') };
      node.seen.push(seen);
      const browser = ['origin', 'referer', 'sec-fetch-site'].some((name) => req.headers[name] !== undefined);
      void Promise.resolve(browser ? json(403, { error: 'the node answers no browser', code: 'browser-refused' }) : node.script(seen)).then(async (answer) => {
        res.writeHead(answer.status, answer.headers ?? {});
        if (answer.after === undefined) return void res.end(answer.body);
        if (answer.body !== undefined) res.write(answer.body);
        await answer.after;
        res.end();
      });
    });
  });
  await new Promise<void>((done) => server.listen(0, '127.0.0.1', done));
  node.origin = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  node.close = () =>
    new Promise((done) => {
      server.closeAllConnections();
      server.close(() => done());
    });
  return node;
}

/** An answer as {@link ask} receives it. */
export interface Asked {
  status: number;
  headers: IncomingHttpHeaders;
  body: string;
  /** The body's bytes as they arrived. */
  bytes: Buffer;
}

/**
 * Sends `method path` to `base` as it is written, with `headers` and `body`, and gives the whole answer. A `base` of
 * HTTPS is called trusting the certificates of `ca` alone.
 */
export function ask(base: string, method: string, path: string, headers: OutgoingHttpHeaders = {}, body?: string | Buffer, ca?: Buffer): Promise<Asked> {
  return new Promise((done, fail) => {
    const url = new URL(base);
    const send = url.protocol === 'https:' ? httpsRequest : request;
    const req = send({ host: url.hostname, port: url.port, method, path, headers, agent: false, ...(ca === undefined ? {} : { ca }) }, (res) => {
      const chunks: Buffer[] = [];
      res.on('data', (chunk: Buffer) => chunks.push(chunk));
      res.on('end', () => {
        const bytes = Buffer.concat(chunks);
        done({ status: res.statusCode ?? 0, headers: res.headers, body: bytes.toString('utf8'), bytes });
      });
      res.on('error', fail);
    });
    req.on('error', fail).end(body);
  });
}

/** A promise and its settling, for a test that holds an answer or a call until it says so. */
export function latch(): { promise: Promise<void>; open: () => void } {
  let open = () => undefined as void;
  const promise = new Promise<void>((done) => (open = done));
  return { promise, open };
}
