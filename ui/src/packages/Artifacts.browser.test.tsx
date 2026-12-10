import { chooseLanguage } from '../language';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page, userEvent } from 'vitest/browser';
import { ArtifactKinds, type ArtifactKind, type NewArtifactProps } from '../artifacts';
import { msg, say, textsIn } from '../language';
import { Page } from '../Page';
import { Shell } from '../Shell';
import { fakeStateOf, type Seed } from './contract/seed';
import { PackagesError } from './api';
import { fakePackagesApi } from './fake';
import { findArtifacts, packagesScreen } from './screen';
import { opened } from '../motion-test';

const NOW = new Date('2026-11-23T10:00:00Z');

const FLOW = 'schemaVersion: 1\nkind: flow\nid: orders\nfrom: { endpoint: in }\nsteps: []\n';
const ENDPOINT = 'schemaVersion: 1\nkind: endpoint\nid: in\ntype: http\n';
const TEST = 'schemaVersion: 1\nkind: test\nid: orders-test\nflow: orders\n';
const BILLING = '# the billing of orders\nschemaVersion: 1\nkind: folder\nnamespace: urn:acme:billing\n';

/** A package of nested folders: billing with a namespace, its folder inbound with a flow, and a flow and a test of their own. */
const NESTED: Seed = {
  clones: [
    {
      folder: 'orders',
      files: {
        'flows/orders.yaml': FLOW,
        'billing/folder.yaml': BILLING,
        'billing/inbound/invoice.yaml': FLOW.replace('id: orders', 'id: invoice'),
        'endpoints/in.yaml': ENDPOINT,
        'tests/orders-test.yaml': TEST,
      },
    },
  ],
};

/** The demo package's files as examples/demo holds them, by their paths within the package. */
const DEMO_FILES: Record<string, string> = Object.fromEntries(
  Object.entries(import.meta.glob<string>('../../../examples/demo/**/*', { query: '?raw', import: 'default', eager: true })).map(([path, text]) => [path.slice('../../../examples/demo/'.length), text]),
);

/** The demo package, with a note that no artifact names. */
const DEMO: Seed = { clones: [{ folder: 'demo', manifest: null, files: { ...DEMO_FILES, 'docs/notes.md': 'nobody names me\n' } }] };

/**
 * A New action as a module gives one, named by its kind's real words: a dialog that names the folder it writes into and
 * the folder within it it starts in, and whose Done tells `onCreated` and closes it.
 */
const newOf = (word: 'flow' | 'mapping'): ArtifactKind['New'] => ({
  label: msg(word === 'flow' ? 'flows.new' : 'mapping.list.new'),
  Dialog: function New({ folder, within, onCreated, onClose }: NewArtifactProps & { onClose: () => void }) {
    return (
      <div role="dialog" aria-label={`New ${word}`}>
        <p>{`New ${word} in ${folder} within ${within === undefined ? 'its own folder' : JSON.stringify(within)}`}</p>
        <button
          onClick={() => {
            onClose();
            onCreated();
          }}
        >
          Done
        </button>
      </div>
    );
  },
});

/** A kind as a module registers one, its tab titled by the kind and the path. */
const kindOf = (kind: ArtifactKind['kind'], extra: Partial<ArtifactKind> = {}): ArtifactKind => ({
  kind,
  open: (path) => ({ id: `${kind}:${path}`, title: `${kind} ${path}`, render: () => <Page title={path}>{`The ${kind} editor of ${path}`}</Page> }),
  Change: ({ path }) => <p>{`The change of ${path}`}</p>,
  ...extra,
});

/** The mappings the mapping kind lists in the folder mappings, which is no package, as the mapping service lists them. */
const CORPUS = [
  { path: 'mappings/order-id-copy.mapping.json', kind: 'mapping' as const, id: 'order-id-copy' },
  { path: 'mappings/deep/order-total.mapping.json', kind: 'mapping' as const, id: 'order-total' },
];

/** A mapping of the package orders, which the mapping service lists too. */
const TOTAL = { path: 'orders/mappings/total.mapping.json', kind: 'mapping' as const, id: 'total' };

/** The flow and the endpoint of the folder package, which is no package, as an adapter's folder holds them. */
const ADAPTER = [
  { path: 'package/flows/orders.yaml', kind: 'flow' as const, id: 'orders' },
  { path: 'package/endpoints/in.yaml', kind: 'endpoint' as const, id: 'in' },
];

const kinds = (list: ArtifactKind['list'] = async () => [...CORPUS, TOTAL]) =>
  new Map([
    ['flow', kindOf('flow', { New: newOf('flow'), list: async () => ADAPTER.filter(({ kind }) => kind === 'flow') })],
    ['endpoint', kindOf('endpoint', { list: async () => ADAPTER.filter(({ kind }) => kind === 'endpoint') })],
    ['mapping', kindOf('mapping', { New: newOf('mapping'), list })],
  ]);

let root: Root | undefined;

/** The Packages screen over `api`, the fake world of `seed`, with the kinds `registered`, and Quick open finding its artifacts. */
function render(seed: Seed, registered: ReadonlyMap<string, ArtifactKind> = kinds(), api = fakePackagesApi(fakeStateOf(seed).state)) {
  const host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(
    <ArtifactKinds.Provider value={registered}>
      <Shell screens={[packagesScreen(api, () => NOW)]} start="packages" find={(found) => findArtifacts(api, found, () => NOW)} />
    </ArtifactKinds.Provider>,
  );
}

afterEach(() => {
  chooseLanguage('en');
  root?.unmount();
  root = undefined;
  document.body.innerHTML = '';
});

const button = (name: string) => page.getByRole('button', { name, exact: true });

/**
 * Opens the tab of the folder `folder`, which is no package and which Packages does not list: Quick open finds its
 * artifact by `term`, and the artifact's breadcrumb leads to the folder's tab.
 */
async function openFolder(term: string, folder: string) {
  await expect.element(page.getByRole('table', { name: 'Packages' })).toBeVisible();
  await userEvent.keyboard('{Control>}k{/Control}');
  await page.getByRole('textbox', { name: 'Find a screen, a tab or an artifact' }).fill(term);
  await userEvent.keyboard('{Enter}');
  await page.getByRole('navigation', { name: 'Breadcrumb' }).getByText(folder, { exact: true }).click();
}

async function openArtifacts(repository: string) {
  await page.getByRole('table', { name: 'Packages' }).getByRole('button', { name: repository, exact: true }).click();
  await page.getByRole('tab', { name: /^Artifacts \(\d+\)$/ }).click();
}

/** Chooses `item` in the tree's Add menu, once the menu has opened. */
async function add(item: string) {
  await button('Add').click();
  const entry = page.getByRole('menuitem', { name: item, exact: true });
  await opened(entry);
  await entry.click();
}

/** Expects New `word` of the Add menu to open its dialog writing into `where`, then closes the dialog with Done. */
async function adds(word: 'flow' | 'mapping', where: string) {
  await add(`New ${word}`);
  const dialog = page.getByRole('dialog', { name: `New ${word}` });
  await expect.element(dialog.getByText(`New ${word} in ${where}`)).toBeVisible();
  await dialog.getByRole('button', { name: 'Done' }).click();
  await expect.element(dialog).not.toBeInTheDocument();
}

/** The names of the items of the tree's Add menu, which it opens and then closes with Add again. */
async function addItems() {
  await button('Add').click();
  // the menu shows after the side menu's in the page
  const menu = page.getByRole('menu').last();
  await opened(menu);
  const names = menu.getByRole('menuitem').elements().map((item) => item.textContent);
  await button('Add').click();
  // once hidden, its items are no longer found by their role
  await expect.element(page.getByRole('menuitem', { name: names[0]!, exact: true })).not.toBeInTheDocument();
  return names;
}

const tree = () => page.getByRole('table', { name: 'Artifacts' });
/** The row of the tree whose name is `name`. */
const row = (name: string) => tree().getByRole('row').filter({ has: page.getByRole('button', { name, exact: true }) });
/** The names of the tree's rows, in their order, each indented by its depth. */
const names = () =>
  tree()
    .getByRole('row')
    .elements()
    .slice(1)
    .map((r) => `${'  '.repeat(Number(r.className.match(/ant-table-row-level-(\d+)/)?.[1] ?? 0))}${r.querySelector('td')?.textContent ?? ''}`);

describe('the artifacts of a package', () => {
  test('are one tree of its folders, folders first, each folder by its name alone and every artifact with its kind', async () => {
    render(NESTED);
    await openArtifacts('orders');
    await expect.element(page.getByRole('heading', { level: 2, name: 'Artifacts' })).toBeVisible();
    await expect.poll(names).toEqual(['billing', '  inbound', '    invoice', 'endpoints', '  in', 'flows', '  orders', 'tests', '  orders-test', 'first.txt']);
    expect(tree().element().textContent).not.toContain('urn:acme:billing');
    await expect.element(row('invoice')).toMatchTextContent(/Flow/);
    await expect.element(tree().getByRole('row').filter({ hasText: 'orders-test' })).toMatchTextContent(/Test/);
    expect(page.getByRole('heading', { level: 2, name: 'Flows' }).elements()).toHaveLength(0);
  });

  test('write a new artifact into the folder chosen in the tree, and into its own folder when none is chosen', async () => {
    render(NESTED);
    await openArtifacts('orders');
    expect(await addItems()).toEqual(['New flow', 'New mapping', 'New folder…']);
    await adds('flow', 'orders within its own folder');
    await adds('mapping', 'orders within its own folder');

    await row('inbound').getByRole('button', { name: 'inbound', exact: true }).click();
    await expect.element(button('inbound')).toHaveAttribute('aria-pressed', 'true');
    await expect.element(page.getByText('New in billing/inbound/')).toBeVisible();
    await adds('flow', 'orders within "billing/inbound"');
    await adds('mapping', 'orders within "billing/inbound"');

    await button('Choose no folder').click();
    await adds('flow', 'orders within its own folder');
    await row('billing').getByRole('button', { name: 'billing', exact: true }).click();
    await button('billing').click();
    await adds('flow', 'orders within its own folder');
  });

  test('filter by kind in one click and by text in names only', async () => {
    render(NESTED);
    await openArtifacts('orders');
    const kinds = page.getByRole('radiogroup', { name: 'Kinds shown' });
    await kinds.getByText('Flows 2').click();
    await expect.poll(names).toEqual(['billing', '  inbound', '    invoice', 'flows', '  orders']);
    await kinds.getByText('Other 1').click();
    await expect.poll(names).toEqual(['first.txt']);
    await kinds.getByText('All').click();

    const filter = page.getByRole('searchbox', { name: 'Filter by name' });
    await filter.fill('BILL');
    await expect.poll(names).toEqual(['billing', '  inbound', '    invoice']);
    await filter.fill('orders');
    await expect.poll(names).toEqual(['flows', '  orders', 'tests', '  orders-test']);
    for (const text of ['acme:billing', 'tests/', 'orders.yaml']) {
      await filter.fill(text);
      await expect.element(page.getByText('No artifact matches the filter.')).toBeVisible();
    }
  });

  test('keep Add, their kinds, the filter and Expand all and Collapse all in one row', async () => {
    chooseLanguage('cs');
    render(NESTED);
    await page.getByRole('table', { name: 'Balíčky' }).getByRole('button', { name: 'orders', exact: true }).click();
    await page.getByRole('tab', { name: /^Artefakty \(\d+\)$/ }).click();
    const collapse = button('Sbalit vše');
    const parts = [button('Přidat'), page.getByRole('radiogroup', { name: 'Zobrazené druhy' }), page.getByRole('searchbox'), button('Rozbalit vše'), collapse];
    await expect.element(collapse).toBeVisible();
    const middle = (box: DOMRect) => Math.round((box.top + box.bottom) / 2);
    expect(new Set(parts.map((part) => middle(part.element().getBoundingClientRect())))).toHaveLength(1);
  });

  test('keep each row\'s action inside the table in Czech, beside a long route', async () => {
    const preview = kinds();
    preview.set('flow', kindOf('flow', { Preview: () => <span>Z Billing › SFTP outbox → extractKey → partner → Do ACME ERP (ACME Corporation) › REST API</span> }));
    chooseLanguage('cs');
    for (const [width, height] of [[1280, 800], [1440, 900]] as const) {
      await page.viewport(width, height);
      render(NESTED, preview);
      await page.getByRole('table', { name: 'Balíčky' }).getByRole('button', { name: 'orders', exact: true }).click();
      await page.getByRole('tab', { name: /^Artefakty \(\d+\)$/ }).click();
      const table = page.getByRole('table', { name: 'Artefakty' });
      const actions = table.getByRole('button', { name: /^Upravit složku/ });
      await expect.element(actions.first()).toBeVisible();
      const end = table.element().getBoundingClientRect().right;
      for (const action of actions.elements()) expect(action.getBoundingClientRect().right, `${action.textContent} at ${width} px`).toBeLessThanOrEqual(end);
      root?.unmount();
      document.body.innerHTML = '';
    }
    await page.viewport(1280, 800);
  });

  test('keep the folders closed while the tab lives, and Expand all opens them', async () => {
    render(NESTED);
    await openArtifacts('orders');
    await row('billing').getByRole('button', { name: /expand|collapse/i }).click();
    await expect.poll(names).toEqual(['billing', 'endpoints', '  in', 'flows', '  orders', 'tests', '  orders-test', 'first.txt']);
    await page.getByRole('tab', { name: /^Changes/ }).click();
    await page.getByRole('tab', { name: /^Artifacts \(\d+\)$/ }).click();
    await expect.poll(names).toEqual(['billing', 'endpoints', '  in', 'flows', '  orders', 'tests', '  orders-test', 'first.txt']);

    await button('Collapse all').click();
    await expect.poll(names).toEqual(['billing', 'endpoints', 'flows', 'tests', 'first.txt']);
    await button('Expand all').click();
    await expect.poll(names).toHaveLength(10);
  });

  test('New folder… makes a folder with its namespace in the chosen folder, which the tree then shows chosen and open', async () => {
    render(NESTED);
    await openArtifacts('orders');
    await row('billing').getByRole('button', { name: /expand|collapse/i }).click();
    await row('billing').getByRole('button', { name: 'billing', exact: true }).click();
    await add('New folder…');
    const dialog = page.getByRole('dialog', { name: 'New folder' });
    await expect.element(dialog.getByText('orders/billing/')).toBeVisible();
    const name = dialog.getByRole('textbox', { name: 'Name' });
    await name.fill('Outbound');
    await expect.element(name).toHaveAccessibleDescription(/Outbound is no name of a folder/);
    await name.fill('outbound');
    const namespace = dialog.getByRole('textbox', { name: 'Namespace' });
    await namespace.fill('urn:acme:billing');
    await expect.element(namespace).toHaveAccessibleDescription(/is the namespace of the folder billing already/);
    await namespace.fill('urn:acme:billing:out');
    await dialog.getByRole('textbox', { name: 'Description' }).fill('What billing sends');
    await opened(dialog.getByRole('button', { name: 'Create' }));
    await dialog.getByRole('button', { name: 'Create' }).click();

    await expect.element(dialog).not.toBeInTheDocument();
    await expect.element(button('outbound')).toHaveAttribute('aria-pressed', 'true');
    await adds('flow', 'orders within "billing/outbound"');
    await expect.element(tree().getByRole('row').filter({ hasText: 'outbound' })).toMatchTextContent(/Added/);
    await button('Edit folder billing/outbound…').click();
    await expect.element(page.getByRole('dialog', { name: 'Folder billing/outbound' }).getByRole('textbox', { name: 'Namespace' })).toHaveValue('urn:acme:billing:out');
  });

  test('Edit folder… sets the namespace of a folder, keeping what else its folder.yaml says', async () => {
    const seed = NESTED;
    const { state } = fakeStateOf(seed);
    const api = fakePackagesApi(state);
    render(seed, kinds(), api);
    await openArtifacts('orders');
    await button('Edit folder flows…').click();
    const dialog = page.getByRole('dialog', { name: 'Folder flows' });
    await dialog.getByRole('textbox', { name: 'Namespace' }).fill('urn:acme:orders');
    await opened(dialog.getByRole('button', { name: 'Save' }));
    await dialog.getByRole('button', { name: 'Save' }).click();
    await expect.element(dialog).not.toBeInTheDocument();
    await button('Edit folder flows…').click();
    await expect.element(page.getByRole('dialog', { name: 'Folder flows' }).getByRole('textbox', { name: 'Namespace' })).toHaveValue('urn:acme:orders');
    await opened(page.getByRole('dialog', { name: 'Folder flows' }).getByRole('button', { name: 'Cancel' }));
    await page.getByRole('dialog', { name: 'Folder flows' }).getByRole('button', { name: 'Cancel' }).click();

    await button('Edit folder billing…').click();
    const billing = page.getByRole('dialog', { name: 'Folder billing' });
    await expect.element(billing.getByRole('textbox', { name: 'Namespace' })).toHaveValue('urn:acme:billing');
    await billing.getByRole('textbox', { name: 'Namespace' }).fill('urn:acme:invoices');
    await opened(billing.getByRole('button', { name: 'Save' }));
    await billing.getByRole('button', { name: 'Save' }).click();
    await expect.element(billing).not.toBeInTheDocument();
    const written = await api.file('orders', 'work', 'orders/billing/folder.yaml');
    expect('text' in written && written.text).toBe('# the billing of orders\nschemaVersion: 1\nkind: folder\nnamespace: urn:acme:invoices\n');
  });

  test('on a read-only server, offer no New, no New folder and no Edit folder', async () => {
    render({ ...NESTED, readOnly: true });
    await openArtifacts('orders');
    await expect.element(row('billing')).toBeVisible();
    expect(page.getByRole('button', { name: /^Add$|^New |^Edit folder/ }).elements()).toHaveLength(0);
    expect(page.getByRole('columnheader', { name: 'Action' }).elements()).toHaveLength(0);
  });

  test("show the route of each flow in its row, given by the flow's kind with the package's folder, and none in the other rows", async () => {
    const preview = kinds();
    preview.set('flow', kindOf('flow', { Preview: ({ folder, path, name }) => <span>{`The route of ${name} at ${path} in ${folder}`}</span> }));
    render(NESTED, preview);
    await openArtifacts('orders');
    await expect.element(page.getByRole('columnheader', { name: 'Route' })).toBeVisible();
    await expect.element(row('invoice')).toMatchTextContent(/The route of invoice at orders\/billing\/inbound\/invoice\.yaml in orders(?!\/)/);
    await expect.element(row('orders')).toMatchTextContent(/The route of orders at orders\/flows\/orders\.yaml in orders(?!\/)/);
    expect(row('in').element().textContent).not.toContain('The route of');
    expect(row('billing').element().textContent).not.toContain('The route of');
  });

  test('show no Route column when no kind draws a route', async () => {
    render(NESTED);
    await openArtifacts('orders');
    await expect.element(row('billing')).toBeVisible();
    expect(page.getByRole('columnheader', { name: 'Route' }).elements()).toHaveLength(0);
  });
});

describe('the artifacts of the demo package', () => {
  test('are every file of it in its folder: the structures its mapping reads and a file that nothing names, and no system file', async () => {
    expect(Object.keys(DEMO_FILES).filter((path) => path.startsWith('systems/'))).toEqual([]);
    render(DEMO);
    await openArtifacts('demo');
    await expect.poll(names).toEqual(expect.arrayContaining(['  structures', '  notes.md']));
    const shown = names();
    expect(shown).not.toContain('systems');
    const structures = shown.indexOf('  structures');
    expect(shown.slice(structures, structures + 4)).toEqual(['  structures', '    greeting', '      greeting.xsd', '      person.schema.json']);
    const line = (name: string) => tree().getByRole('row').filter({ has: page.getByText(name, { exact: true }) });
    await expect.element(line('person.schema.json')).toMatchTextContent(/^person\.schema\.jsonOtherMapping greeting in demo--$/);
    expect(line('person.schema.json').element().textContent).not.toContain('greeting.mapping.json');
    await expect.element(line('notes.md')).toMatchTextContent(/^notes\.mdOther-/);
  });

  test('keep in every filter each row on one line: a long name in a nested folder keeps its indent, a folder its toggle and name', async () => {
    const long = 'a-folder-whose-name-is-longer-than-any-name-column-could-hold-at-this-width-of-the-screen';
    const longFile = 'a-structure-whose-name-is-longer-than-any-name-column-could-hold-at-this-width.xsd';
    render({ clones: [{ ...DEMO.clones![0]!, files: { ...DEMO.clones![0]!.files, [`docs/${long}/folder.yaml`]: 'schemaVersion: 1\nkind: folder\nnamespace: urn:rail8:demo:long\n', [`docs/${long}/${longFile}`]: '<xs:schema/>\n' } }] });
    await openArtifacts('demo');
    const box = (locator: { element: () => Element }) => locator.element().getBoundingClientRect();
    const middle = (locator: { element: () => Element }) => box(locator).top + box(locator).height / 2;
    const name = (text: string) => tree().getByText(text, { exact: true });
    const folderRow = (name: string) => tree().getByRole('row').filter({ has: page.getByRole('button', { name, exact: true }) }).first();
    const greeting = folderRow('greeting');
    for (const filter of ['All', /^Other \d+$/]) {
      await page.getByRole('radiogroup', { name: 'Kinds shown' }).getByText(filter).click();
      await expect.element(name('invoice-to-partner.xsl')).toBeVisible();
      expect(box(name('invoice-to-partner.xsl')).left).toBeCloseTo(box(name('invoice.xsd')).left, 0);
      expect(box(name('person.schema.json')).left).toBeCloseTo(box(name('greeting.xsd')).left, 0);
      expect(box(name('person.schema.json')).left).toBeGreaterThan(box(tree().getByRole('button', { name: 'flows', exact: true })).left);
      const toggle = greeting.getByRole('button', { name: /expand|collapse/i });
      expect(Math.abs(middle(greeting.getByRole('button', { name: 'greeting', exact: true })) - middle(toggle))).toBeLessThan(6);
      const longRow = folderRow(long);
      expect(Math.abs(middle(longRow.getByRole('button', { name: long, exact: true })) - middle(longRow.getByRole('button', { name: /expand|collapse/i })))).toBeLessThan(6);
      expect(box(name(longFile)).left).toBeGreaterThan(box(longRow.getByRole('button', { name: long, exact: true })).left);
      expect(box(name(longFile)).height).toBeLessThan(box(name('notes.md')).height * 1.5);
    }
  });

  test('end a name that the column cuts with an ellipsis, and show the whole name on hover', async () => {
    const longFile = 'a-structure-whose-name-is-longer-than-any-name-column-could-hold-at-this-width.xsd';
    render({ clones: [{ ...DEMO.clones![0]!, files: { ...DEMO.clones![0]!.files, [`docs/${longFile}`]: '<xs:schema/>\n' } }] });
    await openArtifacts('demo');
    const cut = tree().getByText(longFile, { exact: true });
    await expect.element(cut).toBeVisible();
    expect(getComputedStyle(cut.element()).textOverflow).toBe('ellipsis');
    expect(cut.element().scrollWidth).toBeGreaterThan(cut.element().clientWidth);
    await userEvent.hover(cut.element());
    await expect.element(page.getByRole('tooltip').getByText(longFile, { exact: true })).toBeVisible();
  });

  test('end the name of an artifact that opens with an ellipsis, in the colour of a link', async () => {
    const long = 'a-mapping-whose-name-is-longer-than-any-name-column-could-hold-at-this-width-of-the-screen';
    render({ clones: [{ ...DEMO.clones![0]!, files: { ...DEMO.clones![0]!.files, [`greeting/mappings/${long}.mapping.json`]: DEMO_FILES['greeting/mappings/greeting.mapping.json']! } }] });
    await openArtifacts('demo');
    const link = tree().getByRole('button', { name: long, exact: true });
    const cut = link.getByText(long, { exact: true });
    await expect.element(cut).toBeVisible();
    expect(getComputedStyle(cut.element()).textOverflow).toBe('ellipsis');
    expect(cut.element().scrollWidth).toBeGreaterThan(cut.element().clientWidth);
    expect(getComputedStyle(cut.element()).color).toBe(getComputedStyle(link.element()).color);
    await userEvent.hover(cut.element());
    await expect.element(page.getByRole('tooltip').getByText(long, { exact: true })).toBeVisible();
  });
});

describe('a folder that is no package', () => {
  test('is not listed on Packages, and one that holds mappings opens from the breadcrumb of its mapping in a tab of their tree with New mapping only', async () => {
    render({ clones: [{ folder: 'orders' }], plain: ['mappings', 'notes'] });
    await expect.element(page.getByRole('table', { name: 'Packages' }).getByRole('button', { name: 'orders', exact: true })).toBeVisible();
    expect(document.body.textContent).not.toMatch(/mappings|notes/);
    await openFolder('order-id-copy', 'mappings');

    await expect.element(page.getByRole('heading', { level: 1, name: 'mappings' })).toBeVisible();
    const table = tree();
    await expect.poll(names).toEqual(['deep', '  order-total', 'order-id-copy']);
    await adds('mapping', 'mappings within ""');
    await row('deep').getByRole('button', { name: 'deep', exact: true }).click();
    await adds('mapping', 'mappings within "deep"');
    expect(await addItems()).toEqual(['New mapping']);
    expect(page.getByRole('button', { name: /^Edit folder/ }).elements()).toHaveLength(0);
    const crumbs = page.getByRole('navigation', { name: 'Breadcrumb' }).getByRole('listitem');
    await expect.poll(() => crumbs.elements().map((crumb) => crumb.textContent)).toEqual(['Design', 'Packages', 'mappings']);

    await table.getByRole('button', { name: 'order-total' }).click();
    await expect.element(page.getByText('The mapping editor of mappings/deep/order-total.mapping.json')).toBeVisible();
  });

  test('that holds flows and endpoints, as the folder of an adapter does, opens in a tab of their tree, with New flow', async () => {
    render({ plain: ['package', 'src'] });
    await openFolder('orders', 'package');
    await expect.element(page.getByRole('heading', { level: 1, name: 'package' })).toBeVisible();
    await adds('flow', 'package within "flows"');
    expect(await addItems()).toEqual(['New flow']);
    await expect.poll(names).toEqual(['endpoints', '  in', 'flows', '  orders']);
    await tree().getByRole('button', { name: 'in', exact: true }).click();
    await expect.element(page.getByText('The endpoint editor of package/endpoints/in.yaml')).toBeVisible();
  });
});

describe('the artifacts Quick open finds', () => {
  test('are none on a server that has no working folder, as without a folder', async () => {
    const { state } = fakeStateOf({ clones: [{ folder: 'orders', files: { 'flows/orders.yaml': FLOW } }] });
    const api = { ...fakePackagesApi(state), list: () => Promise.reject(PackagesError.of(404, { error: 'this server has no working folder', code: 'no-working-folder', values: {} })) };
    expect(await findArtifacts(api, kinds(), () => NOW)).toEqual([]);
    const refused = { ...fakePackagesApi(state), list: () => Promise.reject(PackagesError.of(404, { error: 'no such folder', code: 'no-route', values: {} })) };
    await expect(findArtifacts(refused, kinds(), () => NOW)).rejects.toThrow('This address has no route.');
  });

  test("are each package's flows, endpoints and mappings after its tab, its tests on its Artifacts, and the mappings of a folder that is no package, by path, each with its package or folder, a test named without its file's ending", async () => {
    const { state } = fakeStateOf({
      clones: [{ folder: 'orders', files: { 'flows/orders.yaml': FLOW, 'endpoints/in.yaml': ENDPOINT, 'tests/orders-test.yaml': TEST, 'tests/refund.test.yaml': 'schemaVersion: 1\nkind: test\nflow: orders\n', 'mappings/total.mapping.json': '{}' } }],
      plain: ['mappings'],
    });
    const found = await findArtifacts(fakePackagesApi(state), kinds(), () => NOW);
    const texts = textsIn('en');
    expect(found.map(({ name, path, kind, place, screen, trail }) => [name, path, say(texts, kind), place, screen.id, trail.map(({ id }) => id).join(' › ')])).toEqual([
      ['order-total', 'mappings/deep/order-total.mapping.json', 'Mapping', 'mappings', 'mapping:mappings/deep/order-total.mapping.json', 'packages › folder:mappings'],
      ['order-id-copy', 'mappings/order-id-copy.mapping.json', 'Mapping', 'mappings', 'mapping:mappings/order-id-copy.mapping.json', 'packages › folder:mappings'],
      ['in', 'orders/endpoints/in.yaml', 'Endpoint', 'orders', 'endpoint:orders/endpoints/in.yaml', 'packages › package:orders'],
      ['orders', 'orders/flows/orders.yaml', 'Flow', 'orders', 'flow:orders/flows/orders.yaml', 'packages › package:orders'],
      ['total', 'orders/mappings/total.mapping.json', 'Mapping', 'orders', 'mapping:orders/mappings/total.mapping.json', 'packages › package:orders'],
      ['orders-test', 'orders/tests/orders-test.yaml', 'Test', 'orders', 'package:orders', 'packages'],
      ['refund', 'orders/tests/refund.test.yaml', 'Test', 'orders', 'package:orders', 'packages'],
    ]);
  });

  test("open a test in its package's tab on its Artifacts, chosen in the tree, and a corpus mapping after its folder's tab", async () => {
    render({ clones: [{ folder: 'orders', files: { 'tests/orders-test.yaml': TEST } }], plain: ['mappings'] });
    await expect.element(page.getByRole('table', { name: 'Packages' })).toBeVisible();
    const search = page.getByRole('textbox', { name: 'Find a screen, a tab or an artifact' });
    await userEvent.keyboard('{Control>}k{/Control}');
    await search.fill('orders-test');
    await opened(page.getByRole('dialog', { name: 'Quick open' }).getByRole('button', { name: /^orders-test/ }));
    await page.getByRole('dialog', { name: 'Quick open' }).getByRole('button', { name: /^orders-test/ }).click();
    await expect.element(page.getByRole('heading', { level: 1, name: 'orders' })).toBeVisible();
    await expect.element(page.getByRole('tab', { name: /^Artifacts \(\d+\)$/ })).toHaveAttribute('aria-selected', 'true');
    const chosen = tree().getByRole('row').filter({ hasText: 'orders-test' });
    await expect.element(chosen).toHaveClass(/rail8-chosen/);
    await expect.element(page.getByText('New in tests/')).toBeVisible();

    await userEvent.keyboard('{Control>}k{/Control}');
    await search.fill('order-id');
    await userEvent.keyboard('{Enter}');
    await expect.element(page.getByText('The mapping editor of mappings/order-id-copy.mapping.json')).toBeVisible();
    const crumbs = page.getByRole('navigation', { name: 'Breadcrumb' }).getByRole('listitem');
    await expect.poll(() => crumbs.elements().map((crumb) => crumb.textContent)).toEqual(['Design', 'Packages', 'mappings', 'mapping mappings/order-id-copy.mapping.json']);
  });
});
