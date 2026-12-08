import { ProCard, ProTable } from '@ant-design/pro-components';
import { Alert, App, Button, Descriptions, Flex, Table, Typography } from 'antd';
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { EmptyList } from '../EmptyList';
import { HelpIcon } from '../HelpTip';
import { instant, instantInTwo, useText } from '../language';
import { Page } from '../Page';
import { ReadSpinner } from '../ReadSpinner';
import { ActionIcon, KindWord, RowActions, StateTag, UserName, type KindName } from '../rows';
import { Allowed, useAccess } from '../SessionGate';
import { KINDS, type KeyState, type MissingSecret, type NodeKeys, type SecretEntry, type SecretKind, type SecretList as Listed, type SecretsApi } from './api';
import { DeleteSecretDialog } from './DeleteSecretDialog';
import { kindWords, UsedBy } from './parts';
import { SecretDialog } from './SecretDialog';

/** The icon of each kind of secret. */
const KIND_ICONS: Record<SecretKind, KindName> = { value: 'value', credentials: 'credentials', 'key-pair': 'keyPair' };

/** The secrets on one page of the list. */
const PAGE_SIZE = 25;

type Shown = { kind: 'reading' } | { kind: 'failed'; message: string } | { kind: 'read'; list: Listed };

type Dialog = { kind: 'create'; name?: string; kinds?: SecretKind[] } | { kind: 'overwrite'; entry: SecretEntry } | { kind: 'delete'; entry: SecretEntry };

/** The kinds every user of `missing` takes, in the screen's order; every kind when its users name none in common. */
const kindsOf = (missing: MissingSecret): SecretKind[] => {
  const taken = KINDS.filter((kind) => missing.usedBy.every((user) => user.kinds.includes(kind)));
  return taken.length > 0 ? taken : [...KINDS];
};

/**
 * The Secrets screen: every secret of the store by its name, with its kind, its users, whether this node can read it, and
 * who changed it last and when, and beside the name of a key pair whose leaf certificate ends within 30 days or has ended,
 * its end; a key pair's row opens to its algorithm and size, its leaf certificate's subject, issuer and
 * end, and its fingerprint. Beside it the names that uses name and the store does not hold, the state of the store's key
 * on each live node, and the node that answered. No value is ever shown. A secret administrator creates a secret of each
 * kind, overwrites one with a value of its kind and deletes one, confirming with its name when it has a use; what the
 * caller may not do is disabled, saying which role it needs. An empty store says what a secret holds and offers New
 * secret to a caller who may write one.
 */
export function SecretList({ api }: { api: SecretsApi }) {
  const [shown, setShown] = useState<Shown>({ kind: 'reading' });
  const [asked, setAsked] = useState(0);
  const [dialog, setDialog] = useState<Dialog | null>(null);
  const refresh = useCallback(() => setAsked((n) => n + 1), []);
  const { notification } = App.useApp();
  const access = useAccess();
  const texts = useText();
  const { t } = texts;

  useEffect(() => {
    let current = true;
    api.list().then(
      (list) => current && setShown({ kind: 'read', list }),
      (error: unknown) => current && setShown({ kind: 'failed', message: error instanceof Error ? error.message : String(error) }),
    );
    return () => {
      current = false;
    };
  }, [api, asked]);

  const closed = (done: string | null) => {
    setDialog(null);
    if (done !== null) notification.success({ title: done, role: 'status' });
    refresh();
  };

  let body: ReactNode;
  if (shown.kind === 'reading') {
    body = <ReadSpinner label={t('secrets.reading')} />;
  } else if (shown.kind === 'failed') {
    body = <Alert type="error" showIcon title={t('secrets.unread')} description={shown.message} action={<Button onClick={refresh}>{t('frame.tryAgain')}</Button>} />;
  } else {
    const { list } = shown;
    body = (
      <Flex vertical gap="large">
        <ProTable<SecretEntry>
          aria-label={t('secrets.screen')}
          rowKey="name"
          size="small"
          dataSource={list.secrets}
          search={false}
          options={false}
          pagination={{ pageSize: PAGE_SIZE, hideOnSinglePage: true, showSizeChanger: false }}
          headerTitle={<h2>{t('secrets.screen')}</h2>}
          locale={{
            emptyText: (
              <EmptyList title={t('secrets.empty')} text={t('secrets.empty.text')}>
                {access('secret.write') === true ? (
                  <Button type="primary" icon={<ActionIcon name="new" />} onClick={() => setDialog({ kind: 'create' })}>
                    {t('secrets.new')}
                  </Button>
                ) : undefined}
              </EmptyList>
            ),
          }}
          toolBarRender={() => [
            <Typography.Text key="node" type="secondary">
              {t('secrets.node', { node: list.node })}
            </Typography.Text>,
            <Button key="refresh" icon={<ActionIcon name="refresh" />} onClick={refresh}>
              {t('secrets.refresh')}
            </Button>,
            <Allowed key="new" action="secret.write">
              <Button type="primary" icon={<ActionIcon name="new" />} onClick={() => setDialog({ kind: 'create' })}>
                {t('secrets.new')}
              </Button>
            </Allowed>,
          ]}
          expandable={{ rowExpandable: (entry) => entry.keyPair !== undefined, expandedRowRender: (entry) => <KeyPairFacts entry={entry} /> }}
          columns={[
            {
              title: t('secrets.name'),
              dataIndex: 'name',
              className: 'rail8-nowrap',
              render: (_, entry) => (
                <Flex vertical gap="small" align="flex-start">
                  <Typography.Text>{entry.name}</Typography.Text>
                  <CertificateEnd entry={entry} />
                </Flex>
              ),
            },
            { title: t('secrets.kind'), dataIndex: 'kind', render: (_, entry) => <KindWord kind={KIND_ICONS[entry.kind]} text={kindWords(texts, entry.kind)} /> },
            { title: t('secrets.scope'), dataIndex: 'scope', className: 'rail8-nowrap', render: (_, entry) => (entry.scope === 'installation' ? t('secrets.scope.installation') : entry.scope) },
            { title: t('secrets.usedBy'), key: 'usedBy', className: 'rail8-wrap', render: (_, entry) => <UsedBy usedBy={entry.usedBy} users={entry.users} /> },
            {
              title: t('secrets.state'),
              key: 'state',
              className: 'rail8-nowrap',
              render: (_, entry) =>
                entry.unreadable ? <StateTag status="error" text={t('secrets.unreadable')} /> : <StateTag status="success" text={t('secrets.readable')} />,
            },
            {
              title: t('secrets.changed'),
              key: 'changed',
              className: 'rail8-nowrap',
              render: (_, entry) => (
                <Flex vertical>
                  <UserName name={entry.changedBy} />
                  <Typography.Text type="secondary">{instant(texts, entry.changedAt)}</Typography.Text>
                </Flex>
              ),
            },
            {
              title: t('secrets.actions'),
              key: 'actions',
              className: 'rail8-nowrap',
              render: (_, entry) => (
                <RowActions
                  actions={[
                    { key: 'overwrite', icon: 'edit', label: t('secrets.overwrite.open'), may: access('secret.write'), run: () => setDialog({ kind: 'overwrite', entry }) },
                    { key: 'delete', icon: 'delete', label: t('secrets.delete.open'), danger: true, may: access('secret.delete'), run: () => setDialog({ kind: 'delete', entry }) },
                  ]}
                />
              ),
            },
          ]}
        />
        <ProCard
          title={
            <Flex align="center">
              <h2>{t('secrets.missing')}</h2>
              <HelpIcon name={t('secrets.missing')} help={t('secrets.missing.note')} />
            </Flex>
          }
          headerBordered
        >
          <Table<MissingSecret>
            aria-label={t('secrets.missing')}
            rowKey="name"
            size="small"
            dataSource={list.missing}
            pagination={false}
            locale={{ emptyText: t('secrets.missing.empty') }}
            columns={[
              { title: t('secrets.name'), dataIndex: 'name', render: (_, missing) => missing.name },
              { title: t('secrets.usedBy'), key: 'usedBy', render: (_, missing) => <UsedBy usedBy={missing.usedBy} users={missing.users} /> },
              {
                title: t('secrets.actions'),
                key: 'actions',
                width: 230,
                render: (_, missing) => (
                  <RowActions
                    actions={[
                      {
                        key: 'create',
                        icon: 'new',
                        label: t('secrets.missing.create'),
                        may: access('secret.write'),
                        run: () => setDialog({ kind: 'create', name: missing.name, kinds: kindsOf(missing) }),
                      },
                    ]}
                  />
                ),
              },
            ]}
          />
        </ProCard>
        <KeyCards state={list.key} />
      </Flex>
    );
  }

  return (
    <Page title={t('secrets.screen')}>
      {body}
      {dialog?.kind === 'create' && (
        <SecretDialog
          api={api}
          {...(dialog.name === undefined ? {} : { name: dialog.name })}
          {...(dialog.kinds === undefined ? {} : { kinds: dialog.kinds })}
          onClose={(written) => closed(written === null ? null : t('secrets.created', { name: written.name }))}
        />
      )}
      {dialog?.kind === 'overwrite' && (
        <SecretDialog
          api={api}
          name={dialog.entry.name}
          kinds={[dialog.entry.kind]}
          overwrite
          onClose={(written) => closed(written === null ? null : t('secrets.overwritten', { name: written.name }))}
        />
      )}
      {dialog?.kind === 'delete' && (
        <DeleteSecretDialog api={api} entry={dialog.entry} onClose={(deleted) => closed(deleted ? t('secrets.deleted', { name: dialog.entry.name }) : null)} />
      )}
    </Page>
  );
}

/** The mark of a key pair whose leaf certificate ends within 30 days, or has ended, with its end; nothing otherwise. */
function CertificateEnd({ entry }: { entry: SecretEntry }) {
  const texts = useText();
  const facts = entry.keyPair;
  if (facts?.certificate === undefined || facts.notAfter === undefined) return null;
  // the tag breaks between its words and between the date and the time, never inside either
  const at = instantInTwo(texts, facts.notAfter);
  return (
    <div className="rail8-wrap">
      {facts.certificate === 'ended' ? (
        <StateTag status="error" text={texts.t('secrets.certificate.ended', { at })} />
      ) : (
        <StateTag status="warning" text={texts.t('secrets.certificate.ending', { at })} />
      )}
    </div>
  );
}

/** What the store knows of a key pair: never its private key. */
function KeyPairFacts({ entry }: { entry: SecretEntry }) {
  const texts = useText();
  const { t } = texts;
  const facts = entry.keyPair!;
  return (
    <Descriptions
      size="small"
      column={2}
      aria-label={t('secrets.keyPair.of', { name: entry.name })}
      items={[
        { key: 'algorithm', label: t('secrets.keyPair.algorithm'), children: t('secrets.keyPair.size', { algorithm: facts.algorithm, size: facts.size }) },
        { key: 'notAfter', label: t('secrets.keyPair.notAfter'), children: facts.notAfter === undefined ? '-' : instant(texts, facts.notAfter) },
        { key: 'subject', label: t('secrets.keyPair.subject'), children: facts.subject ?? t('secrets.keyPair.noCertificate') },
        { key: 'issuer', label: t('secrets.keyPair.issuer'), children: facts.issuer ?? '-' },
        { key: 'fingerprint', label: t('secrets.keyPair.fingerprint'), span: 2, children: <Typography.Text code>{facts.fingerprint}</Typography.Text> },
      ]}
    />
  );
}

/**
 * The key a live node shares with most of the others: the one every live node names, else the one more joined nodes name
 * than any other; null when two keys are named by as many nodes.
 */
function keyOfMost(state: KeyState): string | null {
  if (state.common !== null) return state.common;
  const counts = new Map<string, number>();
  for (const node of state.nodes) if (node.joined && node.key !== null) counts.set(node.key, (counts.get(node.key) ?? 0) + 1);
  const ranked = [...counts].sort((a, b) => b[1] - a[1]);
  return ranked[0] !== undefined && ranked[0][1] !== ranked[1]?.[1] ? ranked[0][0] : null;
}

/**
 * The key's state, without a key's id: whether every live node holds the same key, else the nodes that differ from most of
 * them, a node that has not joined among them; the rows under another key; whether a previous key is still set; then
 * whether each live node's key is the same as the others' and whether it holds a previous one.
 */
function KeyCards({ state }: { state: KeyState }) {
  const { t } = useText();
  const most = keyOfMost(state);
  const differing = state.nodes.filter((node) => !node.joined || node.key !== most).map((node) => node.node);
  const common =
    state.common !== null ? (
      <StateTag status="success" text={t('secrets.key.same')} />
    ) : most !== null && differing.length > 0 ? (
      <StateTag status="warning" text={t('secrets.key.differsOn', { nodes: differing.join(', ') })} />
    ) : (
      <StateTag status="warning" text={t('secrets.key.differ')} />
    );
  return (
    <>
      <ProCard title={<h2>{t('secrets.key')}</h2>} headerBordered>
        <Descriptions
          size="small"
          column={3}
          items={[
            { key: 'common', label: t('secrets.key.common'), children: common },
            {
              key: 'rows',
              label: t('secrets.key.rows'),
              children:
                state.rowsUnderAnotherKey === 0 ? (
                  <StateTag status="success" text={t('secrets.key.rows.none')} />
                ) : (
                  <StateTag status="processing" text={t('secrets.key.rows.some', { count: state.rowsUnderAnotherKey })} />
                ),
            },
            {
              key: 'previous',
              label: t('secrets.key.previous'),
              children: state.previousSet ? <StateTag status="warning" text={t('secrets.key.previous.set')} /> : <StateTag status="success" text={t('secrets.key.previous.unset')} />,
            },
          ]}
        />
      </ProCard>
      <ProCard title={<h2>{t('secrets.key.nodes')}</h2>} headerBordered>
        <Table<NodeKeys>
          aria-label={t('secrets.key.nodes')}
          rowKey="node"
          size="small"
          dataSource={state.nodes}
          pagination={false}
          locale={{ emptyText: t('secrets.key.nodes.empty') }}
          columns={[
            { title: t('secrets.key.node'), dataIndex: 'node' },
            {
              title: t('secrets.key.current'),
              key: 'key',
              render: (_, node) =>
                !node.joined ? (
                  <StateTag status="default" text={t('secrets.key.notJoined')} />
                ) : node.key !== null && node.key === most ? (
                  <StateTag status="success" text={t('secrets.key.current.same')} />
                ) : (
                  <StateTag status="warning" text={t('secrets.key.current.differs')} />
                ),
            },
            { title: t('secrets.key.previousOf'), key: 'previous', render: (_, node) => t(node.previous === null ? 'secrets.key.previous.unset' : 'secrets.key.previousOf.set') },
          ]}
        />
      </ProCard>
    </>
  );
}
