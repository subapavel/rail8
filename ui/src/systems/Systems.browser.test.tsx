import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { chooseLanguage } from '../language';
import { Shell } from '../Shell';
import type { SystemList, SystemsApi } from './api';
import { systemsScreen } from './screen';

/** The demo's three systems, with a connection in each state and one system that has no instance name yet. */
const DEMO: SystemList = {
  environment: 'dev',
  systems: [
    {
      key: 'acme/erp',
      instanceName: 'ACME-ERP-DEV',
      connections: [
        {
          key: 'acme/erp/rest',
          adapter: 'http',
          state: 'set',
          flows: [
            { flow: 'demo/invoice-sync', step: 'send' },
            { flow: 'demo/sftp-invoice', step: 'send' },
          ],
        },
      ],
    },
    {
      key: 'billing',
      instanceName: 'BILLING-DEV',
      connections: [
        { key: 'billing/archive', adapter: 'sftp', state: 'stopped', flows: [] },
        { key: 'billing/sftp', adapter: 'sftp', state: 'missing', flows: [{ flow: 'demo/sftp-invoice', step: 'from' }] },
      ],
    },
    { key: 'globex/erp', instanceName: null, connections: [{ key: 'globex/erp/rest', adapter: 'http', state: 'mocked', flows: [] }] },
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

/** The Systems screen of a Shell over `list`, which answers each read in turn; gives how many reads it answered. */
function render(...answers: (SystemList | Error)[]) {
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
  root.render(<Shell screens={[systemsScreen(api)]} start="systems" />);
  return reads;
}

const table = () => page.getByRole('table', { name: 'Systems' });
const rowOf = (key: string) => table().getByRole('row').filter({ has: page.getByText(key, { exact: true }) }).first();
const search = () => page.getByRole('searchbox', { name: 'Search the systems' });

describe('the Systems screen', () => {
  test('shows each system with its instance name, and each of its connections with its adapter, state and flows', async () => {
    render(DEMO);
    await expect.element(page.getByRole('heading', { level: 1, name: 'Systems (3)' })).toBeVisible();
    await expect.element(page.getByText('Environment dev', { exact: true })).toBeVisible();
    await expect.element(rowOf('acme/erp')).toMatchTextContent(/acme\/erp\s*ACME-ERP-DEV/);
    await expect.element(rowOf('acme/erp/rest')).toMatchTextContent(/acme\/erp\/rest\s*http\s*Set\s*demo\/invoice-sync, step send\s*demo\/sftp-invoice, step send/);
    await expect.element(rowOf('billing/sftp')).toMatchTextContent(/billing\/sftp\s*sftp\s*Missing\s*demo\/sftp-invoice, its sender/);
    await expect.element(rowOf('billing/archive')).toMatchTextContent(/billing\/archive\s*sftp\s*Stopped\s*-/);
    await expect.element(rowOf('globex/erp')).toMatchTextContent(/globex\/erp\s*Not set/);
    await expect.element(rowOf('globex/erp/rest')).toMatchTextContent(/globex\/erp\/rest\s*http\s*Mocked/);
  });

  test('narrows the tree as a search is typed: a system it matches with all its connections, else only the connections it matches', async () => {
    render(DEMO);
    await search().fill('archive');
    await expect.element(page.getByRole('heading', { level: 1, name: 'Systems (1)' })).toBeVisible();
    await expect.element(rowOf('billing/archive')).toBeVisible();
    await expect.element(rowOf('billing/sftp')).not.toBeInTheDocument();
    await search().fill('BILLING-DEV');
    await expect.element(rowOf('billing/sftp')).toBeVisible();
    await expect.element(rowOf('billing/archive')).toBeVisible();
    await search().fill('mocked');
    await expect.element(rowOf('globex/erp/rest')).toBeVisible();
    await expect.element(rowOf('acme/erp')).not.toBeInTheDocument();
    await search().fill('step send');
    await expect.element(rowOf('acme/erp/rest')).toBeVisible();
    await expect.element(rowOf('billing/sftp')).not.toBeInTheDocument();
    await search().fill('nowhere');
    await expect.element(page.getByText('No system or connection matches “nowhere”')).toBeVisible();
  });

  test('closes a system to hide its connections, and keeps it closed when read again', async () => {
    const crm: SystemList = { ...DEMO, systems: [...DEMO.systems, { key: 'crm', instanceName: 'CRM-DEV', connections: [{ key: 'crm/api', adapter: 'http', state: 'set', flows: [] }] }] };
    const reads = render(DEMO, crm);
    await rowOf('billing').getByRole('button', { name: /collapse/i }).click();
    await expect.element(rowOf('billing/sftp')).not.toBeInTheDocument();
    await page.getByRole('button', { name: 'Refresh' }).click();
    await expect.element(rowOf('crm/api')).toBeVisible();
    expect(reads.count).toBe(2);
    await expect.element(rowOf('billing/sftp')).not.toBeInTheDocument();
  });

  test('says when the environment holds no system', async () => {
    render({ environment: 'dev', systems: [] });
    await expect.element(page.getByText('No system in this environment')).toBeVisible();
  });

  test('shows why the systems could not be read, and reads them again on Try again', async () => {
    const reads = render(new Error('the node answered 503'), DEMO);
    await expect.element(page.getByText('The systems could not be read')).toBeVisible();
    await expect.element(page.getByText('the node answered 503')).toBeVisible();
    await page.getByRole('button', { name: 'Try again' }).click();
    await expect.element(rowOf('acme/erp/rest')).toBeVisible();
    expect(reads.count).toBe(2);
  });

  test('speaks the language chosen, with the terms in English', async () => {
    chooseLanguage('cs');
    render(DEMO);
    await expect.element(rowOf('acme/erp/rest')).toMatchTextContent(/Nastaveno/);
    await expect.element(rowOf('billing/sftp')).toMatchTextContent(/Chybí.*demo\/sftp-invoice, jeho Sender/);
    await expect.element(page.getByRole('columnheader', { name: 'Instance name' })).toBeVisible();
  });
});
