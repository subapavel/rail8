import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { chooseLanguage } from '../language';
import { Shell } from '../Shell';
import type { SystemList, SystemsApi } from './api';
import { partnersScreen, systemsScreen } from './screen';

/**
 * The demo's systems and two more, as the node lists them: ACME's ERP with its name and description from its file, used by two flows; billing,
 * of no partner, whose SFTP is a flow's sender and whose archive no flow uses; a CRM with no instance name and its
 * connection missing; and Globex's ERP, mocked. So each state of a connection shows once.
 */
const DEMO: SystemList = {
  environment: 'dev',
  systems: [
    {
      key: 'acme/erp',
      name: 'erp',
      description: 'ERP of the domestic partner',
      instanceName: 'ACME-ERP-DEV',
      connections: [
        {
          key: 'acme/erp/rest',
          name: 'rest',
          adapter: 'http',
          description: 'Its invoice API',
          state: 'set',
          flows: [
            { flow: 'demo/invoice-sync', step: 'send' },
            { flow: 'demo/sftp-invoice', step: 'partner' },
          ],
        },
      ],
    },
    {
      key: 'billing',
      instanceName: 'BILLING-DEV',
      connections: [
        {
          key: 'billing/archive',
          adapter: 'sftp',
          state: 'stopped',
          flows: [],
        },
        {
          key: 'billing/sftp',
          adapter: 'sftp',
          state: 'set',
          flows: [{ flow: 'demo/sftp-invoice', step: 'from' }],
        },
      ],
    },
    {
      key: 'crm',
      instanceName: null,
      connections: [
        {
          key: 'crm/api',
          adapter: 'http',
          description: 'Customers and their orders',
          state: 'missing',
          flows: [{ flow: 'orders/customer-sync', step: 'send-customer' }],
        },
      ],
    },
    {
      key: 'globex/erp',
      instanceName: 'GLOBEX-ERP-DEV',
      connections: [{ key: 'globex/erp/rest', adapter: 'http', state: 'mocked', flows: [] }],
    },
  ],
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
  test('lists each system by its name, with its partner, instance name, connections and description, and no key', async () => {
    render('systems', DEMO);
    await expect.element(heading('Systems (4)')).toBeVisible();
    await expect.element(page.getByText('Environment dev', { exact: true })).toBeVisible();
    await expect.element(rowIn('Systems', 'ACME-ERP-DEV')).toMatchTextContent(/^acme\s*erp\s*ACME-ERP-DEV\s*1\s*ERP of the domestic partner$/);
    await expect.element(rowIn('Systems', 'billing')).toMatchTextContent(/^-\s*billing\s*BILLING-DEV\s*2\s*-$/);
    await expect.element(rowIn('Systems', 'crm')).toMatchTextContent(/^-\s*crm\s*Not set\s*1/);
    await expect.element(rowIn('Systems', 'GLOBEX-ERP-DEV')).toMatchTextContent(/^globex\s*erp\s*GLOBEX-ERP-DEV/);
    await expect.element(page.getByRole('columnheader', { name: 'Key' })).not.toBeInTheDocument();
    await expect.element(page.getByText('acme/erp', { exact: true })).not.toBeInTheDocument();
    await expect.element(page.getByText('demo/sftp-invoice')).not.toBeInTheDocument();
  });

  test('narrows the systems as a search is typed, by name, partner, instance name and description', async () => {
    render('systems', DEMO);
    await search().fill('globex');
    await expect.element(heading('Systems (1)')).toBeVisible();
    await expect.element(rowIn('Systems', 'GLOBEX-ERP-DEV')).toBeVisible();
    await search().fill('billing-dev');
    await expect.element(rowIn('Systems', 'billing')).toBeVisible();
    await search().fill('domestic');
    await expect.element(rowIn('Systems', 'ACME-ERP-DEV')).toBeVisible();
    await expect.element(heading('Systems (1)')).toBeVisible();
    await search().fill('nowhere');
    await expect.element(page.getByText('Nothing matches “nowhere”')).toBeVisible();
  });

  test('opens a system as a tab with its facts and its connections, each with its type and state, and no flow', async () => {
    render('systems', DEMO);
    await openSystem('billing');
    await expect.element(heading('billing')).toBeVisible();
    await expect.element(page.getByText('BILLING-DEV', { exact: true }).last()).toBeVisible();
    await expect.element(rowIn('Connections', 'archive')).toMatchTextContent(/^archive\s*sftp\s*Stopped\s*-\s*Where used$/);
    await expect.element(rowIn('Connections', 'Set')).toMatchTextContent(/^sftp\s*sftp\s*Set\s*-\s*Where used$/);
    await expect.element(page.getByText('billing/sftp', { exact: true })).not.toBeInTheDocument();
    await page.getByRole('tab', { name: 'Systems' }).click();
    await openSystem('erp', 'acme');
    await expect.element(heading('erp (acme)')).toBeVisible();
    await expect.element(page.getByText('ERP of the domestic partner', { exact: true }).last()).toBeVisible();
    await expect.element(rowIn('Connections', 'rest')).toMatchTextContent(/^rest\s*http\s*Set\s*Its invoice API\s*Where used$/);
  });

  test('opens a connection to its facts, with its whole description and never its key', async () => {
    render('systems', DEMO);
    await openSystem('crm');
    await rowIn('Connections', 'api')
      .getByRole('button', { name: /expand/i })
      .click();
    const facts = page.getByLabelText('Details of api');
    await expect.element(facts).toMatchTextContent(/^Type\s*http\s*State in this environment\s*Missing\s*Description\s*Customers and their orders$/);
    await expect.element(page.getByText(/crm\/api/)).not.toBeInTheDocument();
    await expect.element(page.getByText('Not set', { exact: true }).last()).toBeVisible();
  });

  test('opens where a connection is used as a table of the flows, with how each uses it', async () => {
    render('systems', DEMO);
    await openSystem('erp', 'acme');
    await rowIn('Connections', 'rest').getByRole('button', { name: 'Where used' }).click();
    await expect.element(heading('Where used: erp (acme) › rest (2)')).toBeVisible();
    await expect.element(rowIn('Where used', 'invoice-sync')).toMatchTextContent(/^demo\s*invoice-sync\s*At step send$/);
    await expect.element(rowIn('Where used', 'sftp-invoice')).toMatchTextContent(/^demo\s*sftp-invoice\s*At step partner$/);
  });

  test('opens where a system is used, with the connection each flow uses, a sender among them', async () => {
    render('systems', DEMO);
    await openSystem('billing');
    await page.getByRole('button', { name: 'Where used', exact: true }).first().click();
    await expect.element(heading('Where used: billing (1)')).toBeVisible();
    await expect.element(rowIn('Where used', 'sftp-invoice')).toMatchTextContent(/^demo\s*sftp-invoice\s*sftp\s*As the flow's sender$/);
  });

  test('says when no flow uses a connection', async () => {
    render('systems', DEMO);
    await openSystem('billing');
    await rowIn('Connections', 'archive').getByRole('button', { name: 'Where used' }).click();
    await expect.element(heading('Where used: billing › archive (0)')).toBeVisible();
    await expect.element(page.getByText('No flow of the node uses it')).toBeVisible();
  });

  test('says on its tab, under its name, that a system has left the environment once read again', async () => {
    const gone = { ...DEMO, systems: DEMO.systems.filter((s) => s.key !== 'acme/erp') };
    const reads = render('systems', DEMO, DEMO, gone);
    await openSystem('erp', 'acme');
    await expect.element(rowIn('Connections', 'rest')).toBeVisible();
    const refresh = page.getByRole('button', { name: 'Refresh' });
    await expect.element(refresh).toHaveTextContent('Refresh');
    expect(refresh.element().querySelector('.anticon-reload')).not.toBeNull();
    await refresh.click();
    await expect.element(page.getByText('The environment no longer holds this system')).toBeVisible();
    await expect.element(heading('erp (acme)')).toBeVisible();
    expect(reads.count).toBe(3);
  });

  test('narrows where a system is used as a search is typed', async () => {
    render('systems', DEMO);
    await openSystem('erp', 'acme');
    await page.getByRole('button', { name: 'Where used', exact: true }).first().click();
    await page.getByRole('searchbox', { name: 'Search the flows' }).fill('partner');
    await expect.element(heading('Where used: erp (acme) (1)')).toBeVisible();
    await expect.element(rowIn('Where used', 'sftp-invoice')).toBeVisible();
    await page.getByRole('searchbox', { name: 'Search the flows' }).fill('nowhere');
    await expect.element(page.getByText('Nothing matches “nowhere”')).toBeVisible();
  });

  test('says where a connection is used that it has left the environment once read again', async () => {
    const gone = { ...DEMO, systems: DEMO.systems.filter((s) => s.key !== 'crm') };
    const reads = render('systems', DEMO, DEMO, DEMO, gone);
    await openSystem('crm');
    await rowIn('Connections', 'api').getByRole('button', { name: 'Where used' }).click();
    await expect.element(rowIn('Where used', 'customer-sync')).toBeVisible();
    await page.getByRole('button', { name: 'Refresh' }).last().click();
    await expect.element(page.getByText('The environment no longer holds it')).toBeVisible();
    expect(reads.count).toBe(4);
  });

  test('says when the environment holds no system, and what is listed here', async () => {
    render('systems', { environment: 'dev', systems: [] });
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
    await expect.element(heading('Systémy (4)')).toBeVisible();
    for (const header of ['Partner', 'Název', 'Název instance', 'Spojení', 'Popis'])
      await expect.element(page.getByRole('columnheader', { name: header, exact: true })).toBeVisible();
    await expect.element(rowIn('Systémy', 'crm')).toMatchTextContent(/Nenastaveno/);
    await rowIn('Systémy', 'billing').getByRole('button', { name: 'billing', exact: true }).click();
    await expect.element(page.getByRole('heading', { level: 2, name: 'Spojení' })).toBeVisible();
    await page.getByRole('button', { name: 'Kde se používá', exact: true }).first().click();
    await expect.element(rowIn('Kde se používá', 'sftp-invoice')).toMatchTextContent(/Jako odesílatel toku$/);
  });
});

describe('the Partners screen', () => {
  test('lists the partners the systems name, each with its systems, and opens a system', async () => {
    render('partners', DEMO);
    await expect.element(heading('Partners (2)')).toBeVisible();
    await expect.element(rowIn('Partners', 'acme')).toMatchTextContent(/^acme\s*erp$/);
    await expect.element(rowIn('Partners', 'globex')).toMatchTextContent(/^globex\s*erp$/);
    await expect.element(page.getByText('billing', { exact: true })).not.toBeInTheDocument();
    await rowIn('Partners', 'globex').getByRole('button', { name: 'erp' }).click();
    await expect.element(heading('erp (globex)')).toBeVisible();
    await expect.element(rowIn('Connections', 'rest')).toMatchTextContent(/^rest\s*http\s*Mocked/);
  });

  test('narrows the partners as a search is typed', async () => {
    render('partners', DEMO);
    await page.getByRole('searchbox', { name: 'Search the partners' }).fill('acm');
    await expect.element(heading('Partners (1)')).toBeVisible();
    await expect.element(rowIn('Partners', 'acme')).toBeVisible();
  });

  test('says when no system names a partner', async () => {
    render('partners', {
      environment: 'dev',
      systems: DEMO.systems.filter((s) => !s.key.includes('/')),
    });
    await expect.element(page.getByText('No partners', { exact: true })).toBeVisible();
    await expect.element(page.getByText('A partner is listed here once a system of this environment names one.')).toBeVisible();
  });
});
