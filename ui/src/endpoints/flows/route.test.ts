import { describe, expect, it } from 'vitest';
import { textsIn } from '../../language';
import { routeOf } from './route';

const en = textsIn('en');
const context = { endpoints: [], flows: [], steps: undefined };

describe('the route of a flow', () => {
  it('names its sender, its steps in the main line, and every receiver once', () => {
    const text = [
      'schemaVersion: 1',
      'kind: flow',
      'id: invoices',
      'from: { endpoint: http-in }',
      'steps:',
      '  - { type: xsd, name: validate, schema: flows/invoice.xsd }',
      '  - { type: process, name: enrich, process: enrich }',
      '  - { type: xslt, stylesheet: flows/x.xsl }',
      '  - { type: to, name: partner, byProp: PARTNER, endpoints: { domestic: partner-domestic, foreign: partner-foreign } }',
      'processes:',
      '  enrich:',
      '    steps:',
      '      - { type: jq, name: inner, filter: . }',
      '      - { type: to, endpoint: partner-foreign }',
      '      - { type: to, endpoint: audit }',
      '',
    ].join('\n');
    expect(routeOf(text, context, en)).toEqual({ from: ['http-in'], steps: ['validate', 'enrich', 'xslt', 'partner'], to: ['partner-domestic', 'partner-foreign', 'audit'] });
  });

  it('names the connections of a flow of schemaVersion 2 by their names and systems, the flow a direct address calls, and else the adapter', () => {
    const text = [
      'schemaVersion: 2',
      'kind: flow',
      'id: billing',
      'from: { adapter: sftp, connection: billing/sftp }',
      'steps:',
      '  - { type: to, name: erp, adapter: http, connection: acme/erp/rest }',
      '  - { type: to, name: order, adapter: direct, settings: { address: /orders } }',
      '  - { type: to, name: audit, adapter: direct, settings: { address: /audit } }',
      '',
    ].join('\n');
    const served = { ...context, flows: [{ path: 'demo/flows/order-partner.yaml', id: 'order-partner', mode: 'sync' as const, address: '/orders' }] };
    expect(routeOf(text, served, en)).toEqual({ from: ['sftp of billing'], steps: ['erp', 'order', 'audit'], to: ['rest of erp (acme)', 'order-partner', 'direct'] });
  });

  it('names a sender of schemaVersion 2 without a connection by its adapter, never as the flow its own address serves', () => {
    const text = ['schemaVersion: 2', 'kind: flow', 'id: check', 'from: { adapter: direct, settings: { address: /check } }', 'steps:', '  - { type: jq, name: pick, filter: . }', ''].join('\n');
    const served = { ...context, flows: [{ path: 'demo/flows/check.yaml', id: 'check', mode: 'sync' as const, address: '/check' }] };
    expect(routeOf(text, served, en)).toEqual({ from: ['direct'], steps: ['pick'], to: [] });
  });

  it('leaves out an end the flow does not name', () => {
    const text = ['schemaVersion: 1', 'kind: flow', 'id: quiet', 'steps:', '  - { type: jq, name: pick, filter: . }', ''].join('\n');
    expect(routeOf(text, context, en)).toEqual({ from: [], steps: ['pick'], to: [] });
  });

  it('is null for a file that is no flow', () => {
    expect(routeOf('just: text\n', context, en)).toBeNull();
  });
});
