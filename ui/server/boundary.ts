import { PROXY_BODY_MAX_BYTES } from './adminProxy.ts';

// The requests the session gate and the `/admin` proxy refuse before anything reaches the node, as one table that the
// gate's contract sends to each UI server in front of a fake node, and the stack scenarios in front of the real one.

/** A request the gate or the proxy refuses: what is sent, and the status and code of its refusal. */
export interface Refusal {
  method: string;
  path: string;
  headers: Record<string, string>;
  body?: string | Buffer;
  status: number;
  code: string;
}

/** The session of a request: its secret in the cookie, its id in `Rail8-Session`. */
export interface Held {
  secret: string;
  id: string;
}

/**
 * The refusals of the UI server whose session cookie is `cookie` and whose pages are of `origin`, for a caller that holds
 * `held`, by who refuses them: the gate, the proxy, and the grammar of paths under `/admin`.
 */
export function refusals(ui: { cookie: string; origin: string }, held: Held): Record<'gate' | 'proxy' | 'grammar', Refusal[]> {
  const cookie = `${ui.cookie}=${held.secret}`;
  const page = { 'sec-fetch-site': 'same-origin', origin: ui.origin };
  const holding = { ...page, cookie, 'rail8-session': held.id };
  const json = { ...holding, 'content-type': 'application/json' };
  const row = (method: string, path: string, headers: Record<string, string>, status: number, code: string, body?: string | Buffer): Refusal => ({
    method,
    path,
    headers,
    status,
    code,
    ...(body === undefined ? {} : { body }),
  });
  const otherCookie = ui.cookie === 'rail8-session' ? '__Host-rail8-session' : 'rail8-session';
  return {
    gate: [
      row('GET', '/admin/me', { cookie }, 403, 'foreign-origin'),
      row('GET', '/admin/me', { cookie, 'sec-fetch-site': 'cross-site' }, 403, 'foreign-origin'),
      row('GET', '/admin/me', { cookie, 'sec-fetch-site': 'same-site' }, 403, 'foreign-origin'),
      row('GET', '/admin/me', { cookie, 'sec-fetch-site': 'none' }, 403, 'foreign-origin'),
      row('GET', '/admin/me', { cookie, 'sec-fetch-site': 'same-origin', origin: 'https://other.example' }, 403, 'foreign-origin'),
      row('GET', '/session', { cookie, 'sec-fetch-site': 'cross-site' }, 403, 'foreign-origin'),
      row('POST', '/session', { 'sec-fetch-site': 'same-site', 'content-type': 'application/json' }, 403, 'foreign-origin'),
      row('GET', '/admin/me', page, 401, 'no-credential'),
      row('GET', '/admin/me', { ...page, cookie: `${ui.cookie}=rail8s_short` }, 401, 'no-credential'),
      row('GET', '/admin/me', { ...page, cookie: `${otherCookie}=${held.secret}` }, 401, 'no-credential'),
      row('POST', '/admin/users', { ...page, cookie }, 409, 'session-changed'),
      row('GET', '/admin/me', { ...holding, 'rail8-session': 'ffffffffffffffff' }, 409, 'session-changed'),
      row('POST', '/session/end', { ...page, cookie }, 409, 'session-changed'),
    ],
    proxy: [
      row('DELETE', '/admin/users/anna', holding, 405, 'method-not-allowed'),
      row('POST', '/admin/sessions', json, 403, 'sessions-refused', '{}'),
      row('POST', '/admin/%73essions', json, 403, 'sessions-refused', '{}'),
      row('POST', '/admin/Sessions/x', json, 403, 'sessions-refused', '{}'),
      row('GET', '/admin/%2e%2e/live', holding, 400, 'bad-path'),
      row('GET', '/admin/x/../../live', holding, 400, 'bad-path'),
      row('GET', '/admin/.%2E/session', holding, 400, 'bad-path'),
      row('POST', '/admin/users', { ...holding, 'content-type': 'text/plain' }, 415, 'unsupported-media-type', 'name=anna'),
      row('POST', '/admin/users', json, 413, 'too-large', Buffer.alloc(PROXY_BODY_MAX_BYTES + 1, 0x20)),
    ],
    grammar: [
      ...[
        '/admin/users/a%2Fb',
        '/admin/users/a%2fb',
        '/admin/users/a%5Cb',
        '/admin/users/a%5cb',
        '/admin/users/a%25b',
        '/admin/users/a%2541',
        '/admin/users/a%00b',
        '/admin/users/a%0Ab',
        '/admin/users/a%1Fb',
        '/admin/users/a%7Fb',
        '/admin/users/a%C2%85b',
        '/admin/users/.',
        '/admin/users/..',
        '/admin/users/%2e',
        '/admin/users/x/%2E%2E',
        '/admin/users/x/.%2e/me',
        '/admin/',
        '/admin//me',
        '/admin/me/',
        '/admin/users//anna',
        '/admin/users/?name=anna',
        '/admin/users/a%2',
        '/admin/users/a%zzb',
        '/admin/users/a%FFb',
        '/admin/users/a:b',
        '/admin/users/a@b',
        "/admin/users/a'b",
        '/admin/users/a(b)',
        '/admin/users/a*b',
        '/admin/users/a!b',
        '/admin/users/a$b',
        '/admin/users/a+b',
        '/admin/users/a,b',
        '/admin/users/a=b',
        '/admin/users/a&b',
      ].map((path) => row('GET', path, holding, 400, 'bad-path')),
      row('POST', '/admin/sessions;x', json, 400, 'bad-path', '{}'),
      row('POST', '/admin/config/a%2Fb', { ...json, 'transfer-encoding': 'chunked' }, 400, 'bad-path', '{}'),
    ],
  };
}
