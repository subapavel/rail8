import { describe, expect, test } from 'vitest';
import { textsIn } from '../language';
import { userWords } from './parts';

describe('a user of a secret in words', () => {
  test('names a flow and a draining flow by their names and their packages, never by a key that joins them', () => {
    const en = textsIn('en');
    expect(userWords(en, { kind: 'flow', id: 'orders/order-in', kinds: [] })).toBe('Flow order-in in orders');
    expect(userWords(en, { kind: 'drain', id: 'billing/invoice-out', kinds: [] })).toBe('Draining flow invoice-out in billing');
    expect(userWords(textsIn('cs'), { kind: 'flow', id: 'orders/order-in', kinds: [] })).toBe('Tok order-in v balíčku orders');
  });

  test('names a flow of no package by its name alone', () => {
    expect(userWords(textsIn('en'), { kind: 'flow', id: 'order-in', kinds: [] })).toBe('Flow order-in');
  });

  test('names a connection by its name, its system and its system\'s partner, never by the key that joins them', () => {
    const en = textsIn('en');
    expect(userWords(en, { kind: 'connection', id: 'erp/rest', kinds: [] })).toBe('Connection rest of erp');
    expect(userWords(en, { kind: 'connection', id: 'acme/erp/rest', kinds: [] })).toBe('Connection rest of erp (acme)');
    expect(userWords(textsIn('cs'), { kind: 'connection', id: 'acme/erp/rest', kinds: [] })).toBe('Connection rest, System erp (acme)');
  });
});
