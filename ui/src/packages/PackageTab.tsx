import { ProCard } from '@ant-design/pro-components';
import { Alert, Button, Descriptions, Dropdown, Empty, Flex, Tag, Tooltip, Typography, type ButtonProps, type MenuProps } from 'antd';
import { useId, useState, type ReactNode } from 'react';
import { say, useText, type Texts } from '../language';
import { ActionIcon, StateTag, type ActionName } from '../rows';
import { Page } from '../Page';
import { ReadSpinner } from '../ReadSpinner';
import type { Screen } from '../screens';
import { useMay } from '../SessionGate';
import type { Commit, PackagesApi, PackageState } from './api';
import { CommitDialog } from './CommitDialog';
import { DependenciesCard } from './Dependencies';
import { DeployDialog } from './DeployDialog';
import { DiscardChangesDialog } from './DiscardChangesDialog';
import { useHistory, usePackage } from './data';
import { useRemote } from './remote';
import { conflictsTab } from './conflictsScreen';
import { UsedByCard } from './UsedBy';
import { ArtifactTree } from './ArtifactTree';
import { BUSY, ChangesTable, DeployAlert, deployedStatus, factsOf, HistoryTable, PackageAlerts } from './parts';

export interface PackageTabProps {
  api: PackagesApi;
  repository: string;
  /** The clock the ages of commits are told against. */
  now: () => Date;
  /** Opens a screen in a tab of its own. */
  open: (screen: Screen) => void;
  /** Whether the server takes writes; false under RAIL8_READ_ONLY=true. */
  writable: boolean;
  /**
   * The page's own tab shown first: `overview`, `changes`, `artifacts`, `history`, `dependencies` or `used-by`; by
   * default Changes when a file differs from the last commit as the package is first read, else Artifacts.
   */
  pane?: string;
  /** The path of an artifact the Artifacts tab chooses and shows when it is first drawn. */
  select?: string;
}

/**
 * Why Commit… is disabled for the package `state`, read or not, on a server that takes writes when `writable`, in
 * `texts`' language; null when it is not.
 */
function commitRefused(texts: Texts, writable: boolean, state: PackageState | null): string | null {
  const { t } = texts;
  if (!writable) return t('packages.readOnly');
  if (state === null) return t('packages.notRead');
  if (state.busy !== null) return t('packages.busy', { operation: say(texts, BUSY[state.busy]) });
  if (state.branch === null) return t('packages.detached');
  if (state.identity === null) return t('packages.commit.noIdentity');
  if (state.changes.length === 0) return t('packages.commit.nothing');
  return null;
}

/** Why Discard changes… is disabled for the package `state` with `chosen` changes ticked, in `texts`' language; null when it is not. */
function discardRefused(texts: Texts, writable: boolean, state: PackageState, chosen: number): string | null {
  const { t } = texts;
  if (!writable) return t('packages.readOnly');
  if (state.busy !== null) return t('packages.busy', { operation: say(texts, BUSY[state.busy]) });
  if (chosen === 0) return t('packages.discard.noneTicked');
  return null;
}

/** Why Deploy… is disabled for the package `state`, in `texts`' language; null when it is not. */
function deployRefused({ t }: Texts, state: PackageState | null): string | null {
  if (state === null) return t('packages.notRead');
  if (state.head === null) return t('packages.deploy.nothing');
  return null;
}

/**
 * A button with its action's icon, disabled with `refused`, its reason, when that is not null: the reason is its tooltip
 * and its description.
 */
function RefusableButton({ refused, icon, type, danger, onClick, children }: Pick<ButtonProps, 'type' | 'danger' | 'children'> & { refused: string | null; icon: ActionName; onClick: () => void }) {
  const reasonId = useId();
  return (
    <>
      <Tooltip title={refused}>
        <Button type={type} danger={danger} icon={<ActionIcon name={icon} />} disabled={refused !== null} aria-describedby={refused === null ? undefined : reasonId} onClick={onClick}>
          {children}
        </Button>
      </Tooltip>
      {refused !== null && (
        <span hidden id={reasonId}>
          {refused}
        </span>
      )}
    </>
  );
}

/** An action of the head's More menu: its key, icon and name, why it is disabled (null when it is not, empty while another action runs) and how to run it. */
interface MoreAction {
  key: string;
  icon: ActionName;
  label: string;
  refused: string | null;
  run: () => void;
}

/** The items of a menu of `actions`, each its icon and its name, a disabled one with its reason, when it has one, under its name. */
const itemsOf = (actions: readonly MoreAction[]): MenuProps['items'] =>
  actions.map((action) => ({
    key: action.key,
    icon: <ActionIcon name={action.icon} />,
    disabled: action.refused !== null,
    label: action.refused ? (
      <Flex vertical>
        {action.label}
        <Typography.Text type="secondary">{action.refused}</Typography.Text>
      </Flex>
    ) : (
      action.label
    ),
  }));

/** The commits of the branch in a titled card, with the button that reads older ones in the card's corner; each commit offers its deploy. */
function HistoryCard({ api, repository, state, now, onDeploy }: { api: PackagesApi; repository: string; state: PackageState; now: Date; onDeploy: (commit: Commit) => void }) {
  const { commits, next, failure, read, more, older, retry } = useHistory(api, repository, state.head?.id ?? null);
  const { t } = useText();
  if (failure !== null) return <Alert type="error" showIcon title={t('packages.history.unread')} description={failure} action={<Button onClick={retry}>{t('frame.tryAgain')}</Button>} />;
  return (
    <ProCard
      title={<h2>{state.branch === null ? t('packages.history.detached') : t('packages.history.on', { branch: state.branch })}</h2>}
      headerBordered
      extra={next !== null && (
        <Button icon={<ActionIcon name="older" />} loading={more} onClick={() => older(next)}>
          {t('packages.history.older')}
        </Button>
      )}
    >
      {read && commits.length === 0 ? <Empty description={t('packages.history.none')} /> : <HistoryTable api={api} repository={repository} commits={commits} loading={!read} now={now} onDeploy={onDeploy} />}
    </ProCard>
  );
}

/**
 * The tab of one package, as a detail page. Its head names the package by its title, else its name, with its version
 * and what the node runs as one small status, its description on one line under them, and its actions: Commit… and
 * Deploy…, the one that applies now primary (Commit… while the commit route would take it, else Deploy…), each disabled
 * with the reason as its tooltip; and More, a menu of Refresh, Fetch, Pull and Push, each disabled one with its reason
 * under its name. Under the head, on every tab, the alerts that need action: a refused fetch, pull or push, an unreadable
 * `package.yaml`, lists cut at their limit, and a failed deploy or nodes behind the pool (see {@link DeployAlert}).
 * Then the page's own tabs, each in a titled card: Overview, the package's facts as label–value rows (its description,
 * repository, branch, last commit, upstream, what the node and each node of its pool runs, and how many files changed);
 * Changes lists every file that differs from the last commit, each with
 * its kind and its readable change and a tick box, and Discard changes… in its corner opens the discard dialog of the
 * ticked files (see {@link DiscardChangesDialog}); Artifacts shows the package's folders as one tree holding its flows, endpoints, mappings and tests and the
 * files they use, but not `package.yaml`, each opening in its editor's tab when a module owns its kind, with Add
 * writing a new folder or artifact into the chosen folder, and each folder's namespace (see {@link ArtifactTree}); `select` chooses an artifact in
 * it; History lists the commits of the
 * branch, each opening the files it changed, and each with Deploy this commit…, which is how the author goes back;
 * Dependencies lists what `package.yaml` declares, with its pin, its candidate and Lock (see {@link DependenciesCard});
 * Used by lists the packages the node runs that pin this one, and how each pin relates to what runs (see {@link UsedByCard}).
 * Each of them keeps its open rows and the commits it read while another is shown. Commit… opens the commit dialog;
 * its Commit and deploy goes on to the
 * deploy dialog of the new commit. Deploy… opens the deploy dialog of `HEAD`. Fetch, Pull and Push share the branch
 * with its upstream (see {@link useRemote}). The package is read again when the tab is shown again, when the window gets
 * the focus, on Refresh, when a file changed after its change was listed, and once a New action wrote a file; a
 * commit's answer redraws it. `pane` names the page's own tab shown first.
 */
export function PackageTab({ api, repository, now, open, writable, pane: first, select }: PackageTabProps) {
  const { read, refresh, show, root } = usePackage(api, repository, now);
  // the page's own tab shown; null until the package is first read, when no tab was asked for
  const [pane, setPane] = useState<string | null>(first ?? null);
  // the page's own tabs shown so far: each stays mounted once shown, so it keeps its open rows and the pages it read
  const [shown, setShown] = useState<readonly string[]>(first === undefined ? [] : [first]);
  const [committing, setCommitting] = useState(false);
  const [deploying, setDeploying] = useState<Pick<Commit, 'id' | 'subject'> | null>(null);
  // the paths ticked in the Changes table; a path no longer among the changes, or staged with other content, is not chosen
  const [picked, setPicked] = useState<readonly string[]>([]);
  const [discarding, setDiscarding] = useState(false);
  const texts = useText();
  const { t } = texts;
  const state = read.kind === 'read' ? read.state : null;
  const at = read.kind === 'read' ? read.at : now();
  const readable = useMay('deployment.read');
  const refused = commitRefused(texts, writable, state);
  const undeployable = deployRefused(texts, state);
  const onState = (next: PackageState | null) => (next === null ? refresh() : show(next));
  const remote = useRemote(api, repository, state, writable, onState, () => open(conflictsTab(api, repository)));
  const chosen = state === null ? [] : state.changes.filter((c) => c.index !== 'differs' && picked.includes(c.path));
  // the artifacts the Artifacts tab lists and counts: the package's settings are none, Overview shows them
  const listed = state === null ? [] : state.artifacts.filter((a) => a.kind !== 'package');

  if (pane === null && state !== null) {
    const opening = state.changes.length > 0 ? 'changes' : 'artifacts';
    setPane(opening);
    setShown([opening]);
  }
  const choose = (key: string) => {
    setPane(key);
    setShown((keys) => (keys.includes(key) ? keys : [...keys, key]));
  };
  /** The page's own tab `key` once it was shown, hidden while another one is chosen. */
  const paneOf = (key: string, content: ReactNode) => shown.includes(key) && <div hidden={pane !== key}>{content}</div>;

  const more: MoreAction[] = [
    { key: 'refresh', icon: 'refresh', label: t('packages.refresh'), refused: null, run: refresh },
    ...remote.actions.map((action) => ({ ...action, icon: action.key, refused: action.refused ?? (remote.running === null ? null : '') })),
  ];
  // the action that applies now is the page's primary one, last in the row, the other a quiet text button; none before the package is read
  const main = state === null ? null : refused === null ? 'commit' : 'deploy';
  const deployButton = (
    <RefusableButton key="deploy" type={main === 'deploy' ? 'primary' : 'text'} icon="deploy" refused={undeployable} onClick={() => state?.head && setDeploying(state.head)}>
      {t('packages.deploy.open')}
    </RefusableButton>
  );
  const commitButton = (
    <RefusableButton key="commit" type={main === 'commit' ? 'primary' : 'text'} icon="commit" refused={refused} onClick={() => setCommitting(true)}>
      {t('packages.commit.open')}
    </RefusableButton>
  );
  const deployed = state === null || readable !== true ? null : deployedStatus(texts, state);
  const description = state?.package?.description;

  let body;
  if (read.kind === 'reading') {
    body = <ReadSpinner label={t('packages.package.reading', { name: repository })} />;
  } else if (read.kind === 'failed') {
    body = <Alert type="error" showIcon title={t('packages.package.unread')} description={read.message} action={<Button onClick={refresh}>{t('frame.tryAgain')}</Button>} />;
  } else {
    const { state } = read;
    body = (
      <Flex vertical gap="large">
        {remote.alert}
        <PackageAlerts state={state} />
        <DeployAlert state={state} />
        {paneOf(
          'overview',
          <ProCard title={<h2>{t('packages.details')}</h2>} headerBordered>
            <Descriptions colon={false} column={{ xs: 1, lg: 2 }} items={factsOf(texts, state, at)} />
          </ProCard>,
        )}
        {paneOf(
          'changes',
          <ProCard
            title={<h2>{t('packages.changes.title')}</h2>}
            headerBordered
            extra={
              state.changes.length > 0 && (
                <RefusableButton danger icon="discard" refused={discardRefused(texts, writable, state, chosen.length)} onClick={() => setDiscarding(true)}>
                  {t('packages.discard.open')}
                </RefusableButton>
              )
            }
          >
            {state.changes.length === 0 ? (
              <Empty description={t('packages.changes.none')} />
            ) : (
              <ChangesTable
                api={api}
                repository={repository}
                changes={state.changes}
                artifacts={state.artifacts}
                before={state.head?.id ?? null}
                after="work"
                onStale={refresh}
                label={t('packages.changes')}
                choice={{ picked: chosen.map((c) => c.path), onPick: setPicked }}
              />
            )}
          </ProCard>,
        )}
        {paneOf('artifacts', <ArtifactTree artifacts={listed} folder={repository} writable={writable} open={open} onCreated={refresh} folders={{ api, onState }} select={select} />)}
        {paneOf('history', <HistoryCard api={api} repository={repository} state={state} now={at} onDeploy={setDeploying} />)}
        {paneOf('dependencies', <DependenciesCard api={api} repository={repository} state={state} writable={writable} onState={onState} />)}
        {paneOf('used-by', <UsedByCard usedBy={state.usedBy} now={at} />)}
      </Flex>
    );
  }

  return (
    <div ref={root}>
      <Page
        title={state?.package?.title ?? state?.package?.name ?? repository}
        tags={
          state?.package
            ? [
                <Tag key="version" variant="outlined">
                  {state.package.version}
                </Tag>,
                ...(deployed === null
                  ? []
                  : [
                      <Tooltip key="deployed" title={deployed.hint}>
                        <StateTag status={deployed.status} text={deployed.text} />
                      </Tooltip>,
                    ]),
              ]
            : undefined
        }
        extra={
          <Flex gap="small" align="center">
            <Dropdown
              trigger={['click']}
              menu={{ items: itemsOf(more), onClick: ({ key }) => more.find((action) => action.key === key)?.run() }}
            >
              <Button type="text" icon={<ActionIcon name="more" />}>
                {t('packages.more')}
              </Button>
            </Dropdown>
            {main === 'deploy' ? [commitButton, deployButton] : [deployButton, commitButton]}
          </Flex>
        }
        content={
          description !== undefined && (
            <Typography.Paragraph type="secondary" ellipsis={{ rows: 1, tooltip: description }} className="rail8-head-line">
              {description}
            </Typography.Paragraph>
          )
        }
        tabList={
          state === null
            ? undefined
            : [
                { key: 'overview', tab: t('packages.tab.overview') },
                { key: 'changes', tab: t('packages.tab.changes', { count: state.changes.length }) },
                { key: 'artifacts', tab: t('packages.tab.artifacts', { count: listed.length }) },
                { key: 'history', tab: t('packages.history') },
                { key: 'dependencies', tab: t('packages.tab.dependencies', { count: state.dependencies.length }) },
                { key: 'used-by', tab: state.usedBy.node === 'answered' ? t('packages.tab.usedBy', { count: state.usedBy.consumers.length }) : t('packages.usedBy') },
              ]
        }
        tabActiveKey={pane ?? undefined}
        onTabChange={choose}
      >
        {body}
      </Page>
      {committing && state !== null && (
        <CommitDialog api={api} repository={repository} state={state} onState={onState} onClose={() => setCommitting(false)} onDeploy={setDeploying} />
      )}
      {discarding && state !== null && (
        <DiscardChangesDialog
          api={api}
          repository={repository}
          state={state}
          picked={chosen}
          onState={onState}
          onDiscarded={() => setPicked([])}
          onClose={() => setDiscarding(false)}
        />
      )}
      {deploying !== null && state !== null && (
        <DeployDialog api={api} repository={repository} commit={deploying} state={state} writable={writable} onState={onState} onClose={() => setDeploying(null)} />
      )}
    </div>
  );
}
