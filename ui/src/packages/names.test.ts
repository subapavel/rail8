import { describe, expect, test } from 'vitest';
import { textsIn } from '../language';
import type { Kind } from './api';
import type { Change } from './api';
import { filesOf, nameIn, phrasesOf, shownOf } from './names';

const en = textsIn('en');
const name = (path: string, kind: Kind) => nameIn(en, { path, kind });

describe('the name of an artifact', () => {
  test("is its file's name without its kind's ending", () => {
    expect(name('orders/flows/orders.yaml', 'flow')).toBe('orders');
    expect(name('orders/endpoints/in.yml', 'endpoint')).toBe('in');
    expect(name('orders/tests/orders.test.yaml', 'test')).toBe('orders');
    expect(name('orders/tests/legacy.yaml', 'test')).toBe('legacy');
    expect(name('orders/mappings/order-to-idoc.mapping.json', 'mapping')).toBe('order-to-idoc');
  });

  test('is its id when it has one', () => {
    expect(nameIn(en, { path: 'orders/flows/orders.yaml', kind: 'flow', id: 'orders-in' })).toBe('orders-in');
  });

  test("is a plain file's whole name", () => {
    expect(name('orders/fixtures/order-4711.xml', 'file')).toBe('order-4711.xml');
    expect(name('orders/notes.yaml', 'file')).toBe('notes.yaml');
  });

  test('names the settings of the package, its dependency versions and a folder by what they are', () => {
    expect(name('orders/package.yaml', 'package')).toBe('Package settings');
    expect(name('orders/package.lock', 'lock')).toBe('Dependency versions');
    expect(name('orders/billing/folder.yaml', 'folder')).toBe('Folder settings');
  });
});

describe('a list of artifacts', () => {
  const shown = (items: { path: string; kind: Kind }[]) =>
    [...shownOf(en, items).entries()].map(([path, { name, kind, folder, place, phrase }]) => [path, name, kind, folder, place, phrase]);

  test('shows each by its name and kind, with the folder that holds it when it is not at the top', () => {
    expect(
      shown([
        { path: 'orders/flows/orders.yaml', kind: 'flow' },
        { path: 'orders/tests/orders.test.yaml', kind: 'test' },
        { path: 'orders/package.lock', kind: 'lock' },
        { path: 'orders/fixtures/order-4711.xml', kind: 'file' },
        { path: 'orders/billing/invoices/invoice.yaml', kind: 'flow' },
      ]),
    ).toEqual([
      ['orders/flows/orders.yaml', 'orders', 'Flow', 'flows', 'orders in flows', 'Flow orders in flows'],
      ['orders/tests/orders.test.yaml', 'orders', 'Test', 'tests', 'orders in tests', 'Test orders in tests'],
      ['orders/package.lock', 'Dependency versions', 'Package', null, 'Dependency versions', 'Dependency versions'],
      ['orders/fixtures/order-4711.xml', 'order-4711.xml', 'Other', 'fixtures', 'order-4711.xml in fixtures', 'order-4711.xml in fixtures'],
      ['orders/billing/invoices/invoice.yaml', 'invoice', 'Flow', 'invoices', 'invoice in invoices', 'Flow invoice in invoices'],
    ]);
  });

  test('tells two that would read the same apart by the folders around theirs, and by their files in one folder', () => {
    expect(
      shown([
        { path: 'orders/billing/out/orders.yaml', kind: 'flow' },
        { path: 'orders/shipping/out/orders.yaml', kind: 'flow' },
        { path: 'orders/out/orders.yaml', kind: 'flow' },
        { path: 'orders/flows/in.yaml', kind: 'flow' },
        { path: 'orders/flows/in.yml', kind: 'flow' },
        { path: 'orders/flows/in.xsl', kind: 'file' },
      ]).map(([path, , , , place]) => [path, place]),
    ).toEqual([
      ['orders/billing/out/orders.yaml', 'orders in billing/out'],
      ['orders/shipping/out/orders.yaml', 'orders in shipping/out'],
      ['orders/out/orders.yaml', 'orders in out'],
      ['orders/flows/in.yaml', 'in.yaml in flows'],
      ['orders/flows/in.yml', 'in.yml in flows'],
      ['orders/flows/in.xsl', 'in.xsl in flows'],
    ]);
  });

  test("names a changed artifact by the id the package's artifacts give it, and a file they no longer hold by its file's name", () => {
    const change = (path: string, status: Change['status'], renamedFrom?: string): Change => ({ path, kind: 'flow', status, renamedFrom, index: 'clean', tag: null });
    const changes = [change('orders/flows/orders.yaml', 'modified'), change('orders/flows/gone.yaml', 'deleted'), change('orders/flows/new.yaml', 'renamed', 'orders/flows/old.yaml')];
    const artifacts = [
      { path: 'orders/flows/orders.yaml', kind: 'flow' as const, id: 'orders-in' },
      { path: 'orders/flows/new.yaml', kind: 'flow' as const, id: 'renamed-flow' },
    ];
    expect([...shownOf(en, filesOf(changes, artifacts)).values()].map(({ phrase }) => phrase)).toEqual([
      'Flow orders-in in flows',
      'Flow gone in flows',
      'Flow renamed-flow in flows',
      'Flow old in flows',
    ]);
    expect(phrasesOf(en, ['orders/flows/orders.yaml'], artifacts)).toBe('Flow orders-in in flows');
  });

  test('names paths in a sentence as the list names them, a path it lacks as a plain file', () => {
    const known = [
      { path: 'orders/flows/orders.yaml', kind: 'flow' as const },
      { path: 'orders/billing/orders.yaml', kind: 'flow' as const },
    ];
    expect(phrasesOf(en, ['orders/flows/orders.yaml', 'orders/notes.txt'], known)).toBe('Flow orders in flows, notes.txt');
  });
});
