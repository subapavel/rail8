import { ReloadOutlined } from '@ant-design/icons';
import { ProTable } from '@ant-design/pro-components';
import { Alert, Badge, Button, Empty, Flex, Tag, Tooltip, Typography } from 'antd';
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { useText, type Texts } from '../language';
import { Page } from '../Page';
import { ReadSpinner } from '../ReadSpinner';
import type { ConnectionUse, SystemConnection, SystemEntry, SystemList as Listed, SystemsApi } from './api';

/** The systems on one page of the list. */
const PAGE_SIZE = 50;

type Result = { kind: 'reading' } | { kind: 'failed'; message: string } | { kind: 'read'; list: Listed };

/** A row of the tree: a system, holding its connections as its rows, or one connection of a system. */
type Row = { id: string; system: SystemEntry; rows?: Row[] } | { id: string; connection: SystemConnection };

const STATES: Readonly<Record<string, { status: 'success' | 'warning' | 'default' | 'error'; word: string }>> = {
  set: { status: 'success', word: 'systems.state.set' },
  mocked: { status: 'warning', word: 'systems.state.mocked' },
  stopped: { status: 'default', word: 'systems.state.stopped' },
  missing: { status: 'error', word: 'systems.state.missing' },
};

/** The word of a connection's state in the language shown; a state the UI does not know yet as the node names it. */
const stateWord = ({ t }: Texts, state: string) => (STATES[state] === undefined ? state : t(STATES[state].word));

/** The line of a flow that can reach a connection as plain text, as the Flows column shows it. */
const flowLine = ({ intl }: Texts, use: ConnectionUse) =>
  use.step === 'from'
    ? intl.formatMessage({ id: 'systems.flow.sender' }, { flow: use.flow, code: (chunks: string[]) => chunks.join('') })
    : intl.formatMessage({ id: 'systems.flow.step' }, { flow: use.flow, step: use.step, code: (chunks: string[]) => chunks.join('') });

/** Whether one of the texts the connection's row shows holds `term`, which is lower case. */
const connectionHolds = (texts: Texts, c: SystemConnection, term: string) =>
  [c.key, c.adapter, stateWord(texts, c.state), ...c.flows.map((f) => flowLine(texts, f))].some((text) => text.toLowerCase().includes(term));

/**
 * The rows of `systems` that `term` keeps, which is lower case: a system whose key or instance name holds it with all its
 * connections, else with those of its connections that hold it, and none of its own when none does.
 */
function rowsOf(texts: Texts, systems: readonly SystemEntry[], term: string): Row[] {
  const rows: Row[] = [];
  for (const system of systems) {
    const whole = term === '' || [system.key, system.instanceName ?? ''].some((text) => text.toLowerCase().includes(term));
    const connections = whole ? system.connections : system.connections.filter((c) => connectionHolds(texts, c, term));
    if (!whole && connections.length === 0) continue;
    const children = connections.map((connection) => ({ id: `connection:${connection.key}`, connection }));
    rows.push({ id: `system:${system.key}`, system, ...(children.length === 0 ? {} : { rows: children }) });
  }
  return rows;
}

/** The flows that can reach a connection, one a line: each flow's id with its step, or as the flow's sender. */
function Flows({ connection }: { connection: SystemConnection }) {
  const { rich } = useText();
  if (connection.flows.length === 0) return '-';
  const code = (chunks: ReactNode[]) => <Typography.Text code>{chunks}</Typography.Text>;
  return (
    <Flex vertical>
      {connection.flows.map((use) => (
        <span key={`${use.flow} ${use.step}`}>
          {use.step === 'from' ? rich('systems.flow.sender', { flow: use.flow, code }) : rich('systems.flow.step', { flow: use.flow, step: use.step, code })}
        </span>
      ))}
    </Flex>
  );
}

/**
 * The Systems screen, read-only, as a list page: Refresh in the page's corner and the environment the node runs in
 * beside the heading, which counts the systems shown; one card with a tree of the environment's systems, each with its
 * key and instance name, holding its connections, each with its key, its adapter, its state in the environment (set,
 * mocked, stopped or missing, never a value) and the flows that can reach it. A search by the texts the rows show
 * narrows the tree as it is typed. Every system starts open; a search opens every system it keeps.
 */
export function SystemList({ api }: { api: SystemsApi }) {
  const [result, setResult] = useState<Result>({ kind: 'reading' });
  const [asked, setAsked] = useState(0);
  const refresh = useCallback(() => setAsked((n) => n + 1), []);
  const [query, setQuery] = useState('');
  const [closed, setClosed] = useState<ReadonlySet<string>>(() => new Set());
  const texts = useText();
  const { t } = texts;

  useEffect(() => {
    let current = true;
    api.list().then(
      (list) => current && setResult({ kind: 'read', list }),
      (error: unknown) => current && setResult({ kind: 'failed', message: error instanceof Error ? error.message : String(error) }),
    );
    return () => {
      current = false;
    };
  }, [api, asked]);

  const refreshButton = (
    <Tooltip key="refresh" title={t('systems.refresh')}>
      <Button aria-label={t('systems.refresh')} icon={<ReloadOutlined aria-hidden />} onClick={refresh} />
    </Tooltip>
  );

  let title = t('systems.screen');
  let environment: string | undefined;
  let body: ReactNode;
  if (result.kind === 'reading') {
    body = <ReadSpinner label={t('systems.reading')} />;
  } else if (result.kind === 'failed') {
    body = <Alert showIcon type="error" title={t('systems.unread')} description={result.message} action={<Button onClick={refresh}>{t('frame.tryAgain')}</Button>} />;
  } else {
    const { list } = result;
    const term = query.trim().toLowerCase();
    const rows = rowsOf(texts, list.systems, term);
    const expanded = rows.filter((row) => term !== '' || !closed.has(row.id)).map((row) => row.id);
    title = t('systems.count', { count: rows.length });
    environment = list.environment;
    body = (
      <ProTable<Row>
        aria-label={t('systems.screen')}
        rowKey="id"
        className="rail8-one-line"
        size="small"
        dataSource={rows}
        search={false}
        options={false}
        pagination={{ pageSize: PAGE_SIZE, hideOnSinglePage: true, showSizeChanger: false }}
        expandable={{
          childrenColumnName: 'rows',
          expandedRowKeys: expanded,
          onExpand: (open, row) =>
            term === '' &&
            setClosed((keys) => {
              const next = new Set(keys);
              if (open) next.delete(row.id);
              else next.add(row.id);
              return next;
            }),
        }}
        toolbar={{
          search: {
            'aria-label': t('systems.search'),
            placeholder: t('systems.search.placeholder'),
            allowClear: true,
            value: query,
            onChange: (event) => setQuery(event.target.value),
            onSearch: (value) => setQuery(value),
          },
        }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={list.systems.length > 0 ? t('systems.search.none', { query: query.trim() }) : t('systems.none')}
            />
          ),
        }}
        columns={[
          {
            title: t('systems.key'),
            key: 'key',
            render: (_, row) => <Typography.Text code>{'system' in row ? row.system.key : row.connection.key}</Typography.Text>,
          },
          {
            title: t('systems.instanceName'),
            key: 'instanceName',
            render: (_, row) =>
              'system' in row ? (row.system.instanceName ?? <Badge status="warning" text={t('systems.instanceName.none')} />) : null,
          },
          { title: t('systems.adapter'), key: 'adapter', render: (_, row) => ('connection' in row ? row.connection.adapter : null) },
          {
            title: t('systems.state'),
            key: 'state',
            render: (_, row) =>
              'connection' in row ? <Badge status={STATES[row.connection.state]?.status ?? 'default'} text={stateWord(texts, row.connection.state)} /> : null,
          },
          {
            title: t('systems.flows'),
            key: 'flows',
            className: 'rail8-fill',
            render: (_, row) => ('connection' in row ? <Flows connection={row.connection} /> : null),
          },
        ]}
      />
    );
  }

  return (
    <Page title={title} tags={environment === undefined ? undefined : <Tag>{t('systems.environment', { name: environment })}</Tag>} extra={[refreshButton]}>
      {body}
    </Page>
  );
}
