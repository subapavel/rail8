import { ProTable } from '@ant-design/pro-components';
import { Button, Empty, Flex, Tag } from 'antd';
import { useState } from 'react';
import { EmptyList } from '../EmptyList';
import { useText } from '../language';
import { Page } from '../Page';
import type { SystemEntry, SystemsApi } from './api';
import { holds, NotRead, partnerOf, RefreshButton, systemName, useSystems } from './parts';

/** A partner and its systems. */
interface PartnerRow {
  partner: string;
  systems: SystemEntry[];
}

/** The partners of `systems`, sorted by name, each with its systems in their order. */
function partnersOf(systems: readonly SystemEntry[]): PartnerRow[] {
  const partners = new Map<string, SystemEntry[]>();
  for (const system of systems) {
    const partner = partnerOf(system);
    if (partner !== null) partners.set(partner, [...(partners.get(partner) ?? []), system]);
  }
  return [...partners.entries()].map(([partner, held]) => ({ partner, systems: held })).sort((a, b) => a.partner.localeCompare(b.partner));
}

/**
 * The Partners screen, read-only, as a list page: Refresh in the page's corner and the environment the node runs in
 * beside the heading, which counts the partners shown; one card with a table of the partners the environment's systems
 * name, one row each, with its name and its systems, each a link that opens the system's tab. A search by the partner's
 * and its systems' names narrows the rows as it is typed. A system of no partner is listed on Systems only.
 */
export function PartnerList({ api, onOpen }: { api: SystemsApi; onOpen: (system: SystemEntry) => void }) {
  const { read, refresh } = useSystems(api);
  const [query, setQuery] = useState('');
  const { t } = useText();

  if (read.kind !== 'read') {
    return (
      <Page title={t('systems.partners')} extra={[<RefreshButton key="refresh" onClick={refresh} />]}>
        <NotRead read={read} refresh={refresh} />
      </Page>
    );
  }
  const { list } = read;
  const partners = partnersOf(list.systems);
  const term = query.trim().toLowerCase();
  const rows = partners.filter((row) => holds(term, row.partner, ...row.systems.map(systemName)));
  return (
    <Page
      title={t('systems.partners.count', { count: rows.length })}
      tags={<Tag>{t('systems.environment', { name: list.environment })}</Tag>}
      extra={[<RefreshButton key="refresh" onClick={refresh} />]}
    >
      <ProTable<PartnerRow>
        aria-label={t('systems.partners')}
        rowKey="partner"
        className="rail8-one-line"
        size="small"
        dataSource={rows}
        search={false}
        options={false}
        pagination={false}
        toolbar={{
          search: {
            'aria-label': t('systems.partners.search'),
            placeholder: t('systems.partners.search.placeholder'),
            allowClear: true,
            value: query,
            onChange: (event) => setQuery(event.target.value),
            onSearch: (value) => setQuery(value),
          },
        }}
        locale={{
          emptyText:
            partners.length > 0 ? (
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('systems.search.none', { query: query.trim() })} />
            ) : (
              <EmptyList title={t('systems.partners.none')} text={t('systems.partners.none.text')} />
            ),
        }}
        columns={[
          {
            title: t('systems.partner'),
            key: 'partner',
            render: (_, row) => row.partner,
          },
          {
            title: t('systems.screen'),
            key: 'systems',
            className: 'rail8-fill',
            render: (_, row) => (
              <Flex wrap>
                {row.systems.map((system) => (
                  <Button key={system.key} type="link" className="rail8-link" onClick={() => onOpen(system)}>
                    {systemName(system)}
                  </Button>
                ))}
              </Flex>
            ),
          },
        ]}
      />
    </Page>
  );
}
