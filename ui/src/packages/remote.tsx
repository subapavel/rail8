import { Alert, App, Button, Typography } from 'antd';
import { useState, type ReactNode } from 'react';
import { msg, say, useText, type Message, type Texts } from '../language';
import { useWorkingFiles } from '../workingFiles';
import { PackagesError, type PackagesApi, type PackageState } from './api';
import { phrasesOf } from './names';
import { BUSY } from './parts';

/** What the last fetch, pull or push gave that the page shows: nothing, a refusal with git's lines, or files a pull is kept from. */
type Shown =
  | { kind: 'none' }
  | { kind: 'refused'; title: Message; error: string; output?: string }
  | { kind: 'unsaved'; paths: string[]; show: () => void }
  | { kind: 'conflicts'; count: number; branch: string; names: string }
  | { kind: 'behind'; branch: string };

/**
 * Why Fetch, Pull or Push is disabled for the package `state` on a server that takes writes when `writable`, in
 * `texts`' language; null when it is not.
 */
function remoteRefused(texts: Texts, action: 'fetch' | 'pull' | 'push', writable: boolean, state: PackageState | null): string | null {
  const { t } = texts;
  if (!writable) return t('packages.readOnly');
  if (state === null) return t('packages.notRead');
  if (state.busy !== null) return t('packages.busy', { operation: say(texts, BUSY[state.busy]) });
  if (state.branch === null) return t('packages.detached');
  if (state.upstream === null) return t('packages.remote.noUpstream', { command: 'git push -u <remote> <branch>' }); // untranslated: a git command
  if (action === 'push' && state.upstream.ahead === 0) return t('packages.push.nothing');
  return null;
}

/**
 * Fetch, Pull and Push of the package `repository`, whose state is `state`, and what the page shows of their outcome.
 * Each action carries its name, the reason its route would refuse it (null when it would not) and how to run it;
 * `running` names the one under way, and one runs at a time. Pull is
 * refused while an open tab holds a file of the package with unsaved changes, which the page then names with Show tab;
 * after a pull, the tabs of the files it changed that have no unsaved changes read them again, every file of the
 * package when the pull could not name them. A success is a notification; a refusal stays above the page's sections,
 * with what git said, until it is dismissed or another action runs. Each answer's state is given to `onState`.
 */
export function useRemote(api: PackagesApi, repository: string, state: PackageState | null, writable: boolean, onState: (next: PackageState | null) => void, onConflicts: () => void = () => {}) {
  const { notification } = App.useApp();
  const working = useWorkingFiles();
  const texts = useText();
  const { t } = texts;
  const [running, setRunning] = useState<'fetch' | 'pull' | 'push' | null>(null);
  const [shown, setShown] = useState<Shown>({ kind: 'none' });

  const run = async (action: 'fetch' | 'pull' | 'push', title: Message, work: () => Promise<{ package: PackageState | null; done: string }>) => {
    setShown({ kind: 'none' });
    setRunning(action);
    try {
      const { package: next, done } = await work();
      onState(next);
      const dismiss = { fetch: t('packages.fetch.dismiss'), pull: t('packages.pull.dismiss'), push: t('packages.push.dismiss') }[action];
      notification.success({ key: `${action}:${repository}`, title: done, duration: 8, role: 'status', closable: { 'aria-label': dismiss } });
    } catch (error) {
      const refused = error instanceof PackagesError ? error : new PackagesError(0, String(error));
      if (refused.code === 'pull-conflicts') {
        setShown({ kind: 'conflicts', count: Number(refused.values.count), branch: String(refused.values.branch), names: String(refused.values.names) });
        return;
      }
      if (refused.code === 'push-behind') {
        setShown({ kind: 'behind', branch: String(refused.values.branch) });
        return;
      }
      setShown({ kind: 'refused', title, error: refused.message, ...(refused.output === undefined || refused.output === '' ? {} : { output: refused.output }) });
      if (refused.status === 412 || refused.status === 409) onState(null);
    } finally {
      setRunning(null);
    }
  };

  const fetch = () =>
    run('fetch', msg('packages.fetch.failed'), async () => {
      const answer = await api.fetch(repository);
      const upstream = answer.package?.upstream;
      return {
        package: answer.package,
        done: upstream ? t('packages.fetch.done', { behind: upstream.behind, ahead: upstream.ahead }) : t('packages.fetch.doneAlone'),
      };
    });

  const pull = () => {
    if (state === null || state.head === null) return;
    const unsaved = [...working.files().values()].filter((f) => f.dirty && f.path.startsWith(`${repository}/`));
    if (unsaved.length > 0) {
      setShown({ kind: 'unsaved', paths: unsaved.map((f) => f.path), show: () => unsaved[0]!.show() });
      return;
    }
    const body = { branch: state.branch!, head: state.head.id, upstream: state.upstream?.name ?? null };
    void run('pull', msg('packages.pull.refused'), async () => {
      const answer = await api.pull(repository, body);
      const all = [...working.files().keys()].filter((path) => path.startsWith(`${repository}/`));
      working.reload(answer.changed ?? all);
      const count = answer.changed?.length;
      return {
        package: answer.package,
        done:
          answer.head === body.head
            ? t('packages.pull.nothing')
            : count === undefined
              ? t('packages.pull.done')
              : t('packages.pull.doneFiles', { count }),
      };
    });
  };

  const push = () => {
    if (state === null || state.head === null) return;
    const body = { branch: state.branch!, head: state.head.id, upstream: state.upstream?.name ?? null };
    void run('push', msg('packages.push.refused'), async () => {
      const answer = await api.push(repository, body);
      return { package: answer.package, done: t('packages.push.done') };
    });
  };

  const action = (key: 'fetch' | 'pull' | 'push', label: string, run: () => void) => ({ key, label, refused: remoteRefused(texts, key, writable, state), run });

  let alert: ReactNode = null;
  if (shown.kind === 'refused') {
    alert = (
      <Alert
        type="error"
        showIcon
        title={say(texts, shown.title)}
        closable={{ 'aria-label': t('packages.refusal.dismiss'), onClose: () => setShown({ kind: 'none' }) }}
        description={
          <>
            <Typography.Paragraph style={{ marginBottom: 0 }}>{shown.error}</Typography.Paragraph>
            {shown.output !== undefined && (
              <pre aria-label={t('packages.gitSaid')} style={{ margin: 0, whiteSpace: 'pre-wrap' }}>
                {shown.output}
              </pre>
            )}
          </>
        }
      />
    );
  } else if (shown.kind === 'conflicts') {
    alert = (
      <Alert
        type="warning"
        showIcon
        title={t('packages.pull.conflicts', { count: shown.count, branch: shown.branch })}
        description={t('packages.pull.conflicts.description', { names: shown.names })}
        closable={{ 'aria-label': t('packages.warning.dismiss'), onClose: () => setShown({ kind: 'none' }) }}
        action={
          <Button type="primary" onClick={onConflicts}>
            {t('packages.pull.settle')}
          </Button>
        }
      />
    );
  } else if (shown.kind === 'behind') {
    alert = (
      <Alert
        type="warning"
        showIcon
        title={t('packages.push.behind', { branch: shown.branch })}
        description={t('packages.push.behind.description')}
        closable={{ 'aria-label': t('packages.warning.dismiss'), onClose: () => setShown({ kind: 'none' }) }}
        action={<Button onClick={pull}>{t('packages.pull')}</Button>}
      />
    );
  } else if (shown.kind === 'unsaved') {
    alert = (
      <Alert
        type="warning"
        showIcon
        title={t('packages.pull.unsaved')}
        description={t('packages.pull.unsaved.description', { paths: phrasesOf(texts, shown.paths, state?.artifacts ?? []), count: shown.paths.length })}
        closable={{ 'aria-label': t('packages.warning.dismiss'), onClose: () => setShown({ kind: 'none' }) }}
        action={<Button onClick={shown.show}>{t('packages.showTab')}</Button>}
      />
    );
  }

  return {
    actions: [action('fetch', t('packages.fetch'), () => void fetch()), action('pull', t('packages.pull'), pull), action('push', t('packages.push'), push)],
    running,
    alert,
  };
}
