import { ProCard, ProTable } from '@ant-design/pro-components';
import { Empty, Tag, Typography } from 'antd';
import { useState } from 'react';
import { useText } from '../language';
import { Page } from '../Page';
import type { SystemsApi } from './api';
import { connectionName, flowTitle, holds, NotRead, RefreshButton, useSystems, usedAs } from './parts';

/** A flow's use of a connection of the system. */
interface UseRow {
  id: string;
  pkg: string;
  flow: string;
  connection: string;
  use: string;
}

export interface WhereUsedProps {
  api: SystemsApi;
  /** The key of the system whose connections' uses are listed. */
  systemKey: string;
  /** The key of the one connection whose uses are listed; every connection of the system when absent. */
  connectionKey?: string;
  /** What the page is about, by name: the system, or the connection of it. */
  name: string;
}

/**
 * Where a system or one of its connections is used, as a list page: the flows the node runs that reach it, one row per
 * flow and connection, with the titles of the flow's package and of the flow, "Removed flow" for one the node runs no
 * more, the connection's name for a whole system, and how the flow uses it: as its sender, or at a step. Refresh in the page's corner; the heading counts the rows shown. A search
 * by package, flow, connection and use narrows the rows as it is typed. A system or connection the environment no longer
 * holds says so.
 */
export function WhereUsed({ api, systemKey, connectionKey, name }: WhereUsedProps) {
  const { read, refresh } = useSystems(api);
  const [query, setQuery] = useState('');
  const texts = useText();
  const { t } = texts;
  const refreshButton = <RefreshButton key="refresh" onClick={refresh} />;

  if (read.kind !== 'read') {
    return (
      <Page title={t('systems.whereUsed.of', { name })} extra={[refreshButton]}>
        <NotRead read={read} refresh={refresh} />
      </Page>
    );
  }
  const system = read.list.systems.find((s) => s.key === systemKey);
  const connections = (system?.connections ?? []).filter((c) => connectionKey === undefined || c.key === connectionKey);
  if (system === undefined || connections.length === 0) {
    return (
      <Page title={t('systems.whereUsed.of', { name })} extra={[refreshButton]}>
        <ProCard>
          <Empty description={<Typography.Title level={2}>{t('systems.whereUsed.gone')}</Typography.Title>} />
        </ProCard>
      </Page>
    );
  }
  const uses: UseRow[] = connections
    .flatMap((connection) =>
      connection.flows.map((use) => ({
        id: `${connection.key} ${use.flow.id} ${use.step}`,
        pkg: use.package.title ?? '',
        flow: flowTitle(texts, use),
        connection: connectionName(texts, connection),
        use: usedAs(texts, use),
      })),
    )
    .sort((a, b) => a.pkg.localeCompare(b.pkg) || a.flow.localeCompare(b.flow) || a.connection.localeCompare(b.connection));
  const term = query.trim().toLowerCase();
  const rows = uses.filter((row) => holds(term, row.pkg, row.flow, connectionKey === undefined ? row.connection : '', row.use));
  return (
    <Page
      title={t('systems.whereUsed.count', { name, count: rows.length })}
      tags={<Tag>{t('systems.environment', { name: read.list.environment })}</Tag>}
      extra={[refreshButton]}
    >
      <ProTable<UseRow>
        aria-label={t('systems.whereUsed')}
        rowKey="id"
        className="rail8-one-line"
        size="small"
        dataSource={rows}
        search={false}
        options={false}
        pagination={false}
        toolbar={{
          search: {
            'aria-label': t('systems.whereUsed.search'),
            placeholder: t('systems.whereUsed.search.placeholder'),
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
              description={uses.length > 0 ? t('systems.search.none', { query: query.trim() }) : t('systems.whereUsed.none')}
            />
          ),
        }}
        columns={[
          { title: t('systems.package'), key: 'pkg', render: (_, row) => row.pkg || '-' },
          { title: t('systems.flow'), key: 'flow', render: (_, row) => row.flow },
          ...(connectionKey === undefined ? [{ title: t('systems.connection'), key: 'connection', render: (_: unknown, row: UseRow) => row.connection }] : []),
          { title: t('systems.use'), key: 'use', className: 'rail8-fill', render: (_, row) => row.use },
        ]}
      />
    </Page>
  );
}
