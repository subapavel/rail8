import { HomeOutlined } from '@ant-design/icons';
import { Alert, Button, Card, Col, Empty, Flex, Row, Space, Statistic, Table, theme, Tooltip, Typography } from 'antd';
import { useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { GitCredentialsAlert } from './GitCredentialsAlert';
import { flowWords } from './keys';
import { instant, msg, useText, type Texts } from './language';
import {
  hourStarts,
  HOURS,
  httpOverviewApi,
  total,
  type Behind,
  type Deployed,
  type EndingCertificate,
  type ExpiringToken,
  type Failure,
  type MessageStatus,
  type OverviewApi,
  type PoolNode,
  type StatusCounts,
  type WorkCount,
  type WorkCounts,
} from './overview';
import { Page } from './Page';
import { ReadSpinner } from './ReadSpinner';
import { ActionIcon, KindIcon, StateTag, UserName, type Status } from './rows';
import { RegisteredScreens, type Screen } from './screens';
import { useAccess } from './SessionGate';

/** One part of the overview: not asked for, as for a caller who may not read it; read; or refused, with the reason. */
type Part<T> = { kind: 'none' } | { kind: 'read'; value: T } | { kind: 'failed'; reason: string };

/** What Home shows, each part as it was read. */
interface Overview {
  hours: Part<{ from: Date; to: Date; counts: StatusCounts }[]>;
  failures: Part<Failure[]>;
  packages: Part<Deployed[]>;
  flows: Part<Deployed[]>;
  unset: Part<number>;
  tokens: Part<ExpiringToken[]>;
  certificates: Part<EndingCertificate[]>;
  nodes: Part<PoolNode[]>;
  work: Part<WorkCounts>;
}

/** The text of each part that names it when it could not be read. */
const UNREAD: Record<keyof Overview, string> = {
  hours: 'frame.home.unread.counts',
  failures: 'frame.home.unread.failures',
  packages: 'frame.home.unread.packages',
  flows: 'frame.home.unread.flows',
  unset: 'frame.home.unread.connections',
  tokens: 'frame.home.unread.tokens',
  certificates: 'frame.home.unread.certificates',
  nodes: 'frame.home.unread.nodes',
  work: 'frame.home.unread.work',
};

/** The statuses in the order Home shows them, each with its word and its meaning in the status vocabulary. */
const STATUSES: { status: MessageStatus; word: string; meaning: Status }[] = [
  { status: 'completed', word: 'frame.home.completed', meaning: 'success' },
  { status: 'failed', word: 'frame.home.failed', meaning: 'error' },
  { status: 'running', word: 'frame.home.running', meaning: 'processing' },
  { status: 'cancelled', word: 'frame.home.cancelled', meaning: 'default' },
];

/** How many counts Home asks the node for at a time: the size of the node's pool of connections for counts. */
const COUNTS_AT_ONCE = 2;

/** The Messages screen's time range that matches the hours counted, in minutes. */
const RANGE_MINUTES = String(HOURS * 60);

const BROWSER_CLOCK = () => new Date();

const reasonOf = (failed: unknown) => (failed instanceof Error ? failed.message : String(failed));

/** Reads `read` when `may`; a refusal becomes the part's reason. */
async function part<T>(may: boolean, read: () => Promise<T>): Promise<Part<T>> {
  if (!may) return { kind: 'none' };
  try {
    return { kind: 'read', value: await read() };
  } catch (failed) {
    return { kind: 'failed', reason: reasonOf(failed) };
  }
}

/** Reads every part of the overview the caller may read, the counts of each hour that ends at `now`. */
async function readOverview(api: OverviewApi, may: (action: string) => boolean, now: Date): Promise<Overview> {
  const starts = hourStarts(now);
  const messages = may('message.read');
  const deployments = may('deployment.read');
  const [hours, failures, packages, flows, unset, tokens, certificates, nodes, work] = await Promise.all([
    part(messages, async () => {
      // at most COUNTS_AT_ONCE counts at a time: the node counts on a pool of that many connections, and a count that
      // waits too long for one is refused
      const hours: { from: Date; to: Date; counts: StatusCounts }[] = [];
      for (let n = 0; n < HOURS; n += COUNTS_AT_ONCE) {
        const batch = starts.slice(n, Math.min(n + COUNTS_AT_ONCE, HOURS)).map(async (from, i) => {
          const to = starts[n + i + 1]!;
          return { from, to, counts: await api.counts(from.toISOString(), to.toISOString()) };
        });
        hours.push(...(await Promise.all(batch)));
      }
      return hours;
    }),
    part(messages, () => api.failures(starts[0]!.toISOString(), now.toISOString())),
    part(deployments, () => api.packages()),
    part(deployments, () => api.flows()),
    part(deployments, () => api.unsetConnections()),
    part(may('token.read'), () => api.tokens()),
    part(may('secret.list'), () => api.certificates()),
    part(deployments, () => api.nodes()),
    part(messages, () => api.work()),
  ]);
  return { hours, failures, packages, flows, unset, tokens, certificates, nodes, work };
}

/** Opens the registered screen `id`, or the tab its `focus` names, when the screen is there and takes it. */
function useOpener(open: (screen: Screen) => void) {
  const screens = useContext(RegisteredScreens);
  return useCallback(
    (id: string, focus?: Record<string, string>) => {
      const screen = screens.find((entry) => entry.id === id);
      const shown = screen && focus ? (screen.focus?.(focus) ?? null) : screen;
      if (shown) open(shown);
    },
    [screens, open],
  );
}

/** A section of Home: a card with its title as a heading of level 2, named by it as a region. */
function Section({ title, extra, children }: { title: string; extra?: ReactNode; children: ReactNode }) {
  return (
    <Card role="region" aria-label={title} title={<h2>{title}</h2>} extra={extra} className="rail8-fill-height">
      {children}
    </Card>
  );
}

/** A number as a link that opens what it counts, named by its word and the number; marked "at least" when it is a lower bound. */
function CountLink({ word, value, atLeast, onOpen }: { word: string; value: number; atLeast?: boolean; onOpen: () => void }) {
  const texts = useText();
  const { t } = texts;
  const number = texts.intl.formatNumber(value);
  return (
    <Button type="link" className="rail8-link rail8-count" aria-label={t(atLeast ? 'frame.home.count.atLeast' : 'frame.home.count', { name: word, value: number })} onClick={onOpen}>
      {atLeast ? t('frame.home.atLeast', { value: number }) : number}
    </Button>
  );
}

/**
 * The counts of the hours as stacked bars, one per hour, each naming its hour and its counts in its tooltip. The tooltip
 * opens below the bars and lets the pointer through, so it never covers or blocks the counts above them.
 */
function HourBars({ hours }: { hours: { from: Date; to: Date; counts: StatusCounts }[] }) {
  const texts = useText();
  const { t } = texts;
  const { token } = theme.useToken();
  const colours: Record<MessageStatus, string> = {
    completed: token.colorSuccess,
    failed: token.colorError,
    running: token.colorPrimary,
    cancelled: token.colorTextQuaternary,
  };
  const sums = hours.map(({ counts }) => counts.completed + counts.failed + counts.running + counts.cancelled);
  const highest = Math.max(...sums);
  const time = (at: Date) => texts.intl.formatTime(at, { hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZone: 'UTC' });
  const height = token.controlHeightLG * 3;
  return (
    <Flex vertical gap="small">
      <Flex role="list" aria-label={t('frame.home.perHour')} align="flex-end" gap={token.marginXXS} style={{ height }}>
        {hours.map(({ from, to, counts }, n) => {
          const label = t(counts.since === null ? 'frame.home.hour' : 'frame.home.hour.atLeast', {
            from: time(from),
            to: time(to),
            completed: texts.intl.formatNumber(counts.completed),
            failed: texts.intl.formatNumber(counts.failed),
            running: texts.intl.formatNumber(counts.running),
            cancelled: texts.intl.formatNumber(counts.cancelled),
          });
          return (
            <Tooltip key={from.toISOString()} title={label} placement="bottom" classNames={{ root: 'rail8-tooltip-passive' }}>
              <Flex role="listitem" aria-label={label} tabIndex={0} vertical justify="flex-end" gap={2} className="rail8-bar" style={{ height: '100%' }}>
                {STATUSES.filter(({ status }) => counts[status] > 0)
                  .reverse()
                  .map(({ status }, i) => (
                    <div
                      key={status}
                      style={{
                        height: `${(counts[status] / highest) * 100}%`,
                        minHeight: 2,
                        background: colours[status],
                        borderRadius: i === 0 ? `${token.borderRadiusSM}px ${token.borderRadiusSM}px 0 0` : 0,
                      }}
                    />
                  ))}
                {sums[n] === 0 && <div style={{ height: 1, background: token.colorBorderSecondary }} />}
              </Flex>
            </Tooltip>
          );
        })}
      </Flex>
      <Flex justify="space-between">
        {hours
          .filter((_, n) => n % 6 === 0)
          .map(({ from }) => (
            <Typography.Text key={from.toISOString()} type="secondary">
              {time(from)}
            </Typography.Text>
          ))}
        <Typography.Text type="secondary">{t('frame.home.now')}</Typography.Text>
      </Flex>
    </Flex>
  );
}

/** The messages of the last hours: a count per status, each opening those messages, above the bars of each hour. */
function MessagesSection({ hours, show }: { hours: Part<{ from: Date; to: Date; counts: StatusCounts }[]>; show: (id: string, focus?: Record<string, string>) => void }) {
  const texts = useText();
  const { t } = texts;
  const title = t('frame.home.messages', { hours: HOURS });
  if (hours.kind === 'none') return null;
  if (hours.kind === 'failed') {
    return (
      <Section title={title}>
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('frame.home.unread.short')} />
      </Section>
    );
  }
  const sum = total(hours.value.map(({ counts }) => counts));
  const none = STATUSES.every(({ status }) => sum[status] === 0);
  return (
    <Section title={title}>
      <Flex vertical gap="large">
        <Row gutter={[16, 16]}>
          {STATUSES.map(({ status, word, meaning }) => (
            <Col key={status} xs={12} md={6}>
              <Statistic
                title={<StateTag status={meaning} text={t(word)} />}
                value={sum[status]}
                formatter={() => (
                  <CountLink word={t(word)} value={sum[status]} atLeast={sum.since !== null} onOpen={() => show('messages', { status, minutes: RANGE_MINUTES })} />
                )}
              />
            </Col>
          ))}
        </Row>
        {none ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('frame.home.messages.none', { hours: HOURS })} /> : <HourBars hours={hours.value} />}
      </Flex>
    </Section>
  );
}

/** The newest failed messages, each by its arrival, which opens it, its flow and its business keys. */
function FailuresSection({ failures, show }: { failures: Part<Failure[]>; show: (id: string, focus?: Record<string, string>) => void }) {
  const texts = useText();
  const { t } = texts;
  if (failures.kind === 'none') return null;
  return (
    <Section title={t('frame.home.failures')}>
      <Table<Failure>
        size="small"
        rowKey="id"
        pagination={false}
        dataSource={failures.kind === 'read' ? failures.value : []}
        locale={{
          emptyText: (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={failures.kind === 'read' ? t('frame.home.failures.none', { hours: HOURS }) : t('frame.home.unread.short')} />
          ),
        }}
        columns={[
          {
            title: t('frame.home.startedAt'),
            key: 'startedAt',
            className: 'rail8-nowrap',
            render: (_, row) => (
              <Button type="link" className="rail8-link" onClick={() => show('messages', { message: row.id })}>
                {instant(texts, row.startedAt)}
              </Button>
            ),
          },
          { title: t('frame.home.flow'), key: 'flow', render: (_, row) => flowWords(texts, row.flow) },
          {
            title: t('frame.home.keys'),
            key: 'keys',
            render: (_, row) =>
              Object.keys(row.keys).length === 0
                ? '-'
                : Object.entries(row.keys)
                    .map(([name, value]) => `${name}=${value}`)
                    .join(', '),
          },
        ]}
      />
    </Section>
  );
}

/** How many of `items` are in `state`. */
const inState = (items: Deployed[], state: Deployed['state']) => items.filter((item) => item.state === state).length;

/** A count of the Deployed section, or `-` when its part could not be read. */
function DeployedCount({ word, read, onOpen }: { word: string; read: Part<number>; onOpen: () => void }) {
  return <Statistic title={word} value={read.kind === 'read' ? read.value : '-'} formatter={read.kind === 'read' ? () => <CountLink word={word} value={read.value} onOpen={onOpen} /> : undefined} />;
}

/** What the node runs, with what failed to start, and the connections of its environment that have no value set. */
function DeployedSection({ overview, show }: { overview: Overview; show: (id: string) => void }) {
  const { t } = useText();
  const { packages, flows, unset } = overview;
  if (packages.kind === 'none') return null;
  const count = (items: Part<Deployed[]>): Part<number> => (items.kind === 'read' ? { kind: 'read', value: items.value.length } : items.kind === 'failed' ? items : { kind: 'none' });
  // each state with a count is a link to Packages, which shows what the node runs
  const states: ReactNode[] = [];
  const state = (key: string, status: Status, text: string) =>
    states.push(
      <Button key={key} type="link" className="rail8-link" aria-label={text} onClick={() => show('packages')}>
        <StateTag status={status} text={text} />
      </Button>,
    );
  if (packages.kind === 'read' && inState(packages.value, 'FAILED') > 0) state('packages', 'error', t('frame.home.packages.failed', { count: inState(packages.value, 'FAILED') }));
  if (flows.kind === 'read' && inState(flows.value, 'FAILED') > 0) state('failed', 'error', t('frame.home.flows.failed', { count: inState(flows.value, 'FAILED') }));
  if (flows.kind === 'read' && inState(flows.value, 'RESTARTING') > 0) state('restarting', 'processing', t('frame.home.flows.restarting', { count: inState(flows.value, 'RESTARTING') }));
  const nothing = packages.kind === 'read' && packages.value.length === 0;
  return (
    <Section title={t('frame.home.deployed')}>
      <Flex vertical gap="large">
        {nothing ? (
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('frame.home.packages.none')} />
        ) : (
          <Row gutter={[16, 16]}>
            <Col span={12}>
              <DeployedCount word={t('frame.home.packages')} read={count(packages)} onOpen={() => show('packages')} />
            </Col>
            <Col span={12}>
              <DeployedCount word={t('frame.home.flows')} read={count(flows)} onOpen={() => show('packages')} />
            </Col>
          </Row>
        )}
        {states.length > 0 && <Flex wrap gap="small">{states}</Flex>}
        <DeployedCount word={t('frame.home.connections.unset')} read={unset} onOpen={() => show('systems')} />
      </Flex>
    </Section>
  );
}

/** The words of a package a node runs other than the pool records it. */
function behindWords(t: Texts['t'], { package: name, version, runs }: Behind): string {
  if (version === null) return t(runs === null ? 'frame.home.nodes.behind.neither' : 'frame.home.nodes.behind.dropped', { package: name, runs });
  if (runs === version) return t('frame.home.nodes.behind.commit', { package: name, version });
  return t(runs === null ? 'frame.home.nodes.behind.missing' : 'frame.home.nodes.behind.both', { package: name, runs, version });
}

/**
 * The nodes of the pool: how many are up and how many have a lease that ended, and each node that is not as the pool
 * records it, with what it runs otherwise and why its install was refused. A node that is up and runs the pool's records
 * is only counted. No screen lists the nodes, so the numbers open nothing.
 */
function NodesSection({ nodes }: { nodes: Part<PoolNode[]> }) {
  const texts = useText();
  const { t } = texts;
  if (nodes.kind === 'none') return null;
  const title = t('frame.home.nodes');
  if (nodes.kind === 'failed') {
    return (
      <Section title={title}>
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('frame.home.unread.short')} />
      </Section>
    );
  }
  const ended = nodes.value.filter((node) => node.state === 'lease-ended');
  const up = nodes.value.length - ended.length;
  const notice = nodes.value.filter((node) => node.state === 'lease-ended' || node.behind.length > 0);
  return (
    <Section title={title}>
      <Flex vertical gap="large">
        <Row gutter={[16, 16]}>
          <Col span={12}>
            <Statistic title={t('frame.home.nodes.up')} value={texts.intl.formatNumber(up)} />
          </Col>
          <Col span={12}>
            <Statistic title={t('frame.home.nodes.ended')} value={texts.intl.formatNumber(ended.length)} />
          </Col>
        </Row>
        {notice.length === 0 ? (
          <Typography.Text type="secondary">{t('frame.home.nodes.fine')}</Typography.Text>
        ) : (
          <Flex vertical gap="middle" component="ul" className="rail8-plain-list" aria-label={t('frame.home.nodes.notice')}>
            {notice.map((node) => (
              <Flex key={node.node} vertical gap="small" component="li">
                <Flex wrap gap="small" align="center">
                  <Typography.Text strong>{node.node}</Typography.Text>
                  {node.state === 'lease-ended' ? (
                    <StateTag status="error" text={t('frame.home.nodes.ended.what')} />
                  ) : (
                    <StateTag status="warning" text={t('frame.home.nodes.behind')} />
                  )}
                </Flex>
                {node.behind?.map((behind) => (
                  <Flex key={behind.package} vertical>
                    <Typography.Text>{behindWords(t, behind)}</Typography.Text>
                    {behind.why.map((line) => (
                      <Typography.Text key={line} type="secondary">
                        {line}
                      </Typography.Text>
                    ))}
                  </Flex>
                ))}
              </Flex>
            ))}
          </Flex>
        )}
      </Flex>
    </Section>
  );
}

/** The kinds of work an operator resolves, in the order Home shows them, each with its word. */
const WORK: { kind: keyof WorkCounts; word: string }[] = [
  { kind: 'held', word: 'frame.home.work.held' },
  { kind: 'stopped', word: 'frame.home.work.stopped' },
  { kind: 'lost', word: 'frame.home.work.lost' },
];

/** The work an operator has to resolve, counted: held messages, stopped keys and lost bodies. No screen lists them, so the numbers open nothing. */
function WorkSection({ work }: { work: Part<WorkCounts> }) {
  const texts = useText();
  const { t } = texts;
  if (work.kind === 'none') return null;
  const title = t('frame.home.work');
  if (work.kind === 'failed') {
    return (
      <Section title={title}>
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('frame.home.unread.short')} />
      </Section>
    );
  }
  const shown = ({ rows, more }: WorkCount) => (more ? t('frame.home.work.more', { value: texts.intl.formatNumber(rows) }) : texts.intl.formatNumber(rows));
  const none = WORK.every(({ kind }) => work.value[kind].rows === 0);
  return (
    <Section title={title}>
      <Flex vertical gap="large">
        <Row gutter={[16, 16]}>
          {WORK.map(({ kind, word }) => (
            <Col key={kind} span={8}>
              <Statistic title={t(word)} value={shown(work.value[kind])} />
            </Col>
          ))}
        </Row>
        {none && <Typography.Text type="secondary">{t('frame.home.work.none')}</Typography.Text>}
      </Flex>
    </Section>
  );
}

/** One row of the Expires soon section: a key pair's certificate or a token. */
type Expiring = { kind: 'keyPair'; name: string; user?: undefined; at: string; ended: boolean } | { kind: 'token'; name: string; user: string; at: string; ended: false };

/** The certificates that end within 30 days or have ended, and the tokens that expire within 14 days, soonest first. */
function ExpiresSection({ overview, show }: { overview: Overview; show: (id: string) => void }) {
  const texts = useText();
  const { t } = texts;
  const { tokens, certificates } = overview;
  if (tokens.kind === 'none' && certificates.kind === 'none') return null;
  const rows: Expiring[] = [
    ...(certificates.kind === 'read' ? certificates.value.map((c): Expiring => ({ kind: 'keyPair', name: c.name, at: c.notAfter, ended: c.certificate === 'ended' })) : []),
    ...(tokens.kind === 'read' ? tokens.value.map((token): Expiring => ({ kind: 'token', name: token.name, user: token.user, at: token.expiresAt, ended: false })) : []),
  ].sort((a, b) => a.at.localeCompare(b.at));
  const unread = tokens.kind === 'failed' || certificates.kind === 'failed';
  return (
    <Section title={t('frame.home.expires')}>
      <Table<Expiring>
        size="small"
        rowKey={(row) => `${row.kind}:${row.user ?? ''}:${row.name}`}
        pagination={false}
        dataSource={rows}
        locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t(unread ? 'frame.home.unread.short' : 'frame.home.expires.none')} /> }}
        columns={[
          {
            title: t('frame.home.name'),
            key: 'name',
            render: (_, row) => (
              <Space size="small">
                <Tooltip title={t(row.kind === 'keyPair' ? 'frame.home.kind.keyPair' : 'frame.home.kind.token')}>
                  <span role="img" aria-label={t(row.kind === 'keyPair' ? 'frame.home.kind.keyPair' : 'frame.home.kind.token')}>
                    <KindIcon kind={row.kind} />
                  </span>
                </Tooltip>
                <Button type="link" className="rail8-link" onClick={() => show(row.kind === 'keyPair' ? 'secrets' : 'tokens')}>
                  {row.name}
                </Button>
              </Space>
            ),
          },
          { title: t('frame.home.user'), key: 'user', className: 'rail8-nowrap', render: (_, row) => (row.user === undefined ? '-' : <UserName name={row.user} />) },
          { title: t('frame.home.ends'), key: 'ends', className: 'rail8-nowrap', render: (_, row) => instant(texts, row.at) },
          {
            title: t('frame.home.state'),
            key: 'state',
            className: 'rail8-nowrap',
            render: (_, row) => <StateTag status={row.ended ? 'error' : 'warning'} text={t(row.ended ? 'frame.home.ended' : 'frame.home.ending')} />,
          },
        ]}
      />
    </Section>
  );
}

/** The parts that could not be read, each with its reason, and Try again. */
function Unread({ overview, again }: { overview: Overview; again: () => void }) {
  const texts = useText();
  const { t } = texts;
  const failed = (Object.keys(UNREAD) as (keyof Overview)[]).flatMap((name) => {
    const read = overview[name];
    return read.kind === 'failed' ? [{ name, reason: read.reason }] : [];
  });
  if (failed.length === 0) return null;
  const none = Object.values(overview).every((read: Part<unknown>) => read.kind !== 'read');
  return (
    <Alert
      type={none ? 'error' : 'warning'}
      showIcon
      title={t(none ? 'frame.home.unread.all' : 'frame.home.unread')}
      description={
        <ul>
          {failed.map(({ name, reason }) => (
            <li key={name}>{t(UNREAD[name], { reason })}</li>
          ))}
        </ul>
      }
      action={
        <Button size="small" icon={<ActionIcon name="refresh" />} onClick={again}>
          {t('frame.tryAgain')}
        </Button>
      }
    />
  );
}

/** Whether `overview` holds no part the caller may read. */
const nothingAllowed = (overview: Overview) => Object.values(overview).every((read: Part<unknown>) => read.kind === 'none');

/**
 * The first page, an overview of the node: the warning while its git credentials are refused; the messages that arrived
 * in the last 24 hours, counted in each status and drawn hour by hour; the packages and flows it runs and the connections
 * not set; the nodes of the pool and the work an operator has to resolve; the latest failures; and the certificates and
 * tokens that end soon. Each part shows only to a caller who may read it, every number that a screen lists opens that
 * screen, and Refresh reads it all again up to now.
 */
function Home({ api, now, open }: { api: OverviewApi; now: () => Date; open: (screen: Screen) => void }) {
  const access = useAccess();
  const texts = useText();
  const { t } = texts;
  const show = useOpener(open);
  const [overview, setOverview] = useState<Overview | null>(null);
  const [asked, setAsked] = useState(0);
  // the actions the caller may do, as one text, so that a read starts again only when they change
  const allowed = useMemo(
    () => ['message.read', 'deployment.read', 'token.read', 'secret.list'].filter((action) => access(action) === true).join(' '),
    [access],
  );

  useEffect(() => {
    let live = true;
    void readOverview(api, (action) => allowed.split(' ').includes(action), now()).then((read) => {
      if (live) setOverview(read);
    });
    return () => {
      live = false;
    };
  }, [api, now, allowed, asked]);

  const again = () => {
    setOverview(null);
    setAsked((n) => n + 1);
  };

  return (
    <Page
      title={t('frame.home')}
      extra={[
        <Button key="refresh" icon={<ActionIcon name="refresh" />} onClick={again}>
          {t('frame.refresh')}
        </Button>,
      ]}
    >
      <Flex vertical gap="large">
        <GitCredentialsAlert />
        {overview === null ? (
          <Flex justify="center">
            <ReadSpinner label={t('frame.home.reading')} />
          </Flex>
        ) : nothingAllowed(overview) ? (
          <Empty description={<h2>{t('frame.home.nothing')}</h2>} />
        ) : (
          <>
            <Unread overview={overview} again={again} />
            <Row gutter={[16, 16]}>
              {overview.hours.kind !== 'none' && (
                <Col xs={24} xl={16}>
                  <MessagesSection hours={overview.hours} show={show} />
                </Col>
              )}
              {overview.packages.kind !== 'none' && (
                <Col xs={24} xl={8}>
                  <DeployedSection overview={overview} show={show} />
                </Col>
              )}
              {overview.nodes.kind !== 'none' && (
                <Col xs={24} xl={12}>
                  <NodesSection nodes={overview.nodes} />
                </Col>
              )}
              {overview.work.kind !== 'none' && (
                <Col xs={24} xl={12}>
                  <WorkSection work={overview.work} />
                </Col>
              )}
              {overview.failures.kind !== 'none' && (
                <Col xs={24} xl={12}>
                  <FailuresSection failures={overview.failures} show={show} />
                </Col>
              )}
              {(overview.tokens.kind !== 'none' || overview.certificates.kind !== 'none') && (
                <Col xs={24} xl={12}>
                  <ExpiresSection overview={overview} show={show} />
                </Col>
              )}
            </Row>
          </>
        )}
      </Flex>
    </Page>
  );
}

/** Home over `api`, with `now` the time the hours it counts end at (the browser's clock by default). */
export function homeScreen(api: OverviewApi, now: () => Date = BROWSER_CLOCK): Screen {
  return {
    id: 'home',
    title: msg('frame.home'),
    group: msg('frame.group.overview'),
    icon: <HomeOutlined />,
    render: (open) => <Home api={api} now={now} open={open} />,
  };
}

/** Home over the node's admin API. */
export const home: Screen = homeScreen(httpOverviewApi());

