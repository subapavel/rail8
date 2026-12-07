import type { ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { RoutePicture } from '../../RoutePicture';
import { Rail8Theme } from '../../theme';
import type { EndpointsApi } from '../api';
import type { FlowFile } from '../files/flowFiles';
import { flowKinds } from '../screen';
import type { FlowsApi } from './api';
import { FlowPreview, sharedReads } from './FlowPreview';

let root: Root | null = null;

afterEach(() => {
  root?.unmount();
  root = null;
  document.body.innerHTML = '';
});

const show = (node: ReactNode) => {
  const host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(<Rail8Theme>{() => node}</Rail8Theme>);
};

/** The items of the route named `name`, in order. */
const titles = (name: string) => page.getByRole('list', { name }).getByRole('listitem').elements().map((e) => e.textContent);

const context: FlowFile['context'] = {
  endpoints: [{ id: 'order-call', path: 'demo/endpoints/order-call.yaml', scheme: 'direct', direction: 'out', address: '/orders' }],
  flows: [{ path: 'demo/flows/order.yaml', id: 'order', mode: 'at-least-once', address: '/orders' }],
  packageSystems: [],
  partial: false,
};

const INVOICE = `schemaVersion: 1
kind: flow
id: invoice
from: { endpoint: http-in }
steps:
  - { type: xsd, name: validate, schema: flows/invoice.xsd }
  - { type: to, name: hand-over, endpoint: order-call }
`;

const BILLING = `schemaVersion: 2
kind: flow
id: billing
from: { adapter: sftp, connection: billing/sftp }
steps:
  - { type: to, name: erp, adapter: http, connection: acme/erp/rest }
`;

const SYSTEMS = [
  { key: 'billing', name: 'Billing', partner: null, connections: [{ key: 'billing/sftp', name: 'SFTP outbox', adapter: 'sftp' }] },
  { key: 'acme/erp', name: 'ACME ERP', partner: { key: 'acme', name: 'ACME Corporation' }, connections: [{ key: 'acme/erp/rest', name: 'REST API', adapter: 'http' }] },
];

/**
 * A FlowsApi that gives `files` under any folder, each in `context`, and the systems {@link SYSTEMS}, and counts its
 * requests of each; nothing else of it is called.
 */
const flowsOf = (files: Record<string, string>) => {
  const counted = { requests: 0, systems: 0 };
  const api = {
    readUnder: async () => {
      counted.requests += 1;
      return Object.entries(files).map(([path, text]) => ({ path, text, context }));
    },
    systems: async () => {
      counted.systems += 1;
      return SYSTEMS;
    },
  } as unknown as FlowsApi;
  return { api, counted };
};

/** A FlowsApi whose every request fails. */
const failing = { readUnder: () => Promise.reject(new Error('no answer')), systems: async () => ({ missing: 'no answer' }) } as unknown as FlowsApi;

const preview = (api: FlowsApi, path: string, name: string) => <FlowPreview reads={sharedReads(api)} folder="demo" path={path} name={name} />;

describe('the route of a flow', () => {
  test('names where its messages come from, its steps, and where they go, read from its file', async () => {
    show(preview(flowsOf({ 'demo/flows/invoice.yaml': INVOICE }).api, 'demo/flows/invoice.yaml', 'invoice'));
    await expect.element(page.getByRole('list', { name: 'Route of invoice' })).toBeVisible();
    expect(titles('Route of invoice')).toEqual(['From http-in', 'validate', 'hand-over', 'To order-call']);
  });

  test('names the connections of a flow of schemaVersion 2 by their systems and names', async () => {
    show(preview(flowsOf({ 'demo/flows/billing.yaml': BILLING }).api, 'demo/flows/billing.yaml', 'Billing'));
    await expect.element(page.getByRole('list', { name: 'Route of Billing' })).toBeVisible();
    expect(titles('Route of Billing')).toEqual(['From Billing › SFTP outbox', 'erp', 'To ACME ERP (ACME Corporation) › REST API']);
  });

  test('says so when its file is not among the flows read, is no flow, or the flows cannot be read', async () => {
    const { api } = flowsOf({ 'demo/flows/note.yaml': 'just: text\n' });
    show(
      <>
        {preview(api, 'demo/flows/gone.yaml', 'gone')}
        {preview(api, 'demo/flows/note.yaml', 'note')}
        {preview(failing, 'demo/flows/invoice.yaml', 'invoice')}
      </>,
    );
    await expect.poll(() => page.getByText('Cannot be read', { exact: true }).elements()).toHaveLength(3);
  });

  test("reads every flow of a package's list, and the systems, in one request each, not one per row", async () => {
    const names = Array.from({ length: 12 }, (_, i) => `flow-${i}`);
    const { api, counted } = flowsOf(Object.fromEntries(names.map((name) => [`demo/flows/${name}.yaml`, INVOICE.replace('id: invoice', `id: ${name}`)])));
    const Preview = flowKinds(api, {} as EndpointsApi).find((kind) => kind.kind === 'flow')!.Preview!;
    show(
      <>
        {names.map((name) => (
          <Preview key={name} folder="demo" path={`demo/flows/${name}.yaml`} name={name} />
        ))}
      </>,
    );
    await expect.poll(() => page.getByRole('list', { name: /^Route of flow-/ }).elements()).toHaveLength(12);
    expect(counted).toEqual({ requests: 1, systems: 1 });
  });
});

describe('the picture of a route', () => {
  test('leaves out the ends it is not given, and marks a failed step as failed', async () => {
    show(<RoutePicture label="Ran" steps={[{ name: 'validate' }, { name: 'map', failed: true }]} />);
    await expect.element(page.getByRole('list', { name: 'Ran' })).toBeVisible();
    expect(titles('Ran')).toEqual(['validate', 'map (failed)']);
    expect(page.getByRole('list', { name: 'Ran' }).element().querySelectorAll('.ant-typography-danger')).toHaveLength(1);
  });

  test('draws at most six steps, and counts the rest', async () => {
    const steps = ['a', 'b', 'c', 'd', 'e', 'f', 'g', 'h'].map((name) => ({ name }));
    show(<RoutePicture label="Long" from={['in']} steps={steps} to={['out', 'archive']} />);
    await expect.element(page.getByRole('list', { name: 'Long' })).toBeVisible();
    expect(titles('Long')).toEqual(['From in', 'a', 'b', 'c', 'd', 'e', '3 more steps', 'To out and archive']);
  });
});
