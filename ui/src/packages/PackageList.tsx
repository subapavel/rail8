import { CloudDownloadOutlined, PlusOutlined } from '@ant-design/icons';
import { ProCard, ProTable } from '@ant-design/pro-components';
import { Alert, Button, Empty, Flex, Tag, Tooltip, Typography } from 'antd';
import { useCallback, useEffect, useState } from 'react';
import { EmptyList } from '../EmptyList';
import { GitCredentialsAlert } from '../GitCredentialsAlert';
import { useText } from '../language';
import { isNoWorkingFolder } from '../refusal';
import { ActionIcon, StateTag } from '../rows';
import { Page } from '../Page';
import { ReadSpinner } from '../ReadSpinner';
import type { PackageList as Listed, PackageRow, PackagesApi } from './api';
import { GetPackageDialog } from './GetPackageDialog';
import { NewPackageDialog } from './NewPackageDialog';
import { Age, BranchFact } from './parts';
import { MAX_PACKAGES } from './rules';

export interface PackageListProps {
  api: PackagesApi;
  /** The clock the ages of commits and deploys are told against. */
  now: () => Date;
  /** Opens the package whose clone is the folder `repository` in a tab of its own, on a server that takes writes when `writable`. */
  onOpen: (repository: string, writable: boolean) => void;
}

type Result = { kind: 'reading' } | { kind: 'failed'; message: string } | { kind: 'no-folder' } | { kind: 'read'; list: Listed; at: Date };

/** The name a row goes by: its package's name, or its folder's when `package.yaml` cannot be read. */
const nameOf = (row: PackageRow) => row.package?.name ?? row.repository;
/** The folders and package names a new package's are kept free of: those of the packages listed, none before the list is read. */
const takenOf = (result: Result): ReadonlySet<string> =>
  new Set(result.kind === 'read' ? result.list.packages.flatMap((row) => [row.repository, ...(row.package === null ? [] : [row.package.name])]) : []);

/** Whether the row's folder, package name or description holds `term`, which is lower case; every row holds the empty term. */
const holds = (row: PackageRow, term: string) =>
  term === '' || [row.repository, row.package?.name, row.package?.description].some((text) => text?.toLowerCase().includes(term));

/** Orders two texts as the language orders them. */
const byText = (a: string, b: string) => a.localeCompare(b);

/** The package's name, a link that opens its tab, with its version; below it the folder when it is named otherwise, or why `package.yaml` cannot be read. */
function PackageName({ row, onOpen }: { row: PackageRow; onOpen: () => void }) {
  const { t } = useText();
  return (
    <Flex vertical>
      <Flex gap="small" align="baseline">
        <Button type="link" className="rail8-link" onClick={onOpen}>
          {nameOf(row)}
        </Button>
        {row.package !== null && <Typography.Text type="secondary">{row.package.version}</Typography.Text>}
      </Flex>
      {row.package !== null && row.package.name !== row.repository && (
        <Typography.Text type="secondary">{t('packages.list.inFolder', { folder: row.repository })}</Typography.Text>
      )}
      {row.package === null && <Typography.Text type="danger">{row.problem}</Typography.Text>}
    </Flex>
  );
}

/** Who made the last commit and when, in one line, with its subject on hover. */
function LastCommit({ row, at }: { row: PackageRow; at: Date }) {
  const { t, rich } = useText();
  if (row.head === null) return <Typography.Text type="secondary">{t('packages.commit.none')}</Typography.Text>;
  return (
    <Tooltip title={row.head.subject}>
      <Typography.Text>{rich('packages.list.commit', { author: row.head.author, age: <Age at={row.head.at} now={at} /> })}</Typography.Text>
    </Tooltip>
  );
}

/**
 * The packages of the working folder, as a list page: Refresh, Get a package… and New package in the page's corner,
 * the last two off on a server that takes no writes; above the list, a warning while git's credentials are refused;
 * and one card with the table of the packages, one row each, which a search by name and description narrows as it is
 * typed, the page's heading counting the rows shown. A row holds the package's name, a link that opens its tab, with
 * its version and its folder when that is named otherwise; its description; its branch; its last commit; and how many
 * of its files changed. What the node runs is the package page's, not the list's. Package and Last commit sort, and
 * the description takes the width the other columns leave, each of them as wide as its content. An empty list says
 * what a package holds and, on a server that takes writes, offers Get a package… and New package as well. A folder of
 * the working folder that is no package is not listed. Without a working folder it says how to set one, and on a server
 * that has none, that it has none; a refusal, such as git missing, shows why.
 */
export function PackageList({ api, now, onOpen }: PackageListProps) {
  const [result, setResult] = useState<Result>({ kind: 'reading' });
  const [asked, setAsked] = useState(0);
  const refresh = useCallback(() => setAsked((n) => n + 1), []);
  const [getting, setGetting] = useState(false);
  const [making, setMaking] = useState(false);
  const [query, setQuery] = useState('');
  const { t, rich } = useText();

  useEffect(() => {
    let current = true;
    api.list().then(
      (list) => current && setResult({ kind: 'read', list, at: now() }),
      (error: unknown) =>
        current && setResult(isNoWorkingFolder(error) ? { kind: 'no-folder' } : { kind: 'failed', message: error instanceof Error ? error.message : String(error) }),
    );
    return () => {
      current = false;
    };
  }, [api, asked, now]);

  const refreshButton = (
    <Button key="refresh" icon={<ActionIcon name="refresh" />} onClick={refresh}>
      {t('packages.refresh')}
    </Button>
  );

  const newButton = (writable: boolean) => (
    <Button key="new" type="primary" icon={<PlusOutlined aria-hidden />} disabled={!writable} onClick={() => setMaking(true)}>
      {t('packages.new')}
    </Button>
  );

  const getButton = (writable: boolean) => (
    <Button key="get" icon={<CloudDownloadOutlined aria-hidden />} disabled={!writable} onClick={() => setGetting(true)}>
      {t('packages.get.open')}
    </Button>
  );

  let title = t('packages.screen.title');
  let body;
  if (result.kind === 'reading') {
    body = <ReadSpinner label={t('packages.reading')} />;
  } else if (result.kind === 'failed') {
    body = <Alert showIcon type="error" title={t('packages.unread')} description={result.message} action={<Button onClick={refresh}>{t('frame.tryAgain')}</Button>} />;
  } else if (result.kind === 'no-folder' || !result.list.configured) {
    body = (
      <ProCard>
        <Empty
          description={
            <>
              <Typography.Title level={2}>{t('packages.workspace.none')}</Typography.Title>
              {rich(result.kind === 'no-folder' ? 'packages.workspace.server' : 'packages.workspace.none.hint', { code: (chunks) => <code>{chunks}</code> })}
            </>
          }
        />
      </ProCard>
    );
  } else {
    const { list, at } = result;
    const term = query.trim().toLowerCase();
    const shown = list.packages.filter((row) => holds(row, term));
    title = t('packages.list.count', { count: shown.length });
    body = (
      <Flex vertical gap="large">
        {list.truncated && (
          <Alert
            type="warning"
            showIcon
            title={t('packages.list.truncated')}
            description={t('packages.list.truncated.description', { max: MAX_PACKAGES })}
          />
        )}
        <GitCredentialsAlert />
        <ProTable<PackageRow>
          aria-label={t('packages.screen.title')}
          rowKey="repository"
          className="rail8-one-line"
          size="small"
          dataSource={shown}
          search={false}
          options={false}
          pagination={false}
          toolbar={{
            search: {
              'aria-label': t('packages.search'),
              placeholder: t('packages.search.placeholder'),
              allowClear: true,
              value: query,
              onChange: (event) => setQuery(event.target.value),
              onSearch: (value) => setQuery(value),
            },
          }}
          locale={{
            emptyText:
              list.packages.length > 0 ? (
                <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('packages.search.none', { query: query.trim() })} />
              ) : (
                <EmptyList title={t('packages.list.none')} text={t('packages.list.none.text')}>
                  {list.writable ? [getButton(true), newButton(true)] : undefined}
                </EmptyList>
              ),
          }}
          columns={[
            {
              title: t('frame.package'),
              key: 'package',
              defaultSortOrder: 'ascend',
              sorter: (a, b) => byText(nameOf(a), nameOf(b)) || byText(a.repository, b.repository),
              render: (_, row) => <PackageName row={row} onOpen={() => onOpen(row.repository, list.writable)} />,
            },
            {
              title: t('packages.description'),
              key: 'description',
              className: 'rail8-fill',
              render: (_, row) =>
                row.package?.description === undefined ? '-' : <Typography.Text ellipsis={{ tooltip: row.package.description }}>{row.package.description}</Typography.Text>,
            },
            { title: t('packages.branch'), key: 'branch', render: (_, row) => <BranchFact state={row} /> },
            {
              title: t('packages.lastCommit'),
              key: 'head',
              sorter: (a, b) => (a.head === null ? 0 : Date.parse(a.head.at)) - (b.head === null ? 0 : Date.parse(b.head.at)),
              render: (_, row) => <LastCommit row={row} at={at} />,
            },
            {
              title: t('packages.changes'),
              key: 'changed',
              render: (_, row) => (row.changed === 0 ? '-' : <StateTag status="warning" text={t('packages.list.changed', { count: row.changed })} />),
            },
          ]}
        />
      </Flex>
    );
  }

  const writable = result.kind === 'read' && result.list.configured ? result.list.writable : undefined;
  return (
    <Page
      title={title}
      tags={writable === false ? <Tag>{t('packages.readOnly.tag')}</Tag> : undefined}
      extra={writable === undefined ? [refreshButton] : [refreshButton, getButton(writable), newButton(writable)]}
    >
      {body}
      {making && <NewPackageDialog api={api} taken={takenOf(result)} onMade={refresh} onPackage={(repository) => onOpen(repository, true)} onClose={() => setMaking(false)} />}
      {getting && <GetPackageDialog api={api} onCloned={refresh} onPackage={(repository) => onOpen(repository, true)} onClose={() => setGetting(false)} />}
    </Page>
  );
}
