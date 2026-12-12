import { ProCard } from '@ant-design/pro-components';
import { Alert, Badge, Button, Descriptions, Empty, Flex, Space, Statistic, Table, theme, Tooltip, Typography, type TableColumnsType } from 'antd';
import { useCallback, useEffect, useRef, useState, type HTMLAttributes } from 'react';
import { auditAction, auditActor, AuditHow } from '../audit';
import { instant, msg, preciseInstant, say, useText, type Message, type Texts } from '../language';
import { ActionIcon, StateTag } from '../rows';
import { Page } from '../Page';
import type { PhraseContext } from '../phrase';
import { FailureView, usePhraseBundles } from '../PhraseView';
import { ReadSpinner } from '../ReadSpinner';
import { RoutePicture, type RouteStep } from '../RoutePicture';
import { Allowed, useMay } from '../SessionGate';
import { PAYLOAD_SHOWN, type AdminApi, type Audited, type Execution, type Outcome, type Payload, type StepRecord, type Timeline, type Visit } from './admin';
import { account, byAttempt, connectionWords, duration, flowTitled, latestState, mediaWords, ownStepWords, processOf, processWords, stepWords, type Account, type Row, type WaitReason } from './progress';
import { numbersWords, OwnStepName, spanWords, stepNames, StepTimeline, unrecordedWords, wayWords } from './StepTimeline';
import { snapshotSide, StepInspector, VisitInspector } from './StepInspector';

export interface MessageViewProps {
  api: AdminApi;
  /** The message's id. */
  id: string;
  /**
   * When given, the message is drawn as a pane beside the list of messages instead of as a page: its header is a card
   * whose corner holds Open in its tab, which calls `open`, and Close, which calls `close`, each its icon alone.
   */
  pane?: { open: () => void; close: () => void };
}

type Load = { kind: 'loading' } | { kind: 'missing' } | { kind: 'failed'; message: string } | { kind: 'loaded'; timeline: Timeline };

type Restart = { kind: 'idle' } | { kind: 'running' } | { kind: 'done'; attempt: number } | { kind: 'failed'; message: string };

const waitLabels: Record<WaitReason, Message> = {
  worker: msg('messages.wait.worker'),
  retry: msg('messages.wait.retry'),
  between: msg('messages.wait.between'),
};

const reason = (failed: unknown) => (failed instanceof Error ? failed.message : String(failed));

/** Each outcome with its word and its dot of the status vocabulary. */
const outcomeLabels: Record<Outcome, { text: Message; status: 'success' | 'error' | 'default' }> = {
  OK: { text: msg('messages.outcome.ok'), status: 'success' },
  FILTERED: { text: msg('messages.outcome.filtered'), status: 'default' },
  FAILED: { text: msg('messages.outcome.failed'), status: 'error' },
};

/** The word of each outcome. */
const outcomeWords: Record<Outcome, Message> = { OK: outcomeLabels.OK.text, FILTERED: outcomeLabels.FILTERED.text, FAILED: outcomeLabels.FAILED.text };

function OutcomeLabel({ outcome }: { outcome: Outcome }) {
  const texts = useText();
  const { text, status } = outcomeLabels[outcome];
  return <StateTag status={status} text={say(texts, text)} />;
}

/** The key of a step's row in the Payloads card. */
const payloadKey = (step: StepRecord) => `${step.attempt}:${step.step}`;

/**
 * What happened to one message, as a detail page. Its header names the message and holds Refresh and, when the latest
 * attempt failed, Restart, which runs the message again from its arrival; the message's facts (flow, start, attempts, and
 * the time between steps that no row shows); and at its right the state of the latest attempt and the message's duration,
 * which is the one in the list. Below, the failed step's error, then one titled card per attempt with each recorded step:
 * its outcome, start, wall and CPU time, payload size and error, and the waits between steps that are not negligible. The
 * Payloads card lists the recorded payload of every step; a kept one opens in its row, read when it opens, and the size in a
 * step's row opens it there too. The Audit card lists who retried the message, cancelled it or viewed its payloads, and
 * how they proved who they are. Refresh reads the steps and the audit again.
 */
export function MessageView({ api, id, pane }: MessageViewProps) {
  const [load, setLoad] = useState<Load>({ kind: 'loading' });
  const [reads, setReads] = useState(0);
  const [visibleVisits, setVisibleVisits] = useState<Set<string>>(new Set());
  const showVisits = useCallback((entries: Visit[]) => {
    setVisibleVisits(old => new Set([...old, ...entries.map(entry => entry.id)]));
  }, []);
  const [restart, setRestart] = useState<Restart>({ kind: 'idle' });
  // the rows open in the Payloads card
  const [opened, setOpened] = useState<readonly string[]>([]);
  // the cards of the loaded message, where the row of a payload is found; another view of the same message may be open
  const cards = useRef<HTMLDivElement>(null);
  const { token } = theme.useToken();
  const texts = useText();
  const { t, rich } = texts;

  useEffect(() => {
    let current = true;
    api.timeline(id).then(
      (timeline) => {
        if (current) {
          setVisibleVisits(new Set());
          setLoad(timeline === null ? { kind: 'missing' } : { kind: 'loaded', timeline });
        }
      },
      (failed: unknown) => {
        if (current) setLoad({ kind: 'failed', message: reason(failed) });
      },
    );
    return () => {
      current = false;
    };
  }, [api, id, reads]);

  const refresh = () => {
    setLoad({ kind: 'loading' });
    setRestart({ kind: 'idle' });
    setReads((n) => n + 1);
  };

  const runAgain = () => {
    setRestart({ kind: 'running' });
    api.restart(id).then(
      (restarted) => setRestart({ kind: 'done', attempt: restarted.attempt }),
      (failed: unknown) => setRestart({ kind: 'failed', message: reason(failed) }),
    );
  };

  // opens the recorded payload of `step` in the Payloads card and scrolls its row to the top, the payload under it
  const showPayload = (step: StepRecord) => {
    const key = payloadKey(step);
    setOpened((keys) => (keys.includes(key) ? keys : [...keys, key]));
    requestAnimationFrame(() => cards.current?.querySelector(`[data-payload="${key}"]`)?.scrollIntoView({ block: 'start' }));
  };

  const timeline = load.kind === 'loaded' ? load.timeline : null;
  const lastRun = timeline?.executions?.at(-1);
  const businessKeys = Object.fromEntries(timeline?.steps.flatMap(s => Object.entries(s.keys ?? {})) ?? []);
  const phrases = usePhraseContext(api, timeline);
  const state = timeline === null ? null : latestState(timeline.steps);
  const accounted = timeline === null ? null : account(timeline.steps, timeline.attemptsStartAt, timeline.runs);
  const statistic = { content: { fontSize: token.fontSizeHeading4 } };
  // the fact that draws the steps the latest attempt ran, when it ran any after its arrival
  const latestRoute = ({ attempts }: Account) => {
    const latest = attempts.at(-1);
    const steps = latest === undefined || timeline === null ? [] : ranSteps(texts, latest, timeline.runs);
    if (latest === undefined || steps.length === 0) return [];
    return [{ key: 'route', label: t('messages.route'), span: 2, children: <RoutePicture label={t('messages.route.of', { attempt: latest.attempt })} steps={steps} /> }];
  };

  let body;
  if (load.kind === 'loading') body = <ReadSpinner label={t('messages.loading')} />;
  else if (load.kind === 'missing')
    body = (
      <ProCard>
        <Empty description={rich('messages.missing', { id, h2: (chunks) => <h2>{chunks}</h2> })} />
      </ProCard>
    );
  else if (load.kind === 'failed')
    body = <Alert showIcon type="error" title={t('messages.unread')} description={load.message} action={<Button onClick={refresh}>{t('frame.tryAgain')}</Button>} />;
  else if (timeline !== null && state !== null && accounted !== null)
    body = (
      <Flex ref={cards} vertical gap="large">
        {timeline.executions?.map((execution, index) => (
            <ExecutionView key={execution.id} api={api} id={id} run={execution} number={index + 1} showVisits={showVisits} />
        ))}
        {state.failed && (
          <Alert
            showIcon
            type="error"
            title={failedWords(texts, state.failed, state.attempt)}
            description={<FailureView error={state.failed.error} phrase={state.failed.phrase} context={phrases} />}
          />
        )}
        {restart.kind === 'done' && (
          <Alert showIcon type="success" title={t('messages.restarted', { attempt: restart.attempt })} description={t('messages.restarted.description')} />
        )}
        {restart.kind === 'failed' && <Alert showIcon type="error" title={t('messages.restart.refused')} description={restart.message} />}
        {accounted.attempts.length > 0 && (
          <section aria-label={t('messages.timeline')}>
            <ProCard title={<h2>{t('messages.timeline')}</h2>} headerBordered>
              <StepTimeline accounted={accounted} waits={waitLabels} outcomes={outcomeWords} runs={timeline.runs} />
            </ProCard>
          </section>
        )}
        {accounted.attempts.map(({ attempt, rows }) => {
          const remaining = rows.filter(row => row.kind !== 'step' || !row.step.observation || !visibleVisits.has(row.step.observation.visit));
          return remaining.length > 0 && <ProCard key={attempt} title={<h2>{t('messages.attempt', { attempt })}</h2>} headerBordered>
            <StepsTable api={api} id={id} attempt={attempt} rows={remaining} runs={timeline.runs} connections={timeline.connections} phrases={phrases} onShow={showPayload} />
          </ProCard>;
        })}
        {timeline.steps.length > 0 && (
          <ProCard title={<h2>{t('messages.payloads')}</h2>} headerBordered>
            <PayloadsTable api={api} id={id} steps={timeline.steps} opened={opened} onOpened={setOpened} />
          </ProCard>
        )}
        <MessageAudit api={api} id={id} />
      </Flex>
    );

  const title = t('messages.title', { id });
  const actions = (
    <Flex gap="small" wrap justify="flex-end">
      <Button icon={<ActionIcon name="refresh" />} onClick={refresh} disabled={load.kind === 'loading'}>
        {t('messages.refresh')}
      </Button>
      {state?.failed && (
        <Allowed action="message.retry">
          <Button type="primary" icon={<ActionIcon name="restart" />} onClick={runAgain} disabled={restart.kind === 'running' || restart.kind === 'done'}>
            {t('messages.restart')}
          </Button>
        </Allowed>
      )}
      {pane !== undefined && (
        <Space.Compact>
          <Tooltip title={t('messages.openTab')}>
            <Button icon={<ActionIcon name="open" />} aria-label={t('messages.openTab')} onClick={pane.open} />
          </Tooltip>
          <Tooltip title={t('messages.close')}>
            <Button icon={<ActionIcon name="close" />} aria-label={t('messages.close')} onClick={pane.close} />
          </Tooltip>
        </Space.Compact>
      )}
    </Flex>
  );
  const facts = timeline !== null && accounted !== null && (
    <Descriptions
      size="small"
      column={2}
      items={[
        { key: 'flow', label: t('messages.flow'), children: flowTitled(texts, timeline.flowTitle, timeline.packageTitle) },
        { key: 'started', label: t('messages.startedAt'), children: timeline.steps.length ? instant(texts, byStart(timeline.steps)[0]!.startedAt)
            : timeline.executions?.length ? instant(texts, timeline.executions[0]!.startedAt) : '-' },
        { key: 'attempts', label: t('messages.attempts'), children: Math.max(accounted.attempts.length, lastRun?.attempt ?? 0) },
        ...(Object.keys(businessKeys).length ? [{ key: 'keys', label: t('messages.keys'), children:
          <Space wrap>{Object.entries(businessKeys).map(([name, value]) => <span key={name}>{name}={value}</span>)}</Space> }] : []),
        ...(accounted.otherNanos > 0 ? [{ key: 'other', label: t('messages.otherTime'), children: duration(texts, accounted.otherNanos) }] : []),
        ...latestRoute(accounted),
      ]}
    />
  );
  const keyState = state !== null && accounted !== null && (
    <Flex gap="large">
      <Statistic
        title={t('messages.state')}
        value={lastRun ? t('messages.visit.terminal', { outcome: lastRun.terminal?.outcome ?? 'unknown' }) : say(texts, outcomeLabels[state.outcome].text)}
        prefix={<Badge status={lastRun ? lastRun.terminal?.outcome === 'returned' ? 'success' : lastRun.terminal ? 'error' : 'default' : outcomeLabels[state.outcome].status} />}
        styles={statistic}
      />
      <Statistic title={t('messages.duration')} value={duration(texts, accounted.totalNanos)} styles={statistic} />
    </Flex>
  );

  if (pane === undefined)
    return (
      <Page title={title} extra={actions} content={facts} extraContent={keyState}>
        {body}
      </Page>
    );
  // beside the list the page's header is a card: its title, its actions, and under them the facts and the key state
  return (
    <Flex vertical gap="large">
      <ProCard className="rail8-pane-head" title={<h2>{title}</h2>} headerBordered extra={actions}>
        {(facts || keyState) && (
          <Flex gap="large" justify="space-between" wrap>
            {facts}
            {keyState}
          </Flex>
        )}
      </ProCard>
      {body}
    </Flex>
  );
}

/** The names and adapters' texts the phrases of `timeline` are shown with, in the language shown. */
function usePhraseContext(api: AdminApi, timeline: Timeline | null): PhraseContext {
  const bundles = usePhraseBundles(timeline?.steps.map((step) => step.phrase) ?? [], api.texts);
  return { names: timeline?.names, ...(bundles === undefined ? {} : { bundles }) };
}

/**
 * The steps `attempt` ran after its arrival, in order: each recorded step by its name, a failed one marked; and the
 * steps it ran without recording them, by their names when `runs`, the flow as the node runs it now, names them, else
 * as one item that says which steps were not recorded.
 */
function ranSteps(texts: Texts, { attempt, rows }: Account['attempts'][number], runs: Timeline['runs']): RouteStep[] {
  return rows.flatMap((row): RouteStep[] => {
    if (row.kind === 'step') return row.step.step === 0 ? [] : [{ name: stepWords(texts, row.step), failed: row.step.outcome === 'FAILED' }];
    if (row.kind === 'unknownWay') return [{ name: wayWords(texts, row) }];
    // the steps of the ways not taken did not run
    const steps = row.kind === 'unrecorded' ? row.steps : row.kind === 'wait' ? row.then : undefined;
    if (steps === undefined) return [];
    const names = stepNames(texts, runs, attempt, steps);
    if (names !== null) return names.map((name) => ({ name }));
    return [{ name: texts.t('messages.unrecorded.steps', { count: steps.length, steps: numbersWords(texts, steps) }) }];
  });
}

/** The steps by attempt, then by step. */
const byStart = (steps: readonly StepRecord[]) => byAttempt(steps).flatMap((a) => a.steps);

/**
 * The rows of one attempt: each recorded step, and each wait between two steps across the columns from the step's name
 * to its start, with its time under the wall time, and each run of steps not recorded across the same columns with the
 * time between the recorded steps around it; a send names its connection by `connections`. `ingress` times nothing, so its wall
 * and CPU time show `-`.
 */
function StepsTable({
  api,
  id,
  attempt,
  rows,
  runs,
  connections,
  phrases,
  onShow,
}: {
  api: AdminApi;
  id: string;
  attempt: number;
  rows: Row[];
  runs: Timeline['runs'];
  connections: Timeline['connections'];
  phrases: PhraseContext;
  onShow: (step: StepRecord) => void;
}) {
  const texts = useText();
  const { t } = texts;
  const [selected, setSelected] = useState<number | null>(null);
  const mayReadBody = useMay('message.body');
  // a step by its number, a wait by its place among the rows
  const keys = new Map(rows.map((row, i) => [row, row.kind === 'step' ? `step-${row.step.step}` : `${row.kind}-${i}`]));
  // the label of a wait or of steps not recorded spans the name, the outcome and the start; its time is under the wall
  // time, and nothing follows it
  const across = (span: number) => (row: Row) => (row.kind === 'step' ? {} : { colSpan: span });
  const columns: TableColumnsType<Row> = [
    {
      title: t('messages.step'), key: 'step', width: 64, align: 'right',
      render: (_, row) => row.kind === 'step' && (
        <Button type="link" className="rail8-link" onClick={() => setSelected(selected === row.step.step ? null : row.step.step)}
          aria-expanded={selected === row.step.step} aria-label={t('messages.inspect.open', { step: row.step.step, attempt })}>
          {row.step.step}
        </Button>
      ),
    },
    {
      title: t('messages.step.title'),
      key: 'name',
      onCell: across(3),
      render: (_, row) => {
        if (row.kind === 'step') return <StepName step={row.step} connections={connections} through />;
        if (row.kind === 'wait') return spanWords(texts, row, waitLabels, row.then ? stepNames(texts, runs, attempt, row.then) : null);
        if (row.kind !== 'unrecorded') return <Typography.Text type="secondary">{wayWords(texts, row)}</Typography.Text>;
        return <Typography.Text type="secondary">{unrecordedWords(texts, row, stepNames(texts, runs, attempt, row.steps))}</Typography.Text>;
      },
    },
    { title: t('messages.outcome'), key: 'outcome', className: 'rail8-nowrap', onCell: across(0), render: (_, row) => row.kind === 'step' && <OutcomeLabel outcome={row.step.outcome} /> },
    { title: t('messages.startedAt'), key: 'started', width: 240, onCell: across(0), render: (_, row) => (row.kind === 'step' ? preciseInstant(texts, row.step.startedAt) : '') },
    {
      title: t('messages.wallTime'),
      key: 'wall',
      width: 110,
      align: 'right',
      render: (_, row) => {
        // steps not recorded have no wall time: their label says the time around them; steps that did not run have none
        if (row.kind === 'unrecorded' || row.kind === 'untaken' || row.kind === 'unknownWay') return '';
        if (row.kind === 'wait') return duration(texts, row.nanos);
        return row.step.step === 0 ? '-' : duration(texts, row.step.wallNanos);
      },
    },
    {
      title: t('messages.cpuTime'),
      key: 'cpu',
      width: 110,
      align: 'right',
      onCell: across(3),
      render: (_, row) => {
        if (row.kind !== 'step') return '';
        if (row.step.step === 0) return '-';
        return row.step.cpuNanos === null ? t('messages.cpuTime.unknown') : duration(texts, row.step.cpuNanos);
      },
    },
    {
      title: t('messages.payload'),
      key: 'payload',
      width: 140,
      align: 'right',
      onCell: across(0),
      render: (_, row) =>
        row.kind === 'step' &&
        (row.step.body.kept ? (
          <Allowed action="message.body">
            <Button type="link" className="rail8-link" icon={<ActionIcon name="show" />} onClick={() => onShow(row.step)} aria-label={t('messages.payload.show', { step: row.step.step, attempt })}>
              {t('messages.size', { size: row.step.body.size })}
            </Button>
          </Allowed>
        ) : (
          t('messages.size.notKept', { size: row.step.body.size })
        )),
    },
    {
      title: t('messages.error'),
      key: 'error',
      onCell: across(0),
      render: (_, row) => {
        if (row.kind !== 'step') return '';
        return row.step.outcome === 'FAILED' ? <FailureView error={row.step.error} phrase={row.step.phrase} context={phrases} /> : '-';
      },
    },
  ];
  return (
    <Table<Row>
      aria-label={t('messages.attempt.steps', { attempt })}
      size="small"
      pagination={false}
      rowKey={(row) => keys.get(row) ?? ''}
      columns={columns}
      dataSource={rows}
      expandable={{
        showExpandColumn: false,
        expandedRowKeys: selected === null ? [] : [`step-${selected}`],
        rowExpandable: (row) => row.kind === 'step',
        expandedRowRender: (row) => row.kind === 'step' && selected === row.step.step && (
          row.step.observation ? <VisitInspector api={api} id={id} {...row.step.observation} /> : <StepInspector step={row.step} payload={
            mayReadBody !== true ? <Typography.Text type="secondary">{mayReadBody}</Typography.Text>
            : <Typography.Text type="secondary">{t('messages.visit.availability', { reason: row.step.body.kept ? 'unverified' : 'unknown' })}</Typography.Text>
          } />
        ),
      }}
    />
  );
}

function ExecutionView({ api, id, run, number, showVisits }: {
  api: AdminApi; id: string; run: Execution; number: number; showVisits: (entries: Visit[]) => void
}) {
  const texts = useText();
  const { t } = texts;
  const [selected, setSelected] = useState<string>();
  const [rows, setRows] = useState<Visit[]>([]);
  const [after, setAfter] = useState<string | undefined>();
  const [more, setMore] = useState<string | null>(null);
  const [failed, setFailed] = useState<string>();
  useEffect(() => {
    let active = true;
    api.visits?.(id, run.id, after).then(page => {
      if (active) {
        setRows(old => after === undefined ? page.items : [...old, ...page.items]);
        showVisits(page.items);
        setMore(page.next);
      }
    }, (e: unknown) => { if (active) setFailed(String(e)); });
    return () => { active = false; };
  }, [api, id, run.id, after, showVisits]);
  const title = t('messages.visit.execution', { number });
  return <section aria-label={title}>
    <ProCard headerBordered title={<h2>{title}</h2>} extra={<Typography.Text strong>
      {t('messages.visit.terminal', { outcome: run.terminal?.outcome ?? 'unknown' })}</Typography.Text>}>
      <Flex vertical gap="small">
        <Typography.Text>{t('messages.attempt', { attempt: run.attempt })} · {run.level} · {instant(texts, run.startedAt)}</Typography.Text>
        {run.terminal?.cause && <Typography.Text type="danger">{run.terminal.cause}</Typography.Text>}
        {failed && <Alert type="error" title={t('messages.unread')} description={failed} />}
        {rows.map(v => <div key={v.id}>
          <Button type="link" aria-expanded={selected === v.id} onClick={() => setSelected(selected === v.id ? undefined : v.id)}>
            {t('messages.visit.entry', { number: v.ordinal, step: v.step, outcome: v.outcome })}
          </Button>
          <Typography.Text type="secondary">{[v.path || v.type, duration(texts, v.durationNanos)].filter(Boolean).join(' · ')}</Typography.Text>
          {selected === v.id && <VisitInspector api={api} id={id} execution={run.id} visit={v.id} />}
        </div>)}
        {more && <Button onClick={() => { setMore(null); setAfter(more); }}>{t('messages.more')}</Button>}
      </Flex>
    </ProCard>
  </section>;
}

/** The title of the alert of a step that failed: its number, its name, the process it ran inside if any, and the attempt. */
function failedWords(texts: Texts, failed: StepRecord, attempt: number): string {
  const process = processOf(texts, failed);
  const { step } = failed;
  return process === null
    ? texts.t('messages.step.failed', { step, name: ownStepWords(texts, failed), attempt })
    : texts.t('messages.step.failedInProcess', { step, name: ownStepWords(texts, failed), process, attempt });
}

/**
 * A step's own name, and below it the process it ran inside, when it ran inside one, and, when `through`, the connection
 * a send went through, when it went through one, by the names `connections` gives for its key.
 */
function StepName({ step, connections, through = false }: { step: StepRecord; connections?: Timeline['connections']; through?: boolean }) {
  const texts = useText();
  const connection = through ? step.versions?.connection : undefined;
  const below = [processWords(texts, step), connection === undefined ? null : connectionWords(texts, connections?.[connection])].filter((line) => line !== null);
  const name = <OwnStepName step={step} />;
  if (below.length === 0) return name;
  return (
    <Flex vertical>
      {name}
      {below.map((line) => (
        <Typography.Text key={line} type="secondary">
          {line}
        </Typography.Text>
      ))}
    </Flex>
  );
}

interface PayloadsTableProps {
  api: AdminApi;
  id: string;
  steps: readonly StepRecord[];
  /** The keys of the rows open now. */
  opened: readonly string[];
  onOpened: (keys: readonly string[]) => void;
}

/** The recorded payload of every step of every attempt, with its size; a kept one opens in its row for a caller who may read bodies. */
function PayloadsTable({ api, id, steps, opened, onOpened }: PayloadsTableProps) {
  const texts = useText();
  const { t } = texts;
  const may = useMay('message.body') === true;
  return (
    <Table<StepRecord>
      aria-label={t('messages.payloads')}
      size="small"
      pagination={false}
      rowKey={payloadKey}
      onRow={(step) => ({ 'data-payload': payloadKey(step) }) as HTMLAttributes<HTMLElement>}
      dataSource={byStart(steps)}
      expandable={{
        rowExpandable: (step) => may && step.body.kept,
        expandedRowKeys: opened as string[],
        onExpandedRowsChange: (keys) => onOpened(keys.map(String)),
        expandedRowRender: (step) => <><Typography.Text strong>{snapshotSide(texts, step)}</Typography.Text><PayloadView api={api} id={id} step={step} /></>,
      }}
      columns={[
        { title: t('messages.payloads.attempt'), dataIndex: 'attempt', width: 100, align: 'right' },
        { title: t('messages.step'), dataIndex: 'step', width: 64, align: 'right' },
        { title: t('messages.step.title'), key: 'name', render: (_, step) => <StepName step={step} /> },
        {
          title: t('messages.payload'),
          key: 'size',
          width: 160,
          align: 'right',
          render: (_, step) => (step.body.kept ? t('messages.size', { size: step.body.size }) : t('messages.size.notKept', { size: step.body.size })),
        },
      ]}
    />
  );
}

type PayloadLoad = { kind: 'loading' } | { kind: 'failed'; message: string } | { kind: 'loaded'; payload: Payload };

/** The recorded payload of one step of one attempt, read when it shows: its media type in words and its size and its text, the first part only when it is large. */
function PayloadView({ api, id, step }: { api: AdminApi; id: string; step: StepRecord }) {
  const [load, setLoad] = useState<PayloadLoad>({ kind: 'loading' });
  const texts = useText();
  const { t } = texts;

  useEffect(() => {
    let current = true;
    api.payload(id, step.step, step.attempt).then(
      (payload) => {
        if (current) setLoad({ kind: 'loaded', payload });
      },
      (failed: unknown) => {
        if (current) setLoad({ kind: 'failed', message: reason(failed) });
      },
    );
    return () => {
      current = false;
    };
  }, [api, id, step]);

  return (
    <section aria-label={t('messages.payload.title', { step: step.step, name: stepWords(texts, step), attempt: step.attempt })}>
      {load.kind === 'loading' && <ReadSpinner label={t('messages.payload.loading')} />}
      {load.kind === 'failed' && <Alert showIcon type="error" title={t('messages.payload.unread')} description={load.message} />}
      {load.kind === 'loaded' && (
        <Flex vertical gap="small">
          <Typography.Text type="secondary">{t('messages.payload.facts', { type: mediaWords(texts, load.payload.contentType), size: step.body.size })}</Typography.Text>
          {!load.payload.complete && <Alert showIcon type="info" title={t('messages.payload.part', { shown: PAYLOAD_SHOWN, size: step.body.size })} />}
          <pre className="rail8-payload">{load.payload.text}</pre>
        </Flex>
      )}
    </section>
  );
}

type AuditLoad =
  | { kind: 'loading' }
  | { kind: 'failed'; message: string }
  | { kind: 'loaded'; rows: Audited[]; next: string | null; older: 'idle' | 'loading' | { failed: string } };

/**
 * The message's audit in a titled card, newest first: when, what was done, who did it and how they proved who they are,
 * with the id of their session or token when they had one. Older rows load a page at a time with the button in the
 * card's corner.
 */
function MessageAudit({ api, id }: { api: AdminApi; id: string }) {
  const texts = useText();
  const { t } = texts;
  const [load, setLoad] = useState<AuditLoad>({ kind: 'loading' });
  const [reads, setReads] = useState(0);

  useEffect(() => {
    let current = true;
    api.audit(id).then(
      (page) => {
        if (current) setLoad({ kind: 'loaded', rows: page.items, next: page.next, older: 'idle' });
      },
      (failed: unknown) => {
        if (current) setLoad({ kind: 'failed', message: reason(failed) });
      },
    );
    return () => {
      current = false;
    };
  }, [api, id, reads]);

  const loadOlder = (shown: Extract<AuditLoad, { kind: 'loaded' }>) => {
    if (shown.next === null) return;
    setLoad({ ...shown, older: 'loading' });
    api.audit(id, shown.next).then(
      (page) => setLoad({ kind: 'loaded', rows: [...shown.rows, ...page.items], next: page.next, older: 'idle' }),
      (failed: unknown) => setLoad({ ...shown, older: { failed: reason(failed) } }),
    );
  };

  return (
    <ProCard
      title={<h2>{t('messages.audit')}</h2>}
      headerBordered
      extra={
        load.kind === 'loaded' &&
        load.next !== null && (
          <Button icon={<ActionIcon name="older" />} onClick={() => loadOlder(load)} loading={load.older === 'loading'}>
            {t('messages.audit.older')}
          </Button>
        )
      }
    >
      {load.kind === 'loading' && <ReadSpinner label={t('messages.audit.reading')} />}
      {load.kind === 'failed' && (
        <Alert
          showIcon
          type="error"
          title={t('audit.unread')}
          description={load.message}
          action={
            <Button
              onClick={() => {
                setLoad({ kind: 'loading' });
                setReads((n) => n + 1);
              }}
            >
              {t('frame.tryAgain')}
            </Button>
          }
        />
      )}
      {load.kind === 'loaded' && load.rows.length === 0 && <Empty description={t('messages.audit.none')} />}
      {load.kind === 'loaded' && load.rows.length > 0 && (
        <Flex vertical gap="small">
          <Table<Audited>
            aria-label={t('messages.audit.table')}
            size="small"
            pagination={false}
            rowKey="id"
            dataSource={load.rows}
            columns={[
              { title: t('messages.audit.when'), dataIndex: 'at', width: 240, render: (_, row) => instant(texts, row.at) },
              { title: t('audit.action'), key: 'action', render: (_, row) => auditAction(texts, row) },
              { title: t('audit.who'), dataIndex: 'actor', render: (_, row) => auditActor(texts, row) },
              { title: t('messages.audit.how'), key: 'how', render: (_, row) => <AuditHow row={row} /> },
            ]}
          />
          {typeof load.older === 'object' && <Alert showIcon type="error" title={t('audit.older.unread')} description={load.older.failed} />}
        </Flex>
      )}
    </ProCard>
  );
}
