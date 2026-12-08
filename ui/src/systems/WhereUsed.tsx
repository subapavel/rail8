import { ProCard, ProTable } from '@ant-design/pro-components';
import { Button, Empty, Tag, Typography } from 'antd';
import { useContext, useEffect, useState } from 'react';
import { ArtifactKinds, type Artifact } from '../artifacts';
import { useText } from '../language';
import { Page } from '../Page';
import { RegisteredScreens, type Screen } from '../screens';
import { useAccess } from '../SessionGate';
import type { ConnectionUse, SystemsApi } from './api';
import { connectionName, flowTitle, holds, NotRead, RefreshButton, useSystems, usedAs } from './parts';

/** A flow's use of a connection of the system, with the tabs its package, its flow and its step open; null for plain text. */
interface UseRow {
  id: string;
  pkg: string;
  flow: string;
  connection: string;
  use: string;
  opens: { pkg: Screen | null; flow: Screen | null; use: Screen | null };
}

/** The flow files of the working folder, as the kind flow lists them: none while they are read, or when they cannot be. */
function useFlowFiles(): readonly Artifact[] {
  const list = useContext(ArtifactKinds).get('flow')?.list;
  const [files, setFiles] = useState<readonly Artifact[]>([]);
  useEffect(() => {
    if (list === undefined) return undefined;
    const controller = new AbortController();
    list(controller.signal).then(
      (found) => !controller.signal.aborted && setFiles(found),
      () => undefined,
    );
    return () => controller.abort();
  }, [list]);
  return files;
}

/**
 * What a use's package, flow and step open, each a tab the caller may open, else null: the package's tab, through the
 * focus of the Packages screen, when the working folder holds a flow file in the folder of its repository; and the
 * flow's tab, and that tab at the use's step, when that folder holds the flow's file.
 */
function useOpens(): (use: ConnectionUse) => UseRow['opens'] {
  const packages = useContext(RegisteredScreens).find((screen) => screen.id === 'packages');
  const flowKind = useContext(ArtifactKinds).get('flow');
  const files = useFlowFiles();
  const access = useAccess();
  const allowed = (screen: Screen | null | undefined) => (screen != null && access(screen.action) === true ? screen : null);
  return (use) => {
    const repository = use.package.repository;
    const held = repository === null ? [] : files.filter((file) => file.path.startsWith(`${repository}/`));
    if (repository === null || held.length === 0) return { pkg: null, flow: null, use: null };
    // the node names a flow by its package's name and its own id
    const prefix = `${use.package.name}/`;
    const file = use.flow.id.startsWith(prefix) ? held.find((f) => f.id === use.flow.id.slice(prefix.length)) : undefined;
    return {
      pkg: allowed(packages?.focus?.({ repository })),
      flow: file === undefined ? null : allowed(flowKind?.open(file.path)),
      use: file === undefined ? null : allowed(flowKind?.open(file.path, use.path)),
    };
  };
}

export interface WhereUsedProps {
  api: SystemsApi;
  /** The key of the system whose connections' uses are listed. */
  systemKey: string;
  /** The key of the one connection whose uses are listed; every connection of the system when absent. */
  connectionKey?: string;
  /** What the page is about, by name: the system, or the connection of it. */
  name: string;
  /** Opens a screen in a tab of its own, or shows the tab it has. */
  open: (screen: Screen) => void;
}

/**
 * Where a system or one of its connections is used, as a list page: the flows the node runs that reach it, one row per
 * flow and connection, with the titles of the flow's package and of the flow, "Removed flow" for one the node runs no
 * more, the connection's name for a whole system, and how the flow uses it: as its sender, or at a step. Refresh in the page's corner; the heading counts the rows shown. A search
 * by package, flow, connection and use narrows the rows as it is typed. A system or connection the environment no longer
 * holds says so. The package, the flow and the use are links that open the package's tab, the flow's tab, and the flow's
 * tab at that step, where the working folder holds them and the caller may open them; else plain text.
 */
export function WhereUsed({ api, systemKey, connectionKey, name, open }: WhereUsedProps) {
  const { read, refresh } = useSystems(api);
  const [query, setQuery] = useState('');
  const opensOf = useOpens();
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
        id: `${connection.key} ${use.flow.id} ${use.path}`,
        pkg: use.package.title ?? '',
        flow: flowTitle(texts, use),
        connection: connectionName(texts, connection),
        use: usedAs(texts, use),
        opens: opensOf(use),
      })),
    )
    .sort((a, b) => a.pkg.localeCompare(b.pkg) || a.flow.localeCompare(b.flow) || a.connection.localeCompare(b.connection));
  const term = query.trim().toLowerCase();
  const rows = uses.filter((row) => holds(term, row.pkg, row.flow, connectionKey === undefined ? row.connection : '', row.use));
  const linked = (text: string, screen: Screen | null) =>
    screen === null ? (
      text
    ) : (
      <Button type="link" className="rail8-link" onClick={() => open(screen)}>
        {text}
      </Button>
    );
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
          { title: t('systems.package'), key: 'pkg', render: (_, row) => (row.pkg === '' ? '-' : linked(row.pkg, row.opens.pkg)) },
          { title: t('systems.flow'), key: 'flow', render: (_, row) => linked(row.flow, row.opens.flow) },
          ...(connectionKey === undefined ? [{ title: t('systems.connection'), key: 'connection', render: (_: unknown, row: UseRow) => row.connection }] : []),
          { title: t('systems.use'), key: 'use', className: 'rail8-fill', render: (_, row) => linked(row.use, row.opens.use) },
        ]}
      />
    </Page>
  );
}
