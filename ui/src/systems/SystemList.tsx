import { ProTable } from '@ant-design/pro-components';
import { Button, Empty, Tag, Typography } from 'antd';
import { useState } from 'react';
import { EmptyList } from '../EmptyList';
import { useText } from '../language';
import { StateTag } from '../rows';
import { Page } from '../Page';
import type { SystemEntry, SystemsApi } from './api';
import { holds, NotRead, partnerOf, RefreshButton, systemName, useSystems } from './parts';

/** The systems on one page of the list. */
const PAGE_SIZE = 50;

/**
 * The Systems screen, read-only, as a list page: Refresh in the page's corner and the environment the node runs in
 * beside the heading, which counts the systems shown; one card with a table of the environment's systems, one row each,
 * with its partner, empty for a system of no partner, its name, a link that opens its tab, its instance name, how many
 * connections it has, and its description, which takes the width the other columns leave. A search by name, partner,
 * instance name and description narrows the rows as it is typed.
 */
export function SystemList({ api, onOpen }: { api: SystemsApi; onOpen: (system: SystemEntry) => void }) {
  const { read, refresh } = useSystems(api);
  const [query, setQuery] = useState('');
  const { t } = useText();

  if (read.kind !== 'read') {
    return (
      <Page title={t('systems.screen')} extra={[<RefreshButton key="refresh" onClick={refresh} />]}>
        <NotRead read={read} refresh={refresh} />
      </Page>
    );
  }
  const { list } = read;
  const term = query.trim().toLowerCase();
  const rows = list.systems.filter((s) => holds(term, systemName(s), partnerOf(s), s.instanceName, s.description));
  return (
    <Page
      title={t('systems.count', { count: rows.length })}
      tags={<Tag>{t('systems.environment', { name: list.environment })}</Tag>}
      extra={[<RefreshButton key="refresh" onClick={refresh} />]}
    >
      <ProTable<SystemEntry>
        aria-label={t('systems.screen')}
        rowKey="key"
        className="rail8-one-line"
        size="small"
        dataSource={rows}
        search={false}
        options={false}
        pagination={{
          pageSize: PAGE_SIZE,
          hideOnSinglePage: true,
          showSizeChanger: false,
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
          emptyText:
            list.systems.length > 0 ? (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('systems.search.none', { query: query.trim() })} />
            ) : (
              <EmptyList title={t('systems.none')} text={t('systems.none.text')} />
            ),
        }}
        columns={[
          {
            title: t('systems.partner'),
            key: 'partner',
            render: (_, system) => partnerOf(system) ?? '-',
          },
          {
            title: t('systems.name'),
            key: 'name',
            defaultSortOrder: 'ascend',
            sorter: (a, b) => systemName(a).localeCompare(systemName(b)) || (partnerOf(a) ?? '').localeCompare(partnerOf(b) ?? ''),
            render: (_, system) => (
              <Button type="link" className="rail8-link" onClick={() => onOpen(system)}>
                {systemName(system)}
              </Button>
            ),
          },
          {
            title: t('systems.instanceName'),
            key: 'instanceName',
            render: (_, system) => system.instanceName ?? <StateTag status="warning" text={t('systems.instanceName.none')} />,
          },
          {
            title: t('systems.connections'),
            key: 'connections',
            align: 'right',
            render: (_, system) => system.connections.length,
          },
          {
            title: t('systems.description'),
            key: 'description',
            className: 'rail8-fill',
            render: (_, system) =>
              system.description ? <Typography.Text ellipsis={{ tooltip: system.description }}>{system.description}</Typography.Text> : '-',
          },
        ]}
      />
    </Page>
  );
}
