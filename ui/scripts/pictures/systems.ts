import type { SystemList, SystemsApi } from '../../src/systems/api';

/**
 * The systems of the pictures' environment `dev`, as the node lists them: the demo's three, with the names and descriptions of their files, the
 * foreign partner's ERP mocked, a second connection of billing stopped, and a CRM that a deployed flow sends to and the
 * environment does not hold yet, with no instance name and its connection missing. So each state of a connection shows
 * once.
 */
const SYSTEMS: SystemList = {
  environment: 'dev',
  systems: [
    {
      key: 'acme/erp',
      name: 'erp',
      description: "The domestic partner's ERP, which takes our invoices.",
      instanceName: 'ACME-ERP-DEV',
      connections: [
        {
          key: 'acme/erp/rest',
          name: 'rest',
          adapter: 'http',
          description: 'Its invoice API.',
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
      name: 'billing',
      description: 'Our billing system, which drops each invoice as a file on its SFTP server.',
      instanceName: 'BILLING-DEV',
      connections: [
        { key: 'billing/archive', name: 'archive', adapter: 'sftp', description: 'Invoices kept for ten years.', state: 'stopped', flows: [] },
        {
          key: 'billing/sftp',
          name: 'sftp',
          adapter: 'sftp',
          description: 'Its outbox: the folder /inbox of the SFTP server.',
          state: 'set',
          flows: [{ flow: 'demo/sftp-invoice', step: 'from' }],
        },
      ],
    },
    {
      key: 'crm',
      name: 'crm',
      description: 'Our customer database.',
      instanceName: null,
      connections: [{ key: 'crm/api', name: 'api', adapter: 'http', state: 'missing', flows: [{ flow: 'orders/customer-sync', step: 'send-customer' }] }],
    },
    {
      key: 'globex/erp',
      name: 'erp',
      description: "The foreign partner's ERP, which takes our invoices.",
      instanceName: 'GLOBEX-ERP-DEV',
      connections: [{ key: 'globex/erp/rest', name: 'rest', adapter: 'http', description: 'Its invoice API.', state: 'mocked', flows: [] }],
    },
  ],
};

/** The Partners and Systems screens' node in the pictures: it answers {@link SYSTEMS}, or with `empty` no system. */
export function pictureSystems(empty = false): SystemsApi {
  return { list: async () => (empty ? { ...SYSTEMS, systems: [] } : SYSTEMS) };
}
