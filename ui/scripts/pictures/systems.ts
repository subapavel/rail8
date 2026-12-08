import { adapterNames } from '../../src/adapterTitles';
import type { NamedKind, SystemList, SystemsApi } from '../../src/systems/api';

// the demo was deployed from a repository the working folder does not hold; the orders package's clone holds Invoice out
const DEMO = { name: 'demo', title: 'Demo invoices and orders', repository: 'demo-invoices' };
const ORDERS = { name: 'orders', title: 'Orders', repository: 'orders' };
const INVOICE = { flow: { id: 'demo/invoice-sync', title: 'Invoice to the partner' }, package: DEMO };
const FILE = { flow: { id: 'orders/invoice-out', title: 'Invoice out' }, package: ORDERS };

/**
 * The systems of the pictures' environment `dev`, as the node lists them, by partner name and name: the demo's three,
 * named as the quickstart names them, the foreign partner's ERP mocked, a second connection of Billing stopped, a CRM
 * whose connection a deployed flow sends to and the environment does not hold yet, with no instance name, and a directory
 * a flow uses that the environment does not hold at all. Initech is a partner with no system yet. So each state of a
 * connection shows once.
 */
const SYSTEMS: SystemList = {
  environment: 'dev',
  parties: [
    { key: 'acme', name: 'ACME Corporation', description: 'Our domestic partner, which takes our invoices.' },
    { key: 'globex', name: 'Globex Trading', description: 'Our foreign partner.' },
    { key: 'initech', name: 'Initech', description: null },
  ],
  systems: [
    {
      key: 'acme/erp',
      name: 'ACME ERP',
      description: "The domestic partner's ERP, which takes our invoices.",
      party: { key: 'acme', name: 'ACME Corporation' },
      instanceName: 'ACME-ERP-DEV',
      connections: [
        {
          key: 'acme/erp/rest',
          name: 'REST API',
          adapter: 'http',
          description: 'Its invoice API.',
          state: 'set',
          flows: [
            { ...INVOICE, path: 'm8q1ab/q81mzc', labels: [{ name: 'Partner delivery', type: 'process', process: 'deliver' }, { name: null, type: 'to' }] },
            { ...FILE, path: 'a00007', labels: [{ name: 'partner', type: 'to' }] },
          ],
        },
      ],
    },
    {
      key: 'globex/erp',
      name: 'Globex ERP',
      description: "The foreign partner's ERP, which takes our invoices.",
      party: { key: 'globex', name: 'Globex Trading' },
      instanceName: 'GLOBEX-ERP-DEV',
      connections: [{ key: 'globex/erp/rest', name: 'REST API', adapter: 'http', description: 'Its invoice API.', state: 'mocked', flows: [] }],
    },
    {
      key: 'billing',
      name: 'Billing',
      description: 'Our billing system, which drops each invoice as a file on its SFTP server.',
      party: null,
      instanceName: 'BILLING-DEV',
      connections: [
        { key: 'billing/archive', name: 'Archive', adapter: 'sftp', description: 'Invoices kept for ten years.', state: 'stopped', flows: [] },
        {
          key: 'billing/sftp',
          name: 'SFTP outbox',
          adapter: 'sftp',
          description: 'Its outbox: the folder /inbox of the SFTP server.',
          state: 'set',
          flows: [{ ...FILE, path: 'from', labels: null }],
        },
      ],
    },
    {
      key: 'crm',
      name: 'CRM',
      description: 'Our customer database.',
      party: null,
      instanceName: null,
      connections: [
        {
          key: 'crm/api',
          name: null,
          description: null,
          adapter: 'http',
          state: 'missing',
          flows: [{ flow: { id: 'orders/customer-sync', title: 'Customer to the CRM' }, package: ORDERS, path: 'c7d2e1', labels: [{ name: 'Send customer', type: 'to' }] }],
        },
      ],
    },
    {
      key: 'directory',
      name: null,
      description: null,
      party: null,
      instanceName: null,
      connections: [
        {
          key: 'directory/ldap',
          name: null,
          description: null,
          adapter: 'http',
          state: 'missing',
          flows: [{ flow: { id: 'orders/staff-sync', title: 'Staff to the directory' }, package: ORDERS, path: 'x1y2z3', labels: [{ name: null, type: 'to' }] }],
        },
      ],
    },
  ],
};

/** The name and description of the object `key` of `kind` in {@link SYSTEMS}, undefined for one it lacks. */
function named(kind: NamedKind, key: string): { name: string | null; description: string | null } | undefined {
  if (kind === 'party') return SYSTEMS.parties.find((p) => p.key === key);
  if (kind === 'system') return SYSTEMS.systems.find((s) => s.key === key);
  return SYSTEMS.systems.flatMap((s) => s.connections).find((c) => c.key === key);
}

/**
 * The Partners and Systems screens' node in the pictures: it lists {@link SYSTEMS}, or with `empty` no partner and no system,
 * reads its objects, names its adapters HTTP and SFTP in every language, and takes every write without keeping it.
 */
export function pictureSystems(empty = false): SystemsApi {
  return {
    list: async () => (empty ? { ...SYSTEMS, parties: [], systems: [] } : SYSTEMS),
    adapters: async () =>
      adapterNames([
        { scheme: 'http', title: 'HTTP', titleKey: 'http.title' },
        { scheme: 'sftp', title: 'SFTP', titleKey: 'sftp.title' },
      ]),
    texts: async () => null,
    read: async (kind, key) => ({ etag: 'picture', name: named(kind, key)?.name ?? null, description: named(kind, key)?.description ?? null }),
    createPartner: async () => undefined,
    name: async () => undefined,
    saveSystem: async () => undefined,
    saveConnection: async () => undefined,
  };
}
