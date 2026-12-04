import { ProCard } from '@ant-design/pro-components';
import { Badge, Button, Descriptions, Empty, Table, Tag, Typography } from 'antd';
import { useText } from '../language';
import { Page } from '../Page';
import type { SystemConnection, SystemEntry, SystemsApi } from './api';
import { connectionName, NotRead, partnerOf, RefreshButton, State, systemTitle, useSystems } from './parts';

/** What a connection's row opens to: its type, its state, its description, and its key, small, to copy into a flow file. */
function ConnectionFacts({ connection }: { connection: SystemConnection }) {
  const { t } = useText();
  return (
    <Descriptions
      size="small"
      column={2}
      aria-label={t('systems.connection.of', {
        name: connectionName(connection),
      })}
      items={[
        { key: 'type', label: t('systems.type'), children: connection.adapter },
        {
          key: 'state',
          label: t('systems.state'),
          children: <State state={connection.state} />,
        },
        {
          key: 'description',
          label: t('systems.description'),
          span: 2,
          children: connection.description || '-',
        },
        {
          key: 'key',
          label: t('systems.connection.key'),
          span: 2,
          children: (
            <Typography.Text type="secondary" code copyable={{ tooltips: [t('systems.copy'), t('systems.copied')] }}>
              {connection.key}
            </Typography.Text>
          ),
        },
      ]}
    />
  );
}

export interface SystemTabProps {
  api: SystemsApi;
  /** The key of the system the tab shows. */
  systemKey: string;
  /** Opens the flows that use the system, or one of its connections. */
  onWhereUsed: (system: SystemEntry, connection?: SystemConnection) => void;
}

/**
 * The tab of one system, as a detail page: its name with its partner as the heading, the environment beside it, Refresh
 * and Where used in its corner, and its partner, instance name and description as its facts. Below, one card with its
 * connections, one row each, with its name, its type, its state in the environment and its description, and Where used;
 * a row opens to the connection's facts. Never a value. A system the environment no longer holds says so.
 */
export function SystemTab({ api, systemKey, onWhereUsed }: SystemTabProps) {
  const { read, refresh } = useSystems(api);
  const texts = useText();
  const { t } = texts;
  const refreshButton = <RefreshButton key="refresh" onClick={refresh} />;

  if (read.kind !== 'read') {
    return (
      <Page title={systemKey} extra={[refreshButton]}>
        <NotRead read={read} refresh={refresh} />
      </Page>
    );
  }
  const system = read.list.systems.find((s) => s.key === systemKey);
  if (system === undefined) {
    return (
      <Page title={systemKey} extra={[refreshButton]}>
        <ProCard>
          <Empty description={<Typography.Title level={2}>{t('systems.gone')}</Typography.Title>} />
        </ProCard>
      </Page>
    );
  }
  return (
    <Page
      title={systemTitle(texts, system)}
      tags={<Tag>{t('systems.environment', { name: read.list.environment })}</Tag>}
      extra={[
        refreshButton,
        <Button key="used" onClick={() => onWhereUsed(system)}>
          {t('systems.whereUsed')}
        </Button>,
      ]}
      content={
        <Descriptions
          size="small"
          column={2}
          items={[
            {
              key: 'partner',
              label: t('systems.partner'),
              children: partnerOf(system) ?? '-',
            },
            {
              key: 'instanceName',
              label: t('systems.instanceName'),
              children: system.instanceName ?? <Badge status="warning" text={t('systems.instanceName.none')} />,
            },
            {
              key: 'description',
              label: t('systems.description'),
              span: 2,
              children: system.description || '-',
            },
          ]}
        />
      }
    >
      <ProCard title={<h2>{t('systems.connections')}</h2>} headerBordered>
        <Table<SystemConnection>
          aria-label={t('systems.connections')}
          rowKey="key"
          size="small"
          className="rail8-one-line"
          dataSource={system.connections}
          pagination={false}
          locale={{
            emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('systems.connections.none')} />,
          }}
          expandable={{
            expandedRowRender: (connection) => <ConnectionFacts connection={connection} />,
          }}
          columns={[
            {
              title: t('systems.name'),
              key: 'name',
              render: (_, connection) => connectionName(connection),
            },
            {
              title: t('systems.type'),
              key: 'type',
              render: (_, connection) => connection.adapter,
            },
            {
              title: t('systems.state'),
              key: 'state',
              render: (_, connection) => <State state={connection.state} />,
            },
            {
              title: t('systems.description'),
              key: 'description',
              className: 'rail8-fill',
              render: (_, connection) =>
                connection.description ? <Typography.Text ellipsis={{ tooltip: connection.description }}>{connection.description}</Typography.Text> : '-',
            },
            {
              title: t('systems.actions'),
              key: 'actions',
              render: (_, connection) => (
                <Button type="link" size="small" onClick={() => onWhereUsed(system, connection)}>
                  {t('systems.whereUsed')}
                </Button>
              ),
            },
          ]}
        />
      </ProCard>
    </Page>
  );
}
