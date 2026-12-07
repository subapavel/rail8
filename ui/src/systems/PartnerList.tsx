import { ProTable } from '@ant-design/pro-components';
import { App, Button, Empty, Flex, Tag, Typography } from 'antd';
import { useState } from 'react';
import { EmptyList } from '../EmptyList';
import { useText } from '../language';
import { Page } from '../Page';
import { ActionIcon, RowActions } from '../rows';
import { Allowed, useMay } from '../SessionGate';
import type { Partner, SystemEntry, SystemsApi } from './api';
import { NameDialog } from './NameDialog';
import { holds, NotRead, RefreshButton, systemName, useSystems } from './parts';

/** A partner and its systems. */
interface PartnerRow {
  partner: Partner;
  systems: SystemEntry[];
}

/**
 * The Partners screen, read-only, as a list page: Refresh in the page's corner and the environment the node runs in
 * beside the heading, which counts the partners shown; one card with a table of the environment's partners in the node's
 * order, one row each, with its name, its description and its systems, each a link that opens the system's tab. A search
 * by the partner's name and description and its systems' names narrows the rows as it is typed; a key is never shown and
 * never searched. A system of no partner is listed on Systems only. A partner administrator creates a partner with New
 * partner, from its name and description, and renames and describes one with its row's Edit; for anyone else both are
 * disabled, saying which role they need.
 */
export function PartnerList({ api, onOpen }: { api: SystemsApi; onOpen: (system: SystemEntry) => void }) {
  const { read, refresh } = useSystems(api);
  const [query, setQuery] = useState('');
  // the partner whose dialog is open, or null for New partner; undefined while none is
  const [editing, setEditing] = useState<Partner | null | undefined>(undefined);
  const { notification } = App.useApp();
  const may = useMay('config.partners');
  const texts = useText();
  const { t } = texts;
  const newPartner = (
    <Allowed key="new" action="config.partners">
      <Button type="primary" icon={<ActionIcon name="new" />} onClick={() => setEditing(null)}>
        {t('systems.partners.new')}
      </Button>
    </Allowed>
  );

  if (read.kind !== 'read') {
    return (
      <Page title={t('systems.partners')} extra={[<RefreshButton key="refresh" onClick={refresh} />, newPartner]}>
        <NotRead read={read} refresh={refresh} />
      </Page>
    );
  }
  const { list } = read;
  const partners: PartnerRow[] = list.partners.map((partner) => ({
    partner,
    systems: list.systems.filter((system) => system.partner?.key === partner.key),
  }));
  const term = query.trim().toLowerCase();
  const rows = partners.filter((row) => holds(term, row.partner.name, row.partner.description, ...row.systems.map((system) => system.name)));
  return (
    <Page
      title={t('systems.partners.count', { count: rows.length })}
      tags={<Tag>{t('systems.environment', { name: list.environment })}</Tag>}
      extra={[<RefreshButton key="refresh" onClick={refresh} />, newPartner]}
    >
      {editing !== undefined && (
        <NameDialog
          api={api}
          list={list}
          kind="partner"
          {...(editing === null ? {} : { objectKey: editing.key })}
          title={editing === null ? t('systems.partners.new') : t('systems.edit.of', { name: editing.name })}
          onClose={(done) => {
            setEditing(undefined);
            if (done !== null) {
              notification.success({ title: done, role: 'status' });
              refresh();
            }
          }}
        />
      )}
      <ProTable<PartnerRow>
        aria-label={t('systems.partners')}
        rowKey={(row) => row.partner.key}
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
            render: (_, row) => row.partner.name,
          },
          {
            title: t('systems.description'),
            key: 'description',
            render: (_, row) =>
              row.partner.description ? <Typography.Text ellipsis={{ tooltip: row.partner.description }}>{row.partner.description}</Typography.Text> : '-',
          },
          {
            title: t('systems.screen'),
            key: 'systems',
            className: 'rail8-fill',
            render: (_, row) =>
              row.systems.length === 0 ? (
                '-'
              ) : (
                <Flex wrap>
                  {row.systems.map((system) => (
                    <Button key={system.key} type="link" className="rail8-link" onClick={() => onOpen(system)}>
                      {systemName(texts, system)}
                    </Button>
                  ))}
                </Flex>
              ),
          },
          {
            title: t('systems.actions'),
            key: 'actions',
            className: 'rail8-nowrap',
            render: (_, row) => (
              <RowActions actions={[{ key: 'edit', icon: 'edit', label: t('systems.edit'), may, run: () => setEditing(row.partner) }]} />
            ),
          },
        ]}
      />
    </Page>
  );
}
