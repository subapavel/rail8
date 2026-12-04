import type { SystemList, SystemsApi } from '../../src/systems/api';

/**
 * The systems of the pictures' environment `dev`: the demo's three, with the foreign partner's ERP mocked, a second
 * connection of billing stopped, and a CRM that a deployed flow sends to and the environment does not hold yet, with no
 * instance name and its connection missing. So each state of a connection shows once.
 */
const SYSTEMS: SystemList = {
  environment: 'dev',
  systems: [
    {
      key: 'acme/erp',
      instanceName: 'ACME-ERP-DEV',
      connections: [{ key: 'acme/erp/rest', adapter: 'http', state: 'set', flows: [{ flow: 'demo/sftp-invoice', step: 'post-invoice' }] }],
    },
    {
      key: 'billing',
      instanceName: 'BILLING-DEV',
      connections: [
        { key: 'billing/archive', adapter: 'sftp', state: 'stopped', flows: [] },
        { key: 'billing/sftp', adapter: 'sftp', state: 'set', flows: [{ flow: 'demo/sftp-invoice', step: 'from' }] },
      ],
    },
    { key: 'crm', instanceName: null, connections: [{ key: 'crm/api', adapter: 'http', state: 'missing', flows: [{ flow: 'orders/customer-sync', step: 'send-customer' }] }] },
    { key: 'globex/erp', instanceName: 'GLOBEX-ERP-DEV', connections: [{ key: 'globex/erp/rest', adapter: 'http', state: 'mocked', flows: [] }] },
  ],
};

/** The Systems screen's node in the pictures: it always answers {@link SYSTEMS}. */
export function pictureSystems(): SystemsApi {
  return { list: async () => SYSTEMS };
}
