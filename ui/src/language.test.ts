import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { parse, TYPE, type MessageFormatElement } from '@formatjs/icu-messageformat-parser';
import { describe, expect, test } from 'vitest';
import { instant, instantInTwo, LANGUAGES, messagesOf, pickLanguage, preciseInstant, textsIn, textsOf } from './language';

const files = import.meta.glob<Record<string, string>>('../locales/*/*.json', { eager: true, import: 'default' });
const terms = import.meta.glob<string>('../locales/*/terms.md', { eager: true, query: '?raw', import: 'default' });
const english = textsOf('en');

/**
 * Texts whose English is one of the terms kept in English, translated all the same in every language: the heading of the
 * endpoint form's group of connection settings, translated like the heading of the flow's group beside it; the menu group
 * Configure; Connection and Instance name as the Partners and Systems screens name them; and Sender and Receiver on the
 * flow's canvas, and Sender in the places of its problems.
 */
const TRANSLATED_TERMS = [
  'endpoints.form.group.connection',
  'flows.canvas.receiver',
  'flows.canvas.sender',
  'flows.field.group.from',
  'frame.group.configure',
  'systems.connection',
  'systems.instanceName',
];

/**
 * Texts that name a connection, with the word for Connection translated as the Systems screen translates it: a step of a
 * message that sent through a connection.
 */
const NAMING_A_CONNECTION = ['messages.step.connectionOf', 'messages.step.connectionOfPartner'];

/** Texts about a package's changes and their dialogs, which say what a file is without git's index. */
const CHANGES = /^packages\.(note|commit\.note|commit\.reloaded|discard)\./;

/** git's word for what a commit will take, in every language of the UI. */
const INDEX = /\b(index|indexu|staged|unstaged)\b|индекс/iu;

/** Texts about a router or its branches: its problems, its kind, its help, turning it into branches, its failures, a message's branches. */
const ROUTER = /^(flows\.(view\.(way|ways|route)\.|ways\.|turn(\.|$)|kind\.route$|help\.(route\.|to\.byProp$)|view\.uncovered$|list\.way$)|failure\.route-|messages\.(unknownWay|untaken)$)/;

/** The words for a way or a route, which a router's texts do not use, by language: they say branch and router. */
const NOT_ROUTER: Record<string, RegExp> = {
  en: /\b(ways?|way's|routes?)\b/iu,
  cs: /(?<!\p{L})(cest|tras)/iu,
  de: /(?<!\p{L})(Weg|Wege|Wegen|Wegs|Weges|Route|Routen)(?!\p{L})/u,
  ru: /(?<!\p{L})пут[ьиеёя]|маршрут(?!изац)/iu,
};

/** The texts of the components' fields, in each language, from every component that ships with the platform. */
function componentTexts(language: string): Record<string, string> {
  const components = join(import.meta.dirname, '../../platform/components');
  const texts: Record<string, string> = {};
  for (const component of readdirSync(components)) {
    const folder = join(components, component, 'src/main/resources/META-INF/rail8/texts');
    if (!existsSync(folder)) continue;
    for (const scheme of readdirSync(folder)) {
      const file = join(folder, scheme, `${language}.json`);
      // a scheme without this language shows its English
      if (existsSync(file)) Object.assign(texts, JSON.parse(readFileSync(file, 'utf8')));
    }
  }
  return texts;
}

/** The names of the values a message takes, its tags included, in every branch of its plurals and selects. */
function argumentsOf(elements: readonly MessageFormatElement[], into = new Set<string>()): Set<string> {
  for (const element of elements) {
    if (element.type === TYPE.argument || element.type === TYPE.number || element.type === TYPE.date || element.type === TYPE.time) into.add(element.value);
    if (element.type === TYPE.tag) {
      into.add(element.value);
      argumentsOf(element.children, into);
    }
    if (element.type === TYPE.plural || element.type === TYPE.select) {
      into.add(element.value);
      for (const option of Object.values(element.options)) argumentsOf(option.value, into);
    }
  }
  return into;
}

describe('the files of translations', () => {
  test.each(Object.keys(files))('every key of %s starts with the name of its file', (path) => {
    const name = path.split('/').at(-1)!.replace(/\.json$/, '');
    const strays = Object.keys(files[path]!).filter((key) => !key.startsWith(`${name}.`));
    expect(strays).toEqual([]);
  });

  test.each(Object.keys(files))('every text of %s is a message the library reads', (path) => {
    for (const [key, text] of Object.entries(files[path]!)) expect(() => parse(text), key).not.toThrow();
  });

  test.each(LANGUAGES.filter((language) => language !== 'en'))('every key of %s is a key of English, with the same values', (language) => {
    const own = textsOf(language);
    expect(Object.keys(own).filter((key) => !(key in english))).toEqual([]);
    for (const [key, text] of Object.entries(own)) {
      expect([...argumentsOf(parse(text))].sort(), key).toEqual([...argumentsOf(parse(english[key]!))].sort());
    }
  });

  test.each(LANGUAGES.filter((language) => language !== 'en'))('%s keeps the terms of its list in English', (language) => {
    const list = terms[`../locales/${language}/terms.md`];
    expect(list, `ui/locales/${language}/terms.md`).toBeDefined();
    const kept = list!.split('\n').filter((line) => line.startsWith('- ')).map((line) => line.slice(2).trim());
    const own = textsOf(language);
    for (const [key, text] of Object.entries(english)) {
      if (!(key in own) || TRANSLATED_TERMS.includes(key) || NAMING_A_CONNECTION.includes(key)) continue;
      // a term that is the whole text, or that stands inside it with its capital letter, as a name
      const named = kept.filter((term) => text === term || new RegExp(`(?<=\\S.*)\\b${term}\\b`).test(text));
      for (const term of named) expect(own[key], `${key} keeps "${term}"`).toContain(term);
    }
  });

  test.each(LANGUAGES.filter((language) => language !== 'en'))('%s translates each text that is a term but is translated all the same', (language) => {
    const list = terms[`../locales/${language}/terms.md`]!;
    const kept = list.split('\n').filter((line) => line.startsWith('- ')).map((line) => line.slice(2).trim());
    const own = textsOf(language);
    for (const key of TRANSLATED_TERMS) {
      expect(kept, `the English of ${key} is a term`).toContain(english[key]);
      expect(own[key], `${key} is translated`).toBeDefined();
      expect(own[key], `${key} is translated`).not.toBe(english[key]);
    }
  });

  test.each(LANGUAGES.filter((language) => language !== 'en'))('%s names a connection with the word the Systems screen uses', (language) => {
    const own = textsOf(language);
    for (const key of NAMING_A_CONNECTION) expect(own[key]!.toLowerCase(), key).toContain(own['systems.connection']!.toLowerCase());
  });

  test.each(LANGUAGES.filter((language) => language !== 'en'))('%s says Connection in a component\'s help as the Systems screen does', (language) => {
    const texts = componentTexts(language);
    expect(Object.keys(texts).length).toBeGreaterThan(0);
    for (const [key, text] of Object.entries(texts)) expect(text, key).not.toMatch(/\bConnection\b/u);
  });

  test.each(LANGUAGES)('%s says what a changed file is without git\'s index', (language) => {
    const own = textsOf(language);
    const changes = Object.keys(own).filter((key) => CHANGES.test(key));
    expect(changes.length).toBeGreaterThan(0);
    for (const key of changes) expect(own[key], key).not.toMatch(INDEX);
  });

  test.each(LANGUAGES)('%s says branch and router in every text about a router', (language) => {
    const own = textsOf(language);
    const router = Object.keys(own).filter((key) => ROUTER.test(key));
    expect(router.length).toBeGreaterThan(20);
    // the names of a text's values, such as {ways}, are no words people read
    for (const key of router) expect(own[key]!.replace(/\{\w+\}/gu, ''), key).not.toMatch(NOT_ROUTER[language]!);
  });
});

describe('messagesOf', () => {
  test('a key that a language lacks shows the English text', () => {
    const fake = { '../locales/en/demo.json': { 'demo.a': 'A', 'demo.b': 'B' }, '../locales/cs/demo.json': { 'demo.a': 'Á' } };
    expect(messagesOf('cs', fake)).toEqual({ 'demo.a': 'Á', 'demo.b': 'B' });
  });

  test('every language holds every English key', () => {
    for (const language of LANGUAGES) expect(Object.keys(messagesOf(language)).sort()).toEqual(Object.keys(english).sort());
  });
});

describe('pickLanguage', () => {
  test('the saved choice wins', () => expect(pickLanguage('ru', ['de-DE'])).toBe('ru'));
  test('without one, the first of the browser\'s languages the UI has, by its primary subtag', () => {
    expect(pickLanguage(null, ['sk-SK', 'cs-CZ', 'de'])).toBe('cs');
    expect(pickLanguage('fr', ['de-AT'])).toBe('de');
  });
  test('else English', () => expect(pickLanguage(null, ['fr-FR', 'pl'])).toBe('en'));
});

describe('textsIn', () => {
  test('Czech takes the plural form of each count', () => {
    const { t } = textsIn('cs');
    expect([1, 3, 5, 22].map((count) => t('frame.diff.folded', { count }))).toEqual([
      '1 nezměněný řádek',
      '3 nezměněné řádky',
      '5 nezměněných řádků',
      '22 nezměněných řádků',
    ]);
  });

  test('Russian takes the plural form of each count', () => {
    const { t } = textsIn('ru');
    expect([1, 3, 5, 21, 112].map((count) => t('frame.diff.folded', { count }))).toEqual([
      '1 неизменённая строка',
      '3 неизменённые строки',
      '5 неизменённых строк',
      '21 неизменённая строка',
      '112 неизменённых строк',
    ]);
  });

  test('an instant to the millisecond reads as an instant to the minute does, its seconds and milliseconds added', () => {
    expect(preciseInstant(textsIn('en'), '2026-11-23T09:50:00.0142Z')).toBe('Nov 23, 2026, 09:50:00.014 UTC');
    expect(preciseInstant(textsIn('cs'), '2026-11-23T09:50:00Z')).toBe('23. 11. 2026 9:50:00,000 UTC');
    expect(preciseInstant(textsIn('de'), '2026-11-20T09:50:08.535050Z')).toBe('20.11.2026, 09:50:08,535 UTC');
    expect(preciseInstant(textsIn('en'), 'not a time')).toBe('not a time');
  });

  test('an instant in two keeps its date and its time each on one line, and reads as the instant does', () => {
    const nb = '\u00a0';
    expect(instantInTwo(textsIn('en'), '2026-11-23T09:50:00Z')).toBe(`Nov${nb}23,${nb}2026, 09:50${nb}UTC`);
    expect(instantInTwo(textsIn('cs'), '2026-11-18T00:00:00Z')).toBe(`18.${nb}11.${nb}2026 0:00${nb}UTC`);
    for (const language of LANGUAGES) {
      const texts = textsIn(language);
      const spaced = (text: string) => text.replace(/\s/g, ' ');
      expect(spaced(instantInTwo(texts, '2026-11-20T09:50:00Z')), language).toBe(spaced(instant(texts, '2026-11-20T09:50:00Z')));
    }
    expect(instantInTwo(textsIn('en'), 'not a time')).toBe('not a time');
  });

  test('numbers and lists follow the language', () => {
    expect(textsIn('de').intl.formatNumber(12345.5)).toBe('12.345,5');
    expect(textsIn('cs').t('frame.access.role', { roles: ['developer', 'operator'] })).toBe('Vyžaduje roli developer nebo operator');
    expect(textsIn('en').t('frame.access.role', { roles: ['developer', 'operator'] })).toBe('Needs the role developer or operator');
  });
});
