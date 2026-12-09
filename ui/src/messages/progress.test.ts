import { describe, expect, it } from 'vitest';
import { textsIn } from '../language';
import type { Outcome, StepLabel, StepRecord } from './admin';
import { account, byAttempt, duration, latestState, mediaWords, nanosBetween, stepWords, type Row } from './progress';
import { labelWords } from '../stepLabels';

function step(attempt: number, n: number, outcome: Outcome = 'OK', error: string | null = null): StepRecord {
  return {
    step: n,
    attempt,
    path: n === 0 ? '' : `a0000${n}`,
    labels: n === 0 ? null : [{ name: `step-${n}`, type: 'xslt' }],
    outcome,
    error,
    startedAt: '2026-11-17T10:00:00Z',
    wallNanos: 1,
    cpuNanos: null,
    body: { hash: 'sha256:0', size: 0, kept: true },
  };
}

describe('byAttempt', () => {
  it('groups the steps by attempt, both in order', () => {
    const attempts = byAttempt([step(2, 0), step(1, 1), step(1, 0), step(2, 1)]);
    expect(attempts.map((a) => [a.attempt, a.steps.map((s) => s.step)])).toEqual([
      [1, [0, 1]],
      [2, [0, 1]],
    ]);
  });
});

describe('latestState', () => {
  it('is the failed step of the latest attempt', () => {
    const failed = step(2, 1, 'FAILED', 'partner refused');
    expect(latestState([step(1, 0), step(1, 1, 'FAILED', 'timeout'), step(2, 0), failed])).toEqual({ attempt: 2, outcome: 'FAILED', failed });
  });

  it('is OK once a later attempt went through, whatever an earlier one did', () => {
    expect(latestState([step(1, 0), step(1, 1, 'FAILED', 'timeout'), step(2, 0), step(2, 1)])).toEqual({ attempt: 2, outcome: 'OK', failed: null });
  });

  it('is FILTERED when a step of the latest attempt handed nothing on', () => {
    expect(latestState([step(1, 0), step(1, 1, 'FILTERED')])).toMatchObject({ outcome: 'FILTERED', failed: null });
  });

  it('is attempt 0 when nothing is recorded', () => {
    expect(latestState([])).toEqual({ attempt: 0, outcome: 'OK', failed: null });
  });
});

describe('duration', () => {
  it('picks the unit that reads best', () => {
    const en = textsIn('en');
    expect(duration(en, 0)).toBe('0 ns');
    expect(duration(en, 999)).toBe('999 ns');
    expect(duration(en, 1_500)).toBe('1.5 µs');
    expect(duration(en, 2_340_000)).toBe('2.3 ms');
    expect(duration(en, 3_210_000_000)).toBe('3.21 s');
    expect(duration(en, 12_345_000_000_000)).toBe('12345.00 s');
  });

  it('writes the number in the form of the language', () => {
    expect(duration(textsIn('cs'), 1_500)).toBe('1,5 µs');
    expect(duration(textsIn('de'), 3_210_000_000)).toBe('3,21 s');
  });
});

describe('nanosBetween', () => {
  it('reads the fraction of a second to the nanosecond, whatever its length', () => {
    expect(nanosBetween('2026-11-20T09:50:08Z', '2026-11-20T09:50:08.535050Z')).toBe(535_050_000);
    expect(nanosBetween('2026-11-20T09:50:08.535050Z', '2026-11-20T09:50:09.1Z')).toBe(564_950_000);
    expect(nanosBetween('2026-11-20T09:50:09.000000001Z', '2026-11-20T09:50:08Z')).toBe(-1_000_000_001);
  });
});

describe('stepWords', () => {
  const en = textsIn('en');
  const words = (n: number, labels: StepLabel[] | null) => stepWords(en, { step: n, labels });

  it('names the arrival in words, whatever it holds', () => {
    expect(words(0, null)).toBe('Arrival');
  });

  it('names a step by the name it had, a name with a slash as it is', () => {
    expect(words(2, [{ name: 'Set headers', type: 'xslt' }])).toBe('Set headers');
    expect(words(2, [{ name: 'XSLT A/B to Partner', type: 'xslt' }])).toBe('XSLT A/B to Partner');
  });

  it("names an unnamed step by its type's title, in the language shown", () => {
    expect(words(2, [{ name: null, type: 'xslt' }])).toBe('XSLT transformation');
    expect(words(2, [{ name: null, type: 'to' }])).toBe('Send to an endpoint');
    expect(stepWords(textsIn('de'), { step: 2, labels: [{ name: null, type: 'xslt' }] })).not.toBe('XSLT transformation');
  });

  it('names the calls a step ran inside, outermost first, an unnamed call by its process', () => {
    const chain: StepLabel[] = [
      { name: null, type: 'process', process: 'enrich' },
      { name: 'Customer data', type: 'process', process: 'customer' },
      { name: null, type: 'xslt' },
    ];
    expect(words(3, chain)).toBe('XSLT transformation (in process enrich › Customer data)');
  });

  it('names a way by its name, else its condition, else Otherwise', () => {
    expect(labelWords(en, { name: 'Domestic', way: 'when', when: 'cur = 1' })).toBe('Domestic');
    expect(labelWords(en, { name: null, way: 'when', when: "cur = 'CZK'" })).toBe("cur = 'CZK'");
    expect(labelWords(en, { name: null, way: 'otherwise' })).toBe('Otherwise');
  });

  it('counts only the calls of processes as where a step ran, never a router or its way', () => {
    const router: StepLabel = { name: 'By currency', type: 'route' };
    const way: StepLabel = { name: null, way: 'when', when: "cur = 'CZK'" };
    expect(words(4, [{ name: null, type: 'process', process: 'enrich' }, router, way, { name: null, type: 'xslt' }])).toBe('XSLT transformation (in process enrich)');
    expect(words(4, [router, way, { name: null, type: 'xslt' }])).toBe('XSLT transformation');
  });

  it('names a step the node keeps no labels for by its number', () => {
    expect(words(3, null)).toBe('Step 3');
  });

  it('names an unnamed step of a type the UI has no title for, such as a plugin\'s, by its number, never by its type', () => {
    expect(words(3, [{ name: null, type: 'acme.sign' }])).toBe('Step 3');
    expect(words(3, [{ name: null, type: 'process', process: 'enrich' }, { name: null, type: 'acme.sign' }])).toBe('Step 3 (in process enrich)');
  });
});

describe('account', () => {
  function at(attempt: number, n: number, name: string, startedAt: string, wallNanos: number): StepRecord {
    return { ...step(attempt, n), labels: n === 0 ? null : [{ name, type: 'xslt' }], startedAt, wallNanos };
  }

  /** A step's own name as these tests give it: the arrival as `ingress`. */
  const named = (s: StepRecord) => s.labels?.at(-1)?.name ?? 'ingress';

  /** The nanoseconds the rows of an account show: every wall time, every wait and the time of the steps not recorded. */
  const shown = (rows: Row[]) => rows.reduce((sum, r) => sum + (r.kind === 'step' ? r.step.wallNanos : r.nanos), 0);

  it('shows the wait of a saved message for a worker, and the rows with the other time add up to the duration', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08.535050Z', 0),
      at(1, 1, 'validate', '2026-11-20T09:50:08.554629Z', 2_200_000),
      at(1, 2, 'map', '2026-11-20T09:50:08.556850Z', 924_300),
      at(1, 3, 'send', '2026-11-20T09:50:08.557800Z', 4_300_000),
    ];
    const { attempts, otherNanos, totalNanos } = account(steps);
    // 09:50:08.557800 + 4.3 ms - 09:50:08.535050
    expect(totalNanos).toBe(27_050_000);
    const rows = attempts[0]!.rows;
    expect(rows.map((r) => (r.kind === 'step' ? named(r.step) : r.kind === 'wait' ? `wait ${r.reason} ${r.nanos}` : 'unrecorded'))).toEqual([
      'ingress',
      'wait worker 19579000',
      'validate',
      'map',
      'send',
    ]);
    expect(otherNanos).toBe(46_700);
    expect(shown(rows) + otherNanos).toBe(totalNanos);
  });

  it('shows no wait when every gap is under the threshold, and the sum still holds', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08.000000Z', 0),
      at(1, 1, 'validate', '2026-11-20T09:50:08.000050Z', 10_000_000),
      at(1, 2, 'send', '2026-11-20T09:50:08.010080Z', 5_000_000),
    ];
    const { attempts, otherNanos, totalNanos } = account(steps);
    expect(attempts[0]!.rows.every((r) => r.kind === 'step')).toBe(true);
    expect(totalNanos).toBe(15_080_000);
    expect(otherNanos).toBe(80_000);
    expect(shown(attempts[0]!.rows) + otherNanos).toBe(totalNanos);
  });

  it('shows a wait between steps of at least 1% of the duration and 100 µs', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08Z', 0),
      at(1, 1, 'validate', '2026-11-20T09:50:08.000010Z', 1_000_000),
      at(1, 2, 'send', '2026-11-20T09:50:08.003010Z', 7_000_000),
    ];
    const rows = account(steps).attempts[0]!.rows;
    expect(rows.filter((r) => r.kind === 'wait')).toEqual([{ kind: 'wait', reason: 'between', at: 1_010_000, nanos: 2_000_000 }]);
  });

  it('shows no wait under 100 µs, even when it is 1% of the duration or more', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08Z', 0),
      at(1, 1, 'validate', '2026-11-20T09:50:08.000060Z', 1_000_000),
      at(1, 2, 'send', '2026-11-20T09:50:08.001120Z', 2_000_000),
    ];
    const { attempts, otherNanos, totalNanos } = account(steps);
    expect(totalNanos).toBe(3_120_000);
    expect(attempts[0]!.rows.every((r) => r.kind === 'step')).toBe(true);
    expect(otherNanos).toBe(120_000);
  });

  it('always shows the wait before a retry, and the duration runs to the end of the latest attempt', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08Z', 0),
      at(1, 1, 'send', '2026-11-20T09:50:08.000010Z', 1_000_000),
      at(2, 1, 'send', '2026-11-20T09:50:08.001060Z', 1_000_000),
    ];
    const { attempts, otherNanos, totalNanos } = account(steps);
    expect(attempts.map((a) => a.attempt)).toEqual([1, 2]);
    expect(attempts[1]!.rows).toEqual([
      { kind: 'wait', reason: 'retry', at: 1_010_000, nanos: 50_000 },
      { kind: 'step', step: steps[2], at: 1_060_000 },
    ]);
    expect(totalNanos).toBe(2_060_000);
    expect(shown(attempts.flatMap((a) => a.rows)) + otherNanos).toBe(totalNanos);
  });

  it('places each row on the time of the message, from the start of its arrival', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08Z', 0),
      at(1, 1, 'validate', '2026-11-20T09:50:08.003Z', 1_000_000),
      at(1, 2, 'send', '2026-11-20T09:50:08.004Z', 2_000_000),
    ];
    expect(account(steps).attempts[0]!.rows.map((r) => [r.kind, r.at])).toEqual([
      ['step', 0],
      ['wait', 0],
      ['step', 3_000_000],
      ['step', 4_000_000],
    ]);
  });

  it('shows the steps that ran between two recorded steps as not recorded, with their time, however short', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08Z', 0),
      at(1, 1, 'validate', '2026-11-20T09:50:08.000010Z', 1_000_000),
      at(1, 4, 'send', '2026-11-20T09:50:08.001060Z', 1_000_000),
    ];
    const { attempts, otherNanos, totalNanos } = account(steps);
    const rows = attempts[0]!.rows;
    expect(rows[2]).toEqual({ kind: 'unrecorded', from: 2, to: 3, at: 1_010_000, nanos: 50_000 });
    expect(rows.map((r) => r.kind)).toEqual(['step', 'step', 'unrecorded', 'step']);
    expect(shown(rows) + otherNanos).toBe(totalNanos);
  });

  it('claims nothing about the steps before the first recorded step of the first attempt, as of a message a split made', () => {
    const steps = [at(1, 3, 'send', '2026-11-20T09:50:08Z', 1_000_000)];
    const { attempts, totalNanos } = account(steps);
    expect(attempts[0]!.rows).toEqual([{ kind: 'step', step: steps[0], at: 0 }]);
    expect(totalNanos).toBe(1_000_000);
  });

  it('claims nothing about the steps before the first recorded step of a later attempt', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08Z', 0),
      at(1, 1, 'send', '2026-11-20T09:50:08.000010Z', 1_000_000),
      at(2, 3, 'send', '2026-11-20T09:50:09Z', 1_000_000),
    ];
    expect(account(steps).attempts[1]!.rows.map((r) => r.kind)).toEqual(['wait', 'step']);
  });

  it('names the steps a later attempt ran before its first recorded step when it starts from the arrival', () => {
    const steps = [
      at(1, 0, 'ingress', '2026-11-20T09:50:08Z', 0),
      at(1, 1, 'send', '2026-11-20T09:50:08.000010Z', 1_000_000),
      at(2, 3, 'send', '2026-11-20T09:50:09Z', 1_000_000),
    ];
    const { attempts, otherNanos, totalNanos } = account(steps, 'arrival');
    // the time between the attempts holds the wait and the run of steps 1 and 2 of attempt 2
    expect(attempts[1]!.rows[0]).toEqual({ kind: 'wait', reason: 'retry', at: 1_010_000, nanos: 998_990_000, then: { from: 1, to: 2 } });
    expect(shown(attempts.flatMap((a) => a.rows)) + otherNanos).toBe(totalNanos);
    // a later attempt whose first recorded step is step 1 ran nothing before it
    expect(account(steps.map((s) => (s.attempt === 2 ? { ...s, step: 1 } : s)), 'arrival').attempts[1]!.rows[0]).not.toHaveProperty('then');
    // a message a split made starts its later attempts at the split, whose number the timeline does not know
    expect(account(steps, 'split').attempts[1]!.rows[0]).not.toHaveProperty('then');
  });

  it('is empty when nothing is recorded', () => {
    expect(account([])).toEqual({ attempts: [], otherNanos: 0, totalNanos: 0 });
  });
});

describe('mediaWords', () => {
  it('names JSON, XML and text by their kind, with or without parameters, and another type as it is', () => {
    const en = textsIn('en');
    expect(mediaWords(en, 'application/json')).toBe('JSON');
    expect(mediaWords(en, 'application/problem+json; charset=utf-8')).toBe('JSON');
    expect(mediaWords(en, 'application/xml')).toBe('XML');
    expect(mediaWords(en, 'text/xml')).toBe('XML');
    expect(mediaWords(en, 'application/soap+xml')).toBe('XML');
    expect(mediaWords(en, 'TEXT/PLAIN; charset=utf-8')).toBe('Text');
    expect(mediaWords(textsIn('ru'), 'text/plain')).toBe('Текст');
    expect(mediaWords(en, 'application/octet-stream')).toBe('application/octet-stream');
  });
});
