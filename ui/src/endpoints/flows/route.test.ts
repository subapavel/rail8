import { describe, expect, it } from 'vitest';
import { textsIn } from '../../language';
import { NAMES } from '../fake/forms';
import { routeOf } from './route';

const en = textsIn('en');
const context = { endpoints: [], flows: [], steps: undefined, ingress: { environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, names: NAMES } };

describe('the route of a flow', () => {
  it('names its sender, its steps in the main line, and every receiver once', () => {
    const text = [
      'schemaVersion: 1',
      'kind: flow',
      'id: invoices',
      'from: { endpoint: http-in }',
      'steps:',
      '  - { type: xsd, id: a00001, name: validate, schema: flows/invoice.xsd }',
      '  - { type: process, id: a00002, process: enrich }',
      '  - { type: xslt, id: a00003, stylesheet: flows/x.xsl }',
      '  - { type: to, id: a00012, name: partner, byProp: PARTNER, endpoints: { domestic: partner-domestic, foreign: partner-foreign } }',
      'processes:',
      '  enrich:',
      '    steps:',
      '      - { type: jq, id: a00004, name: inner, filter: . }',
      '      - { type: to, id: a00005, endpoint: partner-foreign }',
      '      - { type: to, id: a00006, endpoint: audit }',
      '',
    ].join('\n');
    expect(routeOf(text, context, en)).toEqual({ from: ['http-in'], steps: ['validate', 'enrich', 'XSLT transformation', 'partner'], to: ['partner-domestic', 'partner-foreign', 'audit'] });
  });

  const BILLING = [
    'schemaVersion: 2',
    'kind: flow',
    'id: billing',
    'from: { adapter: sftp, connection: billing/sftp }',
    'steps:',
    '  - { type: to, id: a00007, name: erp, adapter: http, connection: acme/erp/rest }',
    '  - { type: to, id: a00013, name: order, adapter: direct, settings: { address: /orders } }',
    '  - { type: to, id: a00014, name: audit, adapter: direct, settings: { address: /audit } }',
    '',
  ].join('\n');
  const systems = [
    { key: 'billing', name: 'Billing', party: null, connections: [{ key: 'billing/sftp', name: 'SFTP outbox', adapter: 'sftp' }] },
    { key: 'acme/erp', name: 'ACME ERP', party: { key: 'acme', name: 'ACME Corporation' }, connections: [{ key: 'acme/erp/rest', name: 'REST API', adapter: 'http' }] },
  ];
  const called = { path: 'demo/flows/order-partner.yaml', id: 'order-partner', mode: 'sync' as const, address: '/orders' };

  it('names the connections of a flow of schemaVersion 2 by their systems and names, the flow a direct address calls by its title, and else the adapter by its title', () => {
    const served = { ...context, flows: [{ ...called, title: 'Orders to the partner' }], systems };
    expect(routeOf(BILLING, served, en)).toEqual({
      from: ['Billing › SFTP outbox'],
      steps: ['erp', 'order', 'audit'],
      to: ['ACME ERP (ACME Corporation) › REST API', 'Orders to the partner', 'Direct call'],
    });
  });

  it('names a connection in words while the systems are not read, and a called flow without a title as untitled', () => {
    const served = { ...context, flows: [called], systems: { missing: 'no answer' } };
    expect(routeOf(BILLING, served, en)).toEqual({ from: ['A connection not read'], steps: ['erp', 'order', 'audit'], to: ['A connection not read', 'Untitled flow', 'Direct call'] });
  });

  it('names a sender of schemaVersion 2 without a connection by its adapter, never as the flow its own address serves', () => {
    const text = ['schemaVersion: 2', 'kind: flow', 'id: check', 'from: { adapter: direct, settings: { address: /check } }', 'steps:', '  - { type: jq, id: a00008, name: pick, filter: . }', ''].join('\n');
    const served = { ...context, flows: [{ path: 'demo/flows/check.yaml', id: 'check', title: 'Check', mode: 'sync' as const, address: '/check' }] };
    expect(routeOf(text, served, en)).toEqual({ from: ['Direct call'], steps: ['pick'], to: [] });
  });

  it('names an adapter by its translated title, one without a title and one the node does not have by fixed words, never by its scheme', () => {
    const text = ['schemaVersion: 2', 'kind: flow', 'id: odd', 'from: { adapter: direct }', 'steps:', '  - { type: to, id: a00009, adapter: mail }', '  - { type: to, id: a00010, adapter: ftp }', ''].join('\n');
    const names = new Map([...NAMES, ['mail', { title: null, titleKey: null }]]);
    const served = { ...context, ingress: { ...context.ingress, names } };
    expect(routeOf(text, served, en)).toEqual({ from: ['Direct call'], steps: ['Send to an endpoint', 'Send to an endpoint'], to: ['An adapter without a name', 'An adapter this node does not have'] });
    const czech = { language: 'cs', bundles: new Map([['direct', { 'direct.title': 'Přímé volání' }]]) };
    expect(routeOf(text, { ...served, adapterTexts: czech }, textsIn('cs'))?.from).toEqual(['Přímé volání']);
    // while the node's adapters are not known, the route names none
    expect(routeOf(text, { ...served, ingress: undefined }, en)).toEqual({ from: [], steps: ['Send to an endpoint', 'Send to an endpoint'], to: [] });
  });

  it('leaves out an end the flow does not name', () => {
    const text = ['schemaVersion: 1', 'kind: flow', 'id: quiet', 'steps:', '  - { type: jq, id: a00011, name: pick, filter: . }', ''].join('\n');
    expect(routeOf(text, context, en)).toEqual({ from: [], steps: ['pick'], to: [] });
  });

  it('is null for a file that is no flow', () => {
    expect(routeOf('just: text\n', context, en)).toBeNull();
  });
});
