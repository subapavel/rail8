import { Alert, Button } from 'antd';
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { useText, type Texts } from '../language';
import { ActionIcon, StateTag } from '../rows';
import { ReadSpinner } from '../ReadSpinner';
import type { ConnectionUse, SystemConnection, SystemEntry, SystemList, SystemsApi } from './api';

/** The name a person reads for `system`: its name, or that the environment does not hold it. */
export const systemName = ({ t }: Texts, system: SystemEntry): string => system.name ?? t('systems.notSet');

/** The name a person reads for `connection`: its name, or that the environment does not hold it. */
export const connectionName = ({ t }: Texts, connection: SystemConnection): string => connection.name ?? t('systems.notSet');

/** `system`'s name with its partner's, as a tab names it: `ERP (ACME)`, or the name alone for a system of no partner. */
export const systemTitle = (texts: Texts, system: SystemEntry): string =>
  system.partner === null ? systemName(texts, system) : texts.t('systems.withPartner', { name: systemName(texts, system), partner: system.partner.name });

/** The title of the flow of `use`, or that the node runs it no more. */
export const flowTitle = ({ t }: Texts, use: ConnectionUse): string => use.flow.title ?? t('systems.flow.removed');

/** How a flow uses a connection, in words: as its sender, or at its step. */
export const usedAs = ({ t }: Texts, use: ConnectionUse): string =>
  use.step === 'from' ? t('systems.use.sender') : t('systems.use.step', { step: use.step });

/** Which flows use `connections` and how, as a sentence, for what the environment does not hold: `Used by Orders (At step send)`. */
export const usedBy = (texts: Texts, connections: readonly SystemConnection[]): string =>
  texts.t('systems.notSet.usedBy', {
    uses: connections
      .flatMap((connection) => connection.flows)
      .map((use) => texts.t('systems.notSet.use', { flow: flowTitle(texts, use), use: usedAs(texts, use) }))
      .join(', '),
  });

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
