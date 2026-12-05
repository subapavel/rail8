import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { chooseLanguage } from '../language';
import { Shell } from '../Shell';
import type { SystemList, SystemsApi } from './api';
import { partnersScreen, systemsScreen } from './screen';

const DEMO_PACKAGE = { name: 'demo', title: 'Demo integrations' };
const SALES_PACKAGE = { name: 'sales', title: 'Orders' };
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
  partners: [
    { key: 'acme', name: 'ACME Corporation', description: 'Our domestic partner' },
    { key: 'globex', name: 'Globex', description: null },
    { key: 'initech', name: 'Initech', description: 'A partner with no system yet' },
  ],
  systems: [
    {
      key: 'acme-erp',
      name: 'ERP',
      description: 'ERP of the domestic partner',
      partner: { key: 'acme', name: 'ACME Corporation' },
      instanceName: 'ACME-ERP-DEV',
      connections: [
        {
          key: 'acme-erp/rest',
          name: 'Invoice API',
          description: 'Its invoices',
          adapter: 'http',
          state: 'set',
          flows: [
            { ...INVOICES, step: 'send' },
            { ...FILES, step: 'partner' },
          ],
        },
      ],
    },
    {
      key: 'billing',
      name: 'Billing',
      description: null,
      partner: null,
      instanceName: 'BILLING-DEV',
      connections: [
        { key: 'billing/archive', name: 'Archive', description: null, adapter: 'sftp', state: 'stopped', flows: [] },
        { key: 'billing/sftp', name: 'Outbox', description: null, adapter: 'sftp', state: 'set', flows: [{ ...FILES, step: 'from' }] },
      ],
    },
    {
      key: 'crm',
      name: 'CRM',
      description: 'Customers and their orders',
      partner: null,
      instanceName: null,
      connections: [
        {
          key: 'crm/api',
          name: null,
          description: null,
          adapter: 'http',
          state: 'missing',
          flows: [{ flow: { id: 'sales/customer-sync', title: 'Customers to the CRM' }, package: SALES_PACKAGE, step: 'send-customer' }],
        },
      ],
    },
    {
      key: 'globex-erp',
      name: 'ERP',
      description: null,
      partner: { key: 'globex', name: 'Globex' },
      instanceName: 'GLOBEX-ERP-DEV',
      connections: [{ key: 'globex-erp/rest', name: 'Invoice API', description: null, adapter: 'http', state: 'mocked', flows: [] }],
    },
    {
      key: 'people-dir',
      name: null,
      description: null,
      partner: null,
      instanceName: null,
      connections: [
        {
          key: 'people-dir/ldap',
          name: null,
          description: null,
          adapter: 'ldap',
          state: 'missing',
          flows: [{ flow: { id: 'sales/staff-sync', title: null }, package: { name: 'sales', title: null }, step: 'send' }],
        },
      ],
    },
  ],
};

/** Every key and id `list` holds: of its partners, systems, connections, flows and packages. */
const keysOf = (list: SystemList): string[] => [
  ...list.partners.map((p) => p.key),
  ...list.systems.flatMap((s) => [
    s.key,
    ...s.connections.flatMap((c) => [c.key, ...c.flows.flatMap((use) => [use.flow.id, use.package.name])]),
  ]),
];

/** Fails when the page's text holds any key or id of {@link DEMO}. */
function expectNoKey() {
  const text = document.body.textContent ?? '';
  expect(keysOf(DEMO).filter((key) => text.includes(key))).toEqual([]);
}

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
      .toMatchTextContent(/^-\s*Not set in this environment\s*Not set\s*1\s*Used by Removed flow \(At step send\)$/);
    await rowIn('Systems', 'Not set in this environment').getByRole('button', { name: 'Not set in this environment' }).click();
    await expect.element(heading('Not set in this environment')).toBeVisible();
    await expect.element(rowIn('Connections', 'ldap')).toMatchTextContent(/^Not set in this environment\s*ldap\s*Missing\s*Used by Removed flow \(At step send\)\s*Where used$/);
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

  test('opens a system as a tab with its facts and its connections, each with its type and state, and no flow', async () => {
    render('systems', DEMO);
    await openSystem('Billing');
    await expect.element(heading('Billing')).toBeVisible();
    await expect.element(page.getByText('BILLING-DEV', { exact: true }).last()).toBeVisible();
    await expect.element(rowIn('Connections', 'Archive')).toMatchTextContent(/^Archive\s*sftp\s*Stopped\s*-\s*Where used$/);
    await expect.element(rowIn('Connections', 'Outbox')).toMatchTextContent(/^Outbox\s*sftp\s*Set\s*-\s*Where used$/);
    await page.getByRole('tab', { name: 'Systems' }).click();
    await openSystem('ERP', 'ACME Corporation');
    await expect.element(heading('ERP (ACME Corporation)')).toBeVisible();
    await expect.element(page.getByText('ACME Corporation', { exact: true }).last()).toBeVisible();
    await expect.element(page.getByText('ERP of the domestic partner', { exact: true }).last()).toBeVisible();
    await expect.element(rowIn('Connections', 'Invoice API')).toMatchTextContent(/^Invoice API\s*http\s*Set\s*Its invoices\s*Where used$/);
    expectNoKey();
  });

  test('says of a connection the environment does not hold that it is not set, and which flows use it, and never its key', async () => {
    render('systems', DEMO);
    await openSystem('CRM');
    const row = rowIn('Connections', 'Missing');
    await expect.element(row).toMatchTextContent(/^Not set in this environment\s*http\s*Missing\s*Used by Customers to the CRM \(At step send-customer\)\s*Where used$/);
    await row.getByRole('button', { name: /expand/i }).click();
    const facts = page.getByLabelText('Details of Not set in this environment');
    await expect.element(facts).toMatchTextContent(/^Type\s*http\s*State in this environment\s*Missing\s*Description\s*-$/);
    await expect.element(page.getByText('Not set', { exact: true }).last()).toBeVisible();
    expectNoKey();
  });

  test('opens where a connection is used as a table of the flows by their titles, with how each uses it', async () => {
    render('systems', DEMO);
    await openSystem('ERP', 'ACME Corporation');
    await rowIn('Connections', 'Invoice API').getByRole('button', { name: 'Where used' }).click();
    await expect.element(heading('Where used: ERP (ACME Corporation) › Invoice API (2)')).toBeVisible();
    await expect.element(rowIn('Where used', 'Invoices to the partner')).toMatchTextContent(/^Demo integrations\s*Invoices to the partner\s*At step send$/);
    await expect.element(rowIn('Where used', 'Invoice files')).toMatchTextContent(/^Demo integrations\s*Invoice files\s*At step partner$/);
    expectNoKey();
  });

  test('opens where a system is used, with the connection each flow uses, a sender among them', async () => {
    render('systems', DEMO);
    await openSystem('Billing');
    await page.getByRole('button', { name: 'Where used', exact: true }).first().click();
    await expect.element(heading('Where used: Billing (1)')).toBeVisible();
    await expect.element(rowIn('Where used', 'Invoice files')).toMatchTextContent(/^Demo integrations\s*Invoice files\s*Outbox\s*As the flow's sender$/);
  });

  test('names a flow no longer deployed as removed where its use is listed', async () => {
    render('systems', DEMO);
    await openSystem('Not set in this environment');
    await page.getByRole('button', { name: 'Where used', exact: true }).first().click();
    await expect.element(heading('Where used: Not set in this environment (1)')).toBeVisible();
    await expect.element(rowIn('Where used', 'Removed flow')).toMatchTextContent(/^-\s*Removed flow\s*Not set in this environment\s*At step send$/);
    expectNoKey();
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
    render('systems', { environment: 'dev', partners: [], systems: [] });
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
    for (const header of ['Partner', 'Název', 'Název instance', 'Spojení', 'Popis'])
      await expect.element(page.getByRole('columnheader', { name: header, exact: true })).toBeVisible();
    await expect.element(rowIn('Systémy', 'CRM')).toMatchTextContent(/Nenastaveno/);
    await expect.element(rowIn('Systémy', 'Toto prostředí ho nemá')).toMatchTextContent(/Používají ho: Odebraný tok \(V kroku send\)$/);
    await rowIn('Systémy', 'BILLING-DEV').getByRole('button', { name: 'Billing', exact: true }).click();
    await expect.element(page.getByRole('heading', { level: 2, name: 'Spojení' })).toBeVisible();
    await page.getByRole('button', { name: 'Kde se používá', exact: true }).first().click();
    await expect.element(rowIn('Kde se používá', 'Invoice files')).toMatchTextContent(/Jako odesílatel toku$/);
  });
});

describe('the Partners screen', () => {
  test('lists every partner by its name, with its description and its systems, and opens a system', async () => {
    render('partners', DEMO);
    await expect.element(heading('Partners (3)')).toBeVisible();
    await expect.element(rowIn('Partners', 'ACME Corporation')).toMatchTextContent(/^ACME Corporation\s*Our domestic partner\s*ERP$/);
    await expect.element(rowIn('Partners', 'Globex')).toMatchTextContent(/^Globex\s*-\s*ERP$/);
    await expect.element(rowIn('Partners', 'Initech')).toMatchTextContent(/^Initech\s*A partner with no system yet\s*-$/);
    await expect.element(page.getByText('Billing', { exact: true })).not.toBeInTheDocument();
    expectNoKey();
    await rowIn('Partners', 'Globex').getByRole('button', { name: 'ERP' }).click();
    await expect.element(heading('ERP (Globex)')).toBeVisible();
    await expect.element(rowIn('Connections', 'Invoice API')).toMatchTextContent(/^Invoice API\s*http\s*Mocked/);
  });

  test('narrows the partners as a search is typed, by name, description and system, never by key', async () => {
    render('partners', DEMO);
    const partners = page.getByRole('searchbox', { name: 'Search the partners' });
    await partners.fill('corp');
    await expect.element(heading('Partners (1)')).toBeVisible();
    await expect.element(rowIn('Partners', 'ACME Corporation')).toBeVisible();
    await partners.fill('no system');
    await expect.element(rowIn('Partners', 'Initech')).toBeVisible();
    await partners.fill('erp');
    await expect.element(heading('Partners (2)')).toBeVisible();
    await partners.fill('initech');
    await expect.element(heading('Partners (1)')).toBeVisible();
    await partners.fill('globex-erp');
    await expect.element(page.getByText('Nothing matches “globex-erp”')).toBeVisible();
  });

  test('says when the environment holds no partner, and what is listed here', async () => {
    render('partners', { ...DEMO, partners: [], systems: DEMO.systems.filter((s) => s.partner === null) });
    await expect.element(page.getByText('No partners', { exact: true })).toBeVisible();
    await expect.element(page.getByText('The partners of this environment and the systems of each are listed here.')).toBeVisible();
  });
});
