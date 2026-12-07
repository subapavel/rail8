import { describe, expect, it } from 'vitest';
import { contextOf, surveyOf } from './flowContext';

const flow = (id: string, from: string) =>
  `schemaVersion: 2\nkind: flow\nid: ${id}\nversion: 0.1.0\nfrom: ${from}\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - { type: to, adapter: http, connection: acme/erp/rest }\n`;

describe('the context of a flow of schemaVersion 2', () => {
  it('gives a flow whose sender is direct the address it serves, and none to another sender or to a system file', () => {
    const survey = surveyOf([
      { path: 'demo/package.yaml', text: 'schemaVersion: 1\nkind: package\nname: demo\nversion: 0.1.0\n' },
      { path: 'demo/flows/orders.yaml', text: flow('orders', '{ adapter: direct, settings: { address: /orders } }') },
      { path: 'demo/flows/inbox.yaml', text: flow('inbox', '{ adapter: sftp, connection: billing/sftp, settings: { address: /not-served } }') },
      { path: 'demo/systems/billing.yaml', text: 'schemaVersion: 1\nkind: system\nname: billing\nconnections:\n  sftp: { adapter: sftp }\n' },
    ]);
    expect(contextOf(survey, 'demo/flows/orders.yaml', false)).toEqual({
      endpoints: [],
      flows: [
        { path: 'demo/flows/orders.yaml', id: 'orders', mode: 'sync', address: '/orders' },
        { path: 'demo/flows/inbox.yaml', id: 'inbox', mode: 'sync' },
      ],
      packageSystems: [{ key: 'billing', connections: [{ key: 'billing/sftp', adapter: 'sftp' }] }],
      partial: false,
    });
  });
});

describe("the systems of a flow's package", () => {
  const system = (body: string) => `schemaVersion: 1\nkind: system\n${body}`;
  it('gives the systems the files of its own package define, with their keys, connections, adapters and descriptions, and none of another package', () => {
    const survey = surveyOf([
      { path: 'demo/package.yaml', text: 'schemaVersion: 1\nkind: package\nname: demo\nversion: 0.1.0\n' },
      { path: 'demo/flows/orders.yaml', text: flow('orders', '{ adapter: direct, settings: { address: /orders } }') },
      {
        path: 'demo/systems/acme-erp.yaml',
        text: system('partner: acme\nname: erp\ndescription: The ERP.\nconnections:\n  rest: { adapter: http, description: Its API. }\n  files: { adapter: sftp }\n'),
      },
      { path: 'demo/other/billing.yml', text: system('name: billing\n') },
      { path: 'other/package.yaml', text: 'schemaVersion: 1\nkind: package\nname: other\nversion: 0.1.0\n' },
      { path: 'other/systems/shop.yaml', text: system('name: shop\nconnections:\n  rest: { adapter: http }\n') },
    ]);
    const context = contextOf(survey, 'demo/flows/orders.yaml', false);
    expect(context.packageSystems).toEqual([
      {
        key: 'acme/erp',
        description: 'The ERP.',
        connections: [
          { key: 'acme/erp/rest', adapter: 'http', description: 'Its API.' },
          { key: 'acme/erp/files', adapter: 'sftp' },
        ],
      },
      { key: 'billing', connections: [] },
    ]);
    expect(context.partial).toBe(false);
  });

  it('counts a system file that cannot be read as a file of the package not read, and leaves it out', () => {
    const survey = surveyOf([
      { path: 'demo/package.yaml', text: 'schemaVersion: 1\nkind: package\nname: demo\nversion: 0.1.0\n' },
      { path: 'demo/flows/orders.yaml', text: flow('orders', '{ adapter: direct, settings: { address: /orders } }') },
      { path: 'demo/systems/broken.yaml', text: system('name: [unclosed\n') },
      { path: 'demo/systems/nameless.yaml', text: system('connections: {}\n') },
    ]);
    const context = contextOf(survey, 'demo/flows/orders.yaml', false);
    expect(context.packageSystems).toEqual([]);
    expect(context.partial).toBe(true);
  });
});

describe('the context of a flow', () => {
  it('gives each flow its title, by which people choose it, and none to a flow without one', () => {
    const survey = surveyOf([
      { path: 'demo/flows/orders.yaml', text: flow('orders', '{ adapter: direct, settings: { address: /orders } }').replace('id: orders', 'title: Order intake\nid: orders') },
      { path: 'demo/flows/inbox.yaml', text: flow('inbox', '{ adapter: direct, settings: { address: /inbox } }') },
    ]);
    expect(contextOf(survey, 'demo/flows/inbox.yaml', false).flows).toEqual([
      { path: 'demo/flows/orders.yaml', id: 'orders', title: 'Order intake', mode: 'sync', address: '/orders' },
      { path: 'demo/flows/inbox.yaml', id: 'inbox', mode: 'sync', address: '/inbox' },
    ]);
  });
});
