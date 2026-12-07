import { ProCard } from '@ant-design/pro-components';
import { App, Button, Descriptions, Empty, Table, Tag, Typography } from 'antd';
import { useState } from 'react';
import { useText } from '../language';
import { ActionIcon, RowActions, StateTag } from '../rows';
import { Page } from '../Page';
import { Allowed, useMay } from '../SessionGate';
import type { SystemConnection, SystemEntry, SystemsApi } from './api';
import { NameDialog, NotSetDialog } from './NameDialog';
import { connectionName, NotRead, RefreshButton, State, systemTitle, useAdapterTitle, useSystems, usedBy } from './parts';

/** The dialog open on the tab: the system's or a connection's Edit, or the Create of one the environment lacks. */
type Dialog = { kind: 'edit'; connection?: SystemConnection } | { kind: 'create'; connection?: SystemConnection };

/** What a connection's row opens to: its type, the title of its adapter `adapter`, its state in the environment and its whole description. */
function ConnectionFacts({ connection, adapter }: { connection: SystemConnection; adapter: string }) {
  const texts = useText();
  const { t } = texts;
  return (
    <Descriptions
      size="small"
      column={2}
      aria-label={t('systems.connection.of', {
        name: connectionName(texts, connection),
      })}
      items={[
        { key: 'type', label: t('systems.type'), children: adapter },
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
      ]}
    />
  );
}

export interface SystemTabProps {
  api: SystemsApi;
  /** The key of the system the tab shows. */
  systemKey: string;
  /** The system's name with its partner, the heading of the tab while it is read, or once it is gone. */
  title: string;
  /** Opens the flows that use the system, or one of its connections. */
  onWhereUsed: (system: SystemEntry, connection?: SystemConnection) => void;
}

/**
 * The tab of one system, as a detail page: its name with its partner as the heading, the environment beside it, Refresh
 * and Where used in its corner, and its partner, instance name and description as its facts. Below, one card with its
 * connections, one row each, with its name, its type by the title of its adapter, its state in the environment and its description, and Where used;
 * a row opens to the connection's facts. A connection a flow uses that the environment does not hold says so in place of
 * its name, and names those flows in place of its description. Never a value and never a key. A system the environment no
 * longer holds says so. A connection administrator renames and describes the system with Edit in the corner, and moves it
 * to another partner or to none while no deployed flow uses it, and renames and describes a connection with its row's
 * Edit. A system or connection the environment lacks has Create in its place, which asks for its name, and a system's
 * instance name. For anyone else these are disabled, saying which role they need.
 */
export function SystemTab({ api, systemKey, title, onWhereUsed }: SystemTabProps) {
  const { read, refresh } = useSystems(api);
  const adapterTitle = useAdapterTitle(api);
  const [dialog, setDialog] = useState<Dialog | null>(null);
  const { notification } = App.useApp();
  const may = useMay('config.connections');
  const texts = useText();
  const { t } = texts;
  const closed = (done: string | null) => {
    setDialog(null);
    if (done !== null) {
      notification.success({ title: done, role: 'status' });
      refresh();
    }
  };
  const refreshButton = <RefreshButton key="refresh" onClick={refresh} />;

  if (read.kind !== 'read') {
    return (
      <Page title={title} extra={[refreshButton]}>
        <NotRead read={read} refresh={refresh} />
      </Page>
    );
  }
  const system = read.list.systems.find((s) => s.key === systemKey);
  if (system === undefined) {
    return (
      <Page title={title} extra={[refreshButton]}>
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
        <Button key="used" icon={<ActionIcon name="whereUsed" />} onClick={() => onWhereUsed(system)}>
          {t('systems.whereUsed')}
        </Button>,
        <Allowed key="edit" action="config.connections">
          {system.name === null ? (
            <Button type="primary" icon={<ActionIcon name="new" />} onClick={() => setDialog({ kind: 'create' })}>
              {t('systems.create')}
            </Button>
          ) : (
            <Button type="primary" icon={<ActionIcon name="edit" />} onClick={() => setDialog({ kind: 'edit' })}>
              {t('systems.edit')}
            </Button>
          )}
        </Allowed>,
      ]}
      content={
        <Descriptions
          size="small"
          column={2}
          items={[
            {
              key: 'partner',
              label: t('systems.partner'),
              children: system.partner?.name ?? '-',
            },
            {
              key: 'instanceName',
              label: t('systems.instanceName'),
              children: system.instanceName ?? <StateTag status="warning" text={t('systems.instanceName.none')} />,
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
      {dialog?.kind === 'create' && <NotSetDialog api={api} list={read.list} system={system} {...(dialog.connection ? { connection: dialog.connection } : {})} onClose={closed} />}
      {dialog?.kind === 'edit' && (
        <NameDialog
          api={api}
          list={read.list}
          kind={dialog.connection === undefined ? 'system' : 'connection'}
          objectKey={dialog.connection?.key ?? system.key}
          {...(dialog.connection === undefined ? { system } : {})}
          title={t('systems.edit.of', {
            name:
              dialog.connection === undefined
                ? systemTitle(texts, system)
                : t('systems.connection.in', { system: systemTitle(texts, system), connection: connectionName(texts, dialog.connection) }),
          })}
          onClose={closed}
        />
      )}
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
            expandedRowRender: (connection) => <ConnectionFacts connection={connection} adapter={adapterTitle(connection.adapter)} />,
          }}
          columns={[
            {
              title: t('systems.name'),
              key: 'name',
              render: (_, connection) => connectionName(texts, connection),
            },
            {
              title: t('systems.type'),
              key: 'type',
              render: (_, connection) => adapterTitle(connection.adapter),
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
              render: (_, connection) => {
                const words = connection.name === null ? usedBy(texts, [connection]) : connection.description;
                return words ? <Typography.Text ellipsis={{ tooltip: words }}>{words}</Typography.Text> : '-';
              },
            },
            {
              title: t('systems.actions'),
              key: 'actions',
              className: 'rail8-nowrap',
              render: (_, connection) => (
                <RowActions
                  actions={[
                    { key: 'used', icon: 'whereUsed', label: t('systems.whereUsed'), run: () => onWhereUsed(system, connection) },
                    connection.name === null
                      ? { key: 'create', icon: 'new', label: t('systems.create'), may, run: () => setDialog({ kind: 'create', connection }) }
                      : { key: 'edit', icon: 'edit', label: t('systems.edit'), may, run: () => setDialog({ kind: 'edit', connection }) },
                  ]}
                />
              ),
            },
          ]}
        />
      </ProCard>
    </Page>
  );
}
