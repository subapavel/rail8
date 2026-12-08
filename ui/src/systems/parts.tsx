import { Alert, Button } from 'antd';
import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { adapterTitle, adapterTranslations, titledSchemes, type AdapterNames } from '../adapterTitles';
import { ENGLISH, type ComponentTexts } from '../componentTexts';
import { useText, type Texts } from '../language';
import { ActionIcon, StateTag } from '../rows';
import { ReadSpinner } from '../ReadSpinner';
import { labelWords } from '../stepLabels';
import type { ConnectionUse, SystemConnection, SystemList, SystemsApi } from './api';

export { connectionName, systemName, systemTitle } from '../systemNames';

/** The title of the flow of `use`, or that the node runs it no more. */
export const flowTitle = ({ t }: Texts, use: ConnectionUse): string => use.flow.title ?? t('systems.flow.removed');

/**
 * How a flow uses a connection, in words: as its sender, or at its step by its labels, the calls it runs inside first; at
 * a step, unnamed, when the node has no labels for it or its own label gives no words.
 */
export function usedAs(texts: Texts, use: ConnectionUse): string {
  if (use.path === 'from') return texts.t('systems.use.sender');
  const words = (use.labels ?? []).map((label) => labelWords(texts, label));
  if (words.at(-1) == null) return texts.t('systems.use.unlabelled');
  return texts.t('systems.use.step', { step: words.filter((word) => word !== null).join(' › ') });
}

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

/**
 * How the screen names an adapter by its scheme: by its title in the language shown, as {@link adapterTitle} words it,
 * once `api` has told the node's adapters; nothing before, and nothing when the node does not tell them.
 */
export function useAdapterTitle(api: SystemsApi): (scheme: string) => string {
  const texts = useText();
  const [names, setNames] = useState<AdapterNames>();
  const [translations, setTranslations] = useState<ComponentTexts>(ENGLISH);
  useEffect(() => {
    let current = true;
    api.adapters().then(
      (found) => current && setNames(found),
      () => undefined,
    );
    return () => {
      current = false;
    };
  }, [api]);
  useEffect(() => {
    let current = true;
    if (names !== undefined) void adapterTranslations(titledSchemes(names), texts.language, api.texts).then((found) => current && setTranslations(found));
    return () => {
      current = false;
    };
  }, [api, names, texts.language]);
  const shown = translations.language === texts.language ? translations : ENGLISH;
  return (scheme) => adapterTitle(texts, names, shown, scheme);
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
