import { describe, expect, it } from 'vitest';
import { textsIn } from '../language';
import type { Outcome, Runs, StepLabel, StepRecord } from './admin';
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

  it("names a router's row by the router and the way it took", () => {
    const router: StepLabel = { name: 'By currency', type: 'route' };
    expect(words(1, [router, { name: 'Domestic', way: 'when' }])).toBe('By currency › Domestic');
    expect(words(1, [{ name: null, type: 'route' }, { name: null, way: 'otherwise' }])).toBe('Router › Otherwise');
    expect(words(3, [{ name: null, type: 'process', process: 'enrich' }, router, { name: null, way: 'when', when: "cur = 'EUR'" }])).toBe(
      "By currency › cur = 'EUR' (in process enrich)",
    );
    expect(words(1, [router])).toBe('By currency');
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
  const shown = (rows: Row[]) => rows.reduce((sum, r) => sum + (r.kind === 'step' ? r.step.wallNanos : 'nanos' in r ? r.nanos : 0), 0);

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
    expect(rows[2]).toEqual({ kind: 'unrecorded', steps: [2, 3], before: 1, after: 4, at: 1_010_000, nanos: 50_000 });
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
    expect(attempts[1]!.rows[0]).toEqual({ kind: 'wait', reason: 'retry', at: 1_010_000, nanos: 998_990_000, then: [1, 2] });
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

describe('account of a router with branches', () => {
  const all = { level: 'all', payload: 'keep' } as const;
  const router: StepLabel = { name: 'By currency', type: 'route' };
  // two ways of one name: only their paths and their numbers tell them apart
  const first = { path: 'w00001', labels: [router, { name: 'Domestic', way: 'when' as const }], first: 2, end: 4 };
  const second = { path: 'w00002', labels: [router, { name: 'Domestic', way: 'when' as const }], first: 4, end: 6 };
  const otherwise = { path: 'w00003', labels: [router, { name: null, way: 'otherwise' as const }], first: 6, end: 6 };
  const runs = (attempts: number[] = [1]): Runs => ({
    packageVersion: '1.0.0',
    commit: 'c'.repeat(40),
    recording: all,
    steps: [
      { step: 0, path: '', labels: null, recording: all },
      { step: 1, path: 'r00001', labels: [router], recording: all, ways: [first, second, otherwise] },
      ...[2, 3, 4, 5, 6].map((n) => ({ step: n, path: `a0000${n}`, labels: [{ name: `step-${n}`, type: 'xslt' }], recording: all })),
    ],
    attempts,
  });

  /** Step `n` of attempt 1, recorded under `path`, `n` microseconds after the arrival. */
  function row(n: number, path = `a0000${n}`, outcome: Outcome = 'OK', attempt = 1): StepRecord {
    return { ...step(attempt, n, outcome), path, startedAt: `2026-11-20T09:50:08.${String(n).padStart(6, '0')}Z`, wallNanos: 100 };
  }

  /** The rows of attempt `attempt` in short: a step's number, the numbers of the rows that are not steps, by their kind. */
  const short = (rows: Row[]) =>
    rows.map((r) => (r.kind === 'step' ? r.step.step : r.kind === 'wait' ? `wait ${r.then?.join(',') ?? ''}` : `${r.kind} ${r.steps.join(',')}`));

  it('shows the steps of the ways not taken as not on its way, never as not recorded, whichever of two ways of one name it took', () => {
    const tookSecond = account([row(0, ''), row(1, 'w00002'), row(4), row(5), row(6)], 'arrival', runs());
    expect(short(tookSecond.attempts[0]!.rows)).toEqual([0, 1, 'untaken 2,3', 4, 5, 6]);
    expect(tookSecond.attempts[0]!.rows[2]).toMatchObject({ ways: [first] });
    const tookFirst = account([row(0, ''), row(1, 'w00001'), row(2), row(3), row(6)], 'arrival', runs());
    expect(short(tookFirst.attempts[0]!.rows)).toEqual([0, 1, 2, 3, 'untaken 4,5', 6]);
    expect(tookFirst.attempts[0]!.rows[4]).toMatchObject({ ways: [second] });
  });

  it('places the steps of the way taken by their numbers when the router is not recorded, and tells them from the ways not taken', () => {
    const { attempts, otherNanos, totalNanos } = account([row(0, ''), row(5, 'a00005', 'FAILED')], 'arrival', runs());
    const rows = attempts[0]!.rows;
    expect(short(rows)).toEqual([0, 'unrecorded 1,4', 'untaken 2,3', 5]);
    expect(rows[1]).toMatchObject({ before: 0, after: 5 });
    expect(rows.reduce((sum, r) => sum + (r.kind === 'step' ? r.step.wallNanos : 'nanos' in r ? r.nanos : 0), 0) + otherNanos).toBe(totalNanos);
  });

  it('says the steps of the way taken were not recorded when only the decision and the last step are', () => {
    expect(short(account([row(0, ''), row(1, 'w00002'), row(6)], 'arrival', runs()).attempts[0]!.rows)).toEqual([0, 1, 'untaken 2,3', 'unrecorded 4,5', 6]);
  });

  it('says it is not recorded which way the message took when neither the decision nor a step of its ways is', () => {
    const rows = account([row(0, ''), row(6, 'a00006', 'FAILED')], 'arrival', runs()).attempts[0]!.rows;
    expect(short(rows)).toEqual([0, 'unrecorded 1', 'unknownWay 2,3,4,5', 6]);
    expect(rows[2]).toMatchObject({ router: { step: 1, labels: [router] } });
  });

  it('marks a router nested in a way not taken with that way, and one in the way taken by its own way', () => {
    const inner: StepLabel = { name: 'By country', type: 'route' };
    const nested = runs();
    // way 1 holds step 2, a router whose ways hold step 3 and step 4; way 2 holds step 5
    nested.steps[1]!.ways = [{ ...first, end: 5 }, { ...second, first: 5 }, otherwise];
    nested.steps[2] = {
      ...nested.steps[2]!,
      labels: [router, first.labels[1]!, inner],
      ways: [
        { path: 'w00011', labels: [inner, { name: 'Home', way: 'when' }], first: 3, end: 4 },
        { path: 'w00012', labels: [inner, { name: 'Abroad', way: 'when' }], first: 4, end: 5 },
      ],
    };
    expect(short(account([row(0, ''), row(1, 'w00002'), row(5), row(6)], 'arrival', nested).attempts[0]!.rows)).toEqual([0, 1, 'untaken 2,3,4', 5, 6]);
    // at the level ends: the inner router's way not taken and the outer router's are rows of their own
    const ends = account([row(0, ''), row(1, 'w00001'), row(2, 'w00011'), row(6)], 'arrival', nested).attempts[0]!.rows;
    expect(short(ends)).toEqual([0, 1, 2, 'unrecorded 3', 'untaken 4', 'untaken 5', 6]);
    expect(ends.slice(4, 6)).toMatchObject([{ ways: [nested.steps[2]!.ways![1]] }, { ways: [nested.steps[1]!.ways![1]] }]);
    const deep = account([row(0, ''), row(1, 'w00001'), row(2, 'w00012'), row(4), row(6)], 'arrival', nested).attempts[0]!.rows;
    expect(short(deep)).toEqual([0, 1, 2, 'untaken 3', 4, 'untaken 5', 6]);
    expect(deep[3]).toMatchObject({ ways: [nested.steps[2]!.ways![0]] });
  });

  it('leaves the ways not taken out of the steps a later attempt ran before its first recorded step', () => {
    const steps = [row(0, ''), row(1, 'w00002'), row(4, 'a00004', 'FAILED'), row(5, 'a00005', 'OK', 2)];
    expect(account(steps, 'arrival', runs([1, 2])).attempts[1]!.rows[0]).toMatchObject({ kind: 'wait', reason: 'retry', then: [1, 4] });
  });

  // The node keeps the ways of the version it runs now only: an attempt of a deploy with no origin, or one that ran before
  // a redeploy, still counts the steps of the ways it did not take as not recorded.
  it('counts every missing number as not recorded in an attempt that did not run the flow the node runs now', () => {
    expect(short(account([row(0, ''), row(1, 'w00002'), row(6)], 'arrival', runs([])).attempts[0]!.rows)).toEqual([0, 1, 'unrecorded 2,3,4,5', 6]);
    const redeployed = account([row(0, ''), row(1, 'w00002'), row(6, 'a00006', 'FAILED'), row(1, 'w00002', 'OK', 2), row(6, 'a00006', 'OK', 2)], 'arrival', runs([2]));
    expect(redeployed.attempts.map((a) => short(a.rows))).toEqual([
      [0, 1, 'unrecorded 2,3,4,5', 6],
      [1, 'untaken 2,3', 'unrecorded 4,5', 6],
    ]);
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
