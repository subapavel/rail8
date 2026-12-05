import type { ReactNode } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { RoutePicture } from '../../RoutePicture';
import { Rail8Theme } from '../../theme';
import type { FlowFile } from '../files/flowFiles';
import type { FlowsApi } from './api';
import { FlowPreview } from './FlowPreview';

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

/** A FlowsApi that reads `files` by path, and refuses any other path; nothing else of it is called. */
const flowsOf = (files: Record<string, string>): FlowsApi =>
  ({
    read: async (path: string) => {
      const text = files[path];
      if (text === undefined) throw new Error(`no file ${path}`);
      return { file: { path, text, editable: true, context }, etag: '"1"' };
    },
  }) as unknown as FlowsApi;

describe('the route of a flow', () => {
  test('names where its messages come from, its steps, and where they go, read from its file', async () => {
    show(<FlowPreview api={flowsOf({ 'demo/flows/invoice.yaml': INVOICE })} path="demo/flows/invoice.yaml" name="invoice" />);
    await expect.element(page.getByRole('list', { name: 'Route of invoice' })).toBeVisible();
    expect(titles('Route of invoice')).toEqual(['From http-in', 'validate', 'hand-over', 'To order-call']);
  });

  test('says so when its file cannot be read or is no flow', async () => {
    show(
      <>
        <FlowPreview api={flowsOf({})} path="demo/flows/gone.yaml" name="gone" />
        <FlowPreview api={flowsOf({ 'demo/flows/note.yaml': 'just: text\n' })} path="demo/flows/note.yaml" name="note" />
      </>,
    );
    await expect.poll(() => page.getByText('Cannot be read', { exact: true }).elements()).toHaveLength(2);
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
