import { createIntl, createIntlCache, type IntlShape } from 'react-intl';

/** One component's translations into one language, as the node serves them: its text keys to ICU messages. */
export type TextBundle = Readonly<Record<string, string>>;

/**
 * The translations of the components shown, in one language: each scheme's bundle, by scheme, the platform's own under
 * {@link PLATFORM}. They are a table of their own, apart from the UI's own texts, so a component named like a module of
 * the UI takes none of the UI's texts.
 */
export interface ComponentTexts {
  language: string;
  bundles: ReadonlyMap<string, TextBundle>;
}

/** The scheme of the platform's own texts, such as the names of its common tabs. */
export const PLATFORM = 'rail8';

/** No translations: every text shows the English the component describes. */
export const ENGLISH: ComponentTexts = { language: 'en', bundles: new Map() };

const cache = createIntlCache();

/** What formats the messages of one bundle, and whether the last message it formatted failed. */
interface Formatter {
  intl: IntlShape;
  failed: boolean;
}

const formatters = new WeakMap<TextBundle, Formatter>();

function formatterOf(language: string, bundle: TextBundle): Formatter {
  let found = formatters.get(bundle);
  if (found === undefined) {
    const made: { intl?: IntlShape; failed: boolean } = { failed: false };
    made.intl = createIntl({ locale: language, defaultLocale: language, messages: bundle, onError: () => (made.failed = true) }, cache);
    found = made as Formatter;
    formatters.set(bundle, found);
  }
  return found;
}

/**
 * The message `id` of `bundle` in `language`, formatted as ICU with `values` and its tags as text; undefined when the
 * bundle has no such message or it does not format, such as for a value it lacks.
 */
export function bundleMessage(language: string, bundle: TextBundle, id: string, values?: Readonly<Record<string, unknown>>): string | undefined {
  if (typeof bundle[id] !== 'string') return undefined;
  const formatter = formatterOf(language, bundle);
  formatter.failed = false;
  const shown = formatter.intl.formatMessage({ id }, values as Record<string, string> | undefined, { ignoreTag: true });
  return formatter.failed || typeof shown !== 'string' ? undefined : shown;
}

/**
 * The text of `key` in `texts`' language: the message of the bundle the key belongs to, the platform's for a key that
 * starts `rail8.`, the scheme's for one that starts with the scheme and a dot, formatted as ICU with its tags as text.
 * Else `english`: for a text without a key, a key no bundle holds, or a message that does not format.
 */
export function componentText(texts: ComponentTexts, scheme: string, key: string | undefined, english: string): string {
  if (key === undefined) return english;
  const owner = key.startsWith(`${PLATFORM}.`) ? PLATFORM : key.startsWith(`${scheme}.`) ? scheme : undefined;
  const bundle = owner === undefined ? undefined : texts.bundles.get(owner);
  return (bundle === undefined ? undefined : bundleMessage(texts.language, bundle, key)) ?? english;
}

/** The translations of the texts of the component of `scheme`, or of the platform's own under `rail8`, into `language`. */
export type TextsLoader = (scheme: string, language: string) => Promise<TextBundle | null>;

/**
 * A {@link TextsLoader} over `/admin/components/<scheme>/texts/<language>`: `read` answers the body there, or null when
 * the node has no texts (404), and rejects when it could not read it. A body that is no object is null; of one that is,
 * only its texts are kept. Each bundle is read once; one whose read rejected is read again the next time.
 */
export function bundleLoader(read: (url: string) => Promise<unknown>): TextsLoader {
  const bundles = new Map<string, Promise<TextBundle | null>>();
  return (scheme, language) => {
    const url = `/admin/components/${encodeURIComponent(scheme)}/texts/${encodeURIComponent(language)}`;
    let found = bundles.get(url);
    if (found === undefined) {
      found = read(url).then((body) => {
        if (body === null || typeof body !== 'object' || Array.isArray(body)) return null;
        // a message is text: any other value stands for no text, and the English shows
        return Object.fromEntries(Object.entries(body).filter(([, message]) => typeof message === 'string')) as TextBundle;
      });
      bundles.set(url, found);
      found.catch(() => bundles.delete(url));
    }
    return found;
  };
}
