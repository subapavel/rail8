import { Flex, theme, Tooltip, Typography } from 'antd';
import type { CSSProperties } from 'react';
import { say, useText, type Message, type Texts } from '../language';
import { StateTag } from '../rows';
import type { Outcome } from './admin';
import { duration, INGRESS, type Account, type Row, type WaitReason } from './progress';

/** The points of the axis, as parts of the message's duration. */
const TICKS = [0, 0.25, 0.5, 0.75, 1];

/** The words of a row that is not a step: its wait, or the steps that ran and were not recorded. */
export function spanWords(texts: Texts, row: Exclude<Row, { kind: 'step' }>, waits: Record<WaitReason, Message>): string {
  if (row.kind === 'wait') return say(texts, waits[row.reason]);
  return texts.t('messages.unrecorded.steps', { count: row.to - row.from + 1, from: row.from, to: row.to });
}

/** The words of steps that were not recorded with the time between the recorded steps around them, which is all that is known of them. */
export function unrecordedWords(texts: Texts, row: Extract<Row, { kind: 'unrecorded' }>): string {
  return texts.t('messages.unrecorded.between', {
    count: row.to - row.from + 1,
    from: row.from,
    to: row.to,
    before: row.from - 1,
    after: row.to + 1,
    took: duration(texts, row.nanos),
  });
}

interface StepTimelineProps {
  accounted: Account;
  /** The word of each reason a message waited. */
  waits: Record<WaitReason, Message>;
  /** The word of each outcome of a step. */
  outcomes: Record<Outcome, Message>;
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
 */
export function StepTimeline({ accounted, waits, outcomes }: StepTimelineProps) {
  const texts = useText();
  const { t } = texts;
  const { token } = theme.useToken();
  const first = accounted.attempts[0]?.rows[0];
  const arrival = first?.kind === 'step' && first.step.step === 0;
  const unrecorded = accounted.attempts.some((a) => a.rows.some((r) => r.kind === 'unrecorded'));
  const several = accounted.attempts.length > 1;
  const colours: Record<Outcome, string> = { OK: token.colorPrimary, FAILED: token.colorError, FILTERED: token.colorTextQuaternary };

  /** The words of `row` and what its line shows: its name, its outcome when it did not go through, its duration and its bar. */
  function described(row: Row, start: number) {
    const at = duration(texts, row.at - start);
    if (row.kind === 'step') {
      const { step } = row;
      const ingress = step.name === INGRESS;
      const outcome = say(texts, outcomes[step.outcome]);
      const took = duration(texts, step.wallNanos);
      return {
        label: ingress
          ? t('messages.timeline.ingress', { step: step.step, name: step.name, at })
          : t('messages.timeline.step', { step: step.step, name: step.name, outcome, at, took }),
        name: (
          <>
            <Typography.Text type="secondary">{step.step}</Typography.Text> {step.name}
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
        label: unrecordedWords(texts, row),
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
            {retry && <Typography.Text type="secondary">{t('messages.timeline.retry', { label: spanWords(texts, retry, waits), took: duration(texts, retry.nanos) })}</Typography.Text>}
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
                const { label, name, tag, took, bar } = described(row, start);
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
      {unrecorded && <Typography.Text type="secondary">{t('messages.unrecorded.why')}</Typography.Text>}
    </Flex>
  );
}
