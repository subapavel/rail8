import { useEffect, useState } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test, vi } from 'vitest';
import { page, userEvent } from 'vitest/browser';
import { chooseLanguage, currentLanguage } from '../../language';
import type { Screen } from '../../screens';
import { Shell } from '../../Shell';
import { useWorkingFiles, type WorkingFiles } from '../../workingFiles';
import type { EndpointFile, EndpointItem, EndpointsApi } from '../api';
import { filesScreen } from '../fake/files';
import { DIRECT_FORMS, HTTP_FORMS, HTTP_RETRY_ON, NAMES, SFTP_FORMS } from '../fake/forms';
import { flowTab } from '../screen';
import { FlowsError, type FlowFile, type FlowsApi } from './api';
import { NewFlowDialog } from './NewFlow';
import { opened } from '../../motion-test';
import { chooseOption, expectOptions } from '../../select-test';
import sftpInvoice from '../../../../examples/demo/flows/sftp-invoice.yaml?raw';

const invoice = `schemaVersion: 1
kind: flow
title: Invoice
id: invoice
version: 0.1.0
description: Validate an invoice and send it on.
from: { endpoint: http-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: xsd
    id: a00001
    name: validate
    schema: flows/invoice.xsd
  - type: route
    id: a00002
    prop: PARTNER
    routes:
      - when: "/Invoice/Currency = 'CZK'"
        set: domestic
    otherwise: foreign
  - type: to
    id: a00003
    name: partner
    byProp: PARTNER
    endpoints:
      domestic: partner-domestic
      foreign: partner-foreign
  - type: to
    id: a00004
    name: hand-over
    endpoint: order-call
`;

const context: FlowFile['context'] = {
  endpoints: [
    { id: 'http-in', path: 'demo/endpoints/http-in.yaml', scheme: 'http', direction: 'in', address: '/in' },
    { id: 'order-call', path: 'demo/endpoints/order-call.yaml', scheme: 'direct', direction: 'out', address: '/orders' },
    { id: 'partner-domestic', path: 'demo/endpoints/partner-domestic.yaml', scheme: 'http', direction: 'out' },
    { id: 'partner-foreign', path: 'demo/endpoints/partner-foreign.yaml', scheme: 'http', direction: 'out' },
  ],
  flows: [
    { path: 'demo/flows/invoice.yaml', id: 'invoice', mode: 'sync' },
    { path: 'demo/flows/order.yaml', id: 'order', title: 'Order intake', mode: 'at-least-once', address: '/orders' },
    { path: 'demo/flows/payment.yaml', id: 'payment', title: 'Payment run', mode: 'sync', address: '/payments' },
  ],
  partial: false,
};

const order = `schemaVersion: 1
kind: flow
title: Order
id: order
version: 0.1.0
from: { endpoint: order-in }
steps:
  - type: to
    id: a00005
    endpoint: partner-domestic
`;

/**
 * A fake of the server over a working folder holding `texts`, by path, each file at version "v1". A save with the
 * file's version writes it as the next one, and one with no version writes a new file; any other version, or no
 * version for a file that exists, is refused with 412.
 */
function fakeFlows(texts: Record<string, string> = { 'demo/flows/invoice.yaml': invoice, 'demo/flows/order.yaml': order }, overrides: Partial<FlowsApi> = {}): FlowsApi {
  const files = { ...texts };
  const versions = new Map<string, number>();
  const etag = (path: string) => `"v${versions.get(path) ?? 1}"`;
  return {
    list: vi.fn(async () => ({
      configured: true,
      editable: true,
      truncated: false,
      items: [
        ...Object.keys(texts).map((path) => ({ path, id: path.split('/').at(-1)!.replace('.yaml', '') })),
        { path: 'demo/flows/broken.yaml', problem: 'the file is not YAML: unclosed' },
      ],
    })),
    read: vi.fn(async (path: string) => ({
      file: { path, text: files[path] ?? 'kind: flow\nid: [unclosed\n', editable: true, context },
      etag: etag(path),
    })),
    readUnder: vi.fn(async (folder: string) => Object.entries(files).flatMap(([path, text]) => (path.startsWith(`${folder}/`) ? [{ path, text, context }] : []))),
    save: vi.fn(async (path: string, text: string, version: string | null) => {
      if (version === null && files[path] !== undefined) throw new FlowsError(412, 'the file exists already; nothing was written');
      if (version !== null && version !== etag(path)) throw new FlowsError(412, 'the file changed since it was read; nothing was saved');
      files[path] = text;
      versions.set(path, (versions.get(path) ?? 1) + 1);
      return { file: { path, text, editable: true, context }, etag: etag(path) };
    }),
    steps: vi.fn(async () => [{ type: 'xsd', configSchema: { type: 'object', required: ['schema'], properties: { schema: { type: 'string', description: 'The XSD file.' } } } }]),
    ingress: vi.fn(async () => undefined),
    systems: vi.fn(async () => []),
    ...overrides,
  };
}

const httpIn: EndpointFile = {
  path: 'demo/endpoints/http-in.yaml',
  editable: true,
  id: 'http-in',
  scheme: 'http',
  direction: 'in',
  description: null,
  config: { port: 8080 },
  environments: [],
};

/** The endpoint files of the working folder New flow offers from: two inbound and two outbound in demo, one of another package, one that cannot be read. */
const ENDPOINT_ITEMS: EndpointItem[] = [
  { path: 'demo/endpoints/partner-domestic.yaml', id: 'partner-domestic', scheme: 'http', direction: 'out' },
  { path: 'demo/endpoints/http-in.yaml', id: 'http-in', scheme: 'http', direction: 'in' },
  { path: 'demo/endpoints/order-call.yaml', id: 'order-call', scheme: 'direct', direction: 'out' },
  { path: 'demo/endpoints/orders-in.yaml', id: 'orders-in', scheme: 'direct', direction: 'in' },
  { path: 'other/endpoints/elsewhere-in.yaml', id: 'elsewhere-in', scheme: 'http', direction: 'in' },
  { path: 'demo/endpoints/broken.yaml', problem: 'the file is not YAML' },
];

function fakeEndpoints(items: EndpointItem[] = ENDPOINT_ITEMS): EndpointsApi {
  return {
    list: vi.fn(async () => ({ configured: true, editable: true, truncated: false, items })),
    read: vi.fn(async () => ({ file: httpIn, etag: '"1"' })),
    save: vi.fn(),
    create: vi.fn(async (path: string) => ({ file: { ...httpIn, path }, etag: '"1"' })),
    texts: vi.fn(async () => null),
    components: vi.fn(async () => ({
      environment: 'dev',
      httpOrigin: null,
      items: [
        {
          scheme: 'http',
          httpPrefix: null,
          settings: {
            format: 2,
            reach: { in: 'connection' as const, out: 'connection' as const },
            described: { connection: true, flow: true },
            tabs: [{ id: 'general' as const, label: 'General', common: true }],
            connection: [{ name: 'port', type: 'integer' as const, label: 'Port', help: 'The port.', tab: 'general', required: true, directions: ['in' as const, 'out' as const] }],
            flow: [],
            rules: [],
          },
          retryOn: HTTP_RETRY_ON,
        },
      ],
    })),
  };
}

let root: Root | undefined;
let host: HTMLElement | undefined;

let working: WorkingFiles | undefined;

/** Gives the test the working files of the shell it is in. */
function Probe() {
  const files = useWorkingFiles();
  useEffect(() => {
    working = files;
  });
  return null;
}

/** `screen` with the probe of the working files beside what it shows. */
const probed = (screen: Screen): Screen => ({ ...screen, render: (open) => <><Probe />{screen.render(open)}</> });

/** New flow, as a menu of the tree offers it: a button that opens the dialog, which goes on its close. */
function NewFlowButton({ flows, endpoints, within, openFlow }: { flows: FlowsApi; endpoints: EndpointsApi; within?: string; openFlow: (path: string, id: string) => void }) {
  const [creating, setCreating] = useState(false);
  return (
    <>
      <button onClick={() => setCreating(true)}>New flow</button>
      {creating && <NewFlowDialog api={flows} endpoints={endpoints} folder="demo" within={within} onCreated={() => {}} onClose={() => setCreating(false)} openFlow={openFlow} />}
    </>
  );
}

function render(flows: FlowsApi, endpoints: EndpointsApi = fakeEndpoints(), within?: string) {
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  const tab = (path: string, id: string) => flowTab(flows, endpoints, path, id);
  const files = filesScreen(
    () => flows.list(),
    tab,
    (open) => <NewFlowButton flows={flows} endpoints={endpoints} within={within} openFlow={(path, id) => open(tab(path, id))} />,
  );
  root.render(<Shell screens={[probed(files)]} start="files" />);
}

afterEach(() => {
  root?.unmount();
  host?.remove();
  working = undefined;
});

const text = (shown: string) => page.getByText(shown, { exact: false });
const button = (name: string) => page.getByRole('button', { name, exact: true });
const canvas = () => page.getByTestId('flow-canvas');
const nodeOf = (label: string) => canvas().getByText(label, { exact: true });

function insideCanvas(element: Element) {
  const bounds = element.getBoundingClientRect();
  const picture = canvas().element().getBoundingClientRect();
  return bounds.top >= picture.top && bounds.bottom <= picture.bottom && bounds.left >= picture.left && bounds.right <= picture.right;
}

async function open(flows: FlowsApi = fakeFlows(), endpoints?: EndpointsApi) {
  render(flows, endpoints);
  await button('invoice').click();
  await expect.element(page.getByRole('heading', { name: 'Invoice', level: 1 })).toBeVisible();
}

describe('Flows', () => {
  test('draws the file while the node is still describing steps and ingress', async () => {
    let finishSteps!: (types: []) => void;
    const steps = new Promise<[]>((resolve) => { finishSteps = resolve; });
    const flows = fakeFlows(undefined, { steps: () => steps, ingress: () => new Promise(() => {}) });
    await open(flows);
    await expect.element(nodeOf('validate')).toBeVisible();
    await expect.element(button('Edit')).toBeDisabled();
    finishSteps([]);
    await expect.element(button('Edit')).toBeEnabled();
  });

  test("heads the flow with the breadcrumb of the screens it was opened from and its title, never its file's folders", async () => {
    await open();
    const crumbs = page.getByRole('navigation', { name: 'Breadcrumb' }).getByRole('listitem');
    await expect.poll(() => crumbs.elements().map((crumb) => crumb.textContent).at(-1)).toBe('Invoice');
    expect(text('demo / flows').elements()).toHaveLength(0);
  });

  test('heads a flow without a title Untitled flow, with its problem', async () => {
    render(fakeFlows({ 'demo/flows/invoice.yaml': invoice.replace('title: Invoice\n', '') }));
    await button('invoice').click();
    await expect.element(page.getByRole('heading', { name: 'Untitled flow', level: 1 })).toBeVisible();
    await button('Show the problems').click();
    await expect.element(text('Flow, title: is required')).toBeVisible();
  });

  test("draws the flow's steps and opens its properties below the canvas", async () => {
    await open();
    await expect.element(button('Edit')).toBeVisible();
    for (const label of ['http-in', 'validate', 'Router', 'partner', 'partner-domestic', 'partner-foreign', 'hand-over', 'Order intake', 'end']) {
      await expect.element(nodeOf(label)).toBeVisible();
    }
    await expect.element(text("domestic · when /Invoice/Currency = 'CZK'")).toBeVisible();
    await expect.element(button('Properties')).toHaveAttribute('aria-expanded', 'false');
    await button('Properties').click();
    const properties = page.getByRole('region', { name: 'Flow properties' });
    expect(properties.element().getBoundingClientRect().top).toBeGreaterThanOrEqual(canvas().element().getBoundingClientRect().bottom - 1);
    await expect.element(properties.getByRole('heading', { name: 'Invoice', level: 2 })).toBeVisible();
    await expect.element(page.getByRole('textbox', { name: 'Description', exact: true })).toHaveValue('Validate an invoice and send it on.');
    await expect.element(page.getByRole('radiogroup', { name: 'Delivery mode', exact: true }).getByRole('radio', { name: 'sync', exact: true })).toBeChecked();
    // the flow's id is neither a field nor shown
    expect(properties.getByLabelText('id', { exact: true }).elements()).toHaveLength(0);
    expect([...properties.element().querySelectorAll('input, textarea')].map((e) => (e as HTMLInputElement).value)).not.toContain('invoice');
    expect(properties.element().textContent).not.toContain('Flow invoice');
  });

  test('opens the flow properties from the surrounding canvas, frame interior and description', async () => {
    await open();
    const flowHeading = page.getByRole('heading', { name: 'Invoice', level: 2 });
    await expect.element(button('Properties')).toHaveAttribute('aria-expanded', 'false');
    await expect.element(button('Collapse flow')).toBeVisible();
    await canvas().click({ position: { x: 6, y: 6 } });
    await expect.element(flowHeading).toBeVisible();

    const frame = canvas().getByRole('region', { name: 'Flow Invoice' });
    for (const area of ['interior', 'description']) {
      await nodeOf('validate').click();
      await expect.element(page.getByRole('heading', { name: 'validate', level: 2 })).toBeVisible();
      const pane = canvas().element().getBoundingClientRect();
      const rect = (area === 'interior' ? frame : frame.getByText('Validate an invoice and send it on.')).element().getBoundingClientRect();
      await canvas().click({ position: {
        x: rect.left - pane.left + 5,
        // the interior's lowest point in sight: the receivers above and below the frame can push its lower edge out of view
        y: (area === 'interior' ? Math.min(rect.bottom, pane.bottom) - 6 : rect.top + rect.height / 2) - pane.top,
      } });
      await expect.element(flowHeading).toBeVisible();
      await expect.element(button('Inspect validate')).toHaveAttribute('aria-pressed', 'false');
    }
  });

  test("shows a step's settings when its node is chosen, and its name on the General tab", async () => {
    await open();
    await nodeOf('validate').click();
    await expect.element(page.getByRole('heading', { name: 'validate', level: 2 })).toBeVisible();
    await expect.element(page.getByLabelText('Schema', { exact: true })).toHaveValue('flows/invoice.xsd');
    await page.getByRole('tab', { name: 'General', exact: true }).click();
    await expect.element(page.getByLabelText('Name', { exact: true })).toHaveValue('validate');
    await button("Show the flow's settings").click();
    await expect.element(page.getByRole('heading', { name: 'Invoice', level: 2 })).toBeVisible();
  });

  test("shows a route's rules and a to's endpoints as tables", async () => {
    await open();
    await nodeOf('partner').click();
    const endpoints = page.getByRole('table', { name: 'Endpoints by value' });
    await expect.element(endpoints.getByText('partner-foreign')).toBeVisible();
    await expect.element(endpoints.getByRole('columnheader', { name: 'Endpoint', exact: true })).toBeVisible();
    await nodeOf('Router').click();
    const rules = page.getByRole('table', { name: 'Rules' });
    await expect.element(rules.getByText("/Invoice/Currency = 'CZK'")).toBeVisible();
    await expect.element(rules.getByRole('columnheader', { name: 'Condition', exact: true })).toBeVisible();
    await expect.element(rules.getByRole('columnheader', { name: 'Value', exact: true })).toBeVisible();
  });

  test("shows the arrival's endpoint in its component's form, and opens it in a tab of its own", async () => {
    await open();
    await nodeOf('http-in').click();
    await expect.element(page.getByRole('textbox', { name: 'Port', exact: true })).toHaveValue('8080');
    // the flow's own Edit, and none in the endpoint's form
    expect(button('Edit').elements()).toHaveLength(1);
    await button('Open endpoint').click();
    await expect.element(page.getByRole('tab', { name: 'http-in', exact: true })).toBeVisible();
  });

  test('opens the flow a to calls', async () => {
    await open();
    await nodeOf('hand-over').click();
    await button('Open flow Order intake').click();
    await expect.element(page.getByRole('heading', { name: 'Order', level: 1 })).toBeVisible();
  });

  test('opens at the step whose path of ids it is given, chosen with its properties shown, and at its sender for from', async () => {
    const flows = fakeFlows();
    const at = (step: string, path = 'demo/flows/invoice.yaml', id = 'invoice') => flowTab(flows, fakeEndpoints(), path, id, step);
    const start: Screen = {
      id: 'start',
      title: 'Start',
      render: (open) => (
        <>
          <button type="button" onClick={() => open(at('a00003'))}>At partner</button>
          <button type="button" onClick={() => open(at('from', 'demo/flows/order.yaml', 'order'))}>At the sender of order</button>
        </>
      ),
    };
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
    root.render(<Shell screens={[start]} start="start" />);
    await button('At partner').click();
    await expect.element(canvas().getByRole('button', { name: 'Inspect partner' })).toHaveAttribute('aria-pressed', 'true');
    await expect.element(page.getByRole('heading', { name: 'partner', level: 2 })).toBeVisible();
    await page.getByRole('tab', { name: 'Start', exact: true }).click();
    await button('At the sender of order').click();
    await expect.element(canvas().getByRole('button', { name: 'Inspect order-in' })).toHaveAttribute('aria-pressed', 'true');
  });

  test('chooses the step it is opened at again while its tab is open, keeping an unsaved edit', async () => {
    const flows = fakeFlows();
    const at = (step: string) => flowTab(flows, fakeEndpoints(), 'demo/flows/invoice.yaml', 'invoice', step);
    const start: Screen = {
      id: 'start',
      title: 'Start',
      render: (open) => (
        <>
          <button type="button" onClick={() => open(at('a00003'))}>At partner</button>
          <button type="button" onClick={() => open(at('a00001'))}>At validate</button>
        </>
      ),
    };
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
    root.render(<Shell screens={[start]} start="start" />);
    await button('At partner').click();
    await expect.element(canvas().getByRole('button', { name: 'Inspect partner' })).toHaveAttribute('aria-pressed', 'true');
    await button('Edit').click();
    await page.getByRole('tab', { name: 'General', exact: true }).click();
    await page.getByLabelText('Name', { exact: true }).fill('partner-out');
    await expect.element(canvas().getByRole('button', { name: 'Inspect partner-out' })).toBeVisible();
    await page.getByRole('tab', { name: 'Start', exact: true }).click();
    await button('At validate').click();
    await expect.element(canvas().getByRole('button', { name: 'Inspect validate' })).toHaveAttribute('aria-pressed', 'true');
    await expect.element(page.getByRole('heading', { name: 'validate', level: 2 })).toBeVisible();
    // the edit is still there, unsaved
    await expect.element(canvas().getByRole('button', { name: 'Inspect partner-out' })).toBeVisible();
    await expect.element(button('Undo')).toBeEnabled();
  });

  test('finds the receiver of an unconditional delivery by its endpoint name', async () => {
    render(fakeFlows());
    await button('order').click();
    await page.getByRole('combobox', { name: 'Find step' }).fill('partner-domestic');
    await expect.element(page.getByRole('option', { name: 'partner-domestic', exact: true })).toBeInTheDocument();
    await userEvent.keyboard('{Enter}');
    await expect.element(canvas().getByRole('button', { name: 'Inspect partner-domestic' })).toHaveAttribute('aria-pressed', 'true');
    await expect.element(button('Open endpoint')).toBeVisible();
  });

  test('explains why a flow cannot be drawn without opening a source view', async () => {
    render(fakeFlows());
    await button('broken.yaml').click();
    await expect.element(text('The flow cannot be drawn')).toBeVisible();
    await expect.element(text('Flow: the file is not YAML')).toBeVisible();
    expect(host!.querySelector('pre')).toBeNull();
  });

  test('finds a route, resizes its properties, and restores the split after maximizing and minimizing', async () => {
    await open();
    const tools = page.getByRole('toolbar', { name: 'Flow editing' });
    const find = tools.getByRole('combobox', { name: 'Find step' });
    await find.fill('Router');
    await expect.element(page.getByRole('option', { name: 'Router', exact: true })).toBeInTheDocument();
    await userEvent.keyboard('{Enter}');
    const properties = page.getByRole('region', { name: 'Flow properties' });
    await expect.element(properties.getByRole('table', { name: 'Rules' })).toBeVisible();
    const height = () => properties.element().getBoundingClientRect().height;
    const before = height();
    await button('Resize properties with arrow keys').click();
    await userEvent.keyboard('{ArrowUp}');
    await expect.poll(height).toBeGreaterThan(before);
    const resized = height();
    await button('Maximize properties').click();
    await expect.poll(height).toBeGreaterThan(resized);
    await userEvent.keyboard('{Escape}');
    await expect.poll(height).toBeCloseTo(resized, 0);
    await button('Minimize properties').click();
    await expect.element(button('Properties')).toHaveAttribute('aria-expanded', 'false');
    await button('Restore split view').click();
    await expect.element(properties.getByRole('table', { name: 'Rules' })).toBeVisible();
    await button('Collapse flow').click();
    await find.fill('Router');
    await userEvent.keyboard('{Enter}');
    await expect.element(canvas().getByRole('button', { name: 'Inspect Router' })).toHaveAttribute('aria-pressed', 'true');
  });

  test("shows a module's step undescribed when the node does not answer", async () => {
    await open(fakeFlows(undefined, { steps: vi.fn(async () => ({ missing: 'the server does not answer' })) }));
    await nodeOf('validate').click();
    await expect.element(text("The node's step types could not be read: the server does not answer")).toBeVisible();
    await expect.element(text('"schema": "flows/invoice.xsd"')).toBeVisible();
  });
});

const handOver = '  - type: to\n    id: a00004\n    name: hand-over\n    endpoint: order-call\n';
const partner = '  - type: to\n    id: a00003\n    name: partner\n';

describe('Editing a flow', () => {
  test('clears an edge marker when two steps of the same type exchange places and when that move is undone', async () => {
    const yaml = invoice.slice(0, invoice.indexOf('steps:')) + 'steps:\n  - type: xsd\n    id: a00012\n    name: first\n  - type: xsd\n    id: a00013\n    name: second\n';
    await open(fakeFlows({ 'demo/flows/invoice.yaml': yaml }));
    await button('Edit').click();
    await button('Actions before second').click();
    await opened(page.getByRole('menuitem', { name: 'Set simulation start here' }));
    await page.getByRole('menuitem', { name: 'Set simulation start here' }).click();
    await nodeOf('second').click();
    await button('Move up').click();
    await expect.element(button('Actions before first')).toHaveAttribute('title', 'Actions before first');
    await button('Actions before second').click();
    await opened(page.getByRole('menuitem', { name: 'Set simulation start here' }));
    await page.getByRole('menuitem', { name: 'Set simulation start here' }).click();
    await button('Undo').click();
    await expect.element(button('Actions before first')).toHaveAttribute('title', 'Actions before first');
  });
  test('Edit gives a step without an id and the later of two steps with one id new ids, as a change Save writes and Undo takes back', async () => {
    const broken = invoice.replace('  - type: route\n    id: a00002\n', '  - type: route\n').replace('    id: a00003\n    name: partner\n', '    id: a00001\n    name: partner\n');
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': broken });
    await open(flows);
    await expect.element(page.getByText('2 problems', { exact: true })).toBeVisible();
    await button('Edit').click();
    await expect.element(page.getByText(/^\d+ problems?$/)).not.toBeInTheDocument();
    await button('Save').click();
    // a missing id goes at the end of the step's keys; a repeated one is replaced where it stands
    expect(givenIds(lastSave(flows), broken)).toBe(
      broken.replace('    otherwise: foreign\n', '    otherwise: foreign\n    id: new\n').replace('    id: a00001\n    name: partner\n', '    id: new\n    name: partner\n'),
    );
    await button('Undo').click();
    await expect.element(page.getByText('2 problems', { exact: true })).toBeVisible();
    await button('Save').click();
    await expect.poll(() => lastSave(flows)).toBe(broken);
  });
  test('inserts after the selected step through the toolbar and can undo its removal', async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('validate').click();
    await button('Add step').click();
    await opened(page.getByRole('menuitem', { name: /^filter/ }));
    await page.getByRole('menuitem', { name: /^filter/ }).click();
    await expect.element(page.getByRole('heading', { name: 'Filter', level: 2 })).toBeVisible();
    await button('Delete selected').click();
    await expect.element(nodeOf('Filter')).not.toBeInTheDocument();
    await button('Undo').click();
    await button('Save').click();
    expect(givenIds(lastSave(flows), invoice)).toBe(invoice.replace('  - type: route\n', '  - type: filter\n    id: new\n  - type: route\n'));
  });
  test('removes a receiver chosen in the picture with what names it: its entry in a send by prop, then the send with its last entry, and a send by its called flow', async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('partner-foreign').click();
    await button('Delete selected').click();
    await expect.element(nodeOf('partner-foreign')).not.toBeInTheDocument();
    await button('Save').click();
    expect(lastSave(flows)).toBe(invoice.replace('      foreign: partner-foreign\n', ''));
    await nodeOf('partner-domestic').click();
    await userEvent.keyboard('{Delete}');
    await expect.element(nodeOf('partner')).not.toBeInTheDocument();
    await nodeOf('Order intake').click();
    await button('Delete selected').click();
    await expect.element(nodeOf('hand-over')).not.toBeInTheDocument();
    await button('Save').click();
    expect(lastSave(flows)).toBe(invoice.replace(/ {2}- type: to\n[\s\S]*$/, ''));
  });
  test('keeps a receiver of a send the editor does not change: its delete is disabled', async () => {
    await open(fakeFlows({ 'demo/flows/invoice.yaml': invoice.replace('    name: partner\n', '    name: !!str partner\n') }));
    await button('Edit').click();
    await nodeOf('partner-domestic').click();
    await expect.element(button('Delete selected')).toBeDisabled();
  });
  test('adds a step of the type chosen where the button on an edge is pressed, and Save writes the text with the version it read', async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await button('Add a step: After the step validate').click();
    await opened(page.getByRole('menuitem', { name: /^filter/ }));
    await page.getByRole('menuitem', { name: /^filter/ }).click();
    await expect.element(nodeOf('Filter')).toBeVisible();
    await expect.element(page.getByRole('heading', { name: 'Filter', level: 2 })).toBeVisible();
    await button('Save').click();
    expect(flows.save).toHaveBeenCalledWith('demo/flows/invoice.yaml', expect.any(String), '"v1"');
    expect(givenIds(lastSave(flows), invoice)).toBe(invoice.replace('  - type: route\n', '  - type: filter\n    id: new\n  - type: route\n'));
    await expect.element(text('Saved: Invoice')).toBeVisible();
    await expect.element(button('Save')).toBeDisabled();
  });

  test("moves and deletes the chosen step from its properties, and Undo takes a change back", async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('hand-over').click();
    await expect.element(button('Move down')).toBeDisabled();
    await button('Move up').click();
    // the selection followed the step
    await expect.element(button('Move down')).toBeEnabled();
    await button('Save').click();
    expect(flows.save).toHaveBeenCalledWith('demo/flows/invoice.yaml', invoice.replace(handOver, '').replace(partner, `${handOver}${partner}`), '"v1"');
    await expect.element(button('Save')).toBeDisabled();
    await button('Delete').click();
    await expect.element(nodeOf('hand-over')).not.toBeInTheDocument();
    await button('Undo').click();
    await expect.element(nodeOf('hand-over')).toBeVisible();
    await expect.element(button('Save')).toBeDisabled();
    // undo goes back through the save too
    await button('Undo').click();
    await expect.element(button('Save')).toBeEnabled();
    await nodeOf('hand-over').click();
    await expect.element(button('Move down')).toBeDisabled();
  });

  test('Save and close with a field that is not valid saves nothing and keeps the tab open, saying why', async () => {
    const flows = fakeFlows(undefined, { steps: vi.fn(async () => ({ missing: 'the server does not answer' })) });
    await open(flows);
    await button('Edit').click();
    await nodeOf('Router').click();
    await button('Move up').click();
    await nodeOf('validate').click();
    await page.getByRole('textbox', { name: 'Settings', exact: true }).fill('{ not json');
    await button('Close invoice').click();
    await opened(button('Save and close'));
    await button('Save and close').click();
    await expect.element(text('Some fields are not valid. Correct them, then save.')).toBeVisible();
    await expect.element(page.getByRole('tab', { name: 'invoice', exact: true })).toHaveAttribute('aria-selected', 'true');
    expect(flows.save).not.toHaveBeenCalled();
  });

  test('a field holding what cannot become a value blocks Save until its form is gone', async () => {
    await open(fakeFlows(undefined, { steps: vi.fn(async () => ({ missing: 'the server does not answer' })) }));
    await button('Edit').click();
    await nodeOf('Router').click();
    await button('Move up').click();
    await nodeOf('validate').click();
    await page.getByRole('textbox', { name: 'Settings', exact: true }).fill('{ not json');
    await button('Minimize properties').click();
    await expect.element(button('Save')).toBeDisabled();
    await button('Restore split view').click();
    await expect.element(page.getByRole('textbox', { name: 'Settings', exact: true })).toHaveValue('{ not json');
    await expect.element(button('Save')).toBeDisabled();
    await button('Delete').click();
    await expect.element(button('Save')).toBeEnabled();
  });

  test("an undo that takes away the selection's place shows the flow's own settings", async () => {
    await open();
    await button('Edit').click();
    await button('Add a step: After the step hand-over').click();
    await opened(page.getByRole('menuitem', { name: /^filter/ }));
    await page.getByRole('menuitem', { name: /^filter/ }).click();
    await expect.element(page.getByRole('heading', { name: 'Filter', level: 2 })).toBeVisible();
    await button('Undo').click();
    await expect.element(page.getByRole('heading', { name: 'Invoice', level: 2 })).toBeVisible();
  });

  test('the canvas takes the arrows, Ctrl+Z and Delete while it has the focus, and never the keys typed into a field', async () => {
    await open();
    await button('Edit').click();
    await nodeOf('validate').click();
    await userEvent.keyboard('{ArrowDown}');
    await expect.element(button('Move up')).toBeEnabled();
    await expect.element(page.getByRole('heading', { name: 'validate', level: 2 })).toBeVisible();
    await userEvent.keyboard('{Control>}z{/Control}');
    // the selection keeps its place, which holds the route again
    await expect.element(page.getByRole('heading', { name: 'Router', level: 2 })).toBeVisible();
    await nodeOf('validate').click();
    await expect.element(button('Move up')).toBeDisabled();
    await page.getByRole('tab', { name: 'General', exact: true }).click();
    const name = page.getByLabelText('Name', { exact: true });
    await name.click();
    await userEvent.keyboard('{End}{Backspace}');
    await expect.element(name).toHaveValue('validat');
    await expect.element(nodeOf('validat')).toBeVisible();
    await nodeOf('validat').click();
    await userEvent.keyboard('{Delete}');
    await expect.element(nodeOf('validat')).not.toBeInTheDocument();
  });

  test('navigating the edge action menu leaves the selected step in place', async () => {
    await open();
    await button('Edit').click();
    await nodeOf('validate').click();
    await button('Actions before Router').click();
    await userEvent.keyboard('{ArrowDown}');
    await expect.element(page.getByRole('menuitem', { name: 'Insert step here' })).toBeVisible();
    await userEvent.keyboard('{ArrowDown}{Escape}');
    await expect.element(button('Save')).toBeDisabled();
    await expect.element(button('Move up')).toBeDisabled();
  });

  test("a field's changes in a row are undone at once, and the problems are found again after each change without blocking Save", async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('validate').click();
    const schema = page.getByLabelText('Schema', { exact: true });
    await schema.fill('flows/other.xsd');
    await schema.fill('');
    await expect.element(text('1 problem')).toBeVisible();
    await button('Undo').click();
    await expect.element(schema).toHaveValue('flows/invoice.xsd');
    await expect.element(text('1 problem')).not.toBeInTheDocument();
    await expect.element(button('Undo')).toBeDisabled();
    await schema.fill('');
    await button('Save').click();
    expect(flows.save).toHaveBeenCalledWith('demo/flows/invoice.yaml', invoice.replace('schema: flows/invoice.xsd', 'schema: ""'), '"v1"');
  });

  test('Check lists the problems the flow has now', async () => {
    await open();
    await button('Edit').click();
    await button('Check').click();
    await expect.element(text('Check passed')).toBeVisible();
    await nodeOf('validate').click();
    await page.getByLabelText('Schema', { exact: true }).fill('');
    await button('Check').click();
    await expect.element(text('Check found issues')).toBeVisible();
    await expect.element(page.getByRole('list', { name: 'Issues' }).getByText('Step validate, Schema: must not be empty', { exact: true })).toBeVisible();
    expect(page.getByRole('list', { name: 'Issues' }).element().textContent).not.toContain('steps[');
  });

  test('a file changed on disk since it was read opens a dialog, and Reload shows it as it is now', async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('validate').click();
    await page.getByLabelText('Schema', { exact: true }).fill('flows/other.xsd');
    // another program writes the file
    await flows.save('demo/flows/invoice.yaml', invoice.replace('name: validate', 'name: check'), '"v1"');
    await button('Save').click();
    await expect.element(text('The file changed on disk')).toBeVisible();
    await opened(button('Reload'));
    await button('Reload').click();
    await expect.element(nodeOf('check')).toBeVisible();
    await expect.element(button('Edit')).toBeVisible();
  });

  test('gives the shell its file, with unsaved changes while its working copy differs, and reads it again when the shell asks while it has none', async () => {
    const flows = fakeFlows();
    await open(flows);
    await expect.poll(() => working?.files().get('demo/flows/invoice.yaml')?.dirty).toBe(false);

    await button('Edit').click();
    await nodeOf('validate').click();
    await page.getByLabelText('Schema', { exact: true }).fill('flows/other.xsd');
    expect(working!.files().get('demo/flows/invoice.yaml')?.dirty).toBe(true);
    // a hook rewrites the file
    await flows.save('demo/flows/invoice.yaml', invoice.replace('name: validate', 'name: check'), '"v1"');
    working!.reload(['demo/flows/invoice.yaml']);
    await expect.element(page.getByLabelText('Schema', { exact: true })).toHaveValue('flows/other.xsd');

    await button('Cancel').click();
    await opened(button('Discard changes'));
    await button('Discard changes').click();
    working!.reload(['demo/flows/invoice.yaml']);
    await expect.element(nodeOf('check')).toBeVisible();
  });

  test('Edit waits for the read a reload started, so the working copy starts from the text the read gives, with its tag', async () => {
    const flows = fakeFlows();
    const reading = flows.read;
    let held: (() => void) | undefined;
    await open(flows);
    await expect.poll(() => working?.files().get('demo/flows/invoice.yaml')?.dirty).toBe(false);
    // a hook rewrites the file, and the read the reload starts waits
    await flows.save('demo/flows/invoice.yaml', invoice.replace('name: validate', 'name: check'), '"v1"');
    flows.read = vi.fn((path: string, signal?: AbortSignal) => new Promise<Awaited<ReturnType<FlowsApi['read']>>>((done) => (held = () => void reading(path, signal).then(done))));

    working!.reload(['demo/flows/invoice.yaml']);
    await expect.element(button('Edit')).toBeDisabled();
    held!();
    await expect.element(nodeOf('check')).toBeVisible();
    await button('Edit').click();
    await nodeOf('check').click();
    await page.getByLabelText('Schema', { exact: true }).fill('flows/other.xsd');
    await button('Save').click();

    expect(flows.save).toHaveBeenLastCalledWith('demo/flows/invoice.yaml', expect.stringContaining('name: check'), '"v2"');
  });

  test('a save the server refuses says why, and the changes stay', async () => {
    await open(fakeFlows(undefined, { save: vi.fn(async () => Promise.reject(new FlowsError(403, 'this server shows flow files read-only'))) }));
    await button('Edit').click();
    await nodeOf('validate').click();
    await button('Delete').click();
    await button('Save').click();
    await expect.element(text('The file was not saved')).toBeVisible();
    await expect.element(text('this server shows flow files read-only')).toBeVisible();
    await expect.element(nodeOf('validate')).not.toBeInTheDocument();
  });

  test('Save and close saves the flow as it is now, then closes the tab', async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('validate').click();
    await button('Delete').click();
    await button('Close invoice').click();
    await opened(button('Save and close'));
    await button('Save and close').click();
    await expect.element(page.getByRole('heading', { name: 'Invoice', level: 1 })).not.toBeInTheDocument();
    expect(flows.save).toHaveBeenCalledOnce();
    expect(vi.mocked(flows.save).mock.calls[0]?.[1]).not.toContain('name: validate');
  });

  test('a file the server shows read-only offers no Edit', async () => {
    const flows = fakeFlows();
    const read = flows.read;
    await open({
      ...flows,
      read: async (path) => {
        const stored = await read(path);
        return { ...stored, file: { ...stored.file, editable: false } };
      },
    });
    await expect.element(page.getByText('Read-only', { exact: true })).toBeVisible();
    expect(button('Edit').elements()).toHaveLength(0);
  });

  test('Cancel and closing the tab with unsaved changes ask first', async () => {
    await open();
    await button('Edit').click();
    await nodeOf('validate').click();
    await button('Delete').click();
    await button('Cancel').click();
    await opened(button('Keep editing'));
    await button('Keep editing').click();
    await expect.element(nodeOf('validate')).not.toBeInTheDocument();
    await button('Cancel').click();
    await opened(button('Discard changes'));
    await button('Discard changes').click();
    await expect.element(nodeOf('validate')).toBeVisible();
    await button('Edit').click();
    await nodeOf('validate').click();
    await button('Delete').click();
    await button('Close invoice').click();
    await expect.element(page.getByRole('dialog', { name: 'Save changes to invoice?' })).toBeVisible();
    await opened(button('Close without saving'));
    await button('Close without saving').click();
    await expect.element(page.getByRole('heading', { name: 'Invoice', level: 1 })).not.toBeInTheDocument();
  });

  test('a change the editor cannot make says why and changes nothing', async () => {
    render(fakeFlows());
    await button('order').click();
    await button('Edit').click();
    await nodeOf('Send to an endpoint').click();
    await button('Delete').click();
    await expect.element(text('The change was not made')).toBeVisible();
    await expect.element(nodeOf('Send to an endpoint')).toBeVisible();
    await expect.element(button('Save')).toBeDisabled();
  });

  test('a flow written in a form the editor does not keep is shown read-only, with the reason', async () => {
    await open(fakeFlows({ 'demo/flows/invoice.yaml': invoice.replace(/steps:\n[\s\S]*$/, 'steps: [{ type: to, id: a00020, endpoint: partner-domestic }]\n') }));
    await expect.element(page.getByText('Read-only', { exact: true })).toBeVisible();
    await expect.element(text('The editor shows this flow read-only: the steps of the flow are written on one line ([ … ]).')).toBeVisible();
    expect(button('Edit').elements()).toHaveLength(0);
  });

  test('a flow of schemaVersion 2 is edited: its schedule, a call of a flow by its address with no endpoint file, and a step that sends by adapter and connection', async () => {
    const systems = vi.fn(async () => [
      { key: 'acme/erp', name: 'erp', party: { key: 'acme', name: 'acme' }, connections: [{ key: 'acme/erp/rest', name: 'rest', adapter: 'http' }] },
      { key: 'billing', name: 'billing', party: null, connections: [{ key: 'billing/sftp', name: 'sftp', adapter: 'sftp' }] },
    ]);
    const ingress = vi.fn(async () => ({ environment: 'dev', httpOrigin: null, prefixes: {}, modes: { sftp: 'rounds' as const }, adapters: { in: ['http', 'sftp'], out: ['direct', 'http'] }, names: NAMES }));
    const flows = fakeFlows({ 'demo/flows/sftp-invoice.yaml': sftpInvoice }, { systems, ingress });
    const endpoints = fakeEndpoints();
    render(flows, endpoints);
    await button('sftp-invoice').click();
    await expect.element(page.getByRole('heading', { name: 'Invoice file from SFTP', level: 1 })).toBeVisible();
    expect(page.getByText('Read-only', { exact: true }).elements()).toHaveLength(0);
    await button('Edit').click();
    // the sender's line: its adapter as its heading, its kind in words under it, and its schedule
    await canvas().getByRole('button', { name: 'Inspect billing › sftp' }).click();
    const properties = page.getByRole('region', { name: 'Flow properties' });
    await expect.element(properties.getByRole('heading', { name: 'SFTP', level: 2 })).toBeVisible();
    await expect.element(properties.getByText('Sender adapter', { exact: true }).first()).toBeVisible();
    expect(properties.getByText('from', { exact: true }).elements()).toHaveLength(0);
    const every = properties.getByRole('textbox', { name: 'Rounds every', exact: true });
    await expect.element(every).toHaveValue('10s');
    await every.fill('30s');
    // a call of a flow: a send to the address it serves, no endpoint file
    await button('Add a step: After the step partner').click();
    await opened(page.getByRole('menuitem', { name: /^Payment run/ }));
    await page.getByRole('menuitem', { name: /^Payment run/ }).click();
    await expect.element(page.getByRole('heading', { name: 'Send with Direct call', level: 2 })).toBeVisible();
    expect(endpoints.create).not.toHaveBeenCalled();
    // a step that sends, by an adapter the node serves and a connection of it, chosen by name
    await button('Add a step: After the step Send with Direct call').click();
    await opened(page.getByRole('menuitem', { name: /^to/ }));
    await page.getByRole('menuitem', { name: /^to/ }).click();
    await expect.element(properties.getByText('Receiver adapter', { exact: true }).first()).toBeVisible();
    await chooseOption(page.getByRole('combobox', { name: 'Receiver adapter', exact: true }), 'HTTP');
    await chooseOption(page.getByRole('combobox', { name: 'Receiver connection', exact: true }), 'erp (acme) › rest');
    await expect.element(page.getByText(/^\d+ problems?$/)).not.toBeInTheDocument();
    await button('Save').click();
    expect(givenIds(lastSave(flows), sftpInvoice)).toBe(
      `${sftpInvoice.replace('schedule: { every: 10s }', 'schedule: { every: 30s }')}  - type: to\n    id: new\n    adapter: direct\n    settings:\n      address: /payments\n  - type: to\n    id: new\n    adapter: http\n    connection: acme/erp/rest\n`,
    );
  });

  test("a flow of schemaVersion 2 shows its sender's and receiver's connections by their system and name, never their keys", async () => {
    const named = `schemaVersion: 2
kind: flow
title: Invoice
id: invoice
version: 0.2.0
from: { adapter: sftp, connection: billing/sftp }
delivery: { mode: at-least-once }
limits: { maxBodyBytes: 1048576 }
steps:
  - { type: to, id: a00021, name: partner, adapter: http, connection: acme/erp/rest }
`;
    const systems = vi.fn(async () => [
      { key: 'acme/erp', name: 'erp', party: { key: 'acme', name: 'acme' }, connections: [{ key: 'acme/erp/rest', name: 'rest', adapter: 'http' }] },
      { key: 'billing', name: 'billing', party: null, connections: [{ key: 'billing/sftp', name: 'sftp', adapter: 'sftp' }] },
    ]);
    const ingress = vi.fn(async () => ({ names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {} }));
    await open(fakeFlows({ 'demo/flows/invoice.yaml': named }, { systems, ingress }));
    await expect.element(nodeOf('billing › sftp')).toBeVisible();
    await expect.element(nodeOf('erp (acme) › rest')).toBeVisible();
    expect(canvas().element().textContent).not.toMatch(/billing\/sftp|acme\/erp\/rest/);
    await canvas().getByRole('button', { name: 'Inspect billing › sftp' }).click();
    const properties = page.getByRole('region', { name: 'Flow properties' });
    await expect.element(properties.getByRole('heading', { name: 'SFTP', level: 2 })).toBeVisible();
    await expect.element(properties.getByRole('combobox', { name: 'Sender connection', exact: true })).toBeVisible();
    await expect.element(properties.getByTitle('billing › sftp', { exact: true })).toBeVisible();
    expect(properties.element().textContent).not.toContain('billing/sftp');
    // the step that sends names its connection the same way
    await expect.element(canvas().getByRole('button', { name: 'Inspect partner' })).toHaveAttribute('title', 'partner\nerp (acme) › rest · HTTP');
    await canvas().getByRole('button', { name: 'Receiver adapter HTTP', exact: true }).click();
    await expect.element(properties.getByTitle('erp (acme) › rest', { exact: true })).toBeVisible();
    expect(properties.element().textContent).not.toContain('acme/erp/rest');
    expect(systems).toHaveBeenCalled();
  });

  test("a step that sends picks its connection from the environment's, each with its state in words, and one the environment lacks is marked in words, never by its key", async () => {
    const named = `schemaVersion: 2
kind: flow
title: Invoice
id: invoice
version: 0.2.0
from: { adapter: http }
delivery: { mode: at-least-once }
limits: { maxBodyBytes: 1048576 }
steps:
  - { type: to, id: a00022, name: partner, adapter: http, connection: globex/erp/rest }
`;
    const systems = vi.fn(async () => [
      { key: 'acme/erp', name: 'ERP', party: { key: 'acme', name: 'ACME' }, connections: [{ key: 'acme/erp/rest', name: 'Invoices', adapter: 'http', state: 'set' }] },
      { key: 'crm', name: 'CRM', party: null, connections: [{ key: 'crm/api', name: 'API', adapter: 'http', state: 'mocked' }] },
      { key: 'shop', name: 'Shop', party: null, connections: [{ key: 'shop/orders', name: 'Orders', adapter: 'http', state: 'stopped' }] },
    ]);
    const ingress = vi.fn(async () => ({ environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['http'], out: ['http'] }, names: NAMES }));
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': named }, { systems, ingress });
    await open(flows);
    // the connection the environment lacks is marked in words on the canvas
    await expect.element(canvas().getByRole('button', { name: 'Inspect partner' })).toHaveAttribute('title', 'partner\nA connection this environment lacks · HTTP');
    expect(canvas().element().textContent).not.toContain('globex');
    await button('Edit').click();
    await canvas().getByRole('button', { name: 'Receiver adapter HTTP', exact: true }).click();
    // and in the form on its line
    const properties = page.getByRole('region', { name: 'Flow properties' });
    await expect.element(properties.getByTitle('A connection this environment lacks', { exact: true })).toBeVisible();
    expect(properties.element().textContent).not.toContain('globex');
    await page.getByRole('combobox', { name: 'Receiver connection', exact: true }).click();
    const list = page.getByRole('listbox');
    const option = (name: string) => list.getByRole('option', { name, exact: true });
    await opened(option('Shop › Orders'));
    await expect.element(option('Shop › Orders')).toHaveAccessibleDescription('Stopped in this environment');
    await expect.element(option('Shop › Orders').getByText('Stopped in this environment', { exact: true })).toBeVisible();
    await expect.element(option('ERP (ACME) › Invoices')).toHaveAccessibleDescription('Set in this environment');
    await expect.element(option('CRM › API')).toHaveAccessibleDescription('Mocked in this environment');
    expect(document.body.textContent).not.toMatch(/globex|shop\/orders|crm\/api|acme\/erp\/rest/);
    await option('Shop › Orders').click();
    await expect.element(properties.getByTitle('Shop › Orders', { exact: true })).toBeVisible();
    await button('Save').click();
    expect(lastSave(flows)).toBe(named.replace('connection: globex/erp/rest', 'connection: shop/orders'));
  });

  describe("the settings of a flow's adapters", () => {
    const ingress = async () => ({
      environment: 'dev',
      httpOrigin: null,
      prefixes: {},
      modes: { sftp: 'rounds' as const },
      adapters: { in: ['http', 'mailbox', 'sftp'], out: ['direct', 'http'] },
      // a plugin's adapter that gives no title receives too
      names: new Map([...NAMES, ['mailbox', { title: null, titleKey: null }]]),
      forms: { http: HTTP_FORMS, sftp: SFTP_FORMS, direct: DIRECT_FORMS },
    });

    const systems = async () => [{ key: 'billing', name: 'Billing', party: null, connections: [{ key: 'billing/sftp', name: 'Outbox', adapter: 'sftp', state: 'set' }] }];

    afterEach(() => {
      chooseLanguage('en');
      localStorage.removeItem('rail8.language');
    });

    test("are fields of the adapter's flow form, and keys no field describes stay apart with their problem", async () => {
      const text = sftpInvoice.replace('afterSuccess: delete }', 'afterSuccess: delete, sort: name }').replace('settings: { path: /invoices }', 'settings: { path: /invoices, verb: POST }');
      const flows = fakeFlows({ 'demo/flows/sftp-invoice.yaml': text }, { ingress, systems });
      render(flows);
      await button('sftp-invoice').click();
      await expect.element(page.getByRole('heading', { name: 'Invoice file from SFTP', level: 1 })).toBeVisible();
      await button('Edit').click();
      await canvas().getByRole('button', { name: 'Inspect Billing › Outbox' }).click();
      const properties = page.getByRole('region', { name: 'Flow properties' });
      // the sender's settings, on the line from the sender: the keys no field describes in General, the fields on their tab
      await expect.element(properties.getByRole('heading', { name: 'SFTP', level: 2 })).toBeVisible();
      expect(properties.getByRole('textbox', { name: 'Sender settings', exact: true }).elements()).toHaveLength(0);
      await expect.element(properties.getByText("Flow, Sender settings: a sender with the adapter 'SFTP' takes no such setting").first()).toBeVisible();
      await expect.element(properties.getByRole('textbox', { name: 'Settings', exact: true })).toHaveValue('{\n  "sort": "name"\n}');
      await properties.getByRole('textbox', { name: 'Settings', exact: true }).fill('{}');
      await properties.getByRole('tab', { name: 'Polling' }).click();
      await expect.element(properties.getByRole('textbox', { name: 'Directory', exact: true })).toHaveValue('/inbox');
      expect(properties.getByRole('textbox', { name: 'Move to', exact: true }).elements(), 'shown only when a file is moved').toHaveLength(0);
      await properties.getByRole('textbox', { name: 'File names', exact: true }).fill('*.xml');
      // a send's settings, on the line to its receiver, with a key the adapter does not take
      await canvas().getByRole('button', { name: 'Receiver adapter HTTP', exact: true }).click();
      await expect.element(properties.getByRole('heading', { name: 'HTTP', level: 2 })).toBeVisible();
      await expect.element(properties.getByText("Step partner, Receiver settings: a send with the adapter 'HTTP' takes no such setting")).toBeVisible();
      await expect.element(properties.getByRole('textbox', { name: 'Settings', exact: true })).toHaveValue('{\n  "verb": "POST"\n}');
      await properties.getByRole('textbox', { name: 'Settings', exact: true }).fill('{}');
      await properties.getByRole('textbox', { name: 'Path', exact: true }).fill('/bills');
      await expect.element(page.getByText(/^\d+ problems?$/)).not.toBeInTheDocument();
      await button('Save').click();
      expect(lastSave(flows)).toBe(sftpInvoice.replace('afterSuccess: delete }', 'afterSuccess: delete, glob: "*.xml" }').replace('settings: { path: /invoices }', 'settings: { path: /bills }'));
    });

    test('sit on the lines between the flow and its systems, which the keyboard reaches, and a send keeps only what is its own', async () => {
      const text = sftpInvoice.replace('settings: { path: /invoices }', 'settings: { path: /invoices, verb: POST }');
      const flows = fakeFlows({ 'demo/flows/sftp-invoice.yaml': text }, { ingress, systems });
      render(flows);
      await button('sftp-invoice').click();
      await button('Edit').click();
      const properties = page.getByRole('region', { name: 'Flow properties' });
      const tabs = () => properties.getByRole('tab').elements().map((e) => e.textContent);
      // the step that sends: its name, then what every step has
      await nodeOf('partner').click();
      await expect.element(properties.getByRole('heading', { name: 'partner', level: 2 })).toBeVisible();
      expect(tabs()).toEqual(['General', 'Processing']);
      expect(properties.getByRole('combobox', { name: 'Receiver adapter', exact: true }).elements()).toHaveLength(0);
      expect(properties.getByText(/takes no such setting/).elements()).toHaveLength(0);
      // the line to its receiver: labelled by its adapter, marked by the problem of its settings, and reached by Tab
      const line = canvas().getByRole('button', { name: 'Receiver adapter HTTP', exact: true });
      await expect.element(line).toHaveTextContent('HTTP');
      await expect.element(line.getByTitle("a send with the adapter 'HTTP' takes no such setting")).toBeInTheDocument();
      (canvas().element() as HTMLElement).focus();
      for (let i = 0; i < 20 && document.activeElement !== line.element(); i++) await userEvent.tab();
      expect(document.activeElement).toBe(line.element());
      await userEvent.keyboard('{Enter}');
      await expect.element(line).toHaveAttribute('aria-pressed', 'true');
      await expect.element(properties.getByRole('heading', { name: 'HTTP', level: 2 })).toBeVisible();
      await expect.element(properties.getByText('Receiver adapter', { exact: true }).first()).toBeVisible();
      expect(tabs()).toEqual(['General']);
      await expect.element(properties.getByRole('combobox', { name: 'Receiver adapter', exact: true })).toBeVisible();
      await expect.element(properties.getByRole('combobox', { name: 'Receiver connection', exact: true })).toBeVisible();
      await expect.element(properties.getByRole('textbox', { name: 'Path', exact: true })).toHaveValue('/invoices');
      await expect.element(properties.getByText("Step partner, Receiver settings: a send with the adapter 'HTTP' takes no such setting")).toBeVisible();
      await properties.getByRole('textbox', { name: 'Settings', exact: true }).fill('{}');
      await expect.element(line.getByTitle("a send with the adapter 'HTTP' takes no such setting")).not.toBeInTheDocument();
      // the line from the sender: its adapter in General, then the tabs of the adapter's form
      await canvas().getByRole('button', { name: 'Sender adapter SFTP', exact: true }).click();
      await expect.element(properties.getByRole('heading', { name: 'SFTP', level: 2 })).toBeVisible();
      expect(tabs()).toEqual(['General', 'Polling']);
      await expect.element(properties.getByRole('combobox', { name: 'Sender adapter', exact: true })).toBeVisible();
      await properties.getByRole('tab', { name: 'Polling' }).click();
      await expect.element(properties.getByRole('textbox', { name: 'Directory', exact: true })).toHaveValue('/inbox');
      // the flow's own settings keep the rest
      await page.getByRole('button', { name: "Show the flow's settings", exact: true }).click();
      await expect.element(properties.getByRole('heading', { name: 'Invoice file from SFTP', level: 2 })).toBeVisible();
      expect(properties.getByRole('combobox', { name: 'Sender adapter', exact: true }).elements()).toHaveLength(0);
      await button('Save').click();
      expect(lastSave(flows)).toBe(sftpInvoice);
    });

    test("show the adapter's own texts in the language of the UI", async () => {
      chooseLanguage('cs');
      const texts = vi.fn(async (scheme: string, language: string) => (scheme === 'sftp' && language === 'cs' ? { 'sftp.field.dir.label': 'Adresář' } : null));
      render(fakeFlows({ 'demo/flows/sftp-invoice.yaml': sftpInvoice }, { ingress, systems }), { ...fakeEndpoints(), texts });
      await button('sftp-invoice').click();
      await canvas().getByRole('button', { name: 'Prohlédnout Billing › Outbox' }).click();
      const properties = page.getByRole('region', { name: 'Vlastnosti toku' });
      await properties.getByRole('tab', { name: 'Polling' }).click();
      await expect.element(properties.getByRole('textbox', { name: 'Adresář', exact: true })).toHaveValue('/inbox');
      await expect.element(properties.getByRole('textbox', { name: 'File names', exact: true })).toBeVisible();
      expect(texts).toHaveBeenCalledWith('sftp', 'cs');
    });

    test('name each adapter by its title, sorted, one without a title last, and one the node does not have in words, never by its scheme', async () => {
      const text = sftpInvoice.replace('adapter: sftp\n  connection: billing/sftp\n', 'adapter: mailbox\n').replace('adapter: http\n    connection: acme/erp/rest\n', 'adapter: ftp\n');
      render(fakeFlows({ 'demo/flows/sftp-invoice.yaml': text }, { ingress, systems }));
      await button('sftp-invoice').click();
      await button('Edit').click();
      await canvas().getByRole('button', { name: 'Inspect An adapter without a name' }).click();
      const properties = page.getByRole('region', { name: 'Flow properties' });
      const adapter = properties.getByRole('combobox', { name: 'Sender adapter', exact: true });
      await expect.element(properties.getByTitle('An adapter without a name', { exact: true })).toBeVisible();
      await expectOptions(adapter, ['HTTP', 'SFTP', 'An adapter without a name']);
      await canvas().getByRole('button', { name: 'Receiver adapter An adapter this node does not have', exact: true }).click();
      await expect.element(properties.getByRole('heading', { name: 'An adapter this node does not have', level: 2 })).toBeVisible();
      await expect.element(properties.getByText('the node does not have this adapter', { exact: true })).toBeVisible();
      await expect.element(properties.getByText(/no connection of the adapter An adapter this node does not have/)).toBeVisible();
      expect(document.body.textContent).not.toMatch(/mailbox|\bftp\b/);
      chooseLanguage('cs');
      const vlastnosti = page.getByRole('region', { name: 'Vlastnosti toku' });
      await expect.element(vlastnosti.getByText('uzel tento adaptér nemá', { exact: true })).toBeVisible();
      await expect.element(vlastnosti.getByText(/spojení adaptéru Adaptér, který tento uzel nemá/)).toBeVisible();
      await expect.element(canvas().getByText('Adaptér bez názvu', { exact: true })).toBeVisible();
      expect(document.body.textContent).not.toMatch(/mailbox|\bftp\b/);
    });
  });
});

const processes = `schemaVersion: 1
kind: flow
title: Invoice
id: invoice
version: 0.1.0
from: { endpoint: http-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: process
    id: a00006
    process: enrich
  - type: to
    id: a00007
    endpoint: partner-domestic
processes:
  enrich:
    steps:
      - type: filter
        id: a00008
        when: "true()"
`;

const lastSave = (flows: FlowsApi) => vi.mocked(flows.save).mock.lastCall?.[1] ?? '';

/** `saved` with each step id that `before` does not hold, an id the editor gave a new step, written as `new`. */
const givenIds = (saved: string, before: string) =>
  saved.replace(/^(\s*(?:- )?id: )([a-z][a-z0-9]{5})$/gm, (line, key: string, id: string) => (before.includes(`id: ${id}\n`) ? line : `${key}new`));

/** A flow whose router has a named branch with a step, an unnamed branch with none, an otherwise with none, and a comment. */
const branched = `${invoice.slice(0, invoice.indexOf('steps:'))}steps:
  - type: route
    id: r00001
    name: By currency
    routes:
      # the home market
      - id: w00001
        name: Domestic
        when: "/Invoice/Currency = 'CZK'"
        steps:
          - type: to
            id: a00001
            name: partner
            endpoint: partner-domestic
      - id: w00002
        when: /b
        steps: []   # nothing yet
    otherwise:
      id: w00003
      steps: []
${handOver}`;

describe('Editing the branches of a router', () => {
  const ways = () => page.getByRole('table', { name: 'Branches' });
  const row = (n: number) => ways().getByRole('row').nth(n);

  test('adds a branch whose condition is a problem until written, names and moves it, keeping the comments of the file', async () => {
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': branched });
    await open(flows);
    await button('Edit').click();
    await nodeOf('By currency').click();
    await expect.element(page.getByRole('textbox', { name: 'Name of branch 1' })).toHaveValue('Domestic');
    await expect.element(page.getByRole('textbox', { name: 'Condition of branch 1' })).toHaveValue("/Invoice/Currency = 'CZK'");
    await expect.element(row(1).getByRole('cell', { name: '1', exact: true })).toBeVisible();
    await expect.element(row(3).getByText('Otherwise', { exact: true })).toBeVisible();
    // the table holds the otherwise too, so no raw settings show it again
    await expect.element(page.getByRole('textbox', { name: 'Settings' })).not.toBeInTheDocument();
    await button('Add branch').click();
    await expect.element(page.getByRole('textbox', { name: 'Condition of branch 3' })).toHaveAttribute('aria-invalid', 'true');
    await expect.element(canvas().getByText('Branch 3', { exact: true }).first()).toBeVisible();
    await expect.element(button('Add a step: First step of branch 3, which has no condition yet')).toBeInTheDocument();
    await page.getByRole('textbox', { name: 'Condition of branch 3' }).fill('/c');
    await page.getByRole('textbox', { name: 'Name of branch 3' }).fill('Third');
    await expect.element(canvas().getByText('Third', { exact: true }).first()).toBeVisible();
    await row(3).getByRole('button', { name: 'More actions' }).click();
    await opened(page.getByRole('menuitem', { name: 'Move up' }));
    await page.getByRole('menuitem', { name: 'Move up' }).click();
    await expect.element(page.getByRole('textbox', { name: 'Name of branch 2' })).toHaveValue('Third');
    await button('Save').click();
    expect(givenIds(lastSave(flows), branched)).toBe(
      branched.replace('      - id: w00002\n', '      - id: new\n        when: /c\n        steps: []\n        name: Third\n      - id: w00002\n'),
    );
  });

  test('removes a branch with its steps after asking, an empty one at once, and never the last branch with a condition', async () => {
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': branched });
    await open(flows);
    await button('Edit').click();
    await nodeOf('By currency').click();
    await row(1).getByRole('button', { name: 'Remove', exact: true }).click();
    const question = page.getByRole('tooltip').filter({ hasText: 'Remove branch 1, Domestic, and the step in it?' });
    await opened(question.getByRole('button', { name: 'Remove' }));
    await question.getByRole('button', { name: 'Remove' }).click();
    await expect.element(nodeOf('partner')).not.toBeInTheDocument();
    // the otherwise holds no step: it goes at once
    await row(2).getByRole('button', { name: 'Remove', exact: true }).click();
    await expect.element(row(2)).not.toBeInTheDocument();
    await expect.element(button('Add otherwise')).toBeVisible();
    await expect.element(row(1).getByRole('button', { name: 'Remove', exact: true })).toBeDisabled();
    await button('Save').click();
    expect(lastSave(flows)).toBe(branched.replace(/ {6}# the home market\n[\s\S]*?(?= {6}- id: w00002)/, '').replace('    otherwise:\n      id: w00003\n      steps: []\n', ''));
    await button('Add otherwise').click();
    await expect.element(row(2).getByText('Otherwise', { exact: true })).toBeVisible();
    // back through Add otherwise and both removals, the save between them too
    for (let i = 0; i < 3; i++) await button('Undo').click();
    await expect.element(button('Undo')).toBeDisabled();
    await expect.element(nodeOf('partner')).toBeVisible();
  });

  test('duplicates a branch, and a router, with new ids for them, their branches and every step in them', async () => {
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': branched });
    await open(flows);
    await button('Edit').click();
    await nodeOf('By currency').click();
    await row(1).getByRole('button', { name: 'More actions' }).click();
    await opened(page.getByRole('menuitem', { name: 'Duplicate' }));
    await page.getByRole('menuitem', { name: 'Duplicate' }).click();
    await expect.element(canvas().getByText('partner', { exact: true }).nth(1)).toBeVisible();
    await button('Save').click();
    // the copy takes the comment above the branch with it
    const domestic = branched.slice(branched.indexOf('      # the home market\n'), branched.indexOf('      - id: w00002\n'));
    expect(givenIds(lastSave(flows), branched)).toBe(branched.replace(domestic, `${domestic}${domestic.replace(/id: [a-z0-9]{6}/g, 'id: new')}`));
    expect(new Set(lastSave(flows).match(/id: [a-z0-9]{6}$/gm)).size).toBe(lastSave(flows).match(/id: [a-z0-9]{6}$/gm)!.length);
    await button('Duplicate').click();
    await expect.element(nodeOf('By currency').nth(1)).toBeVisible();
    await button('Save').click();
    const ids = lastSave(flows).match(/id: [a-z0-9]{6}$/gm)!;
    // the router, its three branches and their two steps, twice; and the step after them
    expect(ids).toHaveLength(15);
    expect(new Set(ids).size).toBe(15);
  });

  test('adds a router from the palette with a branch to write and an otherwise, and a step into its empty branch', async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await button('Add a step: After the step validate').click();
    await opened(page.getByRole('menuitem', { name: /^route/ }));
    await page.getByRole('menuitem', { name: /^route/ }).click();
    await expect.element(page.getByRole('table', { name: 'Branches' })).toBeVisible();
    await expect.element(page.getByRole('textbox', { name: 'Condition of branch 1' })).toHaveAttribute('aria-invalid', 'true');
    await button('Add a step: First step of branch 1, which has no condition yet').click();
    await opened(page.getByRole('menuitem', { name: /^filter/ }));
    await page.getByRole('menuitem', { name: /^filter/ }).click();
    await expect.element(page.getByRole('heading', { name: 'Filter', level: 2 })).toBeVisible();
    await button('Add a step: First step of the branch Otherwise').click();
    await opened(page.getByRole('menuitem', { name: /^filter/ }));
    await page.getByRole('menuitem', { name: /^filter/ }).click();
    await button('Save').click();
    expect(givenIds(lastSave(flows), invoice)).toBe(
      invoice.replace(
        '  - type: route\n    id: a00002\n',
        '  - type: route\n    id: new\n    routes:\n      - id: new\n        when: ""\n        steps:\n          - type: filter\n            id: new\n    otherwise:\n      id: new\n      steps:\n        - type: filter\n          id: new\n  - type: route\n    id: a00002\n',
      ),
    );
  });

  test('moves a step into a branch, named by the branch and its router, and out of it again', async () => {
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': branched });
    await open(flows);
    await button('Edit').click();
    await nodeOf('hand-over').click();
    await chooseOption(page.getByRole('combobox', { name: 'Move to the end of' }), 'branch /b of By currency');
    await button('Save').click();
    expect(lastSave(flows)).toBe(branched.replace(handOver, '').replace('        steps: []   # nothing yet\n', `        steps:   # nothing yet\n${handOver.replace(/^/gm, '        ').replace(/ +$/, '')}`));
    await chooseOption(page.getByRole('combobox', { name: 'Move to the end of' }), 'the flow’s steps');
    // a router never moves into its own branches: the flow's steps hold it, and it holds every other list
    await nodeOf('By currency').click();
    await expect.element(page.getByRole('heading', { name: 'By currency', level: 2 })).toBeVisible();
    await expect.element(page.getByRole('combobox', { name: 'Move to the end of' })).not.toBeInTheDocument();
  });
});

describe('Turning a route into branches', () => {
  test('turns a route and the send by its prop after it into branches, each sending to its receiver, in one edit that Undo takes back', async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('Router').click();
    await button('Turn into branches').click();
    await expect.element(page.getByRole('table', { name: 'Branches' })).toBeVisible();
    await expect.element(nodeOf('partner')).not.toBeInTheDocument();
    // each branch and its send carry the value its rule set
    for (const name of ['domestic', 'foreign']) {
      await expect.element(canvas().getByTitle(name, { exact: true })).toBeVisible();
      await expect.element(button(`Inspect ${name}`)).toBeVisible();
    }
    await button('Save').click();
    expect(givenIds(lastSave(flows), invoice)).toBe(
      invoice
        .replace('    prop: PARTNER\n', '')
        .replace(
          "        set: domestic\n    otherwise: foreign\n",
          "        name: domestic\n        id: new\n        steps:\n          - type: to\n            id: new\n            name: domestic\n            endpoint: partner-domestic\n" +
            '    otherwise:\n      name: foreign\n      id: new\n      steps:\n        - type: to\n          id: new\n          name: foreign\n          endpoint: partner-foreign\n',
        )
        .replace('  - type: to\n    id: a00003\n    name: partner\n    byProp: PARTNER\n    endpoints:\n      domestic: partner-domestic\n      foreign: partner-foreign\n', ''),
    );
    // one Undo goes back to the route and its send
    await button('Undo').click();
    await expect.element(button('Undo')).toBeDisabled();
    await expect.element(nodeOf('partner')).toBeVisible();
    await expect.element(page.getByRole('table', { name: 'Branches' })).not.toBeInTheDocument();
    await expect.element(button('Turn into branches')).toBeEnabled();
  });

  test('says why a route turns into no branches when a step stands between it and its send', async () => {
    const between = invoice.replace('  - type: to\n    id: a00003\n', '  - type: filter\n    id: a00009\n    when: "true()"\n  - type: to\n    id: a00003\n');
    await open(fakeFlows({ 'demo/flows/invoice.yaml': between }));
    await button('Edit').click();
    await nodeOf('Router').click();
    await expect.element(button('Turn into branches')).toBeDisabled();
    await button('Turn into branches').hover();
    await expect.element(page.getByRole('tooltip').filter({ hasText: "This needs the step right after this router to be the send whose receiver the router's rules choose, and here it is not" })).toBeVisible();
    // no other step offers it
    await nodeOf('validate').click();
    await expect.element(button('Turn into branches')).not.toBeInTheDocument();
  });
});

describe('Removing what the picture shows', () => {
  test('removes a send whose receiver is chosen in the picture, as its line', async () => {
    const named = `schemaVersion: 2
kind: flow
title: Invoice
id: invoice
version: 0.2.0
from: { adapter: sftp, connection: billing/sftp }
delivery: { mode: at-least-once }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: xsd
    id: a00020
    name: validate
    schema: flows/invoice.xsd
  - type: to
    id: a00021
    name: partner
    adapter: http
    connection: acme/erp/rest
`;
    const systems = vi.fn(async () => [
      { key: 'acme/erp', name: 'erp', party: { key: 'acme', name: 'acme' }, connections: [{ key: 'acme/erp/rest', name: 'rest', adapter: 'http' }] },
      { key: 'billing', name: 'billing', party: null, connections: [{ key: 'billing/sftp', name: 'sftp', adapter: 'sftp' }] },
    ]);
    const ingress = vi.fn(async () => ({ names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {} }));
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': named }, { systems, ingress });
    await open(flows);
    await button('Edit').click();
    await canvas().getByRole('button', { name: 'Inspect erp (acme) › rest' }).click();
    await expect.element(page.getByRole('region', { name: 'Flow properties' }).getByText('Receiver adapter', { exact: true }).first()).toBeVisible();
    await button('Delete selected').click();
    await expect.element(nodeOf('erp (acme) › rest')).not.toBeInTheDocument();
    await button('Save').click();
    expect(lastSave(flows)).toBe(named.slice(0, named.indexOf('  - type: to\n')));
    // the sender's line is never removed
    await canvas().getByRole('button', { name: 'Inspect billing › sftp' }).click();
    await expect.element(button('Delete selected')).toBeDisabled();
  });
});

describe('Editing the rest of a flow', () => {
  test("adds, changes, moves and removes the rows of a list field, and renames a map field's key in place", async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await nodeOf('Router').click();
    const rows = page.getByRole('table', { name: 'Rules' }).getByRole('row');
    // the only row is neither moved nor removed: its Remove is disabled
    await expect.element(rows.nth(1).getByRole('button', { name: 'Remove', exact: true })).toBeDisabled();
    await button('Add a row').click();
    await page.getByRole('textbox', { name: 'Condition of row 2' }).fill('true()');
    await page.getByRole('textbox', { name: 'Value of row 2' }).fill('euro');
    await rows.nth(2).getByRole('button', { name: 'Move up', exact: true }).click();
    await button('Save').click();
    expect(lastSave(flows)).toContain(`    routes:\n      - when: true()\n        set: euro\n      - when: "/Invoice/Currency = 'CZK'"\n        set: domestic\n`);
    await rows.nth(1).getByRole('button', { name: 'Remove', exact: true }).click();
    await nodeOf('partner').click();
    const key = page.getByRole('textbox', { name: 'Value foreign' });
    await key.fill('domestic');
    await expect.element(text('is taken')).toBeVisible();
    await expect.element(button('Save')).toBeDisabled();
    await key.fill('abroad');
    await userEvent.keyboard('{Enter}');
    await button('Save').click();
    expect(lastSave(flows)).toBe(invoice.replace('      foreign: partner-foreign\n', '      abroad: partner-foreign\n'));
  });

  test("changes the flow's own settings in their form", async () => {
    const flows = fakeFlows();
    await open(flows);
    await button('Edit').click();
    await button('Properties').click();
    await page.getByRole('textbox', { name: 'Description', exact: true }).fill('Send an invoice on.');
    await page.getByRole('radiogroup', { name: 'Delivery mode', exact: true }).getByText('at-least-once', { exact: true }).click();
    await button('Save').click();
    expect(lastSave(flows)).toBe(invoice.replace('Validate an invoice and send it on.', 'Send an invoice on.').replace('{ mode: sync }', '{ mode: at-least-once }'));
  });

  test('adds a process with its first step, renames it and every call of it, moves a step into it, and deletes it once no step calls it', async () => {
    const flows = fakeFlows({ 'demo/flows/invoice.yaml': processes });
    await open(flows);
    await button('Edit').click();
    await button('Properties').click();
    await button('Add a process').click();
    await opened(page.getByRole('dialog'));
    // a refused name says why in the dialog
    await page.getByRole('textbox', { name: 'Name' }).fill('enrich');
    await page.getByRole('dialog').getByRole('button', { name: 'Add', exact: true }).click();
    await expect.element(text('the flow has a process enrich already')).toBeVisible();
    await page.getByRole('textbox', { name: 'Name' }).fill('audit');
    await page.getByRole('combobox', { name: 'First step' }).click();
    await opened(page.getByRole('option', { name: 'validate', exact: true }));
    await page.getByRole('option', { name: 'validate', exact: true }).click();
    await page.getByRole('dialog').getByRole('button', { name: 'Add', exact: true }).click();
    await expect.element(canvas().getByText('process audit')).toBeVisible();
    await expect.poll(() => ['process enrich', 'process audit'].every((name) => insideCanvas(nodeOf(name).element()))).toBe(true);
    await canvas().getByText('process enrich').click();
    await expect.element(text('the message history keeps enrich')).toBeVisible();
    await expect.element(button('Delete process')).toBeDisabled();
    await expect.element(text('A step calls it: enrich.')).toBeVisible();
    await page.getByRole('textbox', { name: 'Name' }).fill('lookup');
    await button('Rename').click();
    await expect.element(canvas().getByText('process lookup')).toBeVisible();
    await nodeOf('Send to an endpoint').click();
    await page.getByRole('combobox', { name: 'Move to the end of' }).click();
    await opened(page.getByRole('option', { name: 'process audit', exact: true }));
    await page.getByRole('option', { name: 'process audit', exact: true }).click();
    await button('Save').click();
    expect(givenIds(lastSave(flows), processes)).toBe(`${processes.replace('  - type: process\n    id: a00006\n    process: enrich\n  - type: to\n    id: a00007\n    endpoint: partner-domestic\n', '  - type: process\n    id: a00006\n    process: lookup\n').replace('  enrich:\n', '  lookup:\n')}  audit:
    steps:
      - type: validate
        id: new
      - type: to
        id: a00007
        endpoint: partner-domestic
`);
    await canvas().getByText('process audit').click();
    await button('Delete process').click();
    await expect.element(canvas().getByText('process audit')).not.toBeInTheDocument();
  });

  test('calls another flow through the direct endpoint of its address, created first when the package has none', async () => {
    // the server lists the endpoint once it is created
    let created = false;
    const callPayment = { id: 'call-payment', path: 'demo/endpoints/call-payment.yaml', scheme: 'direct', direction: 'out' as const, address: '/payments' };
    const endpoints = {
      ...fakeEndpoints(),
      create: vi.fn(async (path: string) => {
        created = true;
        return { file: { ...httpIn, path }, etag: '"1"' };
      }),
    };
    const served = fakeFlows();
    const flows = {
      ...served,
      read: vi.fn(async (path: string) => {
        const stored = await served.read(path);
        return created ? { ...stored, file: { ...stored.file, context: { ...context, endpoints: [...context.endpoints, callPayment] } } } : stored;
      }),
    };
    await open(flows, endpoints);
    await button('Edit').click();
    await button('Add a step: After the step hand-over').click();
    await opened(page.getByRole('menuitem', { name: /^Order intake/ }));
    // the list of flows to call is headed under the dialog's title, no larger
    await expect.element(page.getByRole('dialog').getByRole('heading', { name: 'Call a flow', level: 5 })).toBeVisible();
    // the dialog says where the step goes by the step before it, and names the flows by their titles, with the address
    // each serves, never by a path or an id
    await expect.element(page.getByRole('dialog').getByText('After the step hand-over', { exact: true })).toBeVisible();
    expect(page.getByRole('dialog').element().textContent).not.toContain('steps[');
    expect(page.getByRole('menu', { name: 'Flows to call' }).getByRole('menuitem').elements().map((e) => e.textContent)).toEqual(['Order intake Serves /orders', 'Payment run Serves /payments']);
    await page.getByRole('menuitem', { name: /^Order intake/ }).click();
    await expect.element(page.getByRole('heading', { name: 'Send to an endpoint', level: 2 })).toBeVisible();
    expect(endpoints.create).not.toHaveBeenCalled();
    const append = button('Add a step: After the step Send to an endpoint');
    await expect.poll(() => insideCanvas(append.element())).toBe(true);
    await append.click();
    await opened(page.getByRole('menuitem', { name: /^Payment run/ }));
    await page.getByRole('menuitem', { name: /^Payment run/ }).click();
    await expect.element(nodeOf('Send to an endpoint').nth(1)).toBeVisible();
    expect(endpoints.create).toHaveBeenCalledWith(
      'demo/endpoints/call-payment.yaml',
      'schemaVersion: 1\nkind: endpoint\nid: call-payment\nscheme: direct\ndirection: out\nconfig:\n  address: /payments\n',
    );
    // the picture knows the new endpoint: the step names one, and a second call goes through it
    await expect.element(page.getByText(/^\d+ problems?$/)).not.toBeInTheDocument();
    await page.getByRole('button', { name: 'Add a step: After the step Send to an endpoint', exact: true }).last().click();
    await opened(page.getByRole('menuitem', { name: /^Payment run/ }));
    await page.getByRole('menuitem', { name: /^Payment run/ }).click();
    await expect.element(nodeOf('Send to an endpoint').nth(2)).toBeVisible();
    expect(endpoints.create).toHaveBeenCalledTimes(1);
    await button('Save').click();
    expect(givenIds(lastSave(flows), invoice)).toBe(
      `${invoice}  - type: to\n    id: new\n    endpoint: order-call\n  - type: to\n    id: new\n    endpoint: call-payment\n  - type: to\n    id: new\n    endpoint: call-payment\n`,
    );
  });

  test('a call whose endpoint cannot be created is not added, and says why', async () => {
    let refuse!: (reason: Error) => void;
    const endpoints = { ...fakeEndpoints(), create: vi.fn(() => new Promise<never>((_, failed) => { refuse = failed; })) };
    await open(fakeFlows(), endpoints);
    await button('Edit').click();
    await button('Add a step: After the step hand-over').click();
    await opened(page.getByRole('menuitem', { name: /^Payment run/ }));
    await page.getByRole('menuitem', { name: /^Payment run/ }).click();
    // while it is created, the endpoint is named by its name, never by its file
    await expect.element(page.getByRole('dialog').getByText('Creating the endpoint call-payment', { exact: true })).toBeVisible();
    await expect.element(page.getByRole('dialog').getByLabelText('Creating the endpoint call-payment', { exact: true })).toBeInTheDocument();
    expect(page.getByRole('dialog').element().innerHTML).not.toContain('demo/endpoints');
    refuse(new Error('the file exists already; nothing was written'));
    await expect.element(text('The endpoint call-payment was not created: the file exists already')).toBeVisible();
    expect(page.getByRole('dialog').element().innerHTML).not.toContain('demo/endpoints');
    await page.getByRole('dialog').getByRole('button', { name: 'Close' }).click();
    await expect.element(button('Save')).toBeDisabled();
  });

  test('New flow asks for a title and no id, makes the id free of its package\'s and the file from it, writes a file that does not exist yet and opens it; one over an existing file says it exists', async () => {
    const flows = fakeFlows();
    render(flows);
    await button('New flow').click();
    const file = page.getByRole('textbox', { name: 'File' });
    expect(page.getByRole('textbox', { name: 'Id' }).elements()).toHaveLength(0);
    await page.getByRole('textbox', { name: 'Title' }).fill('Order');
    await chooseOption(page.getByRole('combobox', { name: 'Arrives at' }), 'http-in');
    await chooseOption(page.getByRole('combobox', { name: 'Sends to' }), 'partner-domestic');
    await expect.element(file).toHaveValue('flows/order-2.yaml');
    await expect.element(page.getByRole('dialog', { name: 'New flow' }).getByText('demo/', { exact: true })).toBeVisible();
    await file.fill('flows/order.yaml');
    await opened(button('Create'));
    await button('Create').click();
    await expect.element(text('demo/flows/order.yaml exists already; nothing was written.')).toBeVisible();
    await file.fill('flows/payment.yaml');
    await page.getByRole('textbox', { name: 'Title' }).fill('Payment');
    await button('Create').click();
    expect(flows.save).toHaveBeenLastCalledWith('demo/flows/payment.yaml', expect.any(String), null);
    expect(givenIds(lastSave(flows), '')).toBe(
      `schemaVersion: 1
kind: flow
title: Payment
id: payment
version: 0.1.0
from:
  endpoint: http-in
delivery:
  mode: sync
limits:
  maxBodyBytes: 1048576
steps:
  - type: to
    id: new
    endpoint: partner-domestic
    retryOn:
      - "on": connection
      - "on": timeout
      - "on": status
        codes: 429,500-599
`,
    );
    await expect.element(page.getByRole('heading', { name: 'Payment', level: 1 })).toBeVisible();
  });

  test("New flow offers its package's inbound endpoints where the flow arrives and its outbound ones where it sends, by name and searchable, and takes no typed id", async () => {
    render(fakeFlows());
    await button('New flow').click();
    const from = page.getByRole('combobox', { name: 'Arrives at' });
    const to = page.getByRole('combobox', { name: 'Sends to' });
    await expect.element(from).toBeVisible();
    expect(page.getByRole('textbox', { name: 'Arrives at' }).elements()).toHaveLength(0);
    expect(page.getByRole('textbox', { name: 'Sends to' }).elements()).toHaveLength(0);
    await expect.element(page.getByText('The inbound endpoint of the package where the flow’s messages arrive.')).toBeVisible();
    await expectOptions(from, ['http-in', 'orders-in']);
    await expectOptions(to, ['order-call', 'partner-domestic']);
    await to.fill('domes');
    await expect.element(page.getByRole('listbox').getByRole('option')).toHaveLength(1);
    await expect.element(page.getByRole('listbox').getByRole('option')).toHaveTextContent('partner-domestic');
  });

  test('New flow says which endpoint to create first when its package has no inbound or no outbound one, and creates nothing', async () => {
    render(fakeFlows(), fakeEndpoints(ENDPOINT_ITEMS.filter((item) => !('direction' in item) || item.direction === 'in')));
    await button('New flow').click();
    await page.getByRole('textbox', { name: 'Title' }).fill('Refund');
    await expect.element(page.getByText('The package has no outbound endpoint yet. Create one first, then the flow.')).toBeVisible();
    await expect.element(page.getByRole('combobox', { name: 'Sends to' })).toBeDisabled();
    await chooseOption(page.getByRole('combobox', { name: 'Arrives at' }), 'orders-in');
    await expect.element(button('Create')).toBeDisabled();
  });

  test('New flow says so when its package has no endpoint at all', async () => {
    render(fakeFlows(), fakeEndpoints([]));
    await button('New flow').click();
    await expect.element(page.getByText('The package has no inbound endpoint yet. Create one first, then the flow.')).toBeVisible();
    await expect.element(page.getByText('The package has no outbound endpoint yet. Create one first, then the flow.')).toBeVisible();
  });

  test('New flow starts in flows/ when it is given no folder', async () => {
    render(fakeFlows());
    await button('New flow').click();
    await page.getByRole('textbox', { name: 'Title' }).fill('Refund für Österreich');
    await expect.element(page.getByRole('textbox', { name: 'File' })).toHaveValue('flows/refund-fur-osterreich.yaml');
    await page.getByRole('textbox', { name: 'Title' }).fill('x'.repeat(101));
    await expect.element(page.getByRole('textbox', { name: 'Title' })).toHaveAttribute('aria-invalid', 'true');
    await expect.element(button('Create')).toBeDisabled();
  });

  test('New flow starts at the root of its folder when it is given the root', async () => {
    render(fakeFlows(), undefined, '');
    await button('New flow').click();
    await page.getByRole('textbox', { name: 'Title' }).fill('Refund');
    await expect.element(page.getByRole('textbox', { name: 'File' })).toHaveValue('refund.yaml');
  });

  test('New flow starts in the folder it is given, keeps a typed path, and refuses one that leaves its folder', async () => {
    const flows = fakeFlows();
    render(flows, undefined, 'orders/inbound');
    await button('New flow').click();
    const file = page.getByRole('textbox', { name: 'File' });
    await page.getByRole('textbox', { name: 'Title' }).fill('Refund');
    await expect.element(file).toHaveValue('orders/inbound/refund.yaml');
    await file.fill('../billing/refund.yaml');
    await expect.element(file).toHaveAttribute('aria-invalid', 'true');
    await file.fill('/refund.yaml');
    await expect.element(file).toHaveAttribute('aria-invalid', 'true');
    await expect.element(button('Create')).toBeDisabled();
    await file.fill('refunds/refund.yaml');
    await page.getByRole('textbox', { name: 'Title' }).fill('Refund two');
    await expect.element(file).toHaveValue('refunds/refund.yaml');
    await chooseOption(page.getByRole('combobox', { name: 'Arrives at' }), 'http-in');
    await chooseOption(page.getByRole('combobox', { name: 'Sends to' }), 'partner-domestic');
    await opened(button('Create'));
    await button('Create').click();
    expect(vi.mocked(flows.save).mock.lastCall?.[0]).toBe('demo/refunds/refund.yaml');
  });

  test("shows where messages arrive: a preview of the URL senders call, from the node's origin and prefix", async () => {
    await open(fakeFlows(undefined, { ingress: vi.fn(async () => ({ names: NAMES, environment: 'dev', httpOrigin: 'http://localhost:8080', prefixes: { http: '/http' }, modes: {} })) }));
    await expect.element(canvas().getByText('HTTP · preview · http://localhost:8080/http/in', { exact: true })).toBeVisible();
  });

  test('opens a simulation preview for the steps between marked connections and keeps the range in its flow tab', async () => {
    await open();
    const simulate = button('Open simulation');
    const mark = async (target: string, action: string) => {
      const name = `Actions before ${target}`;
      await button(name).click();
      await opened(page.getByRole('menu', { name }).getByRole('menuitem', { name: action }));
      await page.getByRole('menu', { name }).getByRole('menuitem', { name: action }).click();
    };
    await expect.element(simulate).toBeDisabled();
    await mark('Router', 'Set simulation start here');
    await mark('validate', 'Set simulation end here');
    await expect.element(simulate).toBeDisabled();
    await mark('validate', 'Set simulation start here');
    await expect.element(simulate).toBeDisabled();
    await mark('Router', 'Set simulation end here');
    await simulate.click();
    const preview = page.getByRole('dialog', { name: 'Simulation preview' });
    await expect.element(preview).toBeVisible();
    await expect.element(preview.getByText('validate', { exact: true })).toBeVisible();
    const body = preview.getByRole('textbox', { name: 'Message body' });
    await body.fill('Sample invoice');
    await userEvent.keyboard('{Escape}');
    await page.getByRole('tab', { name: 'Files', exact: true }).click();
    await button('order').click();
    await expect.element(simulate).toBeDisabled();
    await mark('Send to an endpoint', 'Set simulation start here');
    await mark('partner-domestic', 'Set simulation end here');
    await simulate.click();
    await expect.element(body).toHaveValue('');
    await userEvent.keyboard('{Escape}');
    await page.getByRole('tab', { name: 'invoice', exact: true }).click();
    await expect.element(simulate).toBeEnabled();
    await simulate.click();
    await expect.element(body).toHaveValue('Sample invoice');
    await userEvent.keyboard('{Escape}');
    await mark('Router', 'Clear simulation end');
    await expect.element(simulate).toBeDisabled();
  });
});

describe('the flow editor in another language', () => {
  afterEach(() => {
    chooseLanguage('en');
    localStorage.removeItem('rail8.language');
  });

  test('shows the flow editor and its counts in the language chosen in the header', async () => {
    render(fakeFlows());
    await expect.element(button('invoice')).toBeVisible();
    await page.getByRole('button', { name: 'Language: English' }).click();
    await opened(page.getByRole('menuitem', { name: 'Čeština' }));
    await page.getByRole('menuitem', { name: 'Čeština' }).click();
    expect(currentLanguage()).toBe('cs');

    await button('invoice').click();
    await expect.element(page.getByRole('heading', { name: 'Invoice', level: 1 })).toBeVisible();
    await expect.element(page.getByRole('region', { name: 'Tok Invoice' }).getByText('4 kroky', { exact: true })).toBeVisible();
    await expect.element(page.getByRole('toolbar', { name: 'Úpravy toku' }).getByRole('combobox', { name: 'Najít krok' })).toBeVisible();
    await button('Upravit').click();
    await button('Zkontrolovat').click();
    await expect.element(text('Kontrola prošla')).toBeVisible();
    await nodeOf('validate').click();
    await page.getByLabelText('Schéma', { exact: true }).fill('');
    await expect.element(text('1 problém')).toBeVisible();
    await expect.element(button('Přidat krok')).toBeVisible();
  });
});
