import { describe, expect, it } from 'vitest';
import { OPERATIONS, type Fixture, type Sent } from './screenOperations';
import { readGitCheck } from '../src/GitCredentialsAlert';
import { httpAdminApi } from '../src/messages/admin';
import { httpOverviewApi } from '../src/overview';
import { httpSecretsApi } from '../src/secrets/api';
import { httpSystemsApi } from '../src/systems/api';
import { httpAuditApi, httpTokensApi, httpUsersApi } from '../src/users/api';

// The screens the UI's server shows, by the APIs they call the node through; the shell's own calls are the session's.
const apis = (send: typeof fetch) => ({
  overview: httpOverviewApi(send),
  messages: httpAdminApi(send),
  users: httpUsersApi(send),
  tokens: httpTokensApi(send),
  audit: httpAuditApi(send),
  systems: httpSystemsApi(send),
  secrets: httpSecretsApi(send),
});
type Apis = ReturnType<typeof apis>;

const F: Fixture = {
  user: 'anna',
  technical: 'erp-feed',
  made: 'bert',
  password: 'the password',
  ownToken: 'own-1',
  token: 'token-1',
  ceiling: 90,
  message: 'm-1',
  package: 'orders',
  packageCommit: '0123456789abcdef0123456789abcdef01234567',
  secret: 'erp.token',
  party: 'Acme',
  system: 'acme/erp',
  systemEtag: 'etag-system',
  connection: 'acme/erp/orders',
  adapter: 'http',
  connectionEtag: 'etag-connection',
  from: '2026-12-08T10:00:00.000Z',
  to: '2026-12-08T11:00:00.000Z',
};

// How the screens call each operation, with the fixture's values; Home's check of the git credentials is a call of its own.
const CALLS: Readonly<Record<string, (a: Apis, f: Fixture, send: typeof fetch) => Promise<unknown>>> = {
  'overview.counts': (a, f) => a.overview.counts(f.from, f.to),
  'overview.failures': (a, f) => a.overview.failures(f.from, f.to),
  'overview.packages': (a) => a.overview.packages(),
  'overview.flows': (a) => a.overview.flows(),
  'overview.unsetConnections': (a) => a.overview.unsetConnections(),
  'overview.tokens': (a) => a.overview.tokens(),
  'overview.certificates': (a) => a.overview.certificates(),
  'overview.nodes': (a) => a.overview.nodes(),
  'overview.work': (a) => a.overview.work(),
  'overview.git': (_a, _f, send) => readGitCheck(send),
  'messages.list': (a, f) => a.messages.list({ from: f.from, to: f.to, status: 'failed' }),
  'messages.counts': (a, f) => a.messages.counts({ from: f.from, to: f.to }),
  'messages.flows': (a) => a.messages.flows(),
  'messages.timeline': (a, f) => a.messages.timeline(f.message),
  'messages.executions': (a, f) => a.messages.executions!({ from: f.from, to: f.to, flow: f.package }),
  'messages.visits': (a, f) => a.messages.visits!(f.message, 'run'),
  'messages.observation': (a, f) => a.messages.observation!(f.message, 'run', 'entry'),
  'messages.sidePayload': (a, f) => a.messages.sidePayload!(f.message, 'run', 'entry', 'input'),
  'messages.payload': (a, f) => a.messages.payload(f.message, 1, 1),
  'messages.restart': (a, f) => a.messages.restart(f.message),
  'messages.audit': (a, f) => a.messages.audit(f.message),
  'messages.texts': (a) => a.messages.texts('rail8', 'de'),
  'users.list': (a) => a.users.list(),
  'users.create': (a, f) => a.users.create(f.made, 'person', []),
  'users.changeRoles': (a, f) => a.users.changeRoles(f.user, ['operator'], []),
  'users.block': (a, f) => a.users.block(f.user),
  'users.unblock': (a, f) => a.users.unblock(f.user),
  'users.resetPassword': (a, f) => a.users.resetPassword(f.user),
  'users.endSessions': (a, f) => a.users.endSessions(f.user),
  'tokens.mine': (a) => a.tokens.mine(),
  'tokens.issueMine': (a, f) => a.tokens.issueMine('operations', 1, f.password),
  'tokens.revokeMine': (a, f) => a.tokens.revokeMine(f.ownToken),
  'tokens.list': (a) => a.tokens.list(),
  'tokens.issue': (a, f) => a.tokens.issue(f.technical, 'operations', 1),
  'tokens.revoke': (a, f) => a.tokens.revoke(f.token),
  'tokens.setCeiling': (a, f) => a.tokens.setCeiling(f.ceiling),
  'audit.read': (a, f) => a.audit.read({ user: f.user }),
  'systems.list': (a) => a.systems.list(),
  'systems.adapters': (a) => a.systems.adapters(),
  'systems.texts': (a, f) => a.systems.texts(f.adapter, 'de'),
  'systems.read': (a, f) => a.systems.read('system', f.system),
  'systems.createPartner': (a, f) => a.systems.createPartner({ name: f.party }),
  'systems.saveSystem': (a, f) => a.systems.saveSystem(f.system, { expect: f.systemEtag, name: `${f.party} system`, instanceName: 'operations' }),
  'systems.name': (a, f) => a.systems.name('system', f.system, { expect: f.systemEtag, name: `${f.party} system renamed`, description: null }),
  'systems.saveConnection': (a, f) => a.systems.saveConnection(f.connection, { expect: f.connectionEtag, name: `${f.party} connection`, adapter: f.adapter }),
  'secrets.list': (a) => a.secrets.list(),
  'secrets.create': (a, f) => a.secrets.create(f.secret, { kind: 'value', value: 'first' }),
  'secrets.overwrite': (a, f) => a.secrets.overwrite(f.secret, { kind: 'value', value: 'second' }),
  'secrets.remove': (a, f) => a.secrets.remove(f.secret),
};

/** A `send` that records each request and answers it with an empty JSON object. */
function recorder(): { sent: Sent[]; send: typeof fetch } {
  const sent: Sent[] = [];
  const send: typeof fetch = (input, init) => {
    const body = typeof init?.body === 'string' ? (JSON.parse(init.body) as unknown) : undefined;
    sent.push({ method: init?.method ?? 'GET', path: String(input), ...(body === undefined ? {} : { body }) });
    return Promise.resolve(new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } }));
  };
  return { sent, send };
}

describe('the operations of the screens the UI server shows', () => {
  const screens = OPERATIONS.filter((operation) => operation.screen !== false);

  it('each have their row, and every row but those no screen sends is an operation of a screen', () => {
    const operations = Object.entries(apis(fetch)).flatMap(([api, operations]) => Object.keys(operations).map((name) => `${api}.${name}`));
    expect([...operations, 'overview.git'].sort()).toEqual(screens.map((operation) => operation.name).sort());
    expect(Object.keys(CALLS).sort()).toEqual(screens.map((operation) => operation.name).sort());
  });

  it.each(screens.map((operation) => [operation.name, operation] as const))('%s sends the request of its row', async (name, operation) => {
    const { sent, send } = recorder();
    await CALLS[name]!(apis(send), F, send).catch(() => undefined);
    expect(sent).toEqual([operation.request(F)]);
  });

  it('has no operation of a row no screen sends, and sends no such row from an operation of a screen', async () => {
    const hidden = OPERATIONS.filter((operation) => operation.screen === false);
    expect(hidden.length).toBeGreaterThan(0);
    const operations = Object.entries(apis(fetch)).flatMap(([api, operations]) => Object.keys(operations).map((name) => `${api}.${name}`));
    expect(hidden.filter((operation) => operations.includes(operation.name))).toEqual([]);
    const { sent, send } = recorder();
    for (const call of Object.values(CALLS)) await call(apis(send), F, send).catch(() => undefined);
    const route = (request: Sent) => `${request.method} ${request.path.split('?')[0]}`;
    const routes = hidden.map((operation) => route(operation.request(F)));
    expect(sent.map(route).filter((sentRoute) => routes.includes(sentRoute))).toEqual([]);
  });
});
