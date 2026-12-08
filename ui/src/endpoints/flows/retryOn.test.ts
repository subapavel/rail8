import { describe, expect, it } from 'vitest';
import { textsIn } from '../../language';
import type { RetryCondition } from '../api';
import { edit } from './edit';
import { checkRetryOn, commonOf, defaultsOf, retryOnFor, retrySummary } from './retryOn';

const en = textsIn('en');

const condition = (name: string, label: string, extra: Partial<RetryCondition> = {}): RetryCondition => ({
  name,
  label,
  labelKey: `http.retry.${name}`,
  coded: false,
  min: null,
  max: null,
  byDefault: true,
  defaultCodes: null,
  ...extra,
});

/** The conditions the http adapter offers. */
const HTTP = [
  condition('connection', 'Connection failed'),
  condition('timeout', 'Timed out'),
  condition('status', 'Status code', { coded: true, min: 100, max: 599, defaultCodes: '429,500-599' }),
];

const http = [{ name: 'HTTP', offered: HTTP }];
const at = ['steps', 1, 'retryOn'];

describe('the default list of an adapter', () => {
  it('names each condition on its default list, a coded one with its default codes, in the order declared', () => {
    expect(defaultsOf(HTTP)).toEqual([{ on: 'connection' }, { on: 'timeout' }, { on: 'status', codes: '429,500-599' }]);
  });

  it('leaves out a condition not on it, and gives a coded one without default codes all its codes', () => {
    const offered = [condition('connection', 'Connection failed', { byDefault: false }), condition('status', 'Status code', { coded: true, min: 100, max: 599 })];
    expect(defaultsOf(offered)).toEqual([{ on: 'status', codes: '100-599' }]);
  });
});

describe('the conditions a send may list', () => {
  it('are those every adapter it may send with offers, in the order the first declares them', () => {
    expect(commonOf([HTTP, [HTTP[2]!, HTTP[0]!]]).map((c) => c.name)).toEqual(['connection', 'status']);
    expect(commonOf([HTTP])).toEqual(HTTP);
    expect(commonOf([])).toEqual([]);
  });
});

describe('the check of retryOn', () => {
  it('takes no list, an empty one and the default one, as chips', () => {
    for (const value of [undefined, [], defaultsOf(HTTP)]) expect(checkRetryOn(en, value, at, http)).toEqual({ problems: [], chips: true });
  });

  it('refuses a list on a send whose adapter offers no condition', () => {
    expect(checkRetryOn(en, [], at, [{ name: 'Direct call', offered: [] }])).toEqual({
      problems: [{ path: at, message: 'the adapter Direct call offers no retry condition' }],
      chips: false,
    });
    expect(checkRetryOn(en, undefined, at, [{ name: 'Direct call', offered: [] }])).toEqual({ problems: [], chips: false });
  });

  it('refuses what is no list of entries, a condition not offered or named twice, and codes on one that takes none', () => {
    const refused = (value: unknown) => checkRetryOn(en, value, at, http);
    expect(refused('connection')).toEqual({ problems: [{ path: at, message: 'must be a list' }], chips: false });
    expect(refused([{ on: 'timeout', after: 1 }])).toEqual({ problems: [{ path: [...at, 0], message: 'must be a condition, on, with its codes when it takes them' }], chips: false });
    expect(refused([{ on: 'reset' }])).toEqual({ problems: [{ path: [...at, 0, 'on'], message: 'the adapter HTTP offers no condition reset' }], chips: false });
    expect(refused([{ on: 'timeout' }, { on: 'timeout' }])).toEqual({ problems: [{ path: [...at, 1, 'on'], message: 'Timed out is listed twice' }], chips: false });
    expect(refused([{ on: 'timeout', codes: '1' }])).toEqual({ problems: [{ path: [...at, 0, 'codes'], message: 'Timed out takes no codes' }], chips: false });
    expect(refused(Array.from({ length: 17 }, () => ({ on: 'timeout' }))).problems[0]).toEqual({ path: at, message: 'lists more than 16 conditions' });
  });

  it('shows wrong codes under them, as chips', () => {
    const codes = (value: unknown) => checkRetryOn(en, [{ on: 'status', ...(value === undefined ? {} : { codes: value }) }], at, http);
    const under = (message: string) => ({ problems: [{ path: [...at, 0, 'codes'], message }], chips: true });
    expect(codes(undefined)).toEqual(under('name the codes, such as 429,500-599'));
    expect(codes('')).toEqual(under('name the codes, such as 429,500-599'));
    expect(codes('5xx')).toEqual(under('must be codes and ranges joined by commas, such as 429,500-599'));
    expect(codes('599-500')).toEqual(under('the range 599-500 ends below its start'));
    expect(codes('429,600')).toEqual(under('takes codes from 100 to 599, not 600'));
    expect(codes('429,500-599')).toEqual({ problems: [], chips: true });
  });

  it('checks a list against every adapter a send by prop may send with', () => {
    const narrow = [condition('status', 'Status code', { coded: true, min: 400, max: 499 })];
    expect(checkRetryOn(en, [{ on: 'status', codes: '500' }], at, [...http, { name: 'Other', offered: narrow }]).problems).toEqual([
      { path: [...at, 0, 'codes'], message: 'takes codes from 400 to 499, not 500' },
    ]);
    expect(checkRetryOn(en, [{ on: 'timeout' }], at, [...http, { name: 'Other', offered: narrow }]).problems).toEqual([
      { path: [...at, 0, 'on'], message: 'the adapter Other offers no condition timeout' },
    ]);
  });
});

describe('the summary of retryOn on a send', () => {
  it('names the conditions listed with their codes, or says the earlier rules hold, or that no fault is retried', () => {
    expect(retrySummary(en, HTTP, defaultsOf(HTTP))).toBe('Retries on: Connection failed, Timed out, and Status code 429,500-599');
    expect(retrySummary(en, HTTP, [])).toBe('Retries no fault');
    expect(retrySummary(en, HTTP, undefined)).toBe('Retries by the earlier rules');
  });
});

describe('what a new receiver of a send does to its retryOn', () => {
  const step = ['steps', 1];
  const http = { name: 'HTTP', offered: HTTP };
  const direct = { name: 'Direct call', offered: [] };
  it('gives a new send the default list of its adapter', () => {
    expect(retryOnFor(en, step, { type: 'to' }, false, http)).toEqual([{ op: 'add', path: [...step, 'retryOn'], value: defaultsOf(HTTP) }]);
    expect(retryOnFor(en, step, { type: 'to' }, false, direct)).toEqual([]);
  });

  it('keeps a list the new adapter takes, gives one it refuses its defaults, and takes it away when the adapter offers none', () => {
    const chosen = { type: 'to', endpoint: 'partner-a', retryOn: [{ on: 'status', codes: '503' }] };
    expect(retryOnFor(en, step, chosen, true, http)).toEqual([]);
    expect(retryOnFor(en, step, { ...chosen, retryOn: [] }, true, http)).toEqual([]);
    const other = { name: 'Queue', offered: [condition('full', 'Queue full')] };
    expect(retryOnFor(en, step, chosen, true, other)).toEqual([{ op: 'replace', path: [...step, 'retryOn'], value: [{ on: 'full' }] }]);
    expect(retryOnFor(en, step, chosen, true, direct)).toEqual([{ op: 'remove', path: [...step, 'retryOn'] }]);
  });

  it('writes the list in blocks, which the editor changes again, each on quoted so that no reader takes it for true', () => {
    const text = 'schemaVersion: 2\nkind: flow\nsteps:\n  - type: to\n    id: a00001\n';
    expect(edit(text, ...retryOnFor(en, ['steps', 0], { type: 'to' }, false, http))).toBe(
      'schemaVersion: 2\nkind: flow\nsteps:\n  - type: to\n    id: a00001\n    retryOn:\n      - "on": connection\n      - "on": timeout\n      - "on": status\n        codes: 429,500-599\n',
    );
  });

  it('leaves the earlier rules of a send that had a receiver, and every list while the adapter’s conditions are not known', () => {
    expect(retryOnFor(en, step, { type: 'to', adapter: 'sftp' }, true, http)).toEqual([]);
    expect(retryOnFor(en, step, { type: 'to' }, false, undefined)).toEqual([]);
  });
});
