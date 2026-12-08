import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { freshId, isStepId, randomDraw } from './stepIds';

const repo = join(__dirname, '..', '..', '..', '..');

describe('a fresh step id, as the node makes it', () => {
  const file = join(repo, 'platform', 'core', 'src', 'test', 'resources', 'dev', 'rail8', 'core', 'flow', 'step-id-cases.json');
  const { cases } = JSON.parse(readFileSync(file, 'utf8')) as { cases: { name: string; taken: string[]; draws: number[]; id: string }[] };

  it.each(cases)('$name', ({ taken, draws, id }) => {
    const bounds: number[] = [];
    let next = 0;
    const made = freshId(new Set(taken), (bound) => {
      bounds.push(bound);
      return draws[next++]!;
    });
    expect(made).toBe(id);
    expect(next).toBe(draws.length);
    expect(bounds.filter((_, i) => i % 6 === 0).every((b) => b === 26)).toBe(true);
    expect(bounds.filter((_, i) => i % 6 !== 0).every((b) => b === 36)).toBe(true);
  });

  it('refuses a draw outside its bound', () => {
    expect(() => freshId(new Set(), () => 26)).toThrow();
    expect(() => freshId(new Set(), () => -1)).toThrow();
  });

  it('draws ids of the form, each below its bound', () => {
    const taken = new Set<string>();
    for (let i = 0; i < 500; i++) {
      const id = freshId(taken, randomDraw);
      expect(isStepId(id)).toBe(true);
      expect(taken.has(id)).toBe(false);
      taken.add(id);
    }
    for (const bound of [26, 36]) for (let i = 0; i < 200; i++) expect(randomDraw(bound)).toBeLessThan(bound);
  });

  it('knows an id by its form', () => {
    expect(['a00001', 'k3f9x2', 'zzzzzz'].every(isStepId)).toBe(true);
    expect(['A00001', '1a0000', 'a0000', 'a000001', 'a-0001', 7, undefined].some(isStepId)).toBe(false);
  });
});
