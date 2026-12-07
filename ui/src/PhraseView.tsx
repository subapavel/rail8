import { Collapse, Flex, Typography } from 'antd';
import { useEffect, useState, type ReactNode } from 'react';
import { useText } from './language';
import { phraseParts, schemesOf, type Phrase, type PhraseContext, type PhrasePart } from './phrase';
import type { TextBundle, TextsLoader } from './componentTexts';

/** How much of a recorded text without a phrase is shown, in characters. */
const DETAIL_SHOWN = 2048;

/** `text` cut to {@link DETAIL_SHOWN} characters, the cut marked. */
const cut = (text: string) => (text.length <= DETAIL_SHOWN ? text : `${text.slice(0, DETAIL_SHOWN)}…`);

/** A quote as it came, between the language's quotation marks, marked as words the platform did not say. */
function Quote({ text }: { text: string }) {
  const { rich } = useText();
  return <>{rich('phrase.quoted', { text: <Typography.Text code>{text}</Typography.Text> })}</>;
}

/**
 * `parts`, a phrase's words, with each quote apart as it came, and when there is one, a line below that says whose
 * words the quoted ones are.
 */
function PhraseParts({ parts }: { parts: readonly PhrasePart[] }) {
  const { t } = useText();
  const quoted = parts.some((part) => typeof part !== 'string');
  const words: ReactNode = parts.map((part, i) => (typeof part === 'string' ? part : <Quote key={i} text={part.quote} />));
  if (!quoted) return <span>{words}</span>;
  return (
    <Flex vertical>
      <span>{words}</span>
      <Typography.Text type="secondary">{t('phrase.quote.note')}</Typography.Text>
    </Flex>
  );
}

/** `phrase` as the screen shows it in the language shown, with `context`'s names and adapters' texts. */
export function PhraseView({ phrase, context }: { phrase: Phrase; context?: PhraseContext }) {
  const texts = useText();
  return <PhraseParts parts={phraseParts(phrase, { ...context, language: texts.language })} />;
}

/**
 * A recorded failure: its phrase when it has one; else "The step failed.", with the text the node recorded behind an
 * expander, as it came and cut to {@link DETAIL_SHOWN} characters, when there is one.
 */
export function FailureView({ error, phrase, context }: { error: string | null; phrase: Phrase | null | undefined; context?: PhraseContext }) {
  const { t } = useText();
  if (phrase) return <PhraseView phrase={phrase} context={context} />;
  if (error === null || error === '') return <span>{t('phrase.failed')}</span>;
  return (
    <Flex vertical>
      <span>{t('phrase.failed')}</span>
      <Collapse
        ghost
        size="small"
        items={[
          {
            key: 'detail',
            label: t('phrase.detail'),
            children: (
              <Flex vertical gap="small">
                <Typography.Text type="secondary">{t('phrase.detail.note')}</Typography.Text>
                <pre className="rail8-evidence">{cut(error)}</pre>
              </Flex>
            ),
          },
        ]}
      />
    </Flex>
  );
}

/**
 * The texts, in the language shown, of every adapter `phrases` need, each read once through `load`: undefined while they
 * are read and in English, which needs none. An adapter whose texts did not come is left out, and its phrases show its
 * English templates.
 */
export function usePhraseBundles(phrases: readonly (Phrase | null | undefined)[], load: TextsLoader): ReadonlyMap<string, TextBundle> | undefined {
  const { language } = useText();
  const schemes = [...new Set(phrases.flatMap((phrase) => [...schemesOf(phrase)]))].sort().join(' ');
  const key = `${language} ${schemes}`;
  const [read, setRead] = useState<{ key: string; bundles: ReadonlyMap<string, TextBundle> } | null>(null);
  useEffect(() => {
    if (language === 'en' || schemes === '') return;
    let current = true;
    void Promise.all(schemes.split(' ').map(async (scheme) => [scheme, await load(scheme, language)] as const)).then((all) => {
      if (current) setRead({ key, bundles: new Map(all.filter((entry): entry is readonly [string, TextBundle] => entry[1] !== null)) });
    });
    return () => {
      current = false;
    };
  }, [load, language, schemes, key]);
  return read?.key === key ? read.bundles : undefined;
}
