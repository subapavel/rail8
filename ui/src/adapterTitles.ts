import { componentText, ENGLISH, type ComponentTexts, type TextsLoader } from './componentTexts';
import type { Texts } from './language';

/**
 * How an adapter the node serves names itself, as `GET /admin/components` answers: its title in English and the key of
 * that title among its texts, both null for an adapter that gives no title.
 */
export interface AdapterName {
  title: string | null;
  titleKey: string | null;
}

/** The adapters a node serves, by scheme, each with how it names itself. */
export type AdapterNames = ReadonlyMap<string, AdapterName>;

/** The names of the components a node lists, by scheme; a component of a node that serves no title has none. */
export function adapterNames(items: readonly { scheme: string; title?: string | null; titleKey?: string | null }[]): AdapterNames {
  return new Map(items.map((item) => [item.scheme, { title: item.title ?? null, titleKey: item.titleKey ?? null }]));
}

/**
 * What people call the adapter of `scheme` in `texts`' language: its title as its texts in `translations` translate it,
 * else its English title, also for a translation that is blank. An adapter of `names` without a title, and a scheme
 * `names` lacks, read as fixed words; while `names` are not known, nothing, the empty string. Never the scheme.
 */
export function adapterTitle(texts: Texts, names: AdapterNames | undefined, translations: ComponentTexts, scheme: string): string {
  if (names === undefined) return '';
  const named = names.get(scheme);
  if (named === undefined) return texts.t('frame.adapter.missing');
  if (named.title === null) return texts.t('frame.adapter.untitled');
  const shown = componentText(translations, scheme, named.titleKey ?? undefined, named.title);
  return shown.trim() === '' ? named.title : shown;
}

/**
 * Orders schemes by the titles of their adapters in `texts`' language, as {@link adapterTitle} names them, with the
 * adapters that give no title, and the schemes `names` lacks, last.
 */
export function byTitle(texts: Texts, names: AdapterNames | undefined, translations: ComponentTexts): (a: string, b: string) => number {
  const titled = (scheme: string) => typeof names?.get(scheme)?.title === 'string';
  return (a, b) => {
    if (titled(a) !== titled(b)) return titled(a) ? -1 : 1;
    if (!titled(a)) return 0;
    return adapterTitle(texts, names, translations, a).localeCompare(adapterTitle(texts, names, translations, b), texts.language);
  };
}

/** The schemes of `names` whose adapters give a title to translate. */
export function titledSchemes(names: AdapterNames | undefined): string[] {
  return [...(names ?? new Map<string, AdapterName>())].flatMap(([scheme, named]) => (named.titleKey === null ? [] : [scheme]));
}

/**
 * The translations into `language` of the texts of the adapters of `schemes`, each asked of `load`; English when
 * `language` is, or for no scheme. A bundle that cannot be had leaves that adapter's texts in English.
 */
export async function adapterTranslations(schemes: readonly string[], language: string, load: TextsLoader): Promise<ComponentTexts> {
  if (language === 'en' || schemes.length === 0) return ENGLISH;
  const found = await Promise.all(schemes.map((scheme) => load(scheme, language).catch(() => null)));
  return { language, bundles: new Map(schemes.flatMap((scheme, i) => (found[i] == null ? [] : [[scheme, found[i]]]))) };
}
