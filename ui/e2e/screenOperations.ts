/**
 * Every operation of every screen the UI's server shows, as it reaches the node's admin API: the request it sends, the
 * action the node requires of it, and the status the node answers a caller allowed that action; and each route the
 * proxy passes that no screen sends yet. The unit test beside the screens checks that each operation of their APIs has
 * its row here and sends exactly that request; the stack scenario sends each row through the UI's server, once as a
 * caller allowed its action and once as one without it.
 */

/**
 * The values the operations are called with: names of this run, what the stack holds, and what an earlier row's
 * answer gave a later one.
 */
export interface Fixture {
  /** A person the scenario made, whose roles, block, password and sessions the users' operations change. */
  user: string;
  /** A technical account the scenario made, whose token is issued and revoked. */
  technical: string;
  /** The person `users.create` makes. */
  made: string;
  /** The allowed caller's password, which issuing a token of one's own asks again. */
  password: string;
  /** The id of the token `tokens.issueMine` issued. */
  ownToken: string;
  /** The id of the token `tokens.issue` issued. */
  token: string;
  /** The installation's ceiling of a token's days, which `tokens.setCeiling` sets again as it is. */
  ceiling: number;
  /** A message id the node recorded no message under. */
  message: string;
  /** A package the scenario deployed, without flows, and the commit the pool records for it. */
  package: string;
  packageCommit: string;
  /** The secret the secrets' operations create, overwrite and delete. */
  secret: string;
  /** The name of the party `systems.createPartner` creates. */
  party: string;
  /** The key of a system the environment lacks, and the `expect` of its next write. */
  system: string;
  systemEtag: string;
  /** The key of a connection the environment lacks, the adapter it is saved with, and the `expect` of its write. */
  connection: string;
  adapter: string;
  connectionEtag: string;
  /** The hour the reads of messages and counts cover, as ISO-8601 instants. */
  from: string;
  to: string;
}

/** A request as a screen sends it: its method, its path with its query, and its JSON body, when it has one. */
export interface Sent {
  method: string;
  path: string;
  body?: unknown;
}

/** One operation of a screen. */
export interface Operation {
  /** `<api>.<operation>`, as the screen's API names it, such as `users.block`. */
  name: string;
  request: (f: Fixture) => Sent;
  /** The action of the admin API the node requires; a caller without it is refused by the node. */
  action: string;
  /** What the node answers a caller allowed the action. A 404 is the route's answer for an object the stack does not hold. */
  allowed: number;
  /** False for a route the proxy passes that no screen sends: no API of a screen has its operation. */
  screen?: false;
  /** Takes from the allowed caller's answer what a later row needs. */
  keep?: (answer: unknown, f: Fixture) => void;
}

const field = (answer: unknown, name: string): string => String((answer as Record<string, unknown>)[name]);

/** The rows, in the order the stack scenario sends them. */
export const OPERATIONS: readonly Operation[] = [
  { name: 'overview.counts', request: (f) => get(`/admin/message-status-counts?${new URLSearchParams({ from: f.from, to: f.to })}`), action: 'message.read', allowed: 200 },
  {
    name: 'overview.failures',
    request: (f) => get(`/admin/messages?${new URLSearchParams({ from: f.from, to: f.to, status: 'failed', limit: '5' })}`),
    action: 'message.read',
    allowed: 200,
  },
  { name: 'overview.packages', request: () => get('/admin/packages'), action: 'deployment.read', allowed: 200 },
  { name: 'overview.flows', request: () => get('/admin/flows'), action: 'deployment.read', allowed: 200 },
  { name: 'overview.unsetConnections', request: () => get('/admin/systems'), action: 'deployment.uses', allowed: 200 },
  { name: 'overview.tokens', request: () => get('/admin/tokens?expiringWithin=P14D'), action: 'token.read', allowed: 200 },
  { name: 'overview.certificates', request: () => get('/admin/secrets'), action: 'secret.list', allowed: 200 },
  { name: 'overview.nodes', request: () => get('/admin/nodes'), action: 'deployment.read', allowed: 200 },
  { name: 'overview.work', request: () => get('/admin/work/counts'), action: 'message.read', allowed: 200 },
  { name: 'overview.git', request: () => get('/admin/git'), action: 'git.read', allowed: 200 },

  { name: 'messages.list', request: (f) => get(`/admin/messages?${new URLSearchParams({ from: f.from, to: f.to, status: 'failed' })}`), action: 'message.read', allowed: 200 },
  { name: 'messages.counts', request: (f) => get(`/admin/message-status-counts?${new URLSearchParams({ from: f.from, to: f.to })}`), action: 'message.read', allowed: 200 },
  { name: 'messages.flows', request: () => get('/admin/flows'), action: 'deployment.read', allowed: 200 },
  { name: 'messages.timeline', request: (f) => get(`/admin/messages/${f.message}`), action: 'message.read', allowed: 404 },
  { name: 'messages.executions', request: (f) => get(`/admin/executions?${new URLSearchParams({ from: f.from, to: f.to, flow: f.package })}`), action: 'message.read', allowed: 200 },
  { name: 'messages.visits', request: (f) => get(`/admin/messages/${f.message}/executions/run/visits`), action: 'message.read', allowed: 200 },
  { name: 'messages.observation', request: (f) => get(`/admin/messages/${f.message}/executions/run/visits/entry`), action: 'message.read', allowed: 404 },
  { name: 'messages.sidePayload', request: (f) => get(`/admin/messages/${f.message}/executions/run/visits/entry/input/body`), action: 'message.body', allowed: 404 },
  { name: 'messages.payload', request: (f) => get(`/admin/messages/${f.message}/steps/1/body?attempt=1`), action: 'message.body', allowed: 404 },
  { name: 'messages.restart', request: (f) => post(`/admin/dlq/${f.message}/retry`), action: 'message.retry', allowed: 404 },
  { name: 'messages.audit', request: (f) => get(`/admin/messages/${f.message}/audit`), action: 'message.read', allowed: 200 },
  { name: 'messages.texts', request: () => get('/admin/components/rail8/texts/de'), action: 'deployment.read', allowed: 200 },

  { name: 'users.list', request: () => get('/admin/users'), action: 'user.read', allowed: 200 },
  { name: 'users.create', request: (f) => post('/admin/users', { name: f.made, kind: 'person', roles: [] }), action: 'user.create', allowed: 201 },
  { name: 'users.changeRoles', request: (f) => post(`/admin/users/${f.user}/roles`, { add: ['operator'], remove: [] }), action: 'roles.change', allowed: 200 },
  { name: 'users.block', request: (f) => post(`/admin/users/${f.user}/block`), action: 'user.block', allowed: 200 },
  { name: 'users.unblock', request: (f) => post(`/admin/users/${f.user}/unblock`), action: 'user.block', allowed: 200 },
  { name: 'users.resetPassword', request: (f) => post(`/admin/users/${f.user}/password-reset`), action: 'user.password-reset', allowed: 200 },
  { name: 'users.endSessions', request: (f) => post(`/admin/users/${f.user}/sessions/end`), action: 'session.end', allowed: 200 },

  { name: 'tokens.mine', request: () => get('/admin/me/tokens'), action: 'self.tokens', allowed: 200 },
  {
    name: 'tokens.issueMine',
    request: (f) => post('/admin/me/tokens', { name: 'operations', days: 1, password: f.password }),
    action: 'self.token-issue',
    allowed: 201,
    keep: (answer, f) => (f.ownToken = field(answer, 'id')),
  },
  { name: 'tokens.revokeMine', request: (f) => post(`/admin/me/tokens/${f.ownToken}/revoke`), action: 'self.tokens', allowed: 204 },
  { name: 'tokens.list', request: () => get('/admin/tokens'), action: 'token.read', allowed: 200 },
  {
    name: 'tokens.issue',
    request: (f) => post(`/admin/users/${f.technical}/tokens`, { name: 'operations', days: 1 }),
    action: 'token.issue',
    allowed: 201,
    keep: (answer, f) => (f.token = field(answer, 'id')),
  },
  { name: 'tokens.revoke', request: (f) => post(`/admin/tokens/${f.token}/revoke`), action: 'token.revoke', allowed: 204 },
  { name: 'tokens.setCeiling', request: (f) => post('/admin/tokens/ceiling', { maxDays: f.ceiling }), action: 'token.ceiling', allowed: 200 },

  { name: 'audit.read', request: (f) => get(`/admin/audit?${new URLSearchParams({ user: f.user })}`), action: 'audit.read', allowed: 200 },

  { name: 'systems.list', request: () => get('/admin/systems'), action: 'deployment.uses', allowed: 200 },
  { name: 'systems.adapters', request: () => get('/admin/components'), action: 'deployment.read', allowed: 200 },
  { name: 'systems.texts', request: (f) => get(`/admin/components/${f.adapter}/texts/de`), action: 'deployment.read', allowed: 200 },
  { name: 'systems.read', request: (f) => get(`/admin/config/systems/${f.system}`), action: 'config.read', allowed: 404 },
  {
    name: 'systems.createPartner',
    request: (f) => post('/admin/config/parties/-/create', { name: f.party }),
    action: 'config.parties',
    allowed: 201,
  },
  {
    name: 'systems.saveSystem',
    request: (f) => post(`/admin/config/systems/${f.system}/-/save`, { expect: f.systemEtag, name: `${f.party} system`, instanceName: 'operations' }),
    action: 'config.connections',
    allowed: 200,
    keep: (answer, f) => (f.systemEtag = field(answer, 'etag')),
  },
  {
    name: 'systems.name',
    request: (f) => post(`/admin/config/systems/${f.system}/-/name`, { expect: f.systemEtag, name: `${f.party} system renamed`, description: null }),
    action: 'config.connections',
    allowed: 200,
  },
  {
    name: 'systems.saveConnection',
    request: (f) => post(`/admin/config/connections/${f.connection}/-/save`, { expect: f.connectionEtag, name: `${f.party} connection`, adapter: f.adapter, values: {} }),
    action: 'config.connections',
    allowed: 200,
  },

  { name: 'secrets.list', request: () => get('/admin/secrets'), action: 'secret.list', allowed: 200 },
  { name: 'secrets.create', request: (f) => post('/admin/secrets', { name: f.secret, kind: 'value', value: 'first' }), action: 'secret.write', allowed: 201 },
  { name: 'secrets.overwrite', request: (f) => post(`/admin/secrets/${f.secret}`, { kind: 'value', value: 'second' }), action: 'secret.write', allowed: 200 },
  { name: 'secrets.remove', request: (f) => ({ method: 'DELETE', path: `/admin/secrets/${f.secret}` }), action: 'secret.delete', allowed: 204 },

  {
    name: 'packages.undeploy',
    request: (f) => ({ method: 'DELETE', path: `/admin/packages/${f.package}?expect=${f.packageCommit}` }),
    action: 'package.undeploy',
    allowed: 200,
    screen: false,
  },
];

function get(path: string): Sent {
  return { method: 'GET', path };
}

function post(path: string, body?: unknown): Sent {
  return body === undefined ? { method: 'POST', path } : { method: 'POST', path, body };
}
