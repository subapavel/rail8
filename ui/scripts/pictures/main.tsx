import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { ArtifactKinds } from '../../src/artifacts';
import { flowKinds } from '../../src/endpoints/screen';
import { homeScreen } from '../../src/Home';
import { chooseLanguage } from '../../src/language';
import { fakeApiClient } from '../../src/mapping/api/fake/fake-api';
import { mappingKind } from '../../src/mapping/screen';
import { messagesScreen } from '../../src/messages/screen';
import { storageBrowserState } from '../../src/mapping/studio/browser-state/browser-state';
import { PackagesError, type PackagesApi } from '../../src/packages/api';
import { findArtifacts, packagesScreen } from '../../src/packages/screen';
import { screenList, type Screen } from '../../src/screens';
import { sessionClient, type Me } from '../../src/session';
import { SessionGate } from '../../src/SessionGate';
import { Shell } from '../../src/Shell';
import { secretsScreen } from '../../src/secrets/screen';
import { partnersScreen, systemsScreen } from '../../src/systems/screen';
import { auditScreen, myTokensScreen, tokensScreen, usersScreen } from '../../src/users/screen';
import { pictureAudit } from './audit';
import { pictureEndpoints, pictureFlows } from './flows';
import { pictureMessages, type CountsAnswer } from './messages';
import { MonitorProposal } from './MonitorProposal';
import { MonitorTrace } from './MonitorTrace';
import { pictureOverview, type OverviewAnswer } from './overview';
import { pictureSecrets } from './secrets';
import { pictureSystems } from './systems';
import { pictureUsers } from './users';
import { NOW, pictureWorld } from './world';

// The application with every screen of its modules, for the pictures that scripts/pictures.mjs takes: Packages and
// Quick open over the fake world of world.ts at a fixed time, its flows and endpoints opening over the folder of
// flows.ts and its mappings over the fake mapping service, and the other screens as the application has them, which
// the pictures never open. The production build of the application leaves the page out.
const people = pictureUsers(() => NOW);
const modules = import.meta.glob('../../src/*/module.tsx', { eager: true });
const query = new URLSearchParams(location.search);
// with ?workspace=empty, Packages shows a working folder that holds nothing; with ?workspace=none, a server that has no
// working folder, as the UI's server outside development
const folder = query.get('workspace');
const world =
  folder === 'none'
    ? { ...pictureWorld(true), list: () => Promise.reject(PackagesError.of(404, { error: 'this server has no working folder', code: 'no-working-folder', values: {} })) }
    : pictureWorld(folder === 'empty');
// with ?settings=unfinished, the invoice files' settings and the invoice-out flow's sender are not finished
const unfinished = query.get('settings') === 'unfinished';
// with ?orders=constant, expression, unset or old, the orders flow sets the prop its send goes by another way
const kinds = new Map(
  [...flowKinds(pictureFlows(world, unfinished, query.get('orders')), pictureEndpoints(unfinished)), mappingKind(fakeApiClient(), storageBrowserState(window.sessionStorage))].map((kind) => [kind.kind, kind]),
);
// with ?lists=empty, Systems, Partners, Secrets and My tokens show a node that holds none of their rows
const lists = query.get('lists') === 'empty';
const systems = pictureSystems(lists);
/** `api`, whose deploys the node refuses: a flow of the package did not start, its address served by another flow already. */
const startRefused = (api: PackagesApi): PackagesApi => ({
  ...api,
  deploy: (repository, body) =>
    body.check
      ? api.deploy(repository, body)
      : Promise.reject(
          PackagesError.of(500, {
            error: "flow 'orders/from-shop' did not start: the direct address /orders is served by the flow billing/orders-in already",
            code: 'flow-did-not-start',
            values: { flow: 'orders/from-shop' },
            cause: {
              namespace: 'component',
              scheme: 'direct',
              code: 'address-taken',
              template: 'the direct address {address} is served by the flow {flow} already',
              values: { address: '/orders', flow: 'billing/orders-in' },
              refs: { flow: { kind: 'flow', key: 'billing/orders-in' } },
            },
            names: { 'flow:billing/orders-in': { name: 'Orders into billing' } },
          }),
        ),
});
const monitorPreview = query.get('monitor') === 'proposal';
if (monitorPreview && query.get('lang') === 'cs') chooseLanguage('cs');
const messagesApi = pictureMessages((query.get('counts') ?? 'exact') as CountsAnswer);
const messages = messagesScreen(messagesApi, () => NOW);
const fakes: Record<string, Screen> = {
  // with ?deploy=refused, the node refuses every deploy for a flow that did not start
  packages: packagesScreen(query.get('deploy') === 'refused' ? startRefused(world) : world, () => NOW),
  // with ?counts=bound, ended or no-route, the node counts past its limit, its database ends the count, or it is older than the page
  messages: monitorPreview ? { ...messages, render: open => <MonitorProposal api={messagesApi} open={open} initialMessage={query.get('traceExample')}/> } : messages,
  users: usersScreen(people.users, people.tokens),
  tokens: tokensScreen(people.tokens),
  audit: auditScreen(pictureAudit()),
  'my-tokens': myTokensScreen(lists ? { ...people.tokens, mine: async () => ({ ...(await people.tokens.mine()), tokens: [] }) } : people.tokens),
  secrets: secretsScreen(pictureSecrets(() => NOW, lists)),
  partners: partnersScreen(systems),
  systems: systemsScreen(systems),
};
// with ?overview=empty or loading, Home shows a node that runs nothing yet, or one that has not answered yet
const home = homeScreen(pictureOverview((query.get('overview') ?? 'busy') as OverviewAnswer), () => NOW);
const screens = screenList(home, modules).map((screen) => fakes[screen.id] ?? screen);

// With ?session=out, first, in, none, admin, developer, config, secrets or failed, the frame stands behind the session's gate over a
// fake UI server: nobody logged in, an operator with a first password, an operator logged in, who may not open a mapping nor
// read a body, a person with no role, an administrator on a node that holds the emergency key, a developer, a developer
// who also administers connections and partners, a secret administrator, or a UI server that answers 503. `start`
// names the screen open at first. `window.endSession()` ends the session, so the login shows over the open tabs.
const OPERATOR: Me = {
  name: 'anna',
  kind: 'person',
  roles: ['operator'],
  actions: ['self.read', 'self.password', 'self.logout', 'self.tokens', 'self.token-issue', 'message.read', 'message.retry', 'deployment.read', 'deployment.uses'],
  refused: {
    'module.call': { code: 'not-allowed', needs: ['developer', 'administrator'] },
    'message.body': { code: 'not-allowed', needs: ['message-bodies'] },
    'package.deploy': { code: 'not-allowed', needs: ['developer'] },
  },
  via: 'session',
  firstPassword: false,
  expiresAt: '2026-11-24T23:00:00Z',
  emergencyKey: false,
  session: '0123456789abcdef',
};
const NOBODY: Me = {
  ...OPERATOR,
  name: 'bob',
  roles: [],
  actions: ['self.read', 'self.password', 'self.logout', 'self.tokens', 'self.token-issue'],
  refused: {
    ...OPERATOR.refused,
    'message.read': { code: 'not-allowed', needs: ['operator'] },
    'deployment.read': { code: 'not-allowed', needs: ['developer', 'operator'] },
    'deployment.uses': { code: 'not-allowed', needs: ['developer', 'operator', 'connection-administrator', 'party-administrator'] },
  },
};
const ADMINISTRATOR: Me = {
  ...OPERATOR,
  name: 'alice',
  roles: ['administrator'],
  actions: [
    'self.read', 'self.password', 'self.logout', 'self.tokens', 'self.token-issue', 'user.read', 'user.create', 'roles.change', 'administrators.change',
    'user.block', 'user.password-reset', 'session.end', 'token.read', 'token.issue', 'token.revoke', 'token.ceiling', 'audit.read',
  ],
  refused: {
    'message.read': { code: 'not-allowed', needs: ['operator'] },
    'deployment.read': { code: 'not-allowed', needs: ['developer', 'operator'] },
    'deployment.uses': { code: 'not-allowed', needs: ['developer', 'operator', 'connection-administrator', 'party-administrator'] },
    'module.call': { code: 'not-allowed', needs: ['developer'] },
  },
  emergencyKey: true,
};
const DEVELOPER: Me = {
  ...OPERATOR,
  name: 'dana',
  roles: ['developer'],
  actions: ['self.read', 'self.password', 'self.logout', 'self.tokens', 'self.token-issue', 'deployment.read', 'deployment.uses', 'module.call', 'package.deploy', 'secret.list'],
  refused: {
    'message.read': { code: 'not-allowed', needs: ['operator'] },
    'secret.write': { code: 'not-allowed', needs: ['secret-administrator'] },
    'secret.delete': { code: 'not-allowed', needs: ['secret-administrator'] },
    'config.connections': { code: 'not-allowed', needs: ['connection-administrator'] },
    'config.parties': { code: 'not-allowed', needs: ['party-administrator'] },
  },
};
const CONFIGURER: Me = {
  ...DEVELOPER,
  name: 'connie',
  roles: ['developer', 'connection-administrator', 'party-administrator'],
  actions: [...DEVELOPER.actions, 'config.read', 'config.connections', 'config.parties'],
  refused: { 'message.read': { code: 'not-allowed', needs: ['operator'] } },
};
const SECRET_ADMINISTRATOR: Me = {
  ...OPERATOR,
  name: 'sam',
  roles: ['secret-administrator'],
  actions: ['self.read', 'self.password', 'self.logout', 'self.tokens', 'self.token-issue', 'secret.list', 'secret.write', 'secret.delete'],
  refused: {
    'message.read': { code: 'not-allowed', needs: ['operator'] },
    'deployment.read': { code: 'not-allowed', needs: ['developer', 'operator'] },
    'deployment.uses': { code: 'not-allowed', needs: ['developer', 'operator', 'connection-administrator', 'party-administrator'] },
  },
};
const SESSIONS: Record<string, Me> = { none: NOBODY, admin: ADMINISTRATOR, developer: DEVELOPER, config: CONFIGURER, secrets: SECRET_ADMINISTRATOR };
const scene = query.get('session');
let ended = false;
const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });
const client = sessionClient({
  send: async (input, init) => {
    if (String(input) === '/session' && init?.method === 'POST') return json(401, { error: 'the login is refused', code: 'login-refused' });
    // the first password's change is refused, as for a password that is not the one logged in with
    if (String(input) === '/admin/me/password') return json(403, { error: 'the current password is wrong', code: 'wrong-password' });
    if (String(input) === '/session') {
      if (scene === 'out') return json(401, { code: 'no-credential' });
      if (scene === 'failed') return json(503, { error: 'the node at 127.0.0.1:8081 is busy', code: 'busy' });
      return json(200, (scene !== null && SESSIONS[scene]) || { ...OPERATOR, firstPassword: scene === 'first' });
    }
    return ended ? json(401, { code: 'session-ended' }) : json(200, {});
  },
  reload: () => undefined,
  timer: () => new Promise(() => undefined),
});
Object.assign(window, {
  endSession: () => {
    ended = true;
    void client.fetch('/admin/messages');
  },
});

const frame = <Shell screens={screens} start={query.get('start') ?? home.id} find={(found) => findArtifacts(world, found, () => NOW)} />;
const shell = monitorPreview ? <MonitorTrace api={messagesApi} historical={query.has('traceExample')}>{frame}</MonitorTrace> : frame;
createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <ArtifactKinds.Provider value={kinds}>{scene === null ? shell : <SessionGate client={client}>{shell}</SessionGate>}</ArtifactKinds.Provider>
  </StrictMode>,
);
