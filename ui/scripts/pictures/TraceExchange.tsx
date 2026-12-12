import { Alert, Flex, Switch, Table, Tabs, Tag, Typography, theme } from 'antd';
import { useState } from 'react';
import cs from '../../locales/cs/pictures/monitor.json';
import type { StepRecord } from '../../src/messages/admin';
import { stepExchange, time, type Flow, type Sample, type Snapshot } from './monitor-data';

type Field = { key: string; before?: string; after?: string; change: 'same' | 'added' | 'removed' | 'modified' };
const colors = { added: 'success', removed: 'error', modified: 'processing', same: 'default' } as const;
function Fields({
  before,
  after,
  onlyChanges,
  toggle,
}: {
  before: Record<string, string>;
  after?: Record<string, string>;
  onlyChanges: boolean;
  toggle: (checked: boolean) => void;
}) {
  const keys = new Set([...Object.keys(before), ...Object.keys(after ?? {})]);
  const rows = Array.from(keys, (key): Field => {
    const left = before[key],
      right = after?.[key];
    return {
      key,
      before: left,
      after: right,
      change: !after || left === right ? 'same' : left === undefined ? 'added' : right === undefined ? 'removed' : 'modified',
    };
  });
  return (
    <Flex vertical gap="small">
      {after ? (
        <Flex align="center" gap="small">
          <Switch size="small" aria-label={cs.changesOnly} checked={onlyChanges} onChange={toggle} />
          {cs.changesOnly}
        </Flex>
      ) : (
        <Alert type="info" showIcon title={cs.noAfter} />
      )}
      <Table<Field>
        size="small"
        rowKey="key"
        pagination={false}
        locale={{ emptyText: cs.noChanges }}
        dataSource={after && onlyChanges ? rows.filter((r) => r.change !== 'same') : rows}
        columns={[
          { title: cs.field, dataIndex: 'key' },
          { title: cs.before, render: (_, r) => <Typography.Text>{r.before ?? '—'}</Typography.Text> },
          ...(after
            ? [
                { title: cs.after, render: (_: unknown, r: Field) => <Typography.Text>{r.after ?? '—'}</Typography.Text> },
                { title: cs.change, render: (_: unknown, r: Field) => <Tag color={colors[r.change]}>{cs[r.change]}</Tag> },
              ]
            : []),
        ]}
      />
    </Flex>
  );
}

function Body({ title, snapshot }: { title: string; snapshot?: Snapshot }) {
  const { token } = theme.useToken();
  return (
    <Flex vertical gap={6} style={{ flex: '1 1 190px', minWidth: 0 }}>
      <Typography.Text strong>{title}</Typography.Text>
      {snapshot ? (
        <>
          <Typography.Text type="secondary">{snapshot.headers['Content-Type']}</Typography.Text>
          <pre
            style={{
              margin: 0,
              minHeight: 90,
              padding: token.paddingSM,
              background: token.colorFillQuaternary,
              border: '1px solid ' + token.colorBorderSecondary,
              borderRadius: token.borderRadius,
              whiteSpace: 'pre-wrap',
              overflowWrap: 'anywhere',
              fontFamily: token.fontFamilyCode,
            }}
          >
            {snapshot.body}
          </pre>
        </>
      ) : (
        <Typography.Text type="secondary">{cs.noAfter}</Typography.Text>
      )}
    </Flex>
  );
}

export function TraceExchange({ sample, flow, step }: { sample: Sample; flow: Flow; step: StepRecord }) {
  const [onlyChanges, toggle] = useState(true);
  const { before, after } = stepExchange(sample, flow, step);
  const events = [
    { key: 'start', at: step.startedAt, event: cs.stepBegan },
    {
      key: 'end',
      at: Date.parse(step.startedAt) + step.wallNanos / 1e6,
      event: step.outcome === 'FAILED' ? cs.stepFailed : step.outcome === 'FILTERED' ? cs.stepFiltered : cs.stepCompleted,
    },
  ];
  return (
    <Tabs
      items={[
        {
          key: 'content',
          label: cs.content,
          children: (
            <Flex gap="middle" wrap>
              <Body title={cs.before} snapshot={before} />
              <Body title={cs.after} snapshot={after} />
            </Flex>
          ),
        },
        ...(['headers', 'properties'] as const).map((key) => ({
          key,
          label: cs[key],
          children: <Fields before={before[key]} after={after?.[key]} onlyChanges={onlyChanges} toggle={toggle} />,
        })),
        {
          key: 'events',
          label: cs.events,
          children: (
            <Table
              size="small"
              pagination={false}
              dataSource={events}
              columns={[
                { title: cs.eventTime, render: (_, r) => time(r.at, true) },
                { title: cs.event, dataIndex: 'event' },
              ]}
            />
          ),
        },
      ]}
    />
  );
}
