import { execFileSync } from 'node:child_process';
import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { expect, request, test, type APIRequestContext } from '@playwright/test';
import { OPERATIONS, type Fixture, type Sent } from './screenOperations';
import { deployWorkspace, servedPort } from './stack-workspace';

// Every operation of the screens the UI's server shows, and each route it passes that no screen sends yet, sent through
// that server outside development to the quickstart's node: a caller allowed its action gets the node's answer, and a
// caller without it is refused by the node.
const served = `https://localhost:${servedPort}`;
const admin = process.env.RAIL8_ADMIN_URL ?? 'http://127.0.0.1:8081';
const token = process.env.RAIL8_ADMIN_TOKEN ?? '';
// Users are never deleted, so each run has names of its own.
const run = (Number.MAX_SAFE_INTEGER - Date.now()).toString(36);
const PASSWORD = 'the caller of every operation chose this one';
// the roles besides administrator, which only an administrator may grant: the emergency key grants that one alone
const ROLES = ['developer', 'operator', 'message-bodies', 'secret-administrator', 'connection-administrator', 'party-administrator'];

/** A browser's calls to the UI's server: its cookies, and the session its page names on every call under /admin. */
interface Caller {
  context: APIRequestContext;
  session: string;
}

let node: APIRequestContext;
let allowed: Caller;
// a person without a role, whose first password is changed: the node refuses every action of a role
let roleless: Caller;
// a person whose first password is not changed: the node refuses every action but changing it
let unchanged: Caller;
const f: Fixture = {
  user: `e2e-${run}-subject`,
  technical: `e2e-${run}-technical`,
  made: `e2e-${run}-made`,
  password: PASSWORD,
  ownToken: '',
  token: '',
  ceiling: 0,
  message: '00000000000000000000000000',
  package: 'e2e-operations',
  packageCommit: '',
  secret: `e2e-${run}-operations`,
  party: `E2E ${run} operations`,
  system: `ops${run}`,
  systemEtag: '',
  connection: `ops${run}/rest`,
  adapter: 'http',
  connectionEtag: '',
  from: new Date(Date.now() - 3_600_000).toISOString(),
  to: new Date().toISOString(),
};

/**
 * A repository of the package `f.package`, without flows, made afresh in the quickstart's working folder with one commit,
 * whose id it returns.
 */
function packageRepository(): string {
  const repository = join(deployWorkspace, f.package);
  rmSync(repository, { recursive: true, force: true });
  mkdirSync(repository, { recursive: true });
  writeFileSync(
    join(repository, 'package.yaml'),
    `schemaVersion: 1\nkind: package\ntitle: Operations scenario\nname: ${f.package}\nversion: 0.1.0\ndescription: The package the operations scenario undeploys.\ndependencies: []\n`,
  );
  const git = (...args: string[]) => execFileSync('git', args, { cwd: repository, stdio: 'pipe' }).toString().trim();
  git('init', '-q', '-b', 'main');
  git('config', 'user.name', 'Stack Scenario');
  git('config', 'user.email', 'stack@example.com');
  git('add', '-A');
  git('commit', '-q', '-m', 'Start the operations scenario package');
  return git('rev-parse', 'HEAD');
}

/** Sends `sent` as `caller`'s page sends it. */
function send(caller: Caller, sent: Sent) {
  const headers: Record<string, string> = { 'rail8-session': caller.session, accept: 'application/json' };
  if (sent.body !== undefined) headers['content-type'] = 'application/json';
  return caller.context.fetch(sent.path, { method: sent.method, headers, data: sent.body === undefined ? undefined : JSON.stringify(sent.body) });
}

/** Makes the user `name` with the node's emergency key, as `rail8 user add` does: its first password, for a person. */
async function made(name: string, kind: 'person' | 'technical', roles: string[]): Promise<string> {
  const answer = await node.post('/admin/users', { data: { name, kind, roles } });
  expect(answer.status(), await answer.text()).toBe(201);
  return ((await answer.json()) as { firstPassword?: string }).firstPassword ?? '';
}

/** A person with `roles`, logged in through the UI's server; with `change`, their first password changed there too. */
async function person(name: string, roles: string[], change: boolean): Promise<Caller> {
  const first = await made(name, 'person', roles);
  const context = await request.newContext({
    baseURL: served,
    ignoreHTTPSErrors: true,
    extraHTTPHeaders: { 'sec-fetch-site': 'same-origin', 'sec-fetch-dest': 'empty', origin: served },
  });
  const login = await context.post('/session', { data: { name, password: first } });
  expect(login.status(), await login.text()).toBe(200);
  const caller = { context, session: ((await login.json()) as { session: string }).session };
  if (change) {
    const changed = await send(caller, { method: 'POST', path: '/admin/me/password', body: { current: first, next: PASSWORD } });
    expect(changed.status(), await changed.text()).toBe(204);
  }
  return caller;
}

test.beforeAll(async () => {
  node = await request.newContext({ baseURL: admin, extraHTTPHeaders: { authorization: `Bearer ${token}` } });
  allowed = await person(`e2e-${run}-allowed`, ['administrator'], true);
  const granted = await send(allowed, { method: 'POST', path: `/admin/users/e2e-${run}-allowed/roles`, body: { add: ROLES, remove: [] } });
  expect(granted.status(), await granted.text()).toBe(200);
  roleless = await person(`e2e-${run}-roleless`, [], true);
  unchanged = await person(`e2e-${run}-unchanged`, [], false);
  await made(f.user, 'person', []);
  await made(f.technical, 'technical', []);
  const tokens = await send(allowed, { method: 'GET', path: '/admin/tokens' });
  f.ceiling = ((await tokens.json()) as { maxDays: number }).maxDays;
  // what a write that creates the system and the connection states it replaces: the etag the node gives an absent object
  for (const [kind, key] of [['systems', f.system], ['connections', f.connection]] as const) {
    const absent = await send(allowed, { method: 'GET', path: `/admin/config/${kind}/${key}` });
    expect(absent.status(), await absent.text()).toBe(404);
    const etag = ((await absent.json()) as { object: { etag: string } }).object.etag;
    if (kind === 'systems') f.systemEtag = etag;
    else f.connectionEtag = etag;
  }
  // the package the undeploy removes, deployed over whatever an earlier run left
  f.packageCommit = packageRepository();
  const deployed = await send(allowed, { method: 'POST', path: '/admin/deploy', body: { repository: f.package, commit: f.packageCommit, expect: 'any' } });
  expect(deployed.status(), await deployed.text()).toBe(200);
});

test('an undeploy through the UI server that expects another commit is refused with the one the pool records, and the package stays', async () => {
  const other = '0'.repeat(40);
  const stale = await send(allowed, { method: 'DELETE', path: `/admin/packages/${f.package}?expect=${other}` });
  expect([stale.status(), await stale.json()]).toEqual([
    412,
    expect.objectContaining({ code: 'undeploy-stale', replaces: f.packageCommit, values: { package: f.package, expect: other, records: f.packageCommit } }),
  ]);
  const packages = await send(allowed, { method: 'GET', path: '/admin/packages' });
  expect(((await packages.json()) as { items: { name: string }[] }).items.map((item) => item.name)).toContain(f.package);
});

test.afterAll(async () => {
  await Promise.all([node, allowed?.context, roleless?.context, unchanged?.context].map((context) => context?.dispose()));
});

test('every operation of the screens passes the UI server: the node answers a caller allowed its action and refuses one without it', async () => {
  const answers: [string, number, unknown][] = [];
  const refusals: [string, number, unknown][] = [];
  for (const operation of OPERATIONS) {
    const sent = operation.request(f);
    // its own action is the one a person is refused only before changing the first password
    const refused = await send(operation.action.startsWith('self.') ? unchanged : roleless, sent);
    const body = (await refused.json().catch(() => null)) as { code?: string; values?: { action?: string } } | null;
    refusals.push([operation.name, refused.status(), { code: body?.code, action: body?.values?.action }]);
    const answer = await send(allowed, sent);
    const text = await answer.text();
    answers.push([operation.name, answer.status(), answer.status() === operation.allowed ? undefined : text]);
    if (answer.status() === operation.allowed && operation.keep !== undefined) operation.keep(JSON.parse(text), f);
  }
  expect(answers).toEqual(OPERATIONS.map((operation) => [operation.name, operation.allowed, undefined]));
  expect(refusals).toEqual(
    OPERATIONS.map((operation) => [
      operation.name,
      403,
      { code: operation.action.startsWith('self.') ? 'password-change-required' : 'not-allowed', action: operation.action },
    ]),
  );
});
