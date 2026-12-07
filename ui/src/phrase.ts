import { bundleMessage, componentText, type TextBundle } from './componentTexts';
import { currentLanguage, instant, messagesOf, textsIn, type Language, type Texts } from './language';

/**
 * A reference of a phrase, as the node sends it: what kind of object or setting it names, by its key or its keys (a
 * handle no screen shows), the setting a choice belongs to, and for a setting or a choice the adapter (`scheme`) and the
 * form (`connection` or `flow`) it is in, once the node knows them.
 */
export interface PhraseRef {
  kind: string;
  key?: string;
  keys?: readonly string[];
  field?: string;
  scheme?: string;
  form?: string;
}

/**
 * What the platform, a built-in step or an adapter said, as the node sends it: who said it (`platform`, `check` or
 * `component`, with the adapter's scheme for a component), its code, its English template with `{name}` placeholders,
 * the values and the references of its placeholders, and the phrase that caused it. A value is a string, a number, a
 * boolean, a list, or `{quote}`: words from outside the platform.
 */
export interface Phrase {
  namespace: string;
  scheme?: string;
  code: string;
  template: string;
  values: Readonly<Record<string, unknown>>;
  refs: Readonly<Record<string, PhraseRef>>;
  cause?: Phrase | null;
}

/**
 * How a screen names what a phrase refers to, by the reference's key in `names`: an object (`connection:<key>`,
 * `system:<key>`, `partner:<key>`, `flow:<id>`, `package:<name>`) by its name and its state, a system also by its
 * partner's name; a setting (`setting:<scheme>:<form>:<field>`) by its label and its label's key in its adapter's texts,
 * and a choice (`choice:<scheme>:<form>:<field>:<value>`) also by the choice's label and key.
 */
export interface Named {
  name?: string | null;
  state?: string;
  partner?: string | null;
  label?: string;
  labelKey?: string;
  choiceLabel?: string;
  choiceLabelKey?: string;
}

export type Names = Readonly<Record<string, Named>>;

/** A part of a phrase as a screen shows it: the platform's words, or words from outside it, shown as they came. */
export type PhrasePart = string | { quote: string };

/** What a phrase is shown with besides itself. */
export interface PhraseContext {
  /** The names of its references. */
  names?: Names;
  /** The adapters' translations in the language shown, by scheme, the platform's own under `rail8`. */
  bundles?: ReadonlyMap<string, TextBundle>;
  language?: Language;
}

/** The kinds of objects, each read as its noun when its name is not known. */
const OBJECTS = new Set(['connection', 'system', 'partner', 'flow', 'package']);
/** The kinds of objects an environment sets, and so may lack. */
const SET_IN_ENVIRONMENT = new Set(['connection', 'system', 'partner']);
/** The mark of a key or a text the node cut to its limit. */
const CUT = '…';
/** Where a quote stands in a formatted text until the text is split around it. */
const MARK = '\u{F8FF}';
/** A placeholder of one of several settings a phrase names one by one: its name and its number. */
const NUMBERED = /^([a-z]+)([1-9][0-9]*)$/;
/** An instant as the node writes it, ISO 8601 in UTC. */
const INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?Z$/;
/** A duration as the node writes it, ISO 8601 of hours, minutes and seconds. */
const DURATION = /^PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?$/;
const PLACEHOLDER = /\{([a-zA-Z][a-zA-Z0-9]*)\}/g;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/**
 * `value` as a phrase when it is one: an object with a namespace, a code and a template; its values and references of
 * another shape are left out. Null otherwise.
 */
export function phraseOf(value: unknown): Phrase | null {
  if (!isRecord(value)) return null;
  const { namespace, scheme, code, template, values, refs, cause } = value;
  if (typeof namespace !== 'string' || typeof code !== 'string' || typeof template !== 'string') return null;
  const read: Record<string, PhraseRef> = {};
  if (isRecord(refs)) {
    for (const [name, ref] of Object.entries(refs)) if (isRecord(ref) && typeof ref.kind === 'string') read[name] = ref as unknown as PhraseRef;
  }
  return {
    namespace,
    ...(typeof scheme === 'string' ? { scheme } : {}),
    code,
    template,
    values: isRecord(values) ? values : {},
    refs: read,
    cause: phraseOf(cause),
  };
}

/** The UI's own texts, by language. */
const own = new Map<Language, TextBundle>();

/** The UI's message `id` in `language`, formatted with `values`; undefined when it has no such message or a value is missing. */
function ownText(language: Language, id: string, values: Record<string, unknown>): string | undefined {
  let messages = own.get(language);
  if (messages === undefined) {
    messages = messagesOf(language);
    own.set(language, messages);
  }
  return bundleMessage(language, messages, id, values);
}

/** The text of `key` in an adapter's or the platform's bundle, the bundle the key starts with; `english` when it has none. */
function bundleText(context: PhraseContext, language: Language, key: string | undefined, english: string): string {
  if (key === undefined) return english;
  return componentText({ language, bundles: context.bundles ?? new Map() }, key.slice(0, key.indexOf('.')), key, english);
}

/** One kind of what a reference names: a list of settings or choices names settings or choices. */
const kindOf = (ref: Pick<PhraseRef, 'kind'>) => (ref.kind === 'settings' ? 'setting' : ref.kind === 'choices' ? 'choice' : ref.kind);

/**
 * The key in {@link Names} of one key of `ref`: `<kind>:<key>` for an object, `setting:<scheme>:<form>:<field>` for a
 * setting and `choice:<scheme>:<form>:<field>:<value>` for a choice, with the scheme and the form empty when the
 * reference has none, as a form's own check names its settings.
 */
export function nameKey(ref: Omit<PhraseRef, 'key' | 'keys'>, key: string): string {
  const kind = kindOf(ref);
  if (kind === 'setting') return `setting:${ref.scheme ?? ''}:${ref.form ?? ''}:${key}`;
  if (kind === 'choice') return `choice:${ref.scheme ?? ''}:${ref.form ?? ''}:${ref.field ?? ''}:${key}`;
  return `${kind}:${key}`;
}

/** The name a person reads for one key of `ref`. */
function refName(texts: Texts, context: PhraseContext, ref: PhraseRef, key: string): string {
  const { t } = texts;
  const kind = kindOf(ref);
  const names = context.names ?? {};
  if (OBJECTS.has(kind)) {
    const named = key.endsWith(CUT) ? undefined : names[nameKey(ref, key)];
    if (named?.state === 'missing' && SET_IN_ENVIRONMENT.has(kind)) return t(`phrase.missing.${kind}`);
    if (typeof named?.name !== 'string') return t(`phrase.noun.${kind}`);
    const name = kind === 'system' && typeof named.partner === 'string' ? t('phrase.system', { partner: named.partner, system: named.name }) : named.name;
    return named.state === 'removed' ? t('phrase.removed', { name }) : name;
  }
  if (kind === 'setting') {
    const named = names[nameKey(ref, key)];
    return typeof named?.label === 'string' ? bundleText(context, texts.language, named.labelKey, named.label) : t('phrase.noun.setting');
  }
  if (kind === 'choice') {
    const named = names[nameKey(ref, key)];
    if (typeof named?.choiceLabel === 'string') return bundleText(context, texts.language, named.choiceLabelKey, named.choiceLabel);
    if (key === 'true' || key === 'false') return t(`phrase.${key === 'true' ? 'on' : 'off'}`);
    return t('phrase.noun.choice');
  }
  return t('phrase.noun.other');
}

/** What `ref` reads as: the name of its one key, or of its keys as a list of the language, "a, b or c". */
function refText(texts: Texts, context: PhraseContext, ref: PhraseRef): string {
  const keys = ref.keys ?? (ref.key === undefined ? [] : [ref.key]);
  const shown = keys.map((key) => refName(texts, context, ref, key));
  return shown.length === 1 ? shown[0]! : texts.intl.formatList(shown, { type: 'disjunction' });
}

/** The values of `phrase` as its text takes them: names for references, a mark for each quote, which `quotes` collects. */
function filled(texts: Texts, context: PhraseContext, phrase: Phrase, quotes: string[]): Record<string, unknown> {
  const values: Record<string, unknown> = {};
  for (const [name, value] of Object.entries(phrase.values)) {
    if (isRecord(value) && typeof value.quote === 'string') {
      values[name] = `${MARK}${quotes.length}${MARK}`;
      quotes.push(value.quote);
    } else if (typeof value === 'boolean') values[name] = texts.t(value ? 'phrase.on' : 'phrase.off');
    else if (Array.isArray(value)) values[name] = texts.intl.formatList(value.map(String), { type: 'disjunction' });
    else if (typeof value === 'string') values[name] = INSTANT.test(value) ? instant(texts, value) : (durationWords(texts, value) ?? value);
    else if (typeof value === 'number') values[name] = value;
  }
  const numbered = new Map<string, string[]>();
  for (const [name, ref] of Object.entries(phrase.refs)) {
    values[name] = refText(texts, context, ref);
    // the settings a phrase names one by one, field1, field2 and on, are also one list, `fields`
    const at = NUMBERED.exec(name);
    if (at !== null) numbered.set(`${at[1]}s`, [...(numbered.get(`${at[1]}s`) ?? []), values[name] as string]);
  }
  for (const [name, list] of numbered) if (!Object.hasOwn(values, name)) values[name] = texts.intl.formatList(list, { type: 'conjunction' });
  return values;
}

/**
 * An ISO-8601 duration of hours, minutes and seconds, such as `PT1M30S`, in words of `texts`' language, "1 minute and 30
 * seconds"; undefined for any other text.
 */
function durationWords({ intl }: Texts, text: string): string | undefined {
  const at = DURATION.exec(text);
  if (at === null || text === 'PT') return undefined;
  const units = ['hour', 'minute', 'second'] as const;
  const parts = units.flatMap((unit, i) => (at[i + 1] === undefined ? [] : [intl.formatNumber(Number(at[i + 1]), { style: 'unit', unit, unitDisplay: 'long' })]));
  return parts.length === 0 ? undefined : intl.formatList(parts, { type: 'unit' });
}

/** `template` with each placeholder's value; a placeholder without one keeps its braces. */
const fill = (template: string, values: Record<string, unknown>) =>
  template.replace(PLACEHOLDER, (all, name: string) => (Object.hasOwn(values, name) ? String(values[name]) : all));

/**
 * The text of `phrase` alone, its quotes marked: the words a screen has for its code, chosen by its namespace and never
 * across namespaces, with its values; else its English template with them.
 */
function sentence(texts: Texts, context: PhraseContext, phrase: Phrase, quotes: string[]): string {
  const values = filled(texts, context, phrase, quotes);
  const said = (id: string) => ownText(texts.language, id, values);
  let text: string | undefined;
  if (phrase.namespace === 'platform') {
    text = said(`refusal.${phrase.code}`) ?? said(`failure.${phrase.code}`);
  } else if (phrase.namespace === 'check') {
    text = said(`endpoints.check.${phrase.code}`);
  } else if (phrase.namespace === 'component' && phrase.scheme !== undefined) {
    const bundle = context.bundles?.get(phrase.scheme);
    text = bundle === undefined ? undefined : bundleMessage(texts.language, bundle, `${phrase.scheme}.phrase.${phrase.code}`, values);
  }
  return text ?? fill(phrase.template, values);
}

/**
 * `phrase` as a screen shows it in the language of `context` (the one the UI shows now by default): its text in that
 * language, each reference by its name, its quotes apart as they came, then its cause's. A key is never shown: an object
 * whose name is not known reads as its noun, such as "a connection".
 */
export function phraseParts(phrase: Phrase, context: PhraseContext = {}): PhrasePart[] {
  const texts = textsIn(context.language ?? currentLanguage());
  const parts: PhrasePart[] = [];
  for (let at: Phrase | null | undefined = phrase, first = true; at; at = at.cause, first = false) {
    const quotes: string[] = [];
    const text = sentence(texts, context, at, quotes);
    if (!first) parts.push(' ');
    text.split(MARK).forEach((piece, i) => {
      if (i % 2 === 0) {
        if (piece !== '') parts.push(piece);
      } else parts.push({ quote: quotes[Number(piece)] ?? '' });
    });
  }
  // neighbouring words become one string
  return parts.reduce<PhrasePart[]>((all, part) => {
    const last = all.at(-1);
    if (typeof part === 'string' && typeof last === 'string') all[all.length - 1] = last + part;
    else all.push(part);
    return all;
  }, []);
}

/** `phrase` as one text, as {@link phraseParts} shows it, each quote between the language's quotation marks. */
export function phraseText(phrase: Phrase, context: PhraseContext = {}): string {
  const texts = textsIn(context.language ?? currentLanguage());
  return phraseParts(phrase, context)
    .map((part) => (typeof part === 'string' ? part : texts.t('phrase.quoted', { text: part.quote })))
    .join('');
}

/** The schemes whose texts `phrase` needs: its own and its cause's, and those of the settings and choices it names. */
export function schemesOf(phrase: Phrase | null | undefined): Set<string> {
  const schemes = new Set<string>();
  for (let at = phrase; at; at = at.cause) {
    if (at.namespace === 'component' && at.scheme !== undefined) schemes.add(at.scheme);
    for (const ref of Object.values(at.refs)) if (ref.scheme !== undefined) schemes.add(ref.scheme);
  }
  return schemes;
}
