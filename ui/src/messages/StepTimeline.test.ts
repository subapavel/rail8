import { describe, expect, it } from 'vitest';
import { textsIn } from '../language';
import type { StepLabel } from './admin';
import { numbersWords, unrecordedWords, wayWords } from './StepTimeline';

describe('the words of rows that are not steps', () => {
  const en = textsIn('en');
  const router: StepLabel = { name: 'By currency', type: 'route' };
  const way = (name: string | null, kind: 'when' | 'otherwise' = 'when') => ({ path: 'w', labels: [router, { name, way: kind }], first: 0, end: 0 });

  it('writes step numbers in order as runs of consecutive ones, in a list of the language', () => {
    expect(numbersWords(en, [6])).toBe('6');
    expect(numbersWords(en, [2, 3])).toBe('2–3');
    expect(numbersWords(en, [2, 3, 4, 7, 9, 10])).toBe('2–4, 7, and 9–10');
  });

  it('says which steps were not recorded between which recorded ones, the ways not taken aside', () => {
    const row = { kind: 'unrecorded' as const, steps: [1, 4], before: 0, after: 5, at: 0, nanos: 2_000_000 };
    expect(unrecordedWords(en, row)).toBe('Steps 1 and 4 not recorded, between step 0 and step 5: 2.0 ms');
  });

  it('names the branches not taken, and the router whose branch taken is not recorded', () => {
    expect(wayWords(en, { kind: 'untaken', steps: [5, 6, 7, 8], ways: [way('EU'), way(null, 'otherwise')], at: 0 })).toBe(
      "Steps 5–8: branches EU and Otherwise, not taken by this message",
    );
    expect(wayWords(en, { kind: 'untaken', steps: [3], ways: [way('Domestic')], at: 0 })).toBe('Step 3: branch Domestic, not taken by this message');
    expect(wayWords(en, { kind: 'unknownWay', steps: [2, 3, 4, 5], router: { step: 1, labels: [router] }, at: 0 })).toBe(
      'Steps 2–5: not recorded which branch of By currency this message took',
    );
  });
});
