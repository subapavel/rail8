import { ProCard } from '@ant-design/pro-components';
import { Button, Col, Descriptions, Empty, Flex, Row, Segmented, Table, Tooltip, Typography } from 'antd';
import { useContext, useEffect, useMemo, useState } from 'react';
import { ArtifactKinds, type Side } from '../artifacts';
import { useText } from '../language';
import { LineDiff } from '../LineDiff';
import { Page } from '../Page';
import { ReadSpinner } from '../ReadSpinner';
import { ActionIcon, KindIcon, StateTag, type KindName } from '../rows';
import type { Kind, PackagesApi } from './api';
import { differencesOf, settled, type Choice, type ConflictFile, type Difference, type PullConflicts } from './conflicts';

export interface ConflictsTabProps {
  api: PackagesApi;
  repository: string;
  /** Leaves the screen: the working copy is as it was before the pull. */
  onCancel: () => void;
  /** Finishes the pull with the choices made. */
  onFinish: (choices: Record<string, Choice>) => void;
}

/** The icon of a kind of artifact. */
const iconOf = (kind: Kind): KindName => kind as KindName;

/** A side of a comparison over the files of the package on disk, with the text `text`. */
function sideOf(api: PackagesApi, repository: string, text: string): Side {
  return {
    rev: 'work',
    text,
    artifacts: async () => (await api.artifacts(repository, 'work')).artifacts,
    read: async (path) => {
      try {
        const version = await api.file(repository, 'work', path);
        return 'text' in version ? version.text : null;
      } catch {
        return null;
      }
    },
  };
}

/** One side of an artifact, drawn as its kind draws a change: from the version both sides last shared to this side's. */
function SideView({ api, repository, file, side }: { api: PackagesApi; repository: string; file: ConflictFile; side: 'mine' | 'theirs' }) {
  const kinds = useContext(ArtifactKinds);
  const { t } = useText();
  const text = side === 'mine' ? file.mineText : file.theirsText;
  const sides = useMemo(
    () => ({ before: file.base === null ? null : sideOf(api, repository, file.base), after: text === null ? null : sideOf(api, repository, text) }),
    [api, repository, file.base, text],
  );
  if (file.binary !== undefined) {
    const size = file.binary[side];
    return <Typography.Text>{size === null ? t('packages.conflicts.deleted') : t('packages.file.bytes', { count: size })}</Typography.Text>;
  }
  const kind = kinds.get(file.kind);
  if (kind !== undefined) return <kind.Change path={file.path} before={sides.before} after={sides.after} />;
  return <LineDiff before={file.base ?? ''} after={text ?? ''} />;
}

/** The differences of an artifact as a table, each with the side taken: a choice where both changed it, the one side that changed it otherwise. */
function DifferencesTable({ file, differences, choice, onPick }: { file: ConflictFile; differences: Difference[]; choice: Choice | undefined; onPick: (key: string, side: 'mine' | 'theirs') => void }) {
  const { t } = useText();
  const placeTitle = file.kind === 'flow' ? t('packages.conflicts.step') : file.kind === 'mapping' ? t('packages.conflicts.field') : t('packages.conflicts.setting');
  const value = (text: string | null) =>
    text === null ? (
      <Typography.Text type="secondary">-</Typography.Text>
    ) : (
      <Typography.Text code style={{ whiteSpace: 'pre-wrap' }}>
        {text}
      </Typography.Text>
    );
  return (
    <Table<Difference>
      size="small"
      pagination={false}
      rowKey="key"
      aria-label={t('packages.conflicts.differences')}
      dataSource={differences}
      columns={[
        {
          title: placeTitle,
          key: 'place',
          render: (_, d) => (
            <Flex vertical>
              <Typography.Text strong>{d.place}</Typography.Text>
              {file.kind !== 'mapping' && <Typography.Text type="secondary">{d.setting}</Typography.Text>}
            </Flex>
          ),
        },
        { title: t('packages.conflicts.mine'), key: 'mine', render: (_, d) => value(d.mine) },
        { title: t('packages.conflicts.theirs'), key: 'theirs', render: (_, d) => value(d.theirs) },
        {
          title: t('packages.conflicts.take'),
          key: 'take',
          className: 'rail8-nowrap',
          width: 200,
          render: (_, d) => {
            if (!d.conflict) return <StateTag status="success" text={d.mine !== null ? t('packages.conflicts.onlyMine') : t('packages.conflicts.onlyTheirs')} />;
            const picked = choice?.take === 'each' ? choice.picks[d.key] : choice?.take;
            return (
              <Segmented
                aria-label={t('packages.conflicts.takeFor', { place: d.place })}
                value={picked ?? ''}
                options={[
                  { value: 'mine', label: t('packages.conflicts.mine') },
                  { value: 'theirs', label: t('packages.conflicts.theirs') },
                ]}
                onChange={(side) => onPick(d.key, side as 'mine' | 'theirs')}
              />
            );
          },
        },
      ]}
    />
  );
}

/** What each side did to a file that one side deleted. */
function DeletedView({ file, authors }: { file: ConflictFile; authors: string }) {
  const { t } = useText();
  const did = (change: ConflictFile['mine']) => (change === 'deleted' ? t('packages.conflicts.didDelete') : change === 'added' ? t('packages.conflicts.didAdd') : t('packages.conflicts.didChange'));
  return (
    <Descriptions
      colon={false}
      column={1}
      items={[
        { key: 'mine', label: t('packages.conflicts.mine'), children: did(file.mine) },
        { key: 'theirs', label: t('packages.conflicts.theirsBy', { authors }), children: did(file.theirs) },
      ]}
    />
  );
}

/**
 * The screen of a pull that git could not merge by itself, in a tab of its own: the artifacts both sides changed, each
 * settled by a person as mine, as theirs, or one side per difference, and the artifacts only one side changed, taken
 * as they are. Nothing in the working copy changes until Finish pull; Cancel pull leaves it as it was before the pull.
 */
export function ConflictsTab({ api, repository, onCancel, onFinish }: ConflictsTabProps) {
  const { t } = useText();
  const [read, setRead] = useState<PullConflicts | null>(null);
  const [chosen, setChosen] = useState<string | null>(null);
  const [choices, setChoices] = useState<Record<string, Choice>>({});

  useEffect(() => {
    let current = true;
    void api.conflicts?.(repository).then((found) => {
      if (!current) return;
      setRead(found);
      setChosen(found.conflicts[0]?.path ?? null);
    });
    return () => {
      current = false;
    };
  }, [api, repository]);

  if (read === null) return <ReadSpinner label={t('packages.conflicts.reading')} />;
  const authors = read.theirs.authors.join(', ');
  const left = read.conflicts.filter((f) => !settled(f, choices[f.path])).length;
  const file = read.conflicts.find((f) => f.path === chosen) ?? null;
  const differences = file === null ? [] : differencesOf(file);
  const choice = file === null ? undefined : choices[file.path];
  const choose = (path: string, next: Choice) => setChoices((all) => ({ ...all, [path]: next }));
  const pick = (key: string, side: 'mine' | 'theirs') => {
    if (file === null) return;
    const picks = choice?.take === 'each' ? choice.picks : {};
    choose(file.path, { take: 'each', picks: { ...picks, [key]: side } });
  };
  const stateOf = (f: ConflictFile) => {
    const c = choices[f.path];
    if (!settled(f, c)) return <StateTag status="warning" text={t('packages.conflicts.toSettle')} />;
    const gone = c!.take !== 'each' && f[c!.take] === 'deleted';
    const text = gone ? t('packages.conflicts.deleted') : c!.take === 'mine' ? t('packages.conflicts.tookMine') : c!.take === 'theirs' ? t('packages.conflicts.tookTheirs') : t('packages.conflicts.tookEach');
    return <StateTag status="success" text={text} />;
  };
  const conflicts = differences.filter((d) => d.conflict).length;
  const wholeOptions = [
    { value: 'mine', label: conflicts > 0 ? t('packages.conflicts.allMine') : t('packages.conflicts.mine') },
    { value: 'theirs', label: conflicts > 0 ? t('packages.conflicts.allTheirs') : t('packages.conflicts.theirs') },
    ...(conflicts > 0 ? [{ value: 'each', label: file?.kind === 'flow' ? t('packages.conflicts.byStep') : t('packages.conflicts.byField') }] : []),
  ];
  const finishRefused = left === 0 ? null : t('packages.conflicts.left', { count: left });

  return (
    <Page
      title={t('packages.conflicts.title')}
      tags={[<StateTag key="left" status={left === 0 ? 'success' : 'warning'} text={left === 0 ? t('packages.conflicts.allSettled') : t('packages.conflicts.left', { count: left })} />]}
      content={
        <Typography.Paragraph type="secondary" className="rail8-head-line">
          {t('packages.conflicts.sides', { mine: read.mine.commits, theirs: read.theirs.commits, branch: read.theirs.branch, authors })}
        </Typography.Paragraph>
      }
      extra={
        <Flex gap="small">
          <Button type="text" icon={<ActionIcon name="discard" />} onClick={onCancel}>
            {t('packages.conflicts.cancel')}
          </Button>
          <Tooltip title={finishRefused}>
            <Button type="primary" icon={<ActionIcon name="commit" />} disabled={finishRefused !== null} onClick={() => onFinish(choices)}>
              {t('packages.conflicts.finish')}
            </Button>
          </Tooltip>
        </Flex>
      }
    >
      <Row gutter={[16, 16]}>
        <Col xs={24} xl={6}>
          <Flex vertical gap="large">
            <ProCard title={<h2>{t('packages.conflicts.both', { count: read.conflicts.length })}</h2>} headerBordered>
              <Table<ConflictFile>
                size="small"
                pagination={false}
                showHeader={false}
                rowKey="path"
                aria-label={t('packages.conflicts.bothList')}
                dataSource={read.conflicts}
                rowClassName={(f) => (f.path === chosen ? 'rail8-chosen' : '')}
                onRow={(f) => ({ onClick: () => setChosen(f.path), style: { cursor: 'pointer' } })}
                columns={[
                  {
                    key: 'name',
                    render: (_, f) => (
                      <Flex gap="small" align="baseline">
                        <KindIcon kind={iconOf(f.kind)} />
                        <Flex vertical align="start">
                          <Button type="link" className="rail8-link" aria-pressed={f.path === chosen} onClick={() => setChosen(f.path)}>
                            {f.name}
                          </Button>
                          {f.folder !== '' && <Typography.Text type="secondary">{t('packages.conflicts.in', { folder: f.folder })}</Typography.Text>}
                        </Flex>
                      </Flex>
                    ),
                  },
                  { key: 'state', align: 'right', className: 'rail8-nowrap', render: (_, f) => stateOf(f) },
                ]}
              />
            </ProCard>
            <ProCard title={<h2>{t('packages.conflicts.taken', { count: read.taken.length })}</h2>} headerBordered>
              <Table
                size="small"
                pagination={false}
                showHeader={false}
                rowKey="path"
                aria-label={t('packages.conflicts.takenList')}
                dataSource={read.taken}
                columns={[
                  {
                    key: 'name',
                    render: (_, f) => (
                      <Flex gap="small" align="baseline">
                        <KindIcon kind={iconOf(f.kind)} />
                        <Flex vertical>
                          <Typography.Text>{f.name}</Typography.Text>
                          {f.folder !== '' && <Typography.Text type="secondary">{t('packages.conflicts.in', { folder: f.folder })}</Typography.Text>}
                        </Flex>
                      </Flex>
                    ),
                  },
                  {
                    key: 'from',
                    align: 'right',
                    className: 'rail8-nowrap',
                    render: (_, f) => <Typography.Text type="secondary">{f.from === 'mine' ? t('packages.conflicts.fromMine') : t('packages.conflicts.fromTheirs')}</Typography.Text>,
                  },
                ]}
              />
            </ProCard>
          </Flex>
        </Col>
        <Col xs={24} xl={18}>
          {file === null ? (
            <Empty description={t('packages.conflicts.none')} />
          ) : (
            <ProCard
              title={
                <Flex gap="small" align="center">
                  <KindIcon kind={iconOf(file.kind)} />
                  <h2>{file.name}</h2>
                </Flex>
              }
              headerBordered
              extra={
                <Segmented
                  aria-label={t('packages.conflicts.takeFor', { place: file.name })}
                  value={choice?.take ?? ''}
                  options={file.mine === 'deleted' || file.theirs === 'deleted' ? [
                    { value: 'mine', label: file.mine === 'deleted' ? t('packages.conflicts.delete') : t('packages.conflicts.keepMine') },
                    { value: 'theirs', label: file.theirs === 'deleted' ? t('packages.conflicts.delete') : t('packages.conflicts.keepTheirs') },
                  ] : wholeOptions}
                  onChange={(take) => choose(file.path, take === 'each' ? { take: 'each', picks: choice?.take === 'each' ? choice.picks : {} } : { take: take as 'mine' | 'theirs' })}
                />
              }
            >
              <Flex vertical gap="large">
                {file.mine === 'deleted' || file.theirs === 'deleted' ? (
                  <DeletedView file={file} authors={authors} />
                ) : (
                  <>
                    {differences.length > 0 && <DifferencesTable file={file} differences={differences} choice={choice} onPick={pick} />}
                    {(file.kind === 'flow' || differences.length === 0) && (
                      <Row gutter={[16, 16]}>
                        <Col xs={24} lg={12}>
                          <Typography.Title level={3}>{t('packages.conflicts.mine')}</Typography.Title>
                          <SideView api={api} repository={repository} file={file} side="mine" />
                        </Col>
                        <Col xs={24} lg={12}>
                          <Typography.Title level={3}>{t('packages.conflicts.theirsBy', { authors })}</Typography.Title>
                          <SideView api={api} repository={repository} file={file} side="theirs" />
                        </Col>
                      </Row>
                    )}
                  </>
                )}
              </Flex>
            </ProCard>
          )}
        </Col>
      </Row>
    </Page>
  );
}
