import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test, vi } from 'vitest';
import { page, userEvent } from 'vitest/browser';
import { textsIn } from '../../language';
import { opened } from '../../motion-test';
import { chooseOption, expectOptions } from '../../select-test';
import { Rail8Theme } from '../../theme';
import { DIRECT_FORMS, HTTP_FORMS, HTTP_RETRY_ON, NAMES, SFTP_FORMS } from '../fake/forms';
import type { Op } from './edit';
import { FlowPanel, type PanelEdit } from './FlowPanel';
import type { FlowContext, ServedSystem } from './types';
import { problemPlace, view } from './view';

const en = textsIn('en');

const named = `schemaVersion: 2
kind: flow
title: Invoice
id: invoice
version: 0.2.0
from: { adapter: sftp, connection: billing/sftp }
delivery: { mode: at-least-once }
limits: { maxBodyBytes: 1048576 }
steps:
  - { type: to, id: a00001, name: partner, adapter: http, connection: acme/erp/rest }
`;

const systems: ServedSystem[] = [
  { key: 'acme/erp', name: 'erp', party: { key: 'acme', name: 'acme' }, connections: [{ key: 'acme/erp/rest', name: 'rest', adapter: 'http' }] },
  {
    key: 'billing',
    name: 'billing',
    party: null,
    connections: [
      { key: 'billing/sftp', name: 'sftp', adapter: 'sftp' },
      { key: 'billing/archive', name: 'archive', adapter: 'sftp' },
    ],
  },
];

let root: Root | undefined;
let host: HTMLElement | undefined;

afterEach(() => {
  root?.unmount();
  host?.remove();
  root = undefined;
  host = undefined;
});

/**
 * The panel of the flow `text`'s own settings, or of the line from its sender when `sender`, editable, with the context
 * `extra`; answers what each change is told.
 */
function panel(extra: Partial<FlowContext>, text = named, sender = false) {
  const picture = view(text, { endpoints: [], flows: [], steps: [], ...extra }, en);
  const from = picture.nodes.find((n) => n.kind === 'from')!;
  const change = vi.fn<PanelEdit['change']>(() => true);
  const edit: PanelEdit = {
    change,
    invalid: () => {},
    move: () => {},
    remove: () => {},
    duplicate: () => {},
    ids: new Set(),
    up: false,
    down: false,
    lists: [],
    moveTo: () => {},
    renameProcess: () => {},
    deleteProcess: () => {},
    addProcess: () => {},
    generation: 0,
  };
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(
    <Rail8Theme>
      {() => <FlowPanel
        title="Invoice"
        {...(picture.settings === undefined ? {} : { settings: picture.settings })}
        node={sender ? from : null}
        line={sender}
        problems={picture.problems}
        place={(at) => problemPlace(picture, at, en)}
        endpointForm={() => null}
        openEndpoint={() => {}}
        openFlow={() => {}}
        edit={edit}
      />}
    </Rail8Theme>,
  );
  return change;
}

const combobox = (name: string) => page.getByRole('combobox', { name, exact: true });

/** The panel of the line from the sender of the flow `text`, editable, with the context `extra`. */
const senderLine = (extra: Partial<FlowContext>, text = named) => panel(extra, text, true);

describe('a field that names an adapter or a connection, while the flow is edited', () => {
  test('is a select searched by name, showing the connection by its system and name, never its key', async () => {
    const change = senderLine({ systems, ingress: { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['http', 'sftp'], out: ['http'] } } });
    const connection = combobox('Sender connection');
    await expect.element(connection).toBeEnabled();
    expect(host!.textContent).toContain('billing › sftp');
    expect(host!.textContent).not.toContain('billing/sftp');
    await expectOptions(connection, ['billing › archive', 'billing › sftp']);
    await connection.click();
    // searched by the names it shows, not by the keys behind them
    await userEvent.keyboard('› arch');
    await expect.element(page.getByRole('listbox').getByRole('option')).toHaveLength(1);
    await expect.element(page.getByRole('listbox').getByRole('option')).toHaveTextContent('billing › archive');
    await userEvent.keyboard('{Escape}');
    await chooseOption(connection, 'billing › archive');
    const ops = change.mock.lastCall![0] as Op[];
    expect(ops).toEqual([expect.objectContaining({ path: ['from', 'connection'], value: 'billing/archive' })]);
    await expectOptions(combobox('Sender adapter'), ['HTTP', 'SFTP']);
  });

  test('names a connection of another adapter than the one set, which it does not offer, by its system and name', async () => {
    const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['http', 'sftp'], out: ['http'] } };
    senderLine({ systems, ingress }, named.replace('adapter: sftp, connection: billing/sftp', 'adapter: http, connection: billing/sftp'));
    await expect.element(combobox('Sender connection')).toBeEnabled();
    expect(host!.textContent).toContain('billing › sftp');
    expect(host!.textContent).not.toContain('billing/sftp');
  });

  test('is disabled with none to choose, and its help says what to create first', async () => {
    const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: [], out: [] } };
    senderLine({ systems: [], ingress }, named.replace('from: { adapter: sftp, connection: billing/sftp }', 'from: {}'));
    await expect.element(combobox('Sender adapter')).toBeDisabled();
    await expect.element(page.getByText('The node has no adapter that receives messages: add a module with one to the node first.')).toBeVisible();
    await expect.element(combobox('Sender connection')).toBeDisabled();
    await expect.element(page.getByText('The environment has no connection: add one to a system first.')).toBeVisible();
  });

  test('of an adapter with no connection says so', async () => {
    const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['http', 'sftp'], out: ['http'] } };
    senderLine({ systems: systems.filter((s) => s.key !== 'billing'), ingress }, named.replace('connection: billing/sftp', 'settings: {}'));
    await expect.element(combobox('Sender connection')).toBeDisabled();
    await expect.element(page.getByText('The environment has no connection of the adapter SFTP: add one to a system first.')).toBeVisible();
  });
});

describe("the flow's own settings", () => {
  test('name the place of a problem no field shows by the flow, and show a problem of the id, which is no field', async () => {
    panel({ systems }, named.replace('id: invoice', 'id: Bad_Id'));
    expect(page.getByRole('textbox', { name: 'id', exact: true }).elements()).toHaveLength(0);
    await expect.element(page.getByText(/^Flow, Id: /)).toBeVisible();
    expect(host!.textContent).not.toContain('Bad_Id');
  });
});

const MAPPING = { type: 'mapping', configSchema: { type: 'object', required: ['mapping'], additionalProperties: false, properties: { mapping: { type: 'string', minLength: 1, description: 'The mapping to run.' } } } };
const JQ = { type: 'jq', configSchema: { type: 'object', required: ['filter'], properties: { filter: { type: 'string', minLength: 1, description: 'The jq program.' } } } };

const v1 = (steps: string) => `schemaVersion: 1
kind: flow
title: Orders
id: orders
version: 1.0.0
from: { endpoint: orders-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
${steps}`;

/** The panel of the step `label` of the flow `text`, editable when `editable`; answers what each change is told. */
function stepPanel(text: string, label: string, extra: Partial<FlowContext> = {}, editable = true, line = false) {
  const picture = view(text, { endpoints: [], flows: [], steps: [MAPPING, JQ], ...extra }, en);
  const node = picture.nodes.find((n) => n.kind === 'step' && n.label === label)!;
  const change = vi.fn<PanelEdit['change']>(() => true);
  const edit: PanelEdit = {
    change,
    invalid: () => {},
    move: () => {},
    remove: () => {},
    duplicate: () => {},
    ids: new Set(),
    up: false,
    down: false,
    lists: [],
    moveTo: () => {},
    renameProcess: () => {},
    deleteProcess: () => {},
    addProcess: () => {},
    generation: 0,
  };
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(
    <Rail8Theme>
      {() => (
        <FlowPanel
          title="Orders"
          node={node}
          line={line}
          problems={picture.problems}
          place={(at) => problemPlace(picture, at, en)}
          endpointForm={() => null}
          openEndpoint={() => {}}
          openFlow={() => {}}
          {...(editable ? { edit } : {})}
        />
      )}
    </Rail8Theme>,
  );
  return change;
}

/** The names of the step's tabs, in their order, once they show. */
async function tabNames() {
  await expect.element(page.getByRole('tablist')).toBeVisible();
  return page.getByRole('tablist').getByRole('tab').elements().map((tab) => tab.textContent);
}

describe("a step's properties", () => {
  test('show its name and its kind in words, and the tabs General, its kind, Processing, on its kind', async () => {
    stepPanel(v1('  - { type: mapping, id: a00002, name: toIdoc, mapping: orders/order-to-idoc }\n'), 'toIdoc');
    await expect.element(page.getByRole('heading', { name: 'toIdoc', level: 2 })).toBeVisible();
    await expect.element(page.getByText('Mapping', { exact: true }).first()).toBeVisible();
    expect(await tabNames()).toEqual(['General', 'Mapping', 'Processing']);
    await expect.element(page.getByRole('tab', { name: 'Mapping', exact: true })).toHaveAttribute('aria-selected', 'true');
    await page.getByRole('tab', { name: 'General', exact: true }).click();
    await expect.element(page.getByRole('textbox', { name: 'Name', exact: true })).toHaveValue('toIdoc');
  });

  test('of a script step name it in words', async () => {
    stepPanel(v1('  - { type: jq, id: a00003, filter: . }\n'), 'jq script');
    expect(await tabNames()).toEqual(['General', 'jq script', 'Processing']);
    await expect.element(page.getByText('jq script', { exact: true }).first()).toBeVisible();
  });

  test('of a send through an adapter keep only what every step has, and its line names the adapter and gives a tab of its form a tab of its own', async () => {
    const http = {
      ...HTTP_FORMS,
      flow: [
        ...HTTP_FORMS.flow,
        { name: 'signWith', type: 'text', label: 'Signing key', help: 'The key the request is signed with.', tab: 'security', required: false, directions: ['out' as const] },
      ],
    };
    const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['sftp'], out: ['http'] }, forms: { http, sftp: SFTP_FORMS } };
    stepPanel(named, 'partner', { systems, ingress });
    expect(await tabNames()).toEqual(['General', 'Processing']);
    expect(page.getByRole('combobox', { name: 'Receiver adapter', exact: true }).elements()).toHaveLength(0);
    root!.unmount();
    host!.remove();
    stepPanel(named, 'partner', { systems, ingress }, true, true);
    await expect.element(page.getByRole('heading', { name: 'HTTP', level: 2 })).toBeVisible();
    expect(await tabNames()).toEqual(['General', 'Security']);
    await expect.element(page.getByRole('combobox', { name: 'Receiver adapter', exact: true })).toBeVisible();
    await page.getByRole('tab', { name: 'Security', exact: true }).click();
    await expect.element(page.getByRole('textbox', { name: 'Signing key', exact: true })).toBeVisible();
  });

  test('of a process call have no Processing tab', async () => {
    stepPanel(`${v1('  - { type: process, id: a00004, process: enrich }\n')}processes:\n  enrich:\n    steps:\n      - { type: filter, id: a00005, when: "true()" }\n`, 'enrich');
    expect(await tabNames()).toEqual(['General', 'Process call']);
  });

  test('show a description behind a help icon, never under the field', async () => {
    stepPanel(v1('  - { type: mapping, id: a00006, name: toIdoc, mapping: orders/order-to-idoc }\n'), 'toIdoc');
    await expect.element(page.getByRole('textbox', { name: 'Mapping', exact: true })).toBeVisible();
    expect(host!.textContent).not.toContain('The mapping to run.');
    await page.getByRole('img', { name: 'About Mapping', exact: true }).hover();
    await expect.element(page.getByRole('tooltip').getByText('The mapping to run.')).toBeVisible();
  });

  test('offer a choice of two or three as a segmented control with its default in words, and a longer one as a select', async () => {
    const change = stepPanel(v1('  - { type: mapping, id: a00010, name: toIdoc, mapping: m, recording: { level: errors } }\n'), 'toIdoc');
    await page.getByRole('tab', { name: 'Processing', exact: true }).click();
    const retryable = page.getByRole('radiogroup', { name: 'Retryable', exact: true });
    await expect.element(retryable.getByRole('radio', { name: 'Default: no', exact: true })).toBeChecked();
    await expect.element(page.getByRole('radiogroup', { name: 'Recorded payloads', exact: true }).getByRole('radio', { name: 'As the flow', exact: true })).toBeChecked();
    const level = page.getByRole('combobox', { name: 'Recording level', exact: true });
    await expect.element(page.getByText('Failures only', { exact: true })).toBeVisible();
    await expectOptions(level, ['As the flow', 'Every step', 'Arrival, last step and failures', 'Failures only', 'Off']);
    await retryable.getByText('Yes', { exact: true }).click();
    expect(change.mock.lastCall![0]).toEqual([expect.objectContaining({ path: ['steps', 0, 'retryable'], value: true })]);
  });

  test('read-only, still show a choice as a choice', async () => {
    stepPanel(v1('  - { type: mapping, id: a00011, name: toIdoc, mapping: m, retryable: true, recording: { level: errors } }\n'), 'toIdoc', {}, false);
    await page.getByRole('tab', { name: 'Processing', exact: true }).click();
    await expect.element(page.getByRole('radiogroup', { name: 'Retryable', exact: true }).getByRole('radio', { name: 'Yes', exact: true })).toBeChecked();
    await expect.element(page.getByRole('combobox', { name: 'Recording level', exact: true })).toBeVisible();
    await expect.element(page.getByText('Failures only', { exact: true })).toBeVisible();
  });

  test('say what is wrong with a name in words', async () => {
    stepPanel(v1("  - { type: mapping, id: a00007, name: 'Bad ', mapping: m }\n"), 'Bad ');
    await page.getByRole('tab', { name: 'General', exact: true }).click();
    await expect.element(page.getByText('the name starts or ends with a space', { exact: true }).first()).toBeVisible();
  });

  test("put a table row's actions beside it as icons with their names", async () => {
    stepPanel(v1('  - type: to\n    id: a00009\n    name: partner\n    byProp: PARTNER\n    endpoints:\n      domestic: erp-out\n      foreign: erp-out\n'), 'partner');
    const rows = page.getByRole('table', { name: 'Endpoints by value', exact: true }).getByRole('row');
    await expect.element(rows.nth(1).getByRole('button', { name: 'Remove', exact: true })).toHaveTextContent('Remove');
    await expect.element(rows.nth(2).getByRole('button', { name: 'Remove', exact: true })).toHaveTextContent('Remove');
  });

  test('offer Remove on the only entry of a send by prop, disabled, and say why', async () => {
    stepPanel(v1('  - type: to\n    id: a00010\n    name: partner\n    byProp: PARTNER\n    endpoints:\n      domestic: erp-out\n'), 'partner');
    const table = page.getByRole('table', { name: 'Endpoints by value', exact: true });
    await expect.element(table.getByRole('button', { name: 'Remove', exact: true })).toBeDisabled();
  });

  test('of a Set prop with a constant show the prop, a choice of Constant or Expression, and the constant only', async () => {
    const change = stepPanel(v1('  - { type: setProp, id: a00012, name: partner, prop: PARTNER, set: domestic }\n'), 'partner');
    const kind = page.getByRole('radiogroup', { name: 'Value', exact: true });
    await expect.element(kind.getByRole('radio', { name: 'Constant', exact: true })).toBeChecked();
    await expect.element(page.getByRole('textbox', { name: 'Prop', exact: true })).toHaveValue('PARTNER');
    await expect.element(page.getByRole('textbox', { name: 'Constant', exact: true })).toHaveValue('domestic');
    expect(page.getByRole('textbox', { name: 'Expression', exact: true }).elements()).toHaveLength(0);
    await kind.getByText('Expression', { exact: true }).click();
    expect(change.mock.lastCall![0]).toEqual([{ op: 'remove', path: ['steps', 0, 'set'] }, { op: 'add', path: ['steps', 0, 'value'], value: '' }]);
  });

  test('of a Set prop with an expression show the expression, its language and its default, which never answers several items', async () => {
    const change = stepPanel(v1('  - { type: setProp, id: a00013, name: partner, prop: PARTNER, value: /a, language: xpath, default: none }\n'), 'partner');
    const kind = page.getByRole('radiogroup', { name: 'Value', exact: true });
    await expect.element(kind.getByRole('radio', { name: 'Expression', exact: true })).toBeChecked();
    await expect.element(page.getByRole('textbox', { name: 'Expression', exact: true })).toHaveValue('/a');
    await expect.element(page.getByRole('textbox', { name: 'Default', exact: true })).toHaveValue('none');
    expect(page.getByRole('textbox', { name: 'Constant', exact: true }).elements()).toHaveLength(0);
    await kind.getByText('Constant', { exact: true }).click();
    expect(change.mock.lastCall![0]).toEqual([
      { op: 'remove', path: ['steps', 0, 'value'] },
      { op: 'remove', path: ['steps', 0, 'language'] },
      { op: 'remove', path: ['steps', 0, 'default'] },
      { op: 'add', path: ['steps', 0, 'set'], value: '' },
    ]);
    await page.getByRole('img', { name: 'About Default', exact: true }).hover();
    await expect.element(page.getByRole('tooltip').getByText(/selects nothing, or one item with an empty string.*never answers an expression that selects several items/)).toBeVisible();
  });
});

describe('a field that names an endpoint or a process', () => {
  const endpoints = [
    { id: 'orders-in', path: 'orders/endpoints/orders-in.yaml', scheme: 'http', direction: 'in' as const, address: '/orders' },
    { id: 'erp-out', path: 'orders/endpoints/erp-out.yaml', scheme: 'http', direction: 'out' as const, address: 'https://erp.example' },
  ];

  test('is a select even with few to choose from, never a segmented control', async () => {
    stepPanel(v1('  - { type: to, id: a00008, name: erp, endpoint: erp-out }\n'), 'erp', { endpoints });
    await expect.element(page.getByRole('combobox', { name: 'Endpoint', exact: true })).toBeVisible();
    expect(page.getByRole('radiogroup').elements()).toHaveLength(0);
  });

  test("of the flow's own settings is a select too", async () => {
    panel({ endpoints }, v1('  - { type: to, id: a00009, endpoint: erp-out }\n'));
    await expect.element(page.getByRole('combobox', { name: 'Inbound endpoint', exact: true })).toBeVisible();
  });
});

describe('a value that another step of the same flow sets', () => {
  const ordered = (partitionBy: string, steps: string) => v1(steps).replace('{ mode: sync }', '{ mode: at-least-once }').replace('steps:\n', `${partitionBy}steps:\n`);
  const extract = '  - { type: extractKey, id: a00031, key: orderId, xpath: /o }\n  - { type: extractKey, id: a00032, key: customer, xpath: /c }\n';
  const listed = () => [...document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')].map((o) => o.textContent);
  const endpoints = [{ id: 'erp-out', path: 'orders/endpoints/erp-out.yaml', scheme: 'http', direction: 'out' as const, address: 'https://erp.example' }];

  test('the ordering key is chosen from the keys that the flow extracts, and takes none that is typed', async () => {
    const change = panel({}, ordered('', extract));
    const key = combobox('Ordering key');
    await expectOptions(key, ['customer', 'orderId']);
    await key.click();
    await opened(page.getByRole('listbox').getByRole('option').first());
    await userEvent.keyboard('invoiceId');
    expect(page.getByRole('listbox').getByRole('option').elements()).toHaveLength(0);
    await userEvent.keyboard('{Enter}');
    await userEvent.keyboard('{Escape}');
    expect(change).not.toHaveBeenCalled();
    await chooseOption(key, 'orderId');
    expect(change.mock.lastCall![0]).toEqual([{ op: 'add', path: ['partitionBy'], value: 'orderId' }]);
  });

  test('the ordering key, while the flow extracts none, is disabled and says what to add', async () => {
    panel({}, ordered('', '  - { type: filter, id: a00033, when: /a }\n'));
    await expect.element(combobox('Ordering key')).toBeDisabled();
    await expect.element(page.getByText('No step of this flow extracts a key: add an Extract a key step first.', { exact: true })).toBeVisible();
  });

  test('an ordering key that the flow does not extract stays shown, with a warning', async () => {
    panel({}, ordered('partitionBy: invoiceId\n', extract));
    await expect.element(page.getByText('invoiceId', { exact: true })).toBeVisible();
    await expect.element(page.getByText('no step of this flow extracts the key invoiceId', { exact: true })).toBeVisible();
    expect(host!.querySelector('.ant-form-item-has-warning')).not.toBeNull();
  });

  test('the ordering key shows a key that the node refuses as one that cannot be chosen, with why', async () => {
    const change = panel({}, ordered('', `${extract}  - { type: extractKey, id: a00045, key: customer, xpath: /d }\n`));
    const key = combobox('Ordering key');
    await key.click();
    await opened(page.getByRole('listbox').getByRole('option').first());
    await expect.element(page.getByText('Extracted by 2 steps the flow runs: one step extracts the ordering key', { exact: true })).toBeVisible();
    const option = (name: string) => [...document.querySelectorAll('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option')].find((o) => o.textContent?.startsWith(name));
    expect(option('customer')?.classList.contains('ant-select-item-option-disabled')).toBe(true);
    expect(option('orderId')?.classList.contains('ant-select-item-option-disabled')).toBe(false);
    await userEvent.click(page.getByText('Extracted by 2 steps the flow runs: one step extracts the ordering key', { exact: true }));
    expect(change).not.toHaveBeenCalled();
  });

  test('the ordering key that the flow does not extract, while it extracts none, says so in one line', async () => {
    panel({}, ordered('partitionBy: invoiceId\n', '  - { type: filter, id: a00046, when: /a }\n'));
    await expect.element(page.getByText('no step of this flow extracts the key invoiceId', { exact: true })).toBeVisible();
    expect(host!.textContent).not.toContain('No step of this flow extracts a key');
  });

  const props = '  - { type: setProp, id: a00034, prop: PARTNER, set: domestic }\n  - { type: setProp, id: a00035, prop: COUNTRY, value: /c }\n';

  test("a send's prop offers the props that the flow sets, and takes one that is typed", async () => {
    const change = stepPanel(v1(`${props}  - { type: to, id: a00036, name: dispatch }\n`), 'dispatch');
    const prop = combobox('Chosen by prop');
    await prop.click();
    await opened(page.getByRole('listbox').getByRole('option').first());
    expect(listed()).toEqual(['COUNTRY', 'PARTNER']);
    await page.getByRole('listbox').getByRole('option', { name: 'PARTNER', exact: true }).click();
    expect(change.mock.lastCall![0]).toEqual([{ op: 'add', path: ['steps', 2, 'byProp'], value: 'PARTNER' }]);
    await prop.fill('http.method');
    expect(change.mock.lastCall![0]).toEqual([{ op: 'add', path: ['steps', 2, 'byProp'], value: 'http.method' }]);
  });

  test("a send's prop, while the flow sets none, says that one may be typed", async () => {
    stepPanel(v1('  - { type: to, id: a00037, name: dispatch }\n'), 'dispatch');
    await expect.element(combobox('Chosen by prop')).toBeEnabled();
    await expect.element(page.getByText('No step of this flow sets a prop: add a Set prop step before the send, or type a prop that comes with the message.', { exact: true })).toBeVisible();
  });

  test("a send's prop that the flow does not set, while it sets none, says so in one line", async () => {
    stepPanel(v1('  - { type: to, id: a00047, name: dispatch, byProp: REGION, endpoints: { north: erp-out } }\n'), 'dispatch');
    await expect.element(combobox('Chosen by prop')).toHaveValue('REGION');
    await expect.element(page.getByText('no step of this flow sets REGION: a Set prop step before the send sets it', { exact: true }).first()).toBeVisible();
    expect(host!.textContent).not.toContain('No step of this flow sets a prop');
  });

  test('a new value of a send by prop starts from a constant that no entry covers yet', async () => {
    const sets = '  - { type: setProp, id: a00048, prop: P, set: x }\n  - { type: setProp, id: a00049, prop: P, set: y }\n';
    const change = stepPanel(v1(`${sets}  - { type: to, id: a00050, name: dispatch, byProp: P, endpoints: { x: erp-out } }\n`), 'dispatch');
    await page.getByRole('button', { name: 'Add a row' }).click();
    expect(change.mock.lastCall![0]).toEqual([{ op: 'add', path: ['steps', 2, 'endpoints', 'y'], value: '' }]);
  });

  test('the values of a send by prop say why none is offered while every step that sets the prop reads it from the message', async () => {
    stepPanel(v1('  - { type: setProp, id: a00051, prop: P, value: /p }\n  - { type: to, id: a00052, name: dispatch, byProp: P, endpoints: { x: erp-out } }\n'), 'dispatch');
    await expect.element(page.getByText('Each step that sets P reads it from the message: type the values it may take.', { exact: true })).toBeVisible();
  });

  test("a send's prop that the flow does not set stays shown, with a warning", async () => {
    stepPanel(v1(`${props}  - { type: to, id: a00038, name: dispatch, byProp: REGION, endpoints: { north: erp-out } }\n`), 'dispatch');
    await expect.element(combobox('Chosen by prop')).toHaveValue('REGION');
    await expect.element(page.getByText('no step of this flow sets REGION: a Set prop step before the send sets it', { exact: true }).first()).toBeVisible();
  });

  test('a value of a send by prop offers the constants that its prop is set to, but those of other entries, and renames to the one chosen', async () => {
    const sets = '  - { type: setProp, id: a00039, prop: P, set: x }\n  - { type: setProp, id: a00040, prop: P, set: y }\n  - { type: setProp, id: a00041, prop: Q, set: z }\n';
    const change = stepPanel(v1(`${sets}  - { type: to, id: a00042, name: dispatch, byProp: P, endpoints: { x: erp-out, w: erp-out } }\n`), 'dispatch');
    const key = combobox('Value w');
    await key.click();
    await opened(page.getByRole('listbox').getByRole('option').first());
    expect(listed()).toEqual(['y']);
    await page.getByRole('listbox').getByRole('option', { name: 'y', exact: true }).click();
    expect(change.mock.lastCall![0]).toEqual([{ op: 'move', from: ['steps', 3, 'endpoints', 'w'], path: ['steps', 3, 'endpoints', 'y'] }]);
  });

  test('a value of a send by prop that no step sets its prop to is warned at its key, and its endpoint is not marked', async () => {
    stepPanel(v1('  - { type: setProp, id: a00043, prop: P, set: x }\n  - { type: to, id: a00044, name: dispatch, byProp: P, endpoints: { x: erp-out, w: erp-out } }\n'), 'dispatch', { endpoints });
    await expect.element(page.getByText('Step dispatch, Endpoints by value: no step of this flow sets P to w', { exact: true })).toBeVisible();
    await expect.element(combobox('Value w')).toHaveAttribute('aria-invalid', 'false');
    expect(combobox('Value w').element().closest('.ant-select-status-warning')).not.toBeNull();
    expect(combobox('Value x').element().closest('.ant-select-status-warning')).toBeNull();
    expect(host!.querySelector('.ant-select-status-error')).toBeNull();
  });
});

describe("a step's expression language", () => {
  const filter = (language = '') => v1(`  - { type: filter, id: a00020, name: big, when: /a${language} }\n`);
  const field = () => combobox('Expression language');

  test('offers the languages the node has, marks the default, and sets the one chosen', async () => {
    const change = stepPanel(filter(), 'big', { languages: ['jq', 'xpath', 'xquery'] });
    await expect.element(field()).toBeEnabled();
    await expect.element(page.getByText('Not set (default: xpath)', { exact: true })).toBeVisible();
    await field().click();
    const options = page.getByRole('listbox').getByRole('option');
    await opened(options.first());
    expect(options.elements().map((o) => o.getAttribute('aria-label'))).toEqual(['jq', 'xpath', 'xquery']);
    // the list as it shows: the default with its note under its name
    expect([...document.querySelectorAll('.ant-select-dropdown .ant-select-item-option')].map((o) => o.textContent)).toEqual(['jq', 'xpathDefault', 'xquery']);
    await userEvent.keyboard('{Escape}');
    await chooseOption(field(), 'xquery');
    expect(change.mock.lastCall![0]).toEqual([{ op: 'add', path: ['steps', 0, 'language'], value: 'xquery' }]);
  });

  test('takes no language that is typed and not offered', async () => {
    const change = stepPanel(filter(), 'big', { languages: ['jq', 'xpath'] });
    await field().click();
    await opened(page.getByRole('listbox').getByRole('option').first());
    await userEvent.keyboard('groovy');
    expect(page.getByRole('listbox').getByRole('option').elements()).toHaveLength(0);
    await userEvent.keyboard('{Enter}');
    await userEvent.keyboard('{Escape}');
    expect(change).not.toHaveBeenCalled();
    await expect.element(page.getByText('Not set (default: xpath)', { exact: true })).toBeVisible();
  });

  test("shows the language the file names that the node does not have, and says so", async () => {
    stepPanel(filter(', language: groovy'), 'big', { languages: ['jq', 'xpath'] });
    await expect.element(page.getByText('groovy', { exact: true })).toBeVisible();
    await expect.element(page.getByText('the node has no expression language groovy', { exact: true })).toBeVisible();
  });

  test('while the node is asked it is read, and when the node cannot be asked it says why and is disabled', async () => {
    stepPanel(filter(), 'big');
    await expect.element(field()).toBeDisabled();
    expect(host!.querySelector('.ant-select-loading')).not.toBeNull();
    root!.unmount();
    host!.remove();
    stepPanel(filter(), 'big', { languages: { missing: 'not allowed' } });
    await expect.element(field()).toBeDisabled();
    await expect.element(page.getByText("The node's expression languages could not be read: not allowed", { exact: true })).toBeVisible();
    root!.unmount();
    host!.remove();
    stepPanel(filter(), 'big', { languages: [] });
    await expect.element(field()).toBeDisabled();
    await expect.element(page.getByText('The node has no expression language: add a module with one to the node first.', { exact: true })).toBeVisible();
  });

  test('is a choice on every step that takes one', async () => {
    const steps = [
      '  - { type: extractKey, id: a00021, name: k, key: KEY, xpath: /a }\n',
      '  - { type: split, id: a00022, name: s, xpath: /a }\n',
      '  - { type: validate, id: a00023, name: v, required: /a }\n',
      '  - { type: setProp, id: a00024, name: p, prop: P, value: /a }\n',
      '  - type: route\n    id: a00025\n    name: r\n    routes:\n      - { name: a, when: /a, steps: [] }\n',
    ];
    for (const [i, step] of steps.entries()) {
      stepPanel(v1(step), ['k', 's', 'v', 'p', 'r'][i]!, { languages: ['xpath'] });
      await expect.element(field()).toBeEnabled();
      expect(page.getByRole('textbox', { name: 'Expression language', exact: true }).elements()).toHaveLength(0);
      root!.unmount();
      host!.remove();
    }
  });
});

describe("a send's On error tab", () => {
  const ingress = {
    names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['sftp'], out: ['direct', 'http'] },
    forms: { http: HTTP_FORMS, sftp: SFTP_FORMS, direct: DIRECT_FORMS }, retryOn: { http: HTTP_RETRY_ON, direct: [] },
  };
  // the send written in blocks, with its list as `retryOn` gives it, since the editor does not change a list written on one line
  const send = (retryOn: string) =>
    named.replace('  - { type: to, id: a00001, name: partner, adapter: http, connection: acme/erp/rest }\n', `  - type: to\n    id: a00001\n    name: partner\n    adapter: http\n    connection: acme/erp/rest\n${retryOn}`);
  const chip = (name: string) => page.getByRole('checkbox', { name, exact: true });
  const onError = async () => {
    expect(await tabNames()).toEqual(['General', 'On error', 'Processing']);
    await page.getByRole('tab', { name: 'On error', exact: true }).click();
  };

  test("shows the conditions the adapter offers as chips, and writes the list in the adapter's order as one is chosen or left out", async () => {
    const change = stepPanel(send('    retryOn:\n      - on: timeout\n'), 'partner', { systems, ingress });
    await onError();
    await expect.element(chip('Timed out')).toBeChecked();
    await expect.element(chip('Connection failed')).not.toBeChecked();
    await expect.element(chip('Status code')).not.toBeChecked();
    expect(page.getByRole('textbox', { name: 'Status code: codes', exact: true }).elements()).toHaveLength(0);
    await chip('Connection failed').click();
    expect(change.mock.lastCall![0]).toEqual([{ op: 'replace', path: ['steps', 0, 'retryOn'], value: [{ on: 'connection' }, { on: 'timeout' }] }]);
    await chip('Status code').click();
    expect(change.mock.lastCall![0]).toEqual([{ op: 'replace', path: ['steps', 0, 'retryOn'], value: [{ on: 'timeout' }, { on: 'status', codes: '429,500-599' }] }]);
    await chip('Timed out').click();
    expect(change.mock.lastCall![0]).toEqual([{ op: 'replace', path: ['steps', 0, 'retryOn'], value: [] }]);
  });

  test('gives a chosen status its codes, says what is wrong with them, and writes them as typed', async () => {
    const change = stepPanel(send('    retryOn:\n      - { on: status, codes: "600" }\n'), 'partner', { systems, ingress });
    await onError();
    const codes = page.getByRole('textbox', { name: 'Status code: codes', exact: true });
    await expect.element(codes).toHaveValue('600');
    await expect.element(page.getByText('takes codes from 100 to 599, not 600', { exact: true })).toBeVisible();
    await codes.fill('503');
    expect(change.mock.lastCall![0]).toEqual([{ op: 'replace', path: ['steps', 0, 'retryOn', 0, 'codes'], value: '503' }]);
  });

  test("says a send without a list keeps the earlier rules, and writes the adapter's defaults", async () => {
    const change = stepPanel(named, 'partner', { systems, ingress });
    await onError();
    await expect.element(page.getByText('Earlier rules', { exact: true })).toBeVisible();
    expect(page.getByRole('checkbox').elements()).toHaveLength(0);
    await page.getByRole('button', { name: "Use the adapter's defaults", exact: true }).click();
    expect(change.mock.lastCall![0]).toEqual([
      { op: 'add', path: ['steps', 0, 'retryOn'], value: [{ on: 'connection' }, { on: 'timeout' }, { on: 'status', codes: '429,500-599' }] },
    ]);
  });

  test('read-only, shows the chips and the codes but changes nothing', async () => {
    stepPanel(send('    retryOn:\n      - { on: status, codes: "429" }\n'), 'partner', { systems, ingress }, false);
    await onError();
    await expect.element(chip('Status code')).toBeChecked();
    await expect.element(chip('Status code')).toHaveAttribute('aria-disabled', 'true');
    await expect.element(page.getByRole('textbox', { name: 'Status code: codes', exact: true })).toHaveAttribute('readonly');
    root!.unmount();
    host!.remove();
    stepPanel(named, 'partner', { systems, ingress }, false);
    await onError();
    await expect.element(page.getByText('Earlier rules', { exact: true })).toBeVisible();
    expect(page.getByRole('button', { name: "Use the adapter's defaults", exact: true }).elements()).toHaveLength(0);
  });

  test('is not shown for a send whose adapter offers no condition, nor while the node does not tell them', async () => {
    stepPanel(named.replace('adapter: http, connection: acme/erp/rest', 'adapter: direct, settings: { address: /x }'), 'partner', { systems, ingress });
    expect(await tabNames()).not.toContain('On error');
    root!.unmount();
    host!.remove();
    const untold = { ...ingress, retryOn: undefined };
    stepPanel(send('    retryOn:\n      - on: timeout\n'), 'partner', { systems, ingress: untold });
    // the list stays in the raw editor of the send's own keys
    expect(await tabNames()).toEqual(['General', 'Send with HTTP', 'Processing']);
  });

  test("gives a send the default list of the adapter first chosen for it, on its line", async () => {
    const change = stepPanel(named.replace('adapter: http, connection: acme/erp/rest', 'adapter: direct'), 'partner', { systems, ingress }, true, true);
    await chooseOption(combobox('Receiver adapter'), 'HTTP');
    expect(change.mock.lastCall![0]).toEqual([
      { op: 'replace', path: ['steps', 0, 'adapter'], value: 'http' },
    ]);
    root!.unmount();
    host!.remove();
    const fresh = stepPanel(named.replace(', adapter: http, connection: acme/erp/rest', ''), 'partner', { systems, ingress }, true, true);
    await chooseOption(combobox('Receiver adapter'), 'HTTP');
    expect(fresh.mock.lastCall![0]).toEqual([
      { op: 'add', path: ['steps', 0, 'adapter'], value: 'http' },
      { op: 'add', path: ['steps', 0, 'retryOn'], value: [{ on: 'connection' }, { on: 'timeout' }, { on: 'status', codes: '429,500-599' }] },
    ]);
  });

  test('gives a send of schemaVersion 1 the default list of the endpoint first chosen for it', async () => {
    const endpoints = [{ id: 'erp-out', path: 'orders/endpoints/erp-out.yaml', scheme: 'http', direction: 'out' as const }];
    const change = stepPanel(v1('  - { type: to, id: a00012, name: erp }\n'), 'erp', { endpoints, ingress });
    await chooseOption(combobox('Endpoint'), 'erp-out');
    expect(change.mock.lastCall![0]).toEqual([
      { op: 'add', path: ['steps', 0, 'endpoint'], value: 'erp-out' },
      { op: 'add', path: ['steps', 0, 'retryOn'], value: [{ on: 'connection' }, { on: 'timeout' }, { on: 'status', codes: '429,500-599' }] },
    ]);
  });
});
