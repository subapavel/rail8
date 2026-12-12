import { ProCard } from '@ant-design/pro-components';
import { FilterOutlined, FolderOutlined } from '@ant-design/icons';
import { Button, Checkbox, Flex, Input, Select, Spin, Switch, Table, Typography, theme, type TableColumnsType } from 'antd';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Page } from '../../src/Page';
import { msg, useText } from '../../src/language';
import { messageTab } from '../../src/messages/screen';
import { duration } from '../../src/messages/progress';
import type { AdminApi, Status } from '../../src/messages/admin';
import type { Screen } from '../../src/screens';
import { TraceDialog, useFlowTrace } from './MonitorTrace';
import { MonitorStep, statusTag } from './MonitorStep';
import { flows, statuses, time, type Flow, type Sample } from './monitor-data';
import cs from '../../locales/cs/pictures/monitor.json';

type Summary = { id: string; name: string; flow?: Flow; rows: Sample[]; children?: Summary[] };
type Filters = { pkg?: string; flow?: string; status?: Status; sender?: string; receiver?: string; retry?: boolean; captured?: boolean; id?: string };
const packages = [...new Set(flows.map((f) => f.pkg))];
const options = (values: string[]) => [...new Set(values)].map((value) => ({ value, label: value }));
const count = (rows: Sample[], status?: Status) => (status ? rows.filter((r) => r.status === status).length : rows.length);
const labels = (label: string, child: ReactNode) => (
  <Flex vertical gap={4}>
    <Typography.Text type="secondary">{label}</Typography.Text>
    {child}
  </Flex>
);

function openMessageTab(api: AdminApi, open: (s: Screen) => void, row: Sample) {
  const flow = flows.find((f) => f.id === row.flow)!;
  open({
    id: 'monitor-proposal:' + row.id,
    title: row.id,
    group: msg('frame.group.monitor'),
    action: 'message.read',
    render: () => (
      <MonitorStep
        sample={row}
        flow={flow}
        openMessage={(sample) => openMessageTab(api, open, sample)}
        baseline={['m-7f3a', 'm-7f39'].includes(row.id) ? () => open(messageTab(api, row.id)) : undefined}
      />
    ),
  });
}

export function MonitorProposal({ api, open, initialMessage }: { api: AdminApi; open: (s: Screen) => void; initialMessage?: string | null }) {
  const texts = useText();
  const { token } = theme.useToken();
  const { data, now, windows } = useFlowTrace();
  const [dialog, configure] = useState<Flow | null>(null);
  const entered = useRef(false);
  const [tab, setTab] = useState('overview');
  const [minutes, setMinutes] = useState(60);
  const [grouped, setGrouped] = useState(true);
  const [advanced, setAdvanced] = useState(false);
  const [overviewFilters, setOverviewFilters] = useState<Filters>({});
  const [messageFilters, setMessageFilters] = useState<Filters>({});
  const filters = tab === 'overview' ? overviewFilters : messageFilters;
  useEffect(() => {
    if (entered.current || !initialMessage || !data) return;
    entered.current = true;
    const row = data.find((r) => r.id === initialMessage);
    if (row) openMessageTab(api, open, row);
  }, [data, api, open, initialMessage]);
  function setFilters(next: Filters) {
    if (tab === 'overview') setOverviewFilters(next);
    else setMessageFilters(next);
  }
  function change(patch: Partial<Filters>) {
    setFilters({ ...filters, ...patch });
  }
  const scope = flows.filter(
    (f) =>
      (!filters.pkg || f.pkg === filters.pkg) &&
      (!filters.flow || f.id === filters.flow) &&
      (!filters.sender || f.sender === filters.sender) &&
      (!filters.receiver || f.receiver === filters.receiver),
  );
  const rows = (data ?? []).filter(
    (r) =>
      Date.parse(r.startedAt) >= now - minutes * 60_000 &&
      scope.some((f) => f.id === r.flow) &&
      (!filters.status || r.status === filters.status) &&
      (!filters.retry || r.attempts > 1) &&
      (!filters.captured || r.captured) &&
      (!filters.id || r.id.toLowerCase().includes(filters.id.toLowerCase())),
  );
  const summaries = scope.map((flow) => ({ id: flow.id, name: flow.name, flow, rows: rows.filter((r) => r.flow === flow.id) }));
  const groups = packages
    .map((pkg) => {
      const children = summaries.filter((row) => row.flow.pkg === pkg);
      return { id: pkg, name: pkg, rows: rows.filter((r) => children.some((s) => s.id === r.flow)), children };
    })
    .filter((g) => g.children.length);
  function drill(summary?: Summary, status?: Status) {
    setMessageFilters({
      ...filters,
      pkg: summary?.flow?.pkg ?? summary?.name ?? filters.pkg,
      flow: summary?.flow?.id ?? (summary ? undefined : filters.flow),
      status: status ?? filters.status,
    });
    setTab('messages');
  }
  function showMessage(row: Sample) {
    openMessageTab(api, open, row);
  }
  const counts = (summary: Summary, status?: Status) => {
    const value = count(summary.rows, status);
    return value ? (
      <Button
        type="link"
        className="rail8-link rail8-count"
        aria-label={[summary.name, status ? cs[status] : cs.all, value].join(' · ')}
        onClick={() => drill(summary, status)}
      >
        {value}
      </Button>
    ) : (
      <Typography.Text type="secondary">0</Typography.Text>
    );
  };
  const columns: TableColumnsType<Summary> = [
    {
      title: cs.flowName,
      key: 'flow',
      width: '25%',
      render: (_, s) =>
        s.flow ? (
          <Button type="link" className="rail8-link" onClick={() => drill(s)}>
            {s.name}
          </Button>
        ) : (
          <Typography.Text strong>
            <FolderOutlined /> {s.name}
          </Typography.Text>
        ),
    },
    ...(!grouped ? [{ title: cs.pkg, key: 'pkg', render: (_: unknown, s: Summary) => s.flow?.pkg }] : []),
    { title: cs.all, key: 'all', align: 'right', render: (_, s) => counts(s) },
    ...statuses.map((status) => ({ title: cs[status], key: status, align: 'right' as const, render: (_: unknown, s: Summary) => counts(s, status) })),
    { title: cs.activity, key: 'last', align: 'center', render: (_, s) => (s.rows[0] ? time(s.rows[0].startedAt) : '–') },
    {
      title: cs.trace,
      key: 'trace',
      render: (_, s) =>
        s.flow && (
          <Button
            size="small"
            type={(windows[s.flow.id]?.to ?? 0) > now ? 'default' : 'link'}
            className={(windows[s.flow.id]?.to ?? 0) > now ? undefined : 'rail8-link'}
            onClick={() => configure(s.flow!)}
          >
            {(windows[s.flow.id]?.to ?? 0) > now ? cs.traceUntil + ' ' + time(windows[s.flow.id]!.to) : cs.traceOff}
          </Button>
        ),
    },
  ];
  const listColumns: TableColumnsType<Sample> = [
    {
      title: cs.messageId,
      key: 'id',
      render: (_, r) => (
        <Button type="link" className="rail8-link" onClick={() => showMessage(r)}>
          {r.id}
        </Button>
      ),
    },
    { title: cs.status, key: 'state', render: (_, r) => statusTag(r.status) },
    { title: cs.flow, key: 'flow', render: (_, r) => flows.find((f) => f.id === r.flow)?.name },
    { title: cs.started, key: 'date', render: (_, r) => time(r.startedAt, true) },
    { title: cs.duration, key: 'duration', render: (_, r) => duration(texts, r.durationNanos) },
    { title: cs.attempts, key: 'attempts', align: 'center', render: (_, r) => r.attempts },
    {
      title: cs.trace,
      key: 'trace',
      render: (_, r) => <Typography.Text type={r.captured ? undefined : 'secondary'}>{r.captured ? cs.traceSaved : '—'}</Typography.Text>,
    },
  ];
  const filterCount = [filters.sender, filters.receiver, filters.retry, filters.captured].filter(Boolean).length;
  const fieldStyle = { minWidth: 150 };
  const tones = { completed: token.colorSuccess, failed: token.colorError, running: token.colorInfo, cancelled: token.colorTextQuaternary };
  return (
    <Page
      title={cs.monitor}
      tabActiveKey={tab}
      onTabChange={(key) => {
        if (key === 'messages') setMessageFilters(overviewFilters);
        setTab(key);
      }}
      tabList={[
        { key: 'overview', tab: cs.overview },
        { key: 'messages', tab: cs.messages },
      ]}
    >
      <Flex vertical gap="middle">
        <ProCard>
          <Flex vertical gap="middle">
            <Flex align="end" gap="middle" wrap>
              {labels(
                cs.period,
                <Select
                  aria-label={cs.period}
                  value={minutes}
                  onChange={setMinutes}
                  style={fieldStyle}
                  options={[
                    { value: 15, label: cs.recent15 },
                    { value: 60, label: cs.recent60 },
                    { value: 1440, label: cs.recentDay },
                  ]}
                />,
              )}
              {labels(
                cs.pkg,
                <Select
                  aria-label={cs.pkg}
                  value={filters.pkg}
                  allowClear
                  placeholder={cs.allPackages}
                  onChange={(pkg) => change({ pkg, flow: undefined })}
                  style={fieldStyle}
                  options={options(packages)}
                />,
              )}
              {labels(
                cs.flow,
                <Select
                  aria-label={cs.flow}
                  value={filters.flow}
                  allowClear
                  placeholder={cs.allFlows}
                  style={{ width: 200 }}
                  onChange={(flow) => change({ flow })}
                  options={flows.filter((f) => !filters.pkg || filters.pkg === f.pkg).map((f) => ({ value: f.id, label: f.name }))}
                />,
              )}
              {labels(
                cs.status,
                <Select
                  aria-label={cs.status}
                  value={filters.status}
                  allowClear
                  placeholder={cs.allStates}
                  style={fieldStyle}
                  onChange={(status) => change({ status })}
                  options={statuses.map((value) => ({ value, label: cs[value] }))}
                />,
              )}
              <Button icon={<FilterOutlined />} onClick={() => setAdvanced(!advanced)}>
                {advanced ? cs.hideFilters : cs.filters}
                {filterCount ? ' (' + filterCount + ')' : ''}
              </Button>
              {Object.values(filters).some(Boolean) && (
                <Button type="link" className="rail8-link" onClick={() => setFilters({})}>
                  {cs.clear}
                </Button>
              )}
            </Flex>
            {advanced && (
              <Flex align="end" gap="middle" wrap>
                {labels(
                  cs.sender,
                  <Select
                    aria-label={cs.sender}
                    allowClear
                    placeholder={cs.any}
                    style={fieldStyle}
                    value={filters.sender}
                    onChange={(sender) => change({ sender })}
                    options={options(flows.map((f) => f.sender))}
                  />,
                )}
                {labels(
                  cs.receiver,
                  <Select
                    aria-label={cs.receiver}
                    allowClear
                    placeholder={cs.any}
                    style={fieldStyle}
                    value={filters.receiver}
                    onChange={(receiver) => change({ receiver })}
                    options={options(flows.map((f) => f.receiver))}
                  />,
                )}
                <Checkbox checked={!!filters.retry} onChange={(e) => change({ retry: e.target.checked })}>
                  {cs.technical}
                </Checkbox>
                <Checkbox checked={!!filters.captured} onChange={(e) => change({ captured: e.target.checked })}>
                  {cs.recorded}
                </Checkbox>
              </Flex>
            )}
          </Flex>
        </ProCard>
        {!data ? (
          <Spin />
        ) : tab === 'overview' ? (
          <>
            <ProCard
              title={<h2>{cs.summary}</h2>}
              headerBordered
              extra={
                <Typography.Text type="secondary">
                  {minutes === 1440 ? '22. 11. ' : ''}
                  {time(now - minutes * 60_000)} – {minutes === 1440 ? '23. 11. ' : ''}
                  {time(now)} · {cs.zone}
                </Typography.Text>
              }
            >
              <Flex gap="large" wrap>
                {([undefined, ...statuses] as const).map((s) => (
                  <Flex
                    key={s ?? 'all'}
                    vertical
                    gap={2}
                    style={{ flex: '1 1 92px', borderLeft: '3px solid ' + (s ? tones[s] : token.colorBorder), paddingInlineStart: token.paddingSM }}
                  >
                    <Typography.Text type="secondary">{s ? cs[s] : cs.all}</Typography.Text>
                    <Button
                      className="rail8-link rail8-count"
                      type="link"
                      style={{ alignSelf: 'flex-start', fontSize: token.fontSizeHeading3, height: 'auto', fontVariantNumeric: 'tabular-nums' }}
                      onClick={() => drill(undefined, s)}
                    >
                      {count(rows, s)}
                    </Button>
                  </Flex>
                ))}
              </Flex>
            </ProCard>
            <ProCard
              headerBordered
              title={<h2>{cs.flows}</h2>}
              extra={
                <Flex gap="small" align="center">
                  <Switch size="small" aria-label={cs.group} checked={grouped} onChange={setGrouped} />
                  {cs.group}
                </Flex>
              }
            >
              <Table<Summary>
                key={String(grouped)}
                rowKey="id"
                size="small"
                expandable={{ defaultExpandAllRows: true, indentSize: 14 }}
                pagination={false}
                dataSource={grouped ? groups : summaries}
                columns={columns}
                scroll={{ x: 850 }}
              />
            </ProCard>
          </>
        ) : (
          <ProCard
            headerBordered
            title={
              <h2>
                {cs.list} · {rows.length}
              </h2>
            }
            extra={
              <Input.Search
                aria-label={cs.idSearch}
                placeholder={cs.idSearch}
                value={filters.id ?? ''}
                allowClear
                onChange={(e) => change({ id: e.target.value })}
              />
            }
          >
            <Table<Sample>
              rowKey="id"
              size="small"
              pagination={{ pageSize: 12, hideOnSinglePage: true, showSizeChanger: false }}
              dataSource={rows}
              columns={listColumns}
              scroll={{ x: 770 }}
              locale={{ emptyText: cs.noMatch }}
            />
          </ProCard>
        )}
      </Flex>
      {dialog && <TraceDialog flow={dialog} close={() => configure(null)} openMessage={showMessage} />}
    </Page>
  );
}
