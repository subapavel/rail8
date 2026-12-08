import type { Texts } from '../../language';
import type { RetryCondition } from '../api';
import type { Op } from './edit';
import type { FlowProblem, Path } from './types';

/** One entry of a send's `retryOn`: a condition its adapter offers, and the codes it retries when the condition takes codes. */
export interface RetryEntry {
  on: string;
  codes?: string;
}

/** The most entries a `retryOn` lists, and the longest its codes are. */
const MAX_ENTRIES = 16;
const MAX_CODES = 256;
const CODES = /^\d{1,9}(-\d{1,9})?(,\d{1,9}(-\d{1,9})?)*$/;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** The entry that lists `condition` as it is first chosen: a coded one with its default codes, else with all its codes. */
export const entryOf = (condition: RetryCondition): RetryEntry =>
  condition.coded ? { on: condition.name, codes: condition.defaultCodes ?? `${condition.min}-${condition.max}` } : { on: condition.name };

/** The default list of an adapter that offers `offered`: each condition on it, in the order declared. */
export const defaultsOf = (offered: readonly RetryCondition[]): RetryEntry[] => offered.filter((c) => c.byDefault).map(entryOf);

/** The conditions every one of `adapters` offers, each given by what it offers, in the order the first declares them. */
export function commonOf(adapters: readonly (readonly RetryCondition[])[]): RetryCondition[] {
  const [first = [], ...rest] = adapters;
  return first.filter((c) => rest.every((offered) => offered.some((o) => o.name === c.name)));
}

/** What is wrong with `codes` for `condition`, in `texts`' language, or null. */
function codesProblem({ t }: Texts, codes: unknown, condition: RetryCondition): string | null {
  if (codes === undefined || codes === '') return t('flows.retry.check.codes.missing');
  if (typeof codes !== 'string' || codes.length > MAX_CODES || !CODES.test(codes)) return t('flows.retry.check.codes.form');
  for (const part of codes.split(',')) {
    const [low, high = low] = part.split('-').map(Number) as [number, number?];
    if (low > high) return t('flows.retry.check.codes.order', { range: part });
    if (low < condition.min! || high > condition.max!) return t('flows.retry.check.codes.bounds', { min: String(condition.min), max: String(condition.max), codes: part });
  }
  return null;
}

/**
 * What is wrong with `value`, the `retryOn` at `at` of a send that may send with `adapters`, each by the name people call
 * it with the conditions it offers, in `texts`' language, as the node refuses it when the flow loads; and whether the
 * list can be shown as chips: it is absent, or a list of the conditions every adapter offers, each named once, codes
 * only on one that takes them. Wrong or missing codes of a coded condition are shown under them.
 */
export function checkRetryOn(texts: Texts, value: unknown, at: Path, adapters: readonly { name: string; offered: readonly RetryCondition[] }[]): { problems: FlowProblem[]; chips: boolean } {
  const { t } = texts;
  const none = adapters.find((a) => a.offered.length === 0);
  if (none !== undefined) return { problems: value === undefined ? [] : [{ path: at, message: t('flows.retry.check.offersNone', { adapter: none.name }) }], chips: false };
  if (value === undefined) return { problems: [], chips: true };
  if (!Array.isArray(value)) return { problems: [{ path: at, message: t('flows.check.list') }], chips: false };
  const problems: FlowProblem[] = [];
  let chips = true;
  const wrong = (path: Path, message: string, shape = true) => {
    problems.push({ path, message });
    if (shape) chips = false;
  };
  if (value.length > MAX_ENTRIES) wrong(at, t('flows.retry.check.many', { max: MAX_ENTRIES }));
  const seen = new Set<string>();
  value.forEach((entry, i) => {
    if (!isRecord(entry) || typeof entry.on !== 'string' || Object.keys(entry).some((k) => k !== 'on' && k !== 'codes')) {
      return wrong([...at, i], t('flows.retry.check.entry'));
    }
    const on = entry.on;
    for (const adapter of adapters) {
      const condition = adapter.offered.find((c) => c.name === on);
      if (condition === undefined) return wrong([...at, i, 'on'], t('flows.retry.check.unknown', { adapter: adapter.name, on }));
      if (seen.has(on)) return wrong([...at, i, 'on'], t('flows.retry.check.twice', { condition: condition.label }));
      if (!condition.coded) {
        if (entry.codes !== undefined) return wrong([...at, i, 'codes'], t('flows.retry.check.uncoded', { condition: condition.label }));
        continue;
      }
      const problem = codesProblem(texts, entry.codes, condition);
      if (problem !== null) return wrong([...at, i, 'codes'], problem, false);
    }
    seen.add(on);
  });
  return { problems, chips };
}

/**
 * The summary of `value`, the `retryOn` of a send whose adapter offers `offered`, a list the chips show, in `texts`'
 * language: the conditions it lists, by their labels, each coded one with its codes; that no fault is retried; or,
 * without a list, that the earlier rules hold.
 */
export function retrySummary(texts: Texts, offered: readonly RetryCondition[], value: readonly RetryEntry[] | undefined): string {
  const { t } = texts;
  if (value === undefined) return t('flows.retry.summary.earlier');
  if (value.length === 0) return t('flows.retry.summary.nothing');
  const named = value.map((e) => {
    const label = offered.find((c) => c.name === e.on)!.label;
    return e.codes === undefined ? label : `${label} ${e.codes}`;
  });
  return t('flows.retry.summary.on', { conditions: texts.intl.formatList(named, { type: 'conjunction' }) });
}

/**
 * The operations that go with a new receiver of the send at `step`, whose keys are `values`, on `adapter`, by its name in
 * `texts`' language and the conditions it offers (undefined while those are not known): a send that had no receiver gets
 * the adapter's default list; a send keeps a list the adapter takes, gets the adapter's default one for a list it
 * refuses, or loses its list when the adapter offers no condition; a send without a list that had a receiver keeps the
 * earlier rules.
 */
export function retryOnFor(
  texts: Texts,
  step: Path,
  values: Record<string, unknown>,
  hadReceiver: boolean,
  adapter: { name: string; offered: readonly RetryCondition[] } | undefined,
): Op[] {
  const path = [...step, 'retryOn'];
  if (adapter === undefined) return [];
  const { offered } = adapter;
  if (values.retryOn === undefined) return hadReceiver || offered.length === 0 ? [] : [{ op: 'add', path, value: defaultsOf(offered) }];
  if (checkRetryOn(texts, values.retryOn, path, [adapter]).problems.length === 0) return [];
  return offered.length === 0 ? [{ op: 'remove', path }] : [{ op: 'replace', path, value: defaultsOf(offered) }];
}
