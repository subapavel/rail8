import { Flex, theme, Tooltip, Typography } from 'antd';
import type { CSSProperties } from 'react';
import { say, useText, type Message, type Texts } from '../language';
import { StateTag } from '../rows';
import type { Outcome, Recording, Runs } from './admin';
import { duration, INGRESS, stepWords, type Account, type Row, type WaitReason } from './progress';

/** The points of the axis, as parts of the message's duration. */
const TICKS = [0, 0.25, 0.5, 0.75, 1];

/**
 * The names of steps `from` to `to` of `attempt`, from the flow as the node runs it now, each as {@link stepWords} shows
 * it; null unless that attempt ran this version of the flow and the flow has each of those steps.
 */
export function stepNames(texts: Texts, runs: Runs | null | undefined, attempt: number, from: number, to: number): string[] | null {
  if (!runs?.attempts.includes(attempt)) return null;
  const names: string[] = [];
  for (let n = from; n <= to; n++) {
    const known = runs.steps.find((s) => s.step === n);
    if (known === undefined) return null;
    names.push(stepWords(texts, known.name));
  }
  return names;
}

/**
 * The words of a row that is not a step: its wait, with the steps a retry ran and did not record in it; or the steps that
 * ran and were not recorded. The steps are named when `names` gives their names.
 */
export function spanWords(texts: Texts, row: Exclude<Row, { kind: 'step' }>, waits: Record<WaitReason, Message>, names: string[] | null = null): string {
  if (row.kind === 'unrecorded') return texts.t('messages.unrecorded.steps', { count: row.to - row.from + 1, from: row.from, to: row.to });
  const label = say(texts, waits[row.reason]);
  if (row.then === undefined) return label;
  const { from, to } = row.then;
  const values = { label, count: to - from + 1, from, to };
  return names === null ? texts.t('messages.unrecorded.retry', values) : texts.t('messages.unrecorded.retryNamed', { ...values, names: texts.intl.formatList(names) });
}

/**
 * The words of steps that were not recorded with the time between the recorded steps around them, which is all that is
 * known of them, named when `names` gives their names.
 */
export function unrecordedWords(texts: Texts, row: Extract<Row, { kind: 'unrecorded' }>, names: string[] | null = null): string {
  const values = { count: row.to - row.from + 1, from: row.from, to: row.to, before: row.from - 1, after: row.to + 1, took: duration(texts, row.nanos) };
  return names === null ? texts.t('messages.unrecorded.between', values) : texts.t('messages.unrecorded.betweenNamed', { ...values, names: texts.intl.formatList(names) });
}

/** The steps a row says were not recorded, as from and to, or null when it says none. */
const unrecordedOf = (row: Row): { from: number; to: number } | null => (row.kind === 'unrecorded' ? row : row.kind === 'wait' ? (row.then ?? null) : null);

/**
 * The words of why steps were not recorded: the flow's recording named when it does not record every step, every attempt
 * with such steps ran the version the node runs now and each of those steps runs under the flow's own recording; otherwise
 * the recording settings unnamed.
 */
function whyWords(texts: Texts, accounted: Account, runs: Runs | null | undefined): string {
  const level = runs?.recording.level === 'all' ? undefined : runs?.recording.level;
  const named = accounted.attempts.every(({ attempt, rows }) =>
    rows.every((row) => {
      const steps = unrecordedOf(row);
      if (steps === null) return true;
      if (!runs?.attempts.includes(attempt)) return false;
      for (let n = steps.from; n <= steps.to; n++) if (runs.steps.find((s) => s.step === n)?.recording.level !== level) return false;
      return true;
    }),
  );
  return named && level !== undefined ? texts.t('messages.unrecorded.whyLevel', { level }) : texts.t('messages.unrecorded.why');
}

interface StepTimelineProps {
  accounted: Account;
  /** The word of each reason a message waited. */
  waits: Record<WaitReason, Message>;
  /** The word of each outcome of a step. */
  outcomes: Record<Outcome, Message>;
  /** The flow as the node runs it now, null when it is not deployed there, absent when the node does not tell. */
  runs?: Runs | null;
}

/**
 * A message's rows on a time axis, like a browser's network panel: each attempt under the one before on an axis of its
 * own, the wait before a retry as a line between them, and in an attempt one bar per step, per wait and per run of steps
 * that were not recorded, from where it starts to where it ends. A step's bar has
 * the colour of a step, of an error when the step failed, or of quiet text when it handed nothing on; a wait's bar is a
 * fill, and steps not recorded have an outline over the time between the recorded steps around them. Each row names
 * itself, says its outcome when it did not go through, and its duration; it is reached with the keyboard, and its tooltip
 * and its label say where it starts and how long it takes, or for steps not recorded the time between the recorded steps
 * around them. The first attempt's axis starts at the arrival, or at its first recorded step when that is not the
 * arrival, a later one's at its first step; a line under the rows says why steps were not recorded when some were not.
 * With the flow as the node runs it now, a line above the attempts gives its steps and its recording, the steps that record
 * by settings of their own, and which attempts ran that version when not all did and that is known; steps not recorded
 * by an attempt that ran it are named, and the recording that left them out too when it is the flow's own.
 */
export function StepTimeline({ accounted, waits, outcomes, runs }: StepTimelineProps) {
  const texts = useText();
  const { t } = texts;
  const { token } = theme.useToken();
  const first = accounted.attempts[0]?.rows[0];
  const arrival = first?.kind === 'step' && first.step.step === 0;
  const unrecorded = accounted.attempts.some((a) => a.rows.some((r) => unrecordedOf(r) !== null));
  const ran = runs ? accounted.attempts.filter(({ attempt }) => runs.attempts.includes(attempt)).map(({ attempt }) => attempt) : [];
  const same = (a: Recording, b: Recording) => a.level === b.level && a.payload === b.payload;
  // the steps, the arrival among them, that run under a recording of their own rather than the flow's
  const own = runs ? runs.steps.filter((s) => !same(s.recording, runs.recording)) : [];
  const several = accounted.attempts.length > 1;
  const colours: Record<Outcome, string> = { OK: token.colorPrimary, FAILED: token.colorError, FILTERED: token.colorTextQuaternary };

  /** The words of `row` and what its line shows: its name, its outcome when it did not go through, its duration and its bar. */
  function described(row: Row, start: number, attempt: number) {
    const at = duration(texts, row.at - start);
    if (row.kind === 'step') {
      const { step } = row;
      const ingress = step.name === INGRESS;
      const outcome = say(texts, outcomes[step.outcome]);
      const took = duration(texts, step.wallNanos);
      return {
        label: ingress
          ? t('messages.timeline.ingress', { step: step.step, at })
          : t('messages.timeline.step', { step: step.step, name: stepWords(texts, step.name), outcome, at, took }),
        name: (
          <>
            <Typography.Text type="secondary">{step.step}</Typography.Text> {stepWords(texts, step.name)}
          </>
        ),
        tag: step.outcome === 'OK' ? null : <StateTag status={step.outcome === 'FAILED' ? 'error' : 'default'} text={outcome} />,
        took: ingress ? '-' : took,
        bar: { nanos: step.wallNanos, outcome: step.outcome as Outcome | undefined, style: { background: colours[step.outcome] } as CSSProperties },
      };
    }
    const words = spanWords(texts, row, waits);
    const timed = row.nanos > 0;
    if (row.kind === 'unrecorded') {
      // only an outline, which the class of the bar draws, over the time between the recorded steps around them
      return {
        label: unrecordedWords(texts, row, stepNames(texts, runs, attempt, row.from, row.to)),
        name: <Typography.Text type="secondary">{words}</Typography.Text>,
        tag: null,
        took: '-',
        bar: timed ? { nanos: row.nanos, outcome: undefined, style: {} } : null,
      };
    }
    return {
      label: t('messages.timeline.span', { label: words, at, took: duration(texts, row.nanos) }),
      name: words,
      tag: null,
      took: duration(texts, row.nanos),
      bar: { nanos: row.nanos, outcome: undefined, style: { background: token.colorFill } as CSSProperties },
    };
  }

  return (
    <Flex vertical gap="middle">
      {runs && (
        <Flex vertical>
          <Typography.Text type="secondary">
            {t('messages.runs.now', { count: runs.steps.filter((s) => s.step > 0).length, level: runs.recording.level, payload: runs.recording.payload })}
          </Typography.Text>
          {own.length > 0 && (
            <Typography.Text type="secondary">
              {t('messages.runs.own', { count: own.length, list: texts.intl.formatList(own.map((s) => `${s.step} ${stepWords(texts, s.name)}`)) })}
            </Typography.Text>
          )}
          {runs.commit !== null && ran.length < accounted.attempts.length && (
            <Typography.Text type="secondary">{t('messages.runs.attempts', { count: ran.length, list: texts.intl.formatList(ran.map(String)) })}</Typography.Text>
          )}
        </Flex>
      )}
      {accounted.attempts.map(({ attempt, rows }) => {
        const retry = rows[0]?.kind === 'wait' && rows[0].reason === 'retry' ? rows[0] : null;
        const drawn = retry === null ? rows : rows.slice(1);
        const start = drawn[0]?.at ?? 0;
        const end = Math.max(start, ...drawn.map((r) => r.at + (r.kind === 'step' ? r.step.wallNanos : r.nanos)));
        const span = Math.max(end - start, 1);
        const part = (nanos: number) => `${((Math.min(Math.max(nanos, 0), span) / span) * 100).toFixed(3)}%`;
        const since = attempt > 1 ? 'attempt' : arrival ? 'arrival' : 'first';
        return (
          <Flex key={attempt} vertical gap="small">
            {several && <Typography.Text strong>{t('messages.attempt', { attempt })}</Typography.Text>}
            {retry && (
              <Typography.Text type="secondary">
                {t('messages.timeline.retry', {
                  label: spanWords(texts, retry, waits, retry.then ? stepNames(texts, runs, attempt, retry.then.from, retry.then.to) : null),
                  took: duration(texts, retry.nanos),
                })}
              </Typography.Text>
            )}
            <div className="rail8-timeline-row" aria-hidden>
              <Typography.Text type="secondary">{t('messages.timeline.axis', { since })}</Typography.Text>
              <div className="rail8-timeline-track">
                {TICKS.map((tick) => (
                  <Typography.Text key={tick} type="secondary" className="rail8-timeline-tick" style={{ left: `${tick * 100}%` }}>
                    {duration(texts, Math.round((end - start) * tick))}
                  </Typography.Text>
                ))}
              </div>
              <span />
            </div>
            <ol className="rail8-timeline" aria-label={t('messages.timeline.attempt', { attempt })}>
              {drawn.map((row, i) => {
                const { label, name, tag, took, bar } = described(row, start, attempt);
                return (
                  <Tooltip key={row.kind === 'step' ? `step-${row.step.step}-${i}` : `${row.kind}-${i}`} title={label} trigger={['hover', 'focus']}>
                    <li className="rail8-timeline-row" tabIndex={0} aria-label={label}>
                      <Flex gap="small" align="center" className="rail8-timeline-name">
                        <span className="rail8-ellipsis">{name}</span>
                        {tag}
                      </Flex>
                      <div className="rail8-timeline-track">
                        {bar && (
                          <div
                            className={row.kind === 'unrecorded' ? 'rail8-timeline-bar rail8-timeline-unrecorded' : 'rail8-timeline-bar'}
                            data-outcome={bar.outcome}
                            style={{ ...bar.style, left: part(row.at - start), width: `max(${token.lineWidthBold}px, ${part(bar.nanos)})`, borderRadius: token.borderRadiusXS }}
                          />
                        )}
                      </div>
                      <span className="rail8-timeline-took">{took}</span>
                    </li>
                  </Tooltip>
                );
              })}
            </ol>
          </Flex>
        );
      })}
      {unrecorded && <Typography.Text type="secondary">{whyWords(texts, accounted, runs)}</Typography.Text>}
    </Flex>
  );
}
