import { createRoot, type Root } from 'react-dom/client';
import { ArtifactKinds, type Artifact, type ArtifactKind } from '../artifacts';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { chooseLanguage } from '../language';
import { opened } from '../motion-test';
import { chooseOption } from '../select-test';
import { SessionGate } from '../SessionGate';
import type { Screen } from '../screens';
import { sessionClient, type Me } from '../session';
import { Shell } from '../Shell';
import { adapterNames } from '../adapterTitles';
import { SystemsError, type NamedKind, type SystemList, type SystemsApi } from './api';
import { partnersScreen, systemsScreen } from './screen';

const DEMO_PACKAGE = { name: 'demo', title: 'Demo integrations', repository: 'demo-repository' };
const SALES_PACKAGE = { name: 'sales', title: 'Orders', repository: null };
const INVOICES = { flow: { id: 'demo/invoice-sync', title: 'Invoices to the partner' }, package: DEMO_PACKAGE };
const FILES = { flow: { id: 'demo/sftp-invoice', title: 'Invoice files' }, package: DEMO_PACKAGE };

/**
 * The demo's systems and three more, as the node lists them, sorted by partner name and name: ACME's ERP, used by two
 * flows; billing, of no partner, whose outbox is a flow's sender and whose archive no flow uses; a CRM with no instance
 * name and a connection the environment does not hold; Globex's ERP, mocked; and a system a flow uses that the environment
 * does not hold at all. Initech is a partner with no system. So each state of a connection shows once. Every key differs
 * from every name, so that a key on the screen shows.
 */
const DEMO: SystemList = {
  environment: 'dev',
  parties: [
    { key: 'acme', name: 'ACME Corporation', description: 'Our domestic partner' },
    { key: 'globex', name: 'Globex', description: null },
    { key: 'initech', name: 'Initech', description: 'A partner with no system yet' },
  ],
  systems: [
    {
      key: 'acme-erp',
      name: 'ERP',
      description: 'ERP of the domestic partner',
      party: { key: 'acme', name: 'ACME Corporation' },
      instanceName: 'ACME-ERP-DEV',
      connections: [
        {
          key: 'acme-erp/rest',
          name: 'Invoice API',
          description: 'Its invoices',
          adapter: 'http',
          state: 'set',
          flows: [
            { ...INVOICES, path: 'k3f9x2', labels: [{ name: 'send', type: 'to' }] },
            { ...FILES, path: 'm8q1ab/q81mzc', labels: [{ name: 'Partner delivery', type: 'process', process: 'deliver' }, { name: null, type: 'to' }] },
          ],
        },
      ],
    },
    {
      key: 'billing',
      name: 'Billing',
      description: null,
      party: null,
      instanceName: 'BILLING-DEV',
      connections: [
        { key: 'billing/archive', name: 'Archive', description: null, adapter: 'drop', state: 'stopped', flows: [] },
        { key: 'billing/sftp', name: 'Outbox', description: null, adapter: 'sftp', state: 'set', flows: [{ ...FILES, path: 'from', labels: null }] },
      ],
    },
    {
      key: 'crm',
      name: 'CRM',
      description: 'Customers and their orders',
      party: null,
      instanceName: null,
      connections: [
        {
          key: 'crm/api',
          name: null,
          description: null,
          adapter: 'http',
          state: 'missing',
          flows: [{ flow: { id: 'sales/customer-sync', title: 'Customers to the CRM' }, package: SALES_PACKAGE, path: 'c7d2e1', labels: [{ name: 'send-customer', type: 'to' }] }],
        },
      ],
    },
    {
      key: 'globex-erp',
      name: 'ERP',
      description: null,
      party: { key: 'globex', name: 'Globex' },
      instanceName: 'GLOBEX-ERP-DEV',
      connections: [{ key: 'globex-erp/rest', name: 'Invoice API', description: null, adapter: 'http', state: 'mocked', flows: [] }],
    },
    {
      key: 'people-dir',
      name: null,
      description: null,
      party: null,
      instanceName: null,
      connections: [
        {
          key: 'people-dir/ldap',
          name: null,
          description: null,
          adapter: 'ldap',
          state: 'missing',
          flows: [{ flow: { id: 'sales/staff-sync', title: null }, package: { name: 'sales', title: null, repository: null }, path: 'x1y2z3', labels: null }],
        },
      ],
    },
  ],
};

/** Every key, id and scheme `list` holds: of its partners, systems, connections and their adapters, flows and packages. */
const keysOf = (list: SystemList): string[] => [
  ...list.parties.map((p) => p.key),
  ...list.systems.flatMap((s) => [
    s.key,
    ...s.connections.flatMap((c) => [c.key, c.adapter, ...c.flows.flatMap((use) => [use.flow.id, use.package.name])]),
  ]),
];

/**
 * The adapters of the node: HTTP and SFTP by their titles, and one without a title, the Archive's; the node does not have
 * the adapter of the directory's connection. Only SFTP's title has a Czech translation.
 */
const ADAPTERS = adapterNames([
  { scheme: 'drop', title: null, titleKey: null },
  { scheme: 'http', title: 'HTTP', titleKey: 'http.title' },
  { scheme: 'sftp', title: 'SFTP', titleKey: 'sftp.title' },
]);

/** Fails when the page's text holds any key, id or scheme of {@link DEMO}. */
function expectNoKey() {
  const text = document.body.textContent ?? '';
  expect(keysOf(DEMO).filter((key) => text.includes(key))).toEqual([]);
}

/** A node the read-only tests never write to. */
const unwritten: Omit<SystemsApi, 'list'> = {
  adapters: async () => ADAPTERS,
  texts: async (scheme, language) => (scheme === 'sftp' && language === 'cs' ? { 'sftp.title': 'Soubory přes SFTP' } : null),
  read: () => Promise.reject(new Error('no read')),
  createPartner: () => Promise.reject(new Error('no write')),
  name: () => Promise.reject(new Error('no write')),
  saveSystem: () => Promise.reject(new Error('no write')),
  saveConnection: () => Promise.reject(new Error('no write')),
};

let root: Root | undefined;
let host: HTMLElement | undefined;

afterEach(() => {
  root?.unmount();
  host?.remove();
  document.body.innerHTML = '';
  chooseLanguage('en');
  localStorage.removeItem('rail8.language');
});

/** A Shell with the Partners and Systems screens over a node that answers each read with `answers` in turn, on `start`; gives how many reads it answered. */
function render(start: 'partners' | 'systems', ...answers: (SystemList | Error)[]) {
  const reads = { count: 0 };
  const api: SystemsApi = {
    ...unwritten,
    list: async () => {
      const answer = answers[Math.min(reads.count++, answers.length - 1)]!;
      if (answer instanceof Error) throw answer;
      return answer;
    },
  };
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(<Shell screens={[partnersScreen(api), systemsScreen(api)]} start={start} />);
  return reads;
}

/** The flow files of the working folder in the tests that link: the demo's repository holds Invoices to the partner, not Invoice files. */
const WORKING_FLOWS: Artifact[] = [
  { path: 'demo-repository/flows/invoice-sync.yaml', kind: 'flow', id: 'invoice-sync' },
  { path: 'other-repository/flows/sftp-invoice.yaml', kind: 'flow', id: 'sftp-invoice' },
];

/**
 * What the links of Where used open in these tests: the Packages screen, whose focus on a repository is that package's
 * tab, and the kind flow over {@link WORKING_FLOWS}, whose tab says the step it was opened at; each tab needs `action`
 * when one is given.
 */
function linkTargets(action?: string) {
  const needs = action === undefined ? {} : { action };
  const packages: Screen = {
    id: 'packages',
    title: 'Packages',
    render: () => <p>Every package</p>,
    focus: ({ repository }) =>
      repository === undefined ? null : { id: `package:${repository}`, title: 'Package tab', ...needs, render: () => <p>The package in {repository}</p> },
  };
  const flow: ArtifactKind = {
    kind: 'flow',
    open: (path, step) => ({ id: `flow:${path}`, title: 'Flow tab', ...needs, render: () => <p>{`The flow in ${path}${step === undefined ? '' : ` at ${step}`}`}</p> }),
    Change: () => null,
    list: async () => WORKING_FLOWS,
  };
  return { packages, kinds: new Map([['flow', flow]]) };
}

/** A Shell with the Partners, Systems and Packages screens and the kind flow of {@link linkTargets}, over a node that lists {@link DEMO}, as `me` when given. */
function renderLinked({ me, action }: { me?: Me; action?: string } = {}) {
  const api: SystemsApi = { ...unwritten, list: async () => DEMO };
  const { packages, kinds } = linkTargets(action);
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  const shell = (
    <ArtifactKinds.Provider value={kinds}>
      <Shell screens={[partnersScreen(api), systemsScreen(api), packages]} start="systems" />
    </ArtifactKinds.Provider>
  );
  if (me === undefined) {
    root.render(shell);
    return;
  }
  const client = sessionClient({
    send: (async () => new Response(JSON.stringify(me), { status: 200, headers: { 'content-type': 'application/json' } })) as typeof fetch,
    reload: () => undefined,
    timer: () => new Promise(() => undefined),
  });
  root.render(<SessionGate client={client}>{shell}</SessionGate>);
}

const heading = (name: string) => page.getByRole('heading', { level: 1, name });
const rowIn = (table: string, text: string) =>
  page
    .getByRole('table', { name: table })
    .getByRole('row')
    .filter({ has: page.getByText(text, { exact: true }) })
    .first();
const search = () => page.getByRole('searchbox', { name: 'Search the systems' });

/** Opens the system named `name`, of `partner` when it has one, from the Systems screen. */
async function openSystem(name: string, partner?: string) {
  await rowIn('Systems', partner ?? name)
    .getByRole('button', { name, exact: true })
    .click();
}

describe('the Systems screen', () => {
  test('lists each system by its name, with its partner by name, instance name, connections and description, and no key', async () => {
    render('systems', DEMO);
    await expect.element(heading('Systems (5)')).toBeVisible();
    await expect.element(page.getByText('Environment dev', { exact: true })).toBeVisible();
    await expect.element(rowIn('Systems', 'ACME-ERP-DEV')).toMatchTextContent(/^ACME Corporation\s*ERP\s*ACME-ERP-DEV\s*1\s*ERP of the domestic partner$/);
    await expect.element(rowIn('Systems', 'BILLING-DEV')).toMatchTextContent(/^-\s*Billing\s*BILLING-DEV\s*2\s*-$/);
    await expect.element(rowIn('Systems', 'CRM')).toMatchTextContent(/^-\s*CRM\s*Not set\s*1\s*Customers and their orders$/);
    await expect.element(rowIn('Systems', 'GLOBEX-ERP-DEV')).toMatchTextContent(/^Globex\s*ERP\s*GLOBEX-ERP-DEV\s*1\s*-$/);
    await expect.element(page.getByRole('columnheader', { name: 'Key' })).not.toBeInTheDocument();
    expectNoKey();
  });

  test('says of a system the environment does not hold that it is not set, and which flows use it', async () => {
    render('systems', DEMO);
    await expect
      .element(rowIn('Systems', 'Not set in this environment'))
      .toMatchTextContent(/^-\s*Not set in this environment\s*Not set\s*1\s*Used by Removed flow \(At a step\)$/);
    await rowIn('Systems', 'Not set in this environment').getByRole('button', { name: 'Not set in this environment' }).click();
    await expect.element(heading('Not set in this environment')).toBeVisible();
    await expect
      .element(rowIn('Connections', 'Missing'))
      .toMatchTextContent(/^Not set in this environment\s*An adapter this node does not have\s*Missing\s*Used by Removed flow \(At a step\)\s*Where used\s*Create$/);
    expectNoKey();
  });

  test('narrows the systems as a search is typed, by name, partner name, instance name and description, never by key', async () => {
    render('systems', DEMO);
    await search().fill('globex');
    await expect.element(heading('Systems (1)')).toBeVisible();
    await expect.element(rowIn('Systems', 'GLOBEX-ERP-DEV')).toBeVisible();
    await search().fill('corporation');
    await expect.element(heading('Systems (1)')).toBeVisible();
    await expect.element(rowIn('Systems', 'ACME-ERP-DEV')).toBeVisible();
    await search().fill('billing-dev');
    await expect.element(rowIn('Systems', 'BILLING-DEV')).toBeVisible();
    await search().fill('domestic');
    await expect.element(rowIn('Systems', 'ACME-ERP-DEV')).toBeVisible();
    await expect.element(heading('Systems (1)')).toBeVisible();
    await search().fill('people-dir');
    await expect.element(page.getByText('Nothing matches “people-dir”')).toBeVisible();
  });

  test('opens a system as a tab with its facts and its connections, each with its type by its title and state, and no flow', async () => {
    render('systems', DEMO);
    await openSystem('Billing');
    await expect.element(heading('Billing')).toBeVisible();
    await expect.element(page.getByText('BILLING-DEV', { exact: true }).last()).toBeVisible();
    await expect.element(rowIn('Connections', 'Archive')).toMatchTextContent(/^Archive\s*An adapter without a name\s*Stopped\s*-\s*Where used\s*Edit$/);
    await expect.element(rowIn('Connections', 'Outbox')).toMatchTextContent(/^Outbox\s*SFTP\s*Set\s*-\s*Where used\s*Edit$/);
    await page.getByRole('tab', { name: 'Systems' }).click();
    await openSystem('ERP', 'ACME Corporation');
    await expect.element(heading('ERP (ACME Corporation)')).toBeVisible();
    await expect.element(page.getByText('ACME Corporation', { exact: true }).last()).toBeVisible();
    await expect.element(page.getByText('ERP of the domestic partner', { exact: true }).last()).toBeVisible();
    await expect.element(rowIn('Connections', 'Invoice API')).toMatchTextContent(/^Invoice API\s*HTTP\s*Set\s*Its invoices\s*Where used\s*Edit$/);
    expectNoKey();
  });

  test('leaves the types empty while the node does not tell its adapters, never saying it lacks them', async () => {
    const api: SystemsApi = { ...unwritten, adapters: () => Promise.reject(new Error('not allowed')), list: async () => DEMO };
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
    root.render(<Shell screens={[partnersScreen(api), systemsScreen(api)]} start="systems" />);
    await openSystem('Billing');
    await expect.element(rowIn('Connections', 'Outbox')).toMatchTextContent(/^Outbox\s*Set\s*-\s*Where used\s*Edit$/);
    expect(document.body.textContent).not.toContain('An adapter this node does not have');
    expectNoKey();
  });

  test('says of a connection the environment does not hold that it is not set, and which flows use it, and never its key', async () => {
    render('systems', DEMO);
    await openSystem('CRM');
    const row = rowIn('Connections', 'Missing');
    await expect.element(row).toMatchTextContent(/^Not set in this environment\s*HTTP\s*Missing\s*Used by Customers to the CRM \(At step send-customer\)\s*Where used\s*Create$/);
    await row.getByRole('button', { name: /expand/i }).click();
    const facts = page.getByLabelText('Details of Not set in this environment');
    await expect.element(facts).toMatchTextContent(/^Type\s*HTTP\s*State in this environment\s*Missing\s*Description\s*-$/);
    await expect.element(page.getByText('Not set', { exact: true }).last()).toBeVisible();
    expectNoKey();
  });

  test('opens where a connection is used as a table of the flows by their titles, with how each uses it, a step by its labels', async () => {
    render('systems', DEMO);
    await openSystem('ERP', 'ACME Corporation');
    await rowIn('Connections', 'Invoice API').getByRole('button', { name: 'Where used' }).click();
    await expect.element(heading('Where used: ERP (ACME Corporation) › Invoice API (2)')).toBeVisible();
    await expect.element(rowIn('Where used', 'Invoices to the partner')).toMatchTextContent(/^Demo integrations\s*Invoices to the partner\s*At step send$/);
    await expect.element(rowIn('Where used', 'Invoice files')).toMatchTextContent(/^Demo integrations\s*Invoice files\s*At step Partner delivery › Send to an endpoint$/);
    expectNoKey();
  });

  test('opens where a system is used, with the connection each flow uses, a sender among them', async () => {
    render('systems', DEMO);
    await openSystem('Billing');
    await page.getByRole('button', { name: 'Where used', exact: true }).first().click();
    await expect.element(heading('Where used: Billing (1)')).toBeVisible();
    await expect.element(rowIn('Where used', 'Invoice files')).toMatchTextContent(/^Demo integrations\s*Invoice files\s*Outbox\s*As the flow's sender$/);
  });

  test('names a flow no longer deployed as removed where its use is listed, and a step it keeps no labels for as a step', async () => {
    render('systems', DEMO);
    await openSystem('Not set in this environment');
    await page.getByRole('button', { name: 'Where used', exact: true }).first().click();
    await expect.element(heading('Where used: Not set in this environment (1)')).toBeVisible();
    await expect.element(rowIn('Where used', 'Removed flow')).toMatchTextContent(/^-\s*Removed flow\s*Not set in this environment\s*At a step$/);
    expectNoKey();
  });

  test("links a use's package, flow and step to their tabs where the working folder holds them, and the step opens the flow at it", async () => {
    renderLinked();
    await openSystem('ERP', 'ACME Corporation');
    await rowIn('Connections', 'Invoice API').getByRole('button', { name: 'Where used' }).click();
    const invoices = rowIn('Where used', 'Invoices to the partner');
    await expect.element(invoices).toMatchTextContent(/^Demo integrations\s*Invoices to the partner\s*At step send$/);
    await invoices.getByRole('button', { name: 'At step send', exact: true }).click();
    await expect.element(page.getByText('The flow in demo-repository/flows/invoice-sync.yaml at k3f9x2', { exact: true })).toBeVisible();
    await page.getByRole('tab', { name: /^Where used/ }).click();
    await invoices.getByRole('button', { name: 'Demo integrations', exact: true }).click();
    await expect.element(page.getByText('The package in demo-repository', { exact: true })).toBeVisible();
    await page.getByRole('tab', { name: /^Where used/ }).click();
    await invoices.getByRole('button', { name: 'Invoices to the partner', exact: true }).click();
    await expect.element(page.getByText(/^The flow in demo-repository\/flows\/invoice-sync\.yaml/)).toBeVisible();
    // the demo's repository holds no file of Invoice files: its package is a link, the flow and its step plain text
    await page.getByRole('tab', { name: /^Where used/ }).click();
    const files = rowIn('Where used', 'Invoice files');
    await expect.element(files.getByRole('button', { name: 'Demo integrations', exact: true })).toBeVisible();
    expect(files.getByRole('button').elements()).toHaveLength(1);
  });

  test('shows as plain text the package and flow of a use whose package was deployed with no repository', async () => {
    renderLinked();
    await openSystem('CRM');
    await rowIn('Connections', 'Missing').getByRole('button', { name: 'Where used' }).click();
    const row = rowIn('Where used', 'Customers to the CRM');
    await expect.element(row).toMatchTextContent(/^Orders\s*Customers to the CRM\s*At step send-customer$/);
    expect(row.getByRole('button').elements()).toHaveLength(0);
  });

  test('shows as plain text what the caller may not open', async () => {
    renderLinked({ me: READER, action: 'deployment.read' });
    await openSystem('ERP', 'ACME Corporation');
    await rowIn('Connections', 'Invoice API').getByRole('button', { name: 'Where used' }).click();
    const row = rowIn('Where used', 'Invoices to the partner');
    await expect.element(row).toMatchTextContent(/^Demo integrations\s*Invoices to the partner\s*At step send$/);
    expect(row.getByRole('button').elements()).toHaveLength(0);
  });

  test('says when no flow uses a connection', async () => {
    render('systems', DEMO);
    await openSystem('Billing');
    await rowIn('Connections', 'Archive').getByRole('button', { name: 'Where used' }).click();
    await expect.element(heading('Where used: Billing › Archive (0)')).toBeVisible();
    await expect.element(page.getByText('No flow of the node uses it')).toBeVisible();
  });

  test('says on its tab, under its name, that a system has left the environment once read again', async () => {
    const gone = { ...DEMO, systems: DEMO.systems.filter((s) => s.key !== 'acme-erp') };
    const reads = render('systems', DEMO, DEMO, gone);
    await openSystem('ERP', 'ACME Corporation');
    await expect.element(rowIn('Connections', 'Invoice API')).toBeVisible();
    const refresh = page.getByRole('button', { name: 'Refresh' });
    await expect.element(refresh).toHaveTextContent('Refresh');
    expect(refresh.element().querySelector('.anticon-reload')).not.toBeNull();
    await refresh.click();
    await expect.element(page.getByText('The environment no longer holds this system')).toBeVisible();
    await expect.element(heading('ERP (ACME Corporation)')).toBeVisible();
    expect(reads.count).toBe(3);
  });

  test('narrows where a system is used as a search is typed, by package and flow titles', async () => {
    render('systems', DEMO);
    await openSystem('ERP', 'ACME Corporation');
    await page.getByRole('button', { name: 'Where used', exact: true }).first().click();
    await page.getByRole('searchbox', { name: 'Search the flows' }).fill('files');
    await expect.element(heading('Where used: ERP (ACME Corporation) (1)')).toBeVisible();
    await expect.element(rowIn('Where used', 'Invoice files')).toBeVisible();
    await page.getByRole('searchbox', { name: 'Search the flows' }).fill('integrations');
    await expect.element(heading('Where used: ERP (ACME Corporation) (2)')).toBeVisible();
    await page.getByRole('searchbox', { name: 'Search the flows' }).fill('invoice-sync');
    await expect.element(page.getByText('Nothing matches “invoice-sync”')).toBeVisible();
  });

  test('says where a connection is used that it has left the environment once read again', async () => {
    const gone = { ...DEMO, systems: DEMO.systems.filter((s) => s.key !== 'crm') };
    const reads = render('systems', DEMO, DEMO, DEMO, gone);
    await openSystem('CRM');
    await rowIn('Connections', 'Missing').getByRole('button', { name: 'Where used' }).click();
    await expect.element(rowIn('Where used', 'Customers to the CRM')).toBeVisible();
    await page.getByRole('button', { name: 'Refresh' }).last().click();
    await expect.element(page.getByText('The environment no longer holds it')).toBeVisible();
    expect(reads.count).toBe(4);
  });

  test('says when the environment holds no system, and what is listed here', async () => {
    render('systems', { environment: 'dev', parties: [], systems: [] });
    await expect.element(page.getByText('No systems', { exact: true })).toBeVisible();
    await expect.element(page.getByText('The systems of this environment and their connections are listed here.')).toBeVisible();
  });

  test('shows why the systems could not be read, and reads them again on Try again', async () => {
    const reads = render('systems', new Error('the node answered 503'), DEMO);
    await expect.element(page.getByText('The systems could not be read')).toBeVisible();
    await expect.element(page.getByText('the node answered 503')).toBeVisible();
    await page.getByRole('button', { name: 'Try again' }).click();
    await expect.element(rowIn('Systems', 'ACME-ERP-DEV')).toBeVisible();
    expect(reads.count).toBe(2);
  });

  test('speaks Czech, its menu, headings and headers included', async () => {
    chooseLanguage('cs');
    render('systems', DEMO);
    await expect.element(page.getByRole('navigation', { name: 'Obrazovky' }).getByText('Konfigurace', { exact: true })).toBeVisible();
    await expect.element(heading('Systémy (5)')).toBeVisible();
    for (const header of ['Protistrana', 'Název', 'Název instance', 'Spojení', 'Popis'])
      await expect.element(page.getByRole('columnheader', { name: header, exact: true })).toBeVisible();
    await expect.element(rowIn('Systémy', 'CRM')).toMatchTextContent(/Nenastaveno/);
    await expect.element(rowIn('Systémy', 'Toto prostředí ho nemá')).toMatchTextContent(/Používají ho: Odebraný tok \(V jednom z kroků\)$/);
    await rowIn('Systémy', 'BILLING-DEV').getByRole('button', { name: 'Billing', exact: true }).click();
    await expect.element(page.getByRole('heading', { level: 2, name: 'Spojení' })).toBeVisible();
    await expect.element(rowIn('Spojení', 'Outbox')).toMatchTextContent(/^Outbox\s*Soubory přes SFTP\s*/);
    await expect.element(rowIn('Spojení', 'Archive')).toMatchTextContent(/^Archive\s*Adaptér bez názvu\s*/);
    await page.getByRole('button', { name: 'Kde se používá', exact: true }).first().click();
    await expect.element(rowIn('Kde se používá', 'Invoice files')).toMatchTextContent(/Jako odesílatel toku$/);
  });
});

describe('the Partners screen', () => {
  test('lists every partner by its name, with its description and its systems, and opens a system', async () => {
    render('partners', DEMO);
    await expect.element(heading('Parties (3)')).toBeVisible();
    await expect.element(rowIn('Parties', 'ACME Corporation')).toMatchTextContent(/^ACME Corporation\s*Our domestic partner\s*ERP\s*Edit$/);
    await expect.element(rowIn('Parties', 'Globex')).toMatchTextContent(/^Globex\s*-\s*ERP\s*Edit$/);
    await expect.element(rowIn('Parties', 'Initech')).toMatchTextContent(/^Initech\s*A partner with no system yet\s*-\s*Edit$/);
    await expect.element(page.getByText('Billing', { exact: true })).not.toBeInTheDocument();
    expectNoKey();
    await rowIn('Parties', 'Globex').getByRole('button', { name: 'ERP' }).click();
    await expect.element(heading('ERP (Globex)')).toBeVisible();
    await expect.element(rowIn('Connections', 'Invoice API')).toMatchTextContent(/^Invoice API\s*HTTP\s*Mocked/);
  });

  test('narrows the partners as a search is typed, by name, description and system, never by key', async () => {
    render('partners', DEMO);
    const partners = page.getByRole('searchbox', { name: 'Search the parties' });
    await partners.fill('corp');
    await expect.element(heading('Parties (1)')).toBeVisible();
    await expect.element(rowIn('Parties', 'ACME Corporation')).toBeVisible();
    await partners.fill('no system');
    await expect.element(rowIn('Parties', 'Initech')).toBeVisible();
    await partners.fill('erp');
    await expect.element(heading('Parties (2)')).toBeVisible();
    await partners.fill('initech');
    await expect.element(heading('Parties (1)')).toBeVisible();
    await partners.fill('globex-erp');
    await expect.element(page.getByText('Nothing matches “globex-erp”')).toBeVisible();
  });

  test('says when the environment holds no partner, and what is listed here', async () => {
    render('partners', { ...DEMO, parties: [], systems: DEMO.systems.filter((s) => s.party === null) });
    await expect.element(page.getByText('No parties', { exact: true })).toBeVisible();
    await expect.element(page.getByText('The parties of this environment and the systems of each are listed here.')).toBeVisible();
  });
});

/**
 * An administrator of connections and partners, who reads the environment's configuration and what is deployed of its
 * systems, never the rest of the deployment, and writes its systems, connections and partners.
 */
const WRITER: Me = {
  name: 'connie',
  kind: 'person',
  roles: ['connection-administrator', 'party-administrator'],
  actions: ['self.read', 'deployment.uses', 'config.read', 'config.connections', 'config.parties'],
  refused: {},
  via: 'session',
  firstPassword: false,
  expiresAt: '2026-12-07T22:00:00Z',
  emergencyKey: false,
  session: '0123456789abcdef',
};

/** A developer, who reads the screens and writes nothing on them. */
const READER: Me = {
  ...WRITER,
  name: 'dana',
  roles: ['developer'],
  actions: ['self.read', 'deployment.uses', 'config.read'],
  refused: {
    'config.connections': { code: 'not-allowed', needs: ['connection-administrator'] },
    'config.parties': { code: 'not-allowed', needs: ['party-administrator'] },
  },
};

/** A write the node was asked for: its route's verb, the object's kind and key, and its body. */
type Write = [verb: string, kind: NamedKind, key: string, body: unknown];

/**
 * A Shell behind the session's gate, as `me`, with the Partners and Systems screens on `start`, over a node that lists
 * {@link DEMO} and then `after` once something is written, reads each object with the etag `e<n>`, the n-th read, and
 * answers each write with the next of `refusals`, or else takes it; gives the writes asked for.
 */
function renderWriting(start: 'partners' | 'systems', { me = WRITER, after = DEMO, refusals = [] as SystemsError[] } = {}) {
  const writes: Write[] = [];
  let reads = 0;
  const write = async (...call: Write) => {
    writes.push(call);
    const refusal = refusals.shift();
    if (refusal !== undefined) throw refusal;
  };
  const named = (kind: NamedKind, key: string) =>
    kind === 'party'
      ? DEMO.parties.find((p) => p.key === key)
      : kind === 'system'
        ? DEMO.systems.find((s) => s.key === key)
        : DEMO.systems.flatMap((s) => s.connections).find((c) => c.key === key);
  const api: SystemsApi = {
    adapters: unwritten.adapters,
    texts: unwritten.texts,
    list: async () => (writes.length === 0 ? DEMO : after),
    read: async (kind, key) => {
      const found = named(kind, key);
      return { etag: `e${++reads}`, name: found?.name ?? null, description: found?.description ?? null };
    },
    createPartner: async (party) => {
      // The node's create routes take a description only as text: one of null is a 400.
      if ('description' in party && typeof party.description !== 'string') throw refusal(400, 'invalid', 'description must be text');
      await write('create', 'party', '', party);
    },
    name: (kind, key, naming) => write('name', kind, key, naming),
    saveSystem: (key, draft) => write('save', 'system', key, draft),
    saveConnection: (key, draft) => write('save', 'connection', key, draft),
  };
  const client = sessionClient({
    send: (async () => new Response(JSON.stringify(me), { status: 200, headers: { 'content-type': 'application/json' } })) as typeof fetch,
    reload: () => undefined,
    timer: () => new Promise(() => undefined),
  });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(
    <SessionGate client={client}>
      <Shell screens={[partnersScreen(api), systemsScreen(api)]} start={start} />
    </SessionGate>,
  );
  return writes;
}

const dialog = () => page.getByRole('dialog');
/** The open dialog's button whose name ends with `name`: once it has been loading, antd keeps its hidden icon in the name. */
const inDialog = (name: string) => dialog().getByRole('button', { name: new RegExp(`${name}$`) });
/** A refusal of the node with `code`, its values and the rest of its body, as the api gives it. */
const refusal = (status: number, code: string, message: string, rest: Record<string, unknown> = {}) =>
  new SystemsError(status, code, message, { code, error: 'the node’s English names acme-erp', ...rest });

describe('naming on the Partners screen', () => {
  test('creates a partner from its name and description, and lists it once read again', async () => {
    const after = { ...DEMO, parties: [...DEMO.parties, { key: 'umbrella-corp', name: 'Umbrella', description: 'Our new partner' }] };
    const writes = renderWriting('partners', { after });
    await page.getByRole('button', { name: 'New party' }).click();
    await opened(dialog());
    await expect.element(page.getByRole('dialog', { name: 'New party' })).toBeVisible();
    await dialog().getByLabelText('Name', { exact: true }).fill('Umbrella');
    await dialog().getByLabelText('Description', { exact: true }).fill('Our new partner');
    await inDialog('Create').click();
    await expect.element(rowIn('Parties', 'Umbrella')).toMatchTextContent(/^Umbrella\s*Our new partner\s*-\s*Edit$/);
    expect(writes).toEqual([['create', 'party', '', { name: 'Umbrella', description: 'Our new partner' }]]);
    await expect.element(dialog()).not.toBeInTheDocument();
    expectNoKey();
  });

  test('creates a partner with no description, leaving the description out of what it sends', async () => {
    const after = { ...DEMO, parties: [...DEMO.parties, { key: 'umbrella-corp', name: 'Umbrella', description: null }] };
    const writes = renderWriting('partners', { after });
    await page.getByRole('button', { name: 'New party' }).click();
    await opened(dialog());
    await dialog().getByLabelText('Name', { exact: true }).fill('Umbrella');
    await dialog().getByLabelText('Description', { exact: true }).fill('   ');
    await inDialog('Create').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['create', 'party', '', { name: 'Umbrella' }]]);
    await expect.element(rowIn('Parties', 'Umbrella')).toBeVisible();
  });

  test('renames a partner and takes its description away, from the name and description it reads', async () => {
    const writes = renderWriting('partners');
    await rowIn('Parties', 'Initech').getByRole('button', { name: 'Edit' }).click();
    await opened(dialog());
    await expect.element(page.getByRole('dialog', { name: 'Edit Initech' })).toBeVisible();
    await expect.element(dialog().getByLabelText('Name', { exact: true })).toHaveValue('Initech');
    await expect.element(dialog().getByLabelText('Description', { exact: true })).toHaveValue('A partner with no system yet');
    await dialog().getByLabelText('Name', { exact: true }).fill('Initech Ltd');
    await dialog().getByLabelText('Description', { exact: true }).fill('');
    await inDialog('Save').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['name', 'party', 'initech', { expect: 'e1', name: 'Initech Ltd', description: null }]]);
  });

  test('keeps Save off while the name is empty or longer than 100 characters', async () => {
    renderWriting('partners');
    await page.getByRole('button', { name: 'New party' }).click();
    await opened(dialog());
    await expect.element(inDialog('Create')).toBeDisabled();
    await dialog().getByLabelText('Name', { exact: true }).fill('x'.repeat(101));
    await expect.element(dialog().getByText('A name has at most 100 characters')).toBeVisible();
    await expect.element(inDialog('Create')).toBeDisabled();
  });

  test('says in its own words, by name, that a name is taken, and keeps the dialog open', async () => {
    const writes = renderWriting('partners', { refusals: [refusal(409, 'name-taken', 'The name Globex is taken.', { values: { kind: 'party', name: 'Globex' } })] });
    await page.getByRole('button', { name: 'New party' }).click();
    await opened(dialog());
    await dialog().getByLabelText('Name', { exact: true }).fill('globex');
    await inDialog('Create').click();
    await expect.element(dialog().getByText('The name Globex is taken.')).toBeVisible();
    expect(dialog().getByLabelText('Name', { exact: true }).element().closest('.ant-form-item')?.classList.contains('ant-form-item-has-error')).toBe(true);
    expect(writes).toHaveLength(1);
    expectNoKey();
  });

  test('keeps New party and Edit off, saying which role they need, for someone who may not write parties', async () => {
    renderWriting('partners', { me: READER });
    await expect.element(rowIn('Parties', 'Initech')).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'New party' })).toBeDisabled();
    await expect.element(rowIn('Parties', 'Initech').getByRole('button', { name: 'Edit' })).toBeDisabled();
  });
});

describe('naming on a system’s tab', () => {
  test('renames, describes and moves a system that no deployed flow uses, choosing its party by name', async () => {
    const writes = renderWriting('systems');
    await openSystem('ERP', 'Globex');
    await page.getByRole('button', { name: 'Edit', exact: true }).first().click();
    await opened(dialog());
    await expect.element(page.getByRole('dialog', { name: 'Edit ERP (Globex)' })).toBeVisible();
    await dialog().getByLabelText('Name', { exact: true }).fill('Globex ERP');
    await dialog().getByLabelText('Description', { exact: true }).fill('Their ERP');
    await chooseOption(dialog().getByRole('combobox', { name: 'Party' }), 'Initech');
    await inDialog('Save').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['name', 'system', 'globex-erp', { expect: 'e1', name: 'Globex ERP', description: 'Their ERP', party: 'initech' }]]);
  });

  test('renames a system without moving it, its partner unchanged', async () => {
    const writes = renderWriting('systems');
    await openSystem('Billing');
    await page.getByRole('button', { name: 'Edit', exact: true }).first().click();
    await opened(dialog());
    await dialog().getByLabelText('Name', { exact: true }).fill('Billing (SAP)');
    await inDialog('Save').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['name', 'system', 'billing', { expect: 'e1', name: 'Billing (SAP)', description: null }]]);
  });

  test('takes a system out of its partner with No party', async () => {
    const writes = renderWriting('systems');
    await openSystem('ERP', 'Globex');
    await page.getByRole('button', { name: 'Edit', exact: true }).first().click();
    await opened(dialog());
    await chooseOption(dialog().getByRole('combobox', { name: 'Party' }), 'No party');
    await inDialog('Save').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['name', 'system', 'globex-erp', { expect: 'e1', name: 'ERP', description: null, party: null }]]);
  });

  test('keeps the partner of a system that deployed flows use, naming those flows, and renames it all the same', async () => {
    const writes = renderWriting('systems');
    await openSystem('ERP', 'ACME Corporation');
    await page.getByRole('button', { name: 'Edit', exact: true }).first().click();
    await opened(dialog());
    await expect.element(dialog().getByRole('combobox', { name: 'Party' })).toBeDisabled();
    await expect
      .element(dialog().getByText('Deployed flows use this system, so it keeps its party while they are deployed: Invoices to the partner and Invoice files'))
      .toBeVisible();
    await dialog().getByLabelText('Name', { exact: true }).fill('ERP 2');
    await inDialog('Save').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['name', 'system', 'acme-erp', { expect: 'e1', name: 'ERP 2', description: 'ERP of the domestic partner' }]]);
    expectNoKey();
  });

  test('names by their titles the flows the node gives as its reason to refuse a move', async () => {
    const writes = renderWriting('systems', {
      refusals: [refusal(409, 'system-in-use', 'in use', { values: { kind: 'system', key: 'globex-erp' }, flows: ['demo/sftp-invoice', 'sales/staff-sync'] })],
    });
    await openSystem('ERP', 'Globex');
    await page.getByRole('button', { name: 'Edit', exact: true }).first().click();
    await opened(dialog());
    await chooseOption(dialog().getByRole('combobox', { name: 'Party' }), 'ACME Corporation');
    await inDialog('Save').click();
    await expect
      .element(dialog().getByText('Deployed flows use this system, so it keeps its party while they are deployed: Invoice files and Removed flow'))
      .toBeVisible();
    expect(writes).toHaveLength(1);
    expectNoKey();
  });

  test('reads the object again when someone changed it meanwhile, and saves over what it read', async () => {
    const writes = renderWriting('systems', { refusals: [refusal(412, 'changed', 'Someone else changed it after you read it.', { values: { kind: 'system', key: 'billing' } })] });
    await openSystem('Billing');
    await page.getByRole('button', { name: 'Edit', exact: true }).first().click();
    await opened(dialog());
    await dialog().getByLabelText('Name', { exact: true }).fill('Billing 2');
    await inDialog('Save').click();
    await expect.element(dialog().getByText('Someone else changed it after you read it.', { exact: false })).toBeVisible();
    await expect.element(dialog().getByLabelText('Name', { exact: true })).toHaveValue('Billing 2');
    await inDialog('Save').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes.map((w) => (w[3] as { expect: string }).expect)).toEqual(['e1', 'e2']);
  });

  test('renames and describes a connection from its row', async () => {
    const writes = renderWriting('systems');
    await openSystem('Billing');
    await rowIn('Connections', 'Archive').getByRole('button', { name: 'Edit' }).click();
    await opened(dialog());
    await expect.element(page.getByRole('dialog', { name: 'Edit Billing › Archive' })).toBeVisible();
    await expect.element(dialog().getByRole('combobox', { name: 'Party' })).not.toBeInTheDocument();
    await dialog().getByLabelText('Name', { exact: true }).fill('Archive (10 years)');
    await dialog().getByLabelText('Description', { exact: true }).fill('Invoices kept for ten years');
    await inDialog('Save').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['name', 'connection', 'billing/archive', { expect: 'e1', name: 'Archive (10 years)', description: 'Invoices kept for ten years' }]]);
  });

  test('creates a system the environment lacks from its name and instance name', async () => {
    const writes = renderWriting('systems');
    await openSystem('Not set in this environment');
    await page.getByRole('button', { name: 'Create', exact: true }).first().click();
    await opened(dialog());
    await expect.element(page.getByRole('dialog', { name: 'Create the system' })).toBeVisible();
    await expect.element(dialog().getByText('Used by Removed flow (At a step)')).toBeVisible();
    await dialog().getByLabelText('Name', { exact: true }).fill('People directory');
    await dialog().getByLabelText('Instance name', { exact: true }).fill('LDAP-DEV');
    await inDialog('Create').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['save', 'system', 'people-dir', { expect: 'e1', name: 'People directory', instanceName: 'LDAP-DEV' }]]);
    expectNoKey();
  });

  test('creates a system the environment lacks under the partner chosen by name', async () => {
    const writes = renderWriting('systems');
    await openSystem('Not set in this environment');
    await page.getByRole('button', { name: 'Create', exact: true }).first().click();
    await opened(dialog());
    await expect.element(dialog().getByText('No party', { exact: true })).toBeVisible();
    await dialog().getByLabelText('Name', { exact: true }).fill('People directory');
    await dialog().getByLabelText('Instance name', { exact: true }).fill('LDAP-DEV');
    await chooseOption(dialog().getByRole('combobox', { name: 'Party' }), 'Initech');
    await inDialog('Create').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['save', 'system', 'people-dir', { expect: 'e1', name: 'People directory', instanceName: 'LDAP-DEV', party: 'initech' }]]);
    expectNoKey();
  });

  test('creates a connection the environment lacks from its name, its settings to come later', async () => {
    const writes = renderWriting('systems');
    await openSystem('CRM');
    await rowIn('Connections', 'Missing').getByRole('button', { name: 'Create' }).click();
    await opened(dialog());
    await expect.element(page.getByRole('dialog', { name: 'Create the connection' })).toBeVisible();
    await expect.element(dialog().getByText('Used by Customers to the CRM (At step send-customer)')).toBeVisible();
    await expect.element(dialog().getByLabelText('Instance name', { exact: true })).not.toBeInTheDocument();
    await dialog().getByLabelText('Name', { exact: true }).fill('CRM API');
    await inDialog('Create').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes).toEqual([['save', 'connection', 'crm/api', { expect: 'e1', name: 'CRM API', adapter: 'http' }]]);
    expectNoKey();
  });

  test('reads a connection the environment lacks again when someone created it meanwhile, and saves over what it read', async () => {
    const writes = renderWriting('systems', { refusals: [refusal(412, 'changed', 'Someone else changed it after you read it.', { values: { kind: 'connection', key: 'crm/api' } })] });
    await openSystem('CRM');
    await rowIn('Connections', 'Missing').getByRole('button', { name: 'Create' }).click();
    await opened(dialog());
    await dialog().getByLabelText('Name', { exact: true }).fill('CRM API');
    await inDialog('Create').click();
    await expect.element(dialog().getByText('Someone else changed it after you read it.', { exact: false })).toBeVisible();
    await expect.element(dialog().getByLabelText('Name', { exact: true })).toHaveValue('CRM API');
    await inDialog('Create').click();
    await expect.element(dialog()).not.toBeInTheDocument();
    expect(writes.map((w) => (w[3] as { expect: string }).expect)).toEqual(['e1', 'e2']);
  });

  test('keeps Edit and Create off, saying which role they need, for someone who may not write connections', async () => {
    renderWriting('systems', { me: READER });
    await openSystem('CRM');
    await expect.element(page.getByRole('button', { name: 'Edit', exact: true }).first()).toBeDisabled();
    await expect.element(rowIn('Connections', 'Missing').getByRole('button', { name: 'Create' })).toBeDisabled();
  });

  test('speaks Czech in its dialog', async () => {
    chooseLanguage('cs');
    renderWriting('systems');
    await rowIn('Systémy', 'ACME Corporation').getByRole('button', { name: 'ERP', exact: true }).click();
    await page.getByRole('button', { name: 'Upravit', exact: true }).first().click();
    await opened(dialog());
    await expect.element(page.getByRole('dialog', { name: 'Upravit ERP (ACME Corporation)' })).toBeVisible();
    await expect.element(dialog().getByLabelText('Název', { exact: true })).toHaveValue('ERP');
    await expect.element(dialog().getByRole('button', { name: /Uložit$/ })).toBeVisible();
  });
});
