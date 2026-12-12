import { describe, expect, test } from 'vitest';
import { parseLog, parseStatus } from './git.ts';

const ID = 'a'.repeat(40);
const PARENT = 'b'.repeat(40);

test('a line feed inside a path stays in its NUL-delimited status record', () => {
  const record = (name: string) => `1 .D N... 100644 100644 000000 ${ID} ${ID} ${name}\0`;
  expect(parseStatus(record('a\nb.yaml') + record('c.yaml')).entries).toEqual([
    { kind: 'ordinary', xy: '.D', path: 'a\nb.yaml' },
    { kind: 'ordinary', xy: '.D', path: 'c.yaml' },
  ]);
});

describe('the output of git log, read', () => {
  // git 2.45 and later write a time in UTC as Z, older ones as +00:00
  test.each([
    ['2026-11-24T05:00:45Z', '2026-11-24T05:00:45+00:00'],
    ['2026-11-24T05:00:45+00:00', '2026-11-24T05:00:45+00:00'],
    ['2026-11-24T10:30:45+05:30', '2026-11-24T10:30:45+05:30'],
    ['2026-11-24T00:00:45-05:00', '2026-11-24T00:00:45-05:00'],
  ])('a commit git dates %s is answered at %s', (written, answered) => {
    expect(parseLog(`${ID}\0${PARENT}\0Seed Author\0${written}\0second`)).toEqual([
      { id: ID, parents: [PARENT], subject: 'second', author: 'Seed Author', at: answered },
    ]);
  });
});
