import { Alert, Button } from 'antd';
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { useText, type Texts } from '../language';
import { ActionIcon, StateTag } from '../rows';
import { ReadSpinner } from '../ReadSpinner';
import type { ConnectionUse, SystemList, SystemsApi } from './api';

export { connectionName, partnerOf, systemName, systemTitle } from '../systemNames';

/** A flow's id split into its package and its own id, as `<package>/<flow>` names it. */
export const flowOf = (use: ConnectionUse): { pkg: string; flow: string } => {
  const at = use.flow.indexOf('/');
  return at < 0 ? { pkg: '', flow: use.flow } : { pkg: use.flow.slice(0, at), flow: use.flow.slice(at + 1) };
};

/** How a flow uses a connection, in words: as its sender, or at its step. */
export const usedAs = ({ t }: Texts, use: ConnectionUse): string =>
  use.step === 'from' ? t('systems.use.sender') : t('systems.use.step', { step: use.step });

const STATES: Readonly<Record<string, { status: 'success' | 'warning' | 'default' | 'error'; word: string }>> = {
  set: { status: 'success', word: 'systems.state.set' },
  mocked: { status: 'warning', word: 'systems.state.mocked' },
  stopped: { status: 'default', word: 'systems.state.stopped' },
  missing: { status: 'error', word: 'systems.state.missing' },
};

/** The word of a connection's state in the language shown; a state the UI does not know yet as the node names it. */
export const stateWord = ({ t }: Texts, state: string): string => (STATES[state] === undefined ? state : t(STATES[state].word));

/** A connection's state in the environment as a tag with its word. */
export function State({ state }: { state: string }) {
  const texts = useText();
  return <StateTag status={STATES[state]?.status ?? 'default'} text={stateWord(texts, state)} />;
}

export type Read = { kind: 'reading' } | { kind: 'failed'; message: string } | { kind: 'read'; list: SystemList };

/** The node's systems as read from `api`: read once, and again on `refresh`. */
export function useSystems(api: SystemsApi): {
  read: Read;
  refresh: () => void;
} {
  const [read, setRead] = useState<Read>({ kind: 'reading' });
  const [asked, setAsked] = useState(0);
  const refresh = useCallback(() => setAsked((n) => n + 1), []);
  useEffect(() => {
    let current = true;
    api.list().then(
      (list) => current && setRead({ kind: 'read', list }),
      (error: unknown) =>
        current &&
        setRead({
          kind: 'failed',
          message: error instanceof Error ? error.message : String(error),
        }),
    );
    return () => {
      current = false;
    };
  }, [api, asked]);
  return { read, refresh };
}

/** What a page shows while `read` is not read: what it reads, or why it could not, with Try again; null once it is read. */
export function NotRead({ read, refresh }: { read: Read; refresh: () => void }): ReactNode {
  const { t } = useText();
  if (read.kind === 'reading') return <ReadSpinner label={t('systems.reading')} />;
  if (read.kind === 'failed')
    return (
      <Alert showIcon type="error" title={t('systems.unread')} description={read.message} action={<Button onClick={refresh}>{t('frame.tryAgain')}</Button>} />
    );
  return null;
}

/** Refresh, as the button with its icon and its text a page puts first in its corner. */
export function RefreshButton({ onClick }: { onClick: () => void }) {
  const { t } = useText();
  return (
    <Button icon={<ActionIcon name="refresh" />} onClick={onClick}>
      {t('systems.refresh')}
    </Button>
  );
}

/** Whether one of `texts` holds `term`, which is lower case; every list holds the empty term. */
export const holds = (term: string, ...texts: (string | null | undefined)[]) => term === '' || texts.some((text) => text?.toLowerCase().includes(term));
