import { HolderOutlined } from '@ant-design/icons';
import { ProTable, type ProColumns, type ProFormInstance } from '@ant-design/pro-components';
import { Alert, Badge, Button, ConfigProvider, DatePicker, Empty, Flex, Form, Grid, Input, Space, Splitter, Table, theme, Typography, type GetProps } from 'antd';
import type { Dayjs } from 'dayjs';
import { createContext, useCallback, useContext, useEffect, useLayoutEffect, useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from 'react';
import { instant, msg, say, useText, type Message, type Texts } from '../language';
import { ActionIcon, StateTag } from '../rows';
import { Page } from '../Page';
import { ReadSpinner } from '../ReadSpinner';
import { AdminError, type AdminApi, type Counts, type Execution, type FlowTitle, type Listed, type ListQuery, type Status } from './admin';
import { duration, flowTitled } from './progress';

export interface MessageListProps {
  api: AdminApi;
  /** Opens the message with this id in a tab of its own. */
  onOpen: (id: string) => void;
  /**
   * Draws the message with this id beside the list, once it is chosen there, with `close` going back to the list alone.
   * When given, and the window is wide enough for two panes, choosing a message's row shows it beside the list instead
   * of opening it in a tab of its own.
   */
  beside?: (id: string, close: () => void) => ReactNode;
  /** The time the list's range ends at; the browser's clock by default. */
  now?: () => Date;
  /** The time range and the status the list opens on, and Reset goes back to; the last hour of every status by default. */
  initial?: { minutes?: number; status?: Status };
}

/** The time ranges to choose from, each ending now. */
export const RANGES = [
  { label: msg('messages.range.minutes', { count: 15 }), minutes: 15 },
  { label: msg('messages.range.hour'), minutes: 60 },
  { label: msg('messages.range.hours', { count: 24 }), minutes: 24 * 60 },
  { label: msg('messages.range.days', { count: 7 }), minutes: 7 * 24 * 60 },
] as const;

/** The choice of the time range that is an interval of its own, between two times chosen in the interval's field. */
const INTERVAL = 'interval';

/** The most days an interval may span, as the admin API allows. */
const MAX_DAYS = 31;

/** Each status with its word and its dot of the status vocabulary. */
const STATUSES: { value: Status; label: Message; badge: 'success' | 'error' | 'processing' | 'default' }[] = [
  { value: 'completed', label: msg('messages.status.completed'), badge: 'success' },
  { value: 'failed', label: msg('messages.status.failed'), badge: 'error' },
  { value: 'running', label: msg('messages.status.running'), badge: 'processing' },
  { value: 'cancelled', label: msg('messages.status.cancelled'), badge: 'default' },
];

/** What the filters are set to; an empty text is no filter. */
interface Filters {
  /** The minutes of a range that ends now, or an interval of its own. */
  minutes: number | typeof INTERVAL;
  /** The ends of the interval as picked, dates and times read in UTC, once it is chosen; null once it is cleared. */
  interval?: [Dayjs, Dayjs] | null;
  flow: string;
  status: Status | '';
  keyName: string;
  keyValue: string;
}

const DEFAULTS: Filters = { minutes: 60, flow: '', status: '', keyName: '', keyValue: '' };

/** The fields of the search form whose choice reads the list at once; the others wait for Search. */
const AT_ONCE: readonly (keyof Filters)[] = ['minutes', 'interval', 'flow', 'status'];

/** The deployed flows the flow filter picks from: being read, read, or refused. */
type Flows = { kind: 'loading' } | { kind: 'failed'; message: string } | { kind: 'loaded'; flows: FlowTitle[] };

/** What the list read last: the query, the messages, the cursor of the next page, and whether that page is being read. */
interface Shown {
  query: ListQuery;
  items: Listed[];
  next: string | null;
  more: boolean;
}

type Result = { kind: 'loading' } | { kind: 'failed'; message: string } | { kind: 'shown'; shown: Shown };

/**
 * The counts by status of the list's filter: being read, refused or answered without `since` (with the reason shown, if
 * any), refused by a node without their address, or read.
 */
type Counted = { kind: 'loading' } | { kind: 'failed'; message: string | undefined } | { kind: 'noRoute' } | { kind: 'counted'; counts: Counts };

const BROWSER_CLOCK = () => new Date();

const reason = (failed: unknown) => (failed instanceof Error ? failed.message : String(failed));

function FlowExecutions({ search, flow, from, to }: {
  search: NonNullable<AdminApi['executions']>; flow: string; from: string; to: string;
}) {
  const texts = useText();
  const [rows, setRows] = useState<(Execution & { message: string })[]>([]);
  const [after, setAfter] = useState<string>();
  const [next, setNext] = useState<string | null>(null);
  const [error, setError] = useState<string>();
  const [loading, setLoading] = useState(true);
  useEffect(() => {
    let active = true;
    search({ flow, from, to }, after).then(page => {
      if (!active) return;
      setRows(previous => after ? [...previous, ...page.items] : page.items);
      setNext(page.next);
      setLoading(false);
    }, (failure: unknown) => { if (active) { setError(reason(failure)); setLoading(false); } });
    return () => { active = false; };
  }, [search, flow, from, to, after]);
  return <Flex vertical gap="small">
    {rows.map(run => <Space key={run.id} wrap>
      <MessageLink id={run.message} />
      {instant(texts, run.startedAt)}
      {texts.t('messages.attempt', { attempt: run.attempt })}
      {texts.t('messages.visit.terminal', { outcome: run.terminal?.outcome ?? 'unknown' })}
    </Space>)}
    {error && <Alert type="error" title={texts.t('messages.unread')} description={error} />}
    {loading && <ReadSpinner label={texts.t('messages.reading')} />}
    {!loading && !error && !rows.length && <Empty description={texts.t('messages.visit.none')} />}
    {next && <Button disabled={loading} onClick={() => { setLoading(true); setAfter(next); }}>{texts.t('messages.more')}</Button>}
  </Flex>;
}

/** The instant a picked date and time names, read as a time of day in UTC to the minute. */
const utc = (time: Dayjs) => new Date(Date.UTC(time.year(), time.month(), time.date(), time.hour(), time.minute()));

/** The start and end of an interval's `ends`; null when they are not chosen or the interval ends where it starts. */
function intervalOf(ends: [Dayjs, Dayjs] | null | undefined): { from: Date; to: Date } | null {
  if (ends == null) return null;
  const [from, to] = [utc(ends[0]), utc(ends[1])];
  return from < to ? { from, to } : null;
}

/**
 * The two ends of an interval, in UTC to the minute, with `bound` below the calendar. The form passes `value` and
 * `onChange`; the field turns red while its ends make no interval.
 */
function IntervalPicker({ bound, ...props }: GetProps<typeof DatePicker.RangePicker> & { bound: string }) {
  return (
    <DatePicker.RangePicker
      {...props}
      // an interval that ends where it starts is no interval
      status={props.value != null && intervalOf(props.value as [Dayjs, Dayjs]) === null ? 'error' : undefined}
      showTime={{ format: 'HH:mm' }}
      format="YYYY-MM-DD HH:mm"
      suffix="UTC"
      // a day `MAX_DAYS` or more days from the other end is disabled, so an interval is always shorter than `MAX_DAYS` days
      disabledDate={(day, { from }) => from !== undefined && Math.abs(day.startOf('day').diff(from.startOf('day'), 'day')) >= MAX_DAYS}
      renderExtraFooter={() => <Typography.Text type="secondary">{bound}</Typography.Text>}
    />
  );
}

/** The query the filters name, over the range that ends at `now` or over the interval; null when the interval is none. */
function queryOf(filters: Filters, now: Date): ListQuery | null {
  const range = filters.minutes === INTERVAL ? intervalOf(filters.interval) : { from: new Date(now.getTime() - filters.minutes * 60_000), to: now };
  if (range === null) return null;
  const query: ListQuery = { from: range.from.toISOString(), to: range.to.toISOString() };
  if (filters.flow !== '') query.flow = filters.flow;
  if (filters.status !== '') query.status = filters.status;
  if (filters.keyName.trim() !== '') query.key = { name: filters.keyName.trim(), value: filters.keyValue };
  return query;
}

/** A message's status as a tag with its word; a status this screen does not know shows as the node named it. */
export function StatusBadge({ status }: { status: string }) {
  const texts = useText();
  const known = STATUSES.find(({ value }) => value === status);
  return <StateTag status={known?.badge ?? 'default'} text={known === undefined ? status : say(texts, known.label)} />;
}

/**
 * The columns of the list and the fields of its search form, in `texts`' language: the time range, the interval when
 * `interval` says the range is one, the flow, the status, and the business key, which only searches; the flow picks
 * from `flows` and is named by its title there, `-` while they are not read, and the id opens the message. The
 * interval's dates and times are in UTC, as the list shows its times; it is shorter than `MAX_DAYS` days, which its
 * panel says.
 * When `stacked`, the list is a narrow column beside a message, and its one column holds all of a row, one part under
 * another: the id, the flow, the status with the start, and the duration with the business keys; the search form keeps
 * its fields.
 * They stay the same while `texts`, `flows`, `interval` and `stacked` do, so the search form keeps its fields.
 */
function columnsIn(texts: Texts, flows: Flows, start: Filters, interval: boolean, stacked: boolean): ProColumns<Listed, 'text'>[] {
  const { t } = texts;
  const flowOf = (row: Listed) => {
    if (flows.kind !== 'loaded') return '-';
    const flow = flows.flows.find(({ id }) => id === row.flow);
    return flowTitled(texts, flow?.title, flow?.packageTitle);
  };
  // each field carries its name itself: the colon the form draws after a label would be part of it
  const select = { allowClear: false, virtual: false };
  return [
    {
      title: t('messages.range'),
      dataIndex: 'minutes',
      hideInTable: true,
      valueType: 'select',
      initialValue: start.minutes,
      fieldProps: {
        ...select,
        'aria-label': t('messages.range'),
        options: [...RANGES.map(({ minutes, label }) => ({ value: minutes, label: say(texts, label) })), { value: INTERVAL, label: t('messages.range.interval') }],
      },
    },
    {
      title: t('messages.range.interval'),
      dataIndex: 'interval',
      hideInTable: true,
      search: interval,
      // two cells of the filter's grid, so both ends show their date and time whole
      colSize: 2,
      formItemRender: () => <IntervalPicker bound={t('messages.range.bound', { days: MAX_DAYS })} />,
    },
    {
      title: t('messages.id'),
      dataIndex: 'id',
      search: false,
      hideInTable: stacked,
      render: (_, row) => <MessageLink id={row.id} />,
    },
    {
      key: 'message',
      search: false,
      hideInTable: !stacked,
      render: (_, row) => (
        <Flex vertical align="flex-start">
          <MessageLink id={row.id} />
          <Typography.Text type="secondary">{flowOf(row)}</Typography.Text>
          <Space size="small" wrap>
            <StatusBadge status={row.status} />
            {instant(texts, row.startedAt)}
          </Space>
          <Typography.Text type="secondary">{duration(texts, row.durationNanos)}</Typography.Text>
        </Flex>
      ),
    },
    { title: t('messages.startedAt'), dataIndex: 'startedAt', search: false, hideInTable: stacked, width: 240, render: (_, row) => instant(texts, row.startedAt) },
    {
      title: t('messages.flow'),
      dataIndex: 'flow',
      hideInTable: stacked,
      valueType: 'select',
      initialValue: start.flow,
      fieldProps: {
        ...select,
        'aria-label': t('messages.flow'),
        disabled: flows.kind !== 'loaded',
        options: [{ label: t('messages.flow.all'), value: '' }, ...(flows.kind === 'loaded' ? flows.flows.map((flow) => ({ label: flowTitled(texts, flow.title, flow.packageTitle), value: flow.id })) : [])],
      },
      render: (_, row) => flowOf(row),
    },
    {
      title: t('messages.status'),
      dataIndex: 'status',
      hideInTable: stacked,
      valueType: 'select',
      initialValue: start.status,
      className: 'rail8-nowrap',
      fieldProps: { ...select, 'aria-label': t('messages.status'), options: [{ label: t('messages.status.all'), value: '' }, ...STATUSES.map(({ value, label }) => ({ value, label: say(texts, label) }))] },
      render: (_, row) => <StatusBadge status={row.status} />,
    },
    { title: t('messages.duration'), key: 'duration', search: false, hideInTable: stacked, align: 'right', width: 120, render: (_, row) => duration(texts, row.durationNanos) },
    { title: t('messages.key.name'), dataIndex: 'keyName', hideInTable: true, fieldProps: { 'aria-label': t('messages.key.name') } },
    { title: t('messages.key.value'), dataIndex: 'keyValue', hideInTable: true, fieldProps: { 'aria-label': t('messages.key.value') } },
  ];
}

/**
 * What the link of a row's id does: opens the message in a tab of its own, or chooses it to show it beside the list,
 * with the id of the message chosen, when the list chooses at all.
 */
const OpenMessage = createContext<{ open: (id: string) => void; chosen?: string | null }>({ open: () => undefined });

/** The id of a message as the link that opens it or chooses it; a link that chooses says whether its message is the chosen one. */
function MessageLink({ id }: { id: string }) {
  const { open, chosen } = useContext(OpenMessage);
  return (
    <Button type="link" className="rail8-link" aria-pressed={chosen === undefined ? undefined : chosen === id} onClick={() => open(id)}>
      {id}
    </Button>
  );
}

/** The share of the width the list takes beside a message, in per cent: at first, at least, and at most. */
const LIST_SHARE = { start: 35, min: 25, max: 60 } as const;

/** How far, in per cent of the width, an arrow key moves the line between the list and the message. */
const SHARE_STEP = 5;

const clampShare = (percent: number) => Math.max(LIST_SHARE.min, Math.min(LIST_SHARE.max, percent));

/**
 * The list beside the message chosen in it, each in a pane of its own, with the line between them dragged by its grip
 * to share the width, or, once the grip has the focus, moved by the arrow keys a step at a time, and by Home and End to
 * its bounds. The list takes `LIST_SHARE`'s share of the width at first, and keeps within its bounds. The line, its grip
 * under the pointer and the grip while it drags show in the primary colour; the grip with the focus shows its ring.
 */
function BesideSplit({ list, message }: { list: ReactNode; message: ReactNode }) {
  const [share, setShare] = useState<number>(LIST_SHARE.start);
  const { token } = theme.useToken();
  const { t } = useText();
  const resizeByKey = (event: KeyboardEvent) => {
    const next = { ArrowLeft: share - SHARE_STEP, ArrowRight: share + SHARE_STEP, Home: LIST_SHARE.min, End: LIST_SHARE.max }[event.key];
    if (next === undefined) return;
    event.preventDefault();
    setShare(clampShare(next));
  };
  return (
    // the line between the panes in the colour of the lines, in the primary colour under the pointer and while it drags
    <ConfigProvider
      theme={{ components: { Splitter: { controlItemBgHover: token.colorBorder, controlItemBgActive: token.colorPrimaryHover, controlItemBgActiveHover: token.colorPrimary } } }}
    >
      <Splitter
        className="rail8-beside"
        onResize={([first, second]) => {
          if (first !== undefined && second !== undefined && first + second > 0) setShare(clampShare((100 * first) / (first + second)));
        }}
        draggerIcon={
          <button type="button" className="rail8-beside-grip" aria-label={t('messages.resize')} onKeyDown={resizeByKey}>
            <HolderOutlined aria-hidden />
          </button>
        }
      >
        <Splitter.Panel size={`${share}%`} min={`${LIST_SHARE.min}%`} max={`${LIST_SHARE.max}%`}>
          {list}
        </Splitter.Panel>
        <Splitter.Panel>{message}</Splitter.Panel>
      </Splitter>
    </ConfigProvider>
  );
}

/** The filters the search form holds. */
const filtersOf = (values: Partial<Filters>): Filters => ({ ...DEFAULTS, ...values });

/** The filters a list opens on: the defaults with `initial`'s range and status. */
const startOf = (initial: MessageListProps['initial']): Filters => ({ ...DEFAULTS, ...initial });

/**
 * The recent messages on the node, newest first, a page at a time, as a list page: a search form above a card with the
 * table, each message with its id, which opens it in a tab of its own, its start, flow, status, duration and business
 * keys. It opens on the last hour of every flow, or on `initial`'s range and status; the time range, the flow and the
 * status apply when chosen, an interval once both its ends are, the business key with Search, which also reads the
 * list again up to now, as Refresh does, while an interval stays as chosen; Reset goes back to what it opened on.
 * Under the card's title a strip counts the messages the list shows in each status, under the
 * whole filter but its status, each number marked "at least" when the node counted only the newest of them;
 * choosing a count narrows the list to that status, and choosing it again shows every status. In the card's corner, Open
 * opens the message whose id is typed beside it.
 *
 * With `beside`, from the `xl` breakpoint on, a click on a row, or its id from the keyboard, chooses its message: the
 * list narrows to a column of one row under another, with its row marked and kept in view, and the message stands
 * beside it, the line between the two dragged to share the width. Both keep to the tab's height and scroll each on its
 * own; the list keeps its rows, its filters and its place, and choosing another row replaces the message. Closing the
 * message gives the list the whole width again. In a narrower window the list is alone and a row's id opens its message
 * in a tab of its own.
 */
export function MessageList({ api, onOpen, beside, now = BROWSER_CLOCK, initial }: MessageListProps) {
  // the filters it opens on stay those it was first given
  const [start] = useState(() => startOf(initial));
  const [filters, setFilters] = useState<Filters>(start);
  const [flows, setFlows] = useState<Flows>({ kind: 'loading' });
  const [result, setResult] = useState<Result>({ kind: 'loading' });
  const [counted, setCounted] = useState<Counted>({ kind: 'loading' });
  const [id, setId] = useState('');
  // whether the time range chosen in the form is an interval, which shows the interval's field
  const [intervalChosen, setIntervalChosen] = useState(false);
  const form = useRef<ProFormInstance>(undefined);
  // the message chosen to show beside the list, which stays chosen while the window is too narrow to show it
  const [chosen, setChosen] = useState<string | null>(null);
  const screens = Grid.useBreakpoint();
  const split = beside !== undefined && screens.xl === true;
  const shownBeside = split && chosen !== null;
  const { token } = theme.useToken();
  // the list and the row last chosen in it, which stays in view as the list narrows and widens
  const listed = useRef<HTMLDivElement>(null);
  const lastChosen = useRef<string | null>(null);
  const texts = useText();
  const { t } = texts;
  // only the answers to the latest read of the list and of the counts are shown
  const latest = useRef(0);
  const latestCounts = useRef(0);
  const columns = useMemo(() => columnsIn(texts, flows, start, intervalChosen, shownBeside), [texts, flows, start, intervalChosen, shownBeside]);

  useLayoutEffect(() => {
    const row = chosen ?? lastChosen.current;
    lastChosen.current = chosen;
    if (row !== null) listed.current?.querySelector(`[data-row-key="${CSS.escape(row)}"]`)?.scrollIntoView({ block: 'nearest' });
  }, [chosen, shownBeside]);

  // reads the first page of `query` and its counts by status, and shows them, unless a later read began meanwhile; an
  // answer without `since` shows no numbers, and a node without the counts' address says so in this screen's words
  const read = useCallback(
    (query: ListQuery) => {
      const asked = ++latest.current;
      const askedCounts = ++latestCounts.current;
      api.counts(query).then(
        (counts) => {
          if (askedCounts !== latestCounts.current) return;
          const since: unknown = (counts as Partial<Counts>).since;
          setCounted(since === null || typeof since === 'string' ? { kind: 'counted', counts } : { kind: 'failed', message: undefined });
        },
        (failed: unknown) => {
          if (askedCounts !== latestCounts.current) return;
          setCounted(failed instanceof AdminError && failed.code === 'no-route' ? { kind: 'noRoute' } : { kind: 'failed', message: reason(failed) });
        },
      );
      api.list(query).then(
        (page) => {
          if (asked === latest.current) setResult({ kind: 'shown', shown: { query, items: page.items, next: page.next, more: false } });
        },
        (failed: unknown) => {
          if (asked === latest.current) setResult({ kind: 'failed', message: reason(failed) });
        },
      );
    },
    [api],
  );

  useEffect(() => {
    const query = queryOf(start, now());
    if (query !== null) read(query);
  }, [read, start, now]);

  useEffect(() => {
    api.flows().then(
      (listed) => setFlows({ kind: 'loaded', flows: listed }),
      (failed: unknown) => setFlows({ kind: 'failed', message: reason(failed) }),
    );
  }, [api]);

  // an interval not chosen in full, or that ends where it starts, reads nothing, and the list stays as it was
  const readAgain = (chosen: Filters) => {
    const query = queryOf(chosen, now());
    if (query === null) return;
    setFilters(chosen);
    setResult({ kind: 'loading' });
    setCounted({ kind: 'loading' });
    read(query);
  };

  // a count sets the form's status and searches with the whole form, as choosing the status there does
  const chooseStatus = (status: Status | '') => {
    form.current?.setFieldsValue({ status });
    form.current?.submit();
  };

  const loadMore = (shown: Shown) => {
    if (shown.next === null) return;
    const asked = ++latest.current;
    setResult({ kind: 'shown', shown: { ...shown, more: true } });
    api.list(shown.query, shown.next).then(
      (page) => {
        if (asked === latest.current) setResult({ kind: 'shown', shown: { ...shown, items: [...shown.items, ...page.items], next: page.next, more: false } });
      },
      (failed: unknown) => {
        if (asked === latest.current) setResult({ kind: 'failed', message: reason(failed) });
      },
    );
  };

  let strip;
  if (counted.kind === 'loading') strip = <ReadSpinner size="small" label={t('messages.counting')} />;
  else if (counted.kind === 'failed') strip = <Alert showIcon type="error" title={t('messages.counts.unread')} description={counted.message} />;
  else if (counted.kind === 'noRoute') strip = <Alert showIcon type="error" title={t('messages.counts.unread')} description={t('messages.counts.noRoute')} />;
  else {
    const { counts } = counted;
    const bound = counts.since !== null;
    const buttons = (
      <Flex role="group" aria-label={t('messages.byStatus')} gap="small" wrap>
        {STATUSES.map(({ value, label, badge }) => {
          const pressed = filters.status === value;
          const count = texts.intl.formatNumber(counts[value]);
          return (
            <Button
              key={value}
              aria-label={t(bound ? 'messages.byStatus.atLeast' : 'messages.byStatus.count', { status: say(texts, label), count })}
              aria-pressed={pressed}
              color={pressed ? 'primary' : 'default'}
              variant={pressed ? 'outlined' : 'filled'}
              onClick={() => chooseStatus(pressed ? '' : value)}
            >
              <Badge status={badge} text={say(texts, label)} /> <strong>{bound ? `≥ ${count}` : count}</strong>
            </Button>
          );
        })}
      </Flex>
    );
    strip =
      counts.since === null ? (
        buttons
      ) : (
        <Flex vertical gap="small">
          {buttons}
          <Typography.Text type="secondary">
            {t('messages.counts.since', {
              count: texts.intl.formatNumber(STATUSES.reduce((sum, { value }) => sum + counts[value], 0)),
              time: texts.intl.formatTime(counts.since, { timeZone: 'UTC', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZoneName: 'short' }),
            })}
          </Typography.Text>
        </Flex>
      );
  }

  const shown = result.kind === 'shown' ? result.shown : null;
  const more = shown !== null && shown.next !== null && (
    <Flex justify="center">
      <Button icon={<ActionIcon name="older" />} loading={shown.more} disabled={shown.more} onClick={() => loadMore(shown)}>
        {t('messages.more')}
      </Button>
    </Flex>
  );
  // beside a message the list's card and Load more take a column under the search form, the message the rest
  const besideList = (card: ReactNode) => (
    <BesideSplit
      list={
        <Flex vertical gap="large" style={{ paddingInlineEnd: token.padding }}>
          {card}
          {more}
        </Flex>
      }
      message={
        <section aria-label={t('messages.chosen')} style={{ paddingInlineStart: token.padding }}>
          {chosen !== null && beside?.(chosen, () => setChosen(null))}
        </section>
      }
    />
  );
  return (
    <Page title={t('messages.screen.title')}>
      <OpenMessage.Provider value={split ? { open: setChosen, chosen } : { open: onOpen }}>
        <Flex vertical gap="large" ref={listed}>
          {flows.kind === 'failed' && <Alert showIcon type="error" title={t('messages.flows.unread')} description={flows.message} />}
          <ProTable<Listed, Partial<Filters>>
            aria-label={t('messages.screen.title')}
            rowKey="id"
            rowClassName={(row) => (shownBeside && row.id === chosen ? 'rail8-chosen' : '')}
            onRow={(row) => (split ? { onClick: () => setChosen(row.id) } : {})}
            size="small"
            // the one column beside a message holds whole rows, under the card's title that says how they are sorted
            showHeader={!shownBeside}
            columns={columns}
            dataSource={shown?.items ?? []}
            formRef={form}
            form={{
              'aria-label': t('messages.filters'),
              onValuesChange: (changed: Partial<Filters>) => {
                if ('minutes' in changed) setIntervalChosen(changed.minutes === INTERVAL);
                if (AT_ONCE.some((name) => name in changed)) form.current?.submit();
              },
            }}
            search={{ labelWidth: 'auto', defaultCollapsed: false, searchText: t('messages.search') }}
            // the interval's ends reach the filters as picked, not as text
            dateFormatter={false}
            onSubmit={(values) => readAgain(filtersOf(values))}
            onReset={() => {
              setIntervalChosen(false);
              readAgain(start);
            }}
            tableRender={shownBeside ? (_, card) => besideList(card) : undefined}
            tableViewRender={(_, table) => {
              if (result.kind === 'loading') return <ReadSpinner label={t('messages.reading')} />;
              if (result.kind === 'failed')
                return (
                  <Alert
                    showIcon
                    type="error"
                    title={t('messages.list.unread')}
                    description={result.message}
                    action={<Button onClick={() => readAgain(filters)}>{t('frame.tryAgain')}</Button>}
                  />
                );
              return typeof table === 'function' ? table() : table;
            }}
            options={false}
            pagination={false}
            scroll={{ x: 'max-content' }}
            locale={{ emptyText: <Empty description={texts.rich('messages.none', { h2: (chunks) => <h2>{chunks}</h2> })} /> }}
            headerTitle={<h2>{t('messages.newestFirst')}</h2>}
            toolbar={{ multipleLine: true, filter: strip }}
            toolBarRender={() => [
              <Form
                key="open"
                aria-label={t('messages.open.title')}
                onFinish={() => {
                  if (id.trim()) onOpen(id.trim());
                }}
              >
                <Space.Compact>
                  <Input aria-label={t('messages.id')} placeholder={t('messages.id')} value={id} onChange={(e) => setId(e.target.value)} />
                  <Button htmlType="submit" icon={<ActionIcon name="open" />} disabled={!id.trim()}>
                    {t('messages.open')}
                  </Button>
                </Space.Compact>
              </Form>,
              <Button key="refresh" icon={<ActionIcon name="refresh" />} onClick={() => readAgain(filters)}>
                {t('messages.refresh')}
              </Button>,
            ]}
          />
          {!shownBeside && more}
          {!shownBeside && api.executions && shown && flows.kind === 'loaded' &&
            <Table<FlowTitle> size="small" rowKey="id" title={() => <h2>{t('messages.visit.flows')}</h2>}
              dataSource={flows.flows.filter(flow => !shown.query.flow || flow.id === shown.query.flow)}
              columns={[
                { title: t('messages.visit.package'), key: 'package', render: (_, flow) => flow.packageTitle ?? flow.id.split('/')[0],
                  defaultSortOrder: 'ascend', sorter: (a, b) => a.id.split('/')[0]!.localeCompare(b.id.split('/')[0]!) },
                { title: t('messages.flow'), key: 'flow', render: (_, flow) => flow.title || flow.id },
              ]}
              expandable={{ expandedRowRender: flow => <FlowExecutions key={JSON.stringify([shown.query.from, shown.query.to, flow.id])}
                search={api.executions!} flow={flow.id} from={shown.query.from} to={shown.query.to} /> }}
            />}
        </Flex>
      </OpenMessage.Provider>
    </Page>
  );
}
