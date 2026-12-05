import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, test } from 'vitest';
import { freeSlug, MAX_TITLE, slug, titleRule } from './titles';

const schemas = join(__dirname, '..', '..', 'platform', 'schemas', 'src', 'main', 'resources', 'schemas');

describe('a title', () => {
  test('holds 1 to 100 characters, counted as code points', () => {
    expect(titleRule('Orders')).toBeNull();
    expect(titleRule('📦'.repeat(100))).toBeNull();
    expect(titleRule('📦'.repeat(101))).toBe('long');
    expect(titleRule('')).toBe('empty');
  });

  test('has no space at either end and no control or format character', () => {
    expect(titleRule(' Orders')).toBe('spaces');
    expect(titleRule('Orders ')).toBe('spaces');
    expect(titleRule('Orders\tin')).toBe('hidden');
    expect(titleRule('Orders\u200bin')).toBe('hidden');
    expect(titleRule('Orders  in')).toBeNull();
  });

  test.each(['flow', 'package'])('is held to the rule the %s schema holds it to', (kind) => {
    const schema = JSON.parse(readFileSync(join(schemas, `${kind}.schema.json`), 'utf8')) as { required: string[]; properties: { title: { minLength: number; maxLength: number; pattern: string } } };
    const { minLength, maxLength, pattern } = schema.properties.title;
    expect(schema.required).toContain('title');
    expect([minLength, maxLength]).toEqual([1, MAX_TITLE]);
    const matches = new RegExp(pattern, 'u');
    const samples = ['Orders', 'Orders  in', 'Zahlungen für Österreich', ' Orders', 'Orders ', '\u00a0Orders', 'Orders\u3000', 'Orders\tin', 'Orders\nin', 'Orders\u200bin', 'Orders\u00adin', '\ud800'];
    for (const title of samples) expect(matches.test(title), JSON.stringify(title)).toBe(titleRule(title) === null);
  });
});

describe('the slug of a title', () => {
  test('keeps letters and digits without their marks, lower case, a hyphen for each run of anything else', () => {
    expect(slug('Objednávky z e-shopu')).toBe('objednavky-z-e-shopu');
    expect(slug('  Orders / Refunds!  ')).toBe('orders-refunds');
    expect(slug('ＯＲＤＥＲＳ')).toBe('orders');
  });

  test('starts with x- when it would not start with a letter, and holds at most 40 characters without a hyphen at its end', () => {
    expect(slug('2024 orders')).toBe('x-2024-orders');
    expect(slug('Заказы')).toBe('x');
    expect(slug(`${'a'.repeat(39)} b`)).toBe('a'.repeat(39));
  });

  test('is made free of the ids taken with -2, -3 and on, cut so that it stays within 40 characters', () => {
    expect(freeSlug('Orders', new Set())).toBe('orders');
    expect(freeSlug('Orders', new Set(['orders', 'orders-2']))).toBe('orders-3');
    expect(freeSlug('a'.repeat(50), new Set(['a'.repeat(40)]))).toBe(`${'a'.repeat(38)}-2`);
  });
});
