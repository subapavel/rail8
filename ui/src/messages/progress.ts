import type { Texts } from '../language';
import { labelWords } from '../stepLabels';
import type { ConnectionNames, Outcome, StepRecord, Timeline } from './admin';

/** The recorded steps of one attempt, in step order. */
export interface Attempt {
  attempt: number;
  steps: StepRecord[];
}

/** The steps grouped by attempt, the attempts in order and each one's steps in step order. */
export function byAttempt(steps: readonly StepRecord[]): Attempt[] {
  const groups = new Map<number, StepRecord[]>();
  for (const step of steps) groups.set(step.attempt, [...(groups.get(step.attempt) ?? []), step]);
  return [...groups.entries()]
    .sort(([a], [b]) => a - b)
    .map(([attempt, recorded]) => ({ attempt, steps: [...recorded].sort((a, b) => a.step - b.step) }));
}

/** Where the latest attempt of a message stands. */
export interface State {
  /** The latest attempt's number, 0 when nothing is recorded. */
  attempt: number;
  /** FAILED when a step of it failed, else FILTERED when one handed nothing on, else OK. */
  outcome: Outcome;
  /** The step of it that failed, else null. */
  failed: StepRecord | null;
}

/** The state of the latest attempt among `steps`. */
export function latestState(steps: readonly StepRecord[]): State {
  const latest = byAttempt(steps).at(-1);
  if (latest === undefined) return { attempt: 0, outcome: 'OK', failed: null };
  const failed = latest.steps.find((s) => s.outcome === 'FAILED') ?? null;
  const outcome = failed !== null ? 'FAILED' : latest.steps.some((s) => s.outcome === 'FILTERED') ? 'FILTERED' : 'OK';
  return { attempt: latest.attempt, outcome, failed };
}

/**
 * A duration in nanoseconds for people, its number in the form of `texts`' language: nanoseconds, microseconds,
 * milliseconds or seconds, whichever reads best.
 */
export function duration({ intl }: Texts, nanos: number): string {
  const digits = (value: number, fraction: number) =>
    intl.formatNumber(value, { minimumFractionDigits: fraction, maximumFractionDigits: fraction, useGrouping: false });
  if (nanos < 1_000) return `${digits(nanos, 0)} ns`;
  if (nanos < 1_000_000) return `${digits(nanos / 1_000, 1)} µs`;
  if (nanos < 1_000_000_000) return `${digits(nanos / 1_000_000, 1)} ms`;
  return `${digits(nanos / 1_000_000_000, 2)} s`;
}

/** What names a step: its number and its labels, from the outermost call of a local process to the step, null for none. */
export type Labelled = Pick<StepRecord, 'step' | 'labels'>;

/**
 * A step's words in their parts: its own, and those of the calls of the processes it ran inside, outermost first; a router
 * and its way that the step stands in are no calls. Step 0, the arrival, is named in words; a step the node keeps no labels
 * for, or whose labels give no words, by its number.
 */
function stepParts(texts: Texts, { step, labels }: Labelled): { own: string; calls: string[] } {
  if (step === 0) return { own: texts.t('messages.step.arrival'), calls: [] };
  const all = labels ?? [];
  const own = all.length === 0 ? null : labelWords(texts, all.at(-1)!);
  const calls = all.slice(0, -1).flatMap((label) => ('type' in label && label.type === 'process' ? [labelWords(texts, label)] : []));
  return {
    own: own ?? texts.t('messages.step.numbered', { step }),
    calls: calls.filter((call) => call !== null),
  };
}

/** The processes a step ran inside, as one name, outermost first; null for a step of the flow's own steps. */
export function processOf(texts: Texts, step: Labelled): string | null {
  const { calls } = stepParts(texts, step);
  return calls.length === 0 ? null : calls.join(' › ');
}

/** A step's own name as a screen shows it, in words of `texts`' language where it has no name of its own. */
export function ownStepWords(texts: Texts, step: Labelled): string {
  return stepParts(texts, step).own;
}

/** Where a step ran, in words: "in process …", or null for a step of the flow's own steps. */
export function processWords(texts: Texts, step: Labelled): string | null {
  const process = processOf(texts, step);
  return process === null ? null : texts.t('messages.step.process', { process });
}

/**
 * A step's name as a screen shows it on one line: its own name, with the process it ran inside in brackets when it ran
 * inside one.
 */
export function stepWords(texts: Texts, step: Labelled): string {
  const process = processOf(texts, step);
  const own = ownStepWords(texts, step);
  return process === null ? own : texts.t('messages.step.inProcess', { name: own, process });
}

const INSTANT = /^(.+T\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(Z|[+-]\d{2}:\d{2})$/;

function instant(iso: string): { millis: number; nanos: number } {
  const parts = INSTANT.exec(iso);
  if (parts === null) throw new Error(`not an ISO-8601 instant: ${iso}`); // untranslated: a fault of the code, which no screen shows
  return { millis: Date.parse(`${parts[1]}${parts[3]}`), nanos: Number((parts[2] ?? '').padEnd(9, '0')) };
}

/** The nanoseconds from the ISO-8601 instant `from` to `to`, negative when `to` is earlier; the fraction of a second is read to the nanosecond. */
export function nanosBetween(from: string, to: string): number {
  const a = instant(from);
  const b = instant(to);
  return (b.millis - a.millis) * 1_000_000 + (b.nanos - a.nanos);
}

/** Why a message waited before a step: saved after its arrival until a worker took it, before an attempt after the first, or between two steps. */
export type WaitReason = 'worker' | 'retry' | 'between';

/**
 * A row of an attempt's timeline, each at `at`, the nanoseconds from the start of the message's arrival: a recorded step;
 * the time from the end of the row before it to the start of the next step, which before a retry may also hold steps
 * `then` that the retry ran and did not record; or the steps `from` to `to` that ran but were not recorded, with the time
 * from the end of the recorded step before them to the start of the one after them.
 */
export type Row =
  | { kind: 'step'; step: StepRecord; at: number }
  | { kind: 'wait'; reason: WaitReason; at: number; nanos: number; then?: { from: number; to: number } }
  | { kind: 'unrecorded'; from: number; to: number; at: number; nanos: number };

/** A message's whole duration, row by row. */
export interface Account {
  /** The attempts in order, each with its steps in step order and the waits shown between them. */
  attempts: { attempt: number; rows: Row[] }[];
  /** The time no row shows: the total less every wall time, every wait shown and the time of the steps not recorded. */
  otherNanos: number;
  /** From the start of the arrival to the end of the step that started last, as the list of messages has it. */
  totalNanos: number;
}

/** The shortest wait shown between two steps, in nanoseconds; a wait shown is also at least 1% of the message's duration. */
export const WAIT_SHOWN_NANOS = 100_000;

/**
 * The rows of `steps` with the waits between them that matter: a wait before the first step of a later attempt always, any
 * other wait when it is at least {@link WAIT_SHOWN_NANOS} and 1% of the duration. Steps run in the order of their numbers,
 * so a number missing between two recorded steps of one attempt is a step that ran and was not recorded: it always has its
 * row. Of the steps before an attempt's first recorded step, only a later attempt that `startsAt` the arrival says
 * something: it runs from step 1, so its steps before the first recorded one ran and were not recorded, and the wait before
 * it holds them. Nothing is said of the first attempt's (a message a split made starts after its parent's step) nor of a
 * split's. The wall times, the waits, the time around the steps not recorded and the other time add up to the duration.
 */
export function account(steps: readonly StepRecord[], startsAt?: Timeline['attemptsStartAt']): Account {
  const attempts = byAttempt(steps);
  const ordered = attempts.flatMap((a) => a.steps);
  const arrival = ordered.find((s) => s.attempt === 1 && s.step === 0) ?? ordered[0];
  if (arrival === undefined) return { attempts: [], otherNanos: 0, totalNanos: 0 };
  const last = ordered.reduce((latest, s) => {
    const later = nanosBetween(latest.startedAt, s.startedAt);
    return later > 0 || (later === 0 && (s.attempt > latest.attempt || (s.attempt === latest.attempt && s.step > latest.step))) ? s : latest;
  });
  const totalNanos = Math.max(0, nanosBetween(arrival.startedAt, last.startedAt) + last.wallNanos);
  const threshold = Math.max(WAIT_SHOWN_NANOS, totalNanos / 100);
  const since = (step: StepRecord) => nanosBetween(arrival.startedAt, step.startedAt);

  let previous: StepRecord | undefined;
  let shown = 0;
  const rows = attempts.map(({ attempt, steps: recorded }) => {
    const out: Row[] = [];
    recorded.forEach((step, i) => {
      if (previous !== undefined) {
        const at = since(previous) + previous.wallNanos;
        const nanos = nanosBetween(previous.startedAt, step.startedAt) - previous.wallNanos;
        const retry = i === 0;
        if (!retry && step.step > previous.step + 1) {
          out.push({ kind: 'unrecorded', from: previous.step + 1, to: step.step - 1, at, nanos: Math.max(0, nanos) });
          shown += Math.max(0, nanos);
        } else if (retry && startsAt === 'arrival' && step.step > 1) {
          out.push({ kind: 'wait', reason: 'retry', at, nanos: Math.max(0, nanos), then: { from: 1, to: step.step - 1 } });
          shown += Math.max(0, nanos);
        } else if (nanos > 0 && (retry || nanos >= threshold)) {
          out.push({ kind: 'wait', reason: retry ? 'retry' : previous.step === 0 ? 'worker' : 'between', at, nanos });
          shown += nanos;
        }
      }
      out.push({ kind: 'step', step, at: since(step) });
      shown += step.wallNanos;
      previous = step;
    });
    return { attempt, rows: out };
  });
  return { attempts: rows, otherNanos: totalNanos - shown, totalNanos };
}

/**
 * A payload's media type as a person names it: "JSON" for `application/json` and any `+json` type, "XML" for
 * `application/xml`, `text/xml` and any `+xml` type, "Text" for `text/plain`, its parameters aside; another type as it is.
 */
export function mediaWords({ t }: Texts, contentType: string): string {
  const type = contentType.split(';', 1)[0]!.trim().toLowerCase();
  if (type === 'application/json' || type.endsWith('+json')) return t('messages.media.json');
  if (type === 'application/xml' || type === 'text/xml' || type.endsWith('+xml')) return t('messages.media.xml');
  if (type === 'text/plain') return t('messages.media.text');
  return contentType;
}

/**
 * A flow as a person names it: its title in its package's, such as "Orders in Demo", its title alone for a package of no
 * title, and "Removed flow" for one the node does not run, whose title is null or not known.
 */
export function flowTitled({ t }: Texts, title: string | null | undefined, packageTitle: string | null | undefined): string {
  if (title === null || title === undefined) return t('messages.flow.removed');
  return packageTitle === null || packageTitle === undefined ? title : t('messages.flowIn', { name: title, package: packageTitle });
}

/**
 * The connection a send went through, by its names: its own, its system's and the system's party's, each one removed
 * since marked so; "a connection not set in this environment" when the environment holds no such connection or its names
 * are not known.
 */
export function connectionWords({ t }: Texts, names: ConnectionNames | undefined): string {
  if (names === undefined || names.name === null) return t('messages.step.connectionNotSet');
  const name = names.removed ? t('messages.removed', { name: names.name }) : names.name;
  if (names.system === null) return t('messages.step.connection', { name });
  const system = names.system.removed ? t('messages.removed', { name: names.system.name }) : names.system.name;
  return names.party === null ? t('messages.step.connectionOf', { name, system }) : t('messages.step.connectionOfPartner', { name, system, partner: names.party.name });
}
