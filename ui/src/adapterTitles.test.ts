import { describe, expect, it } from 'vitest';
import { adapterNames, adapterTitle, adapterTranslations, byTitle, titledSchemes } from './adapterTitles';
import { ENGLISH, type ComponentTexts, type TextBundle } from './componentTexts';
import { textsIn } from './language';

const en = textsIn('en');
const cs = textsIn('cs');

const names = adapterNames([
  { scheme: 'sftp', title: 'SFTP', titleKey: 'sftp.title' },
  { scheme: 'direct', title: 'Direct call', titleKey: 'direct.title' },
  { scheme: 'legacy', title: null, titleKey: null },
  // an older node serves no title
  { scheme: 'older' },
]);

const czech: ComponentTexts = {
  language: 'cs',
  bundles: new Map<string, TextBundle>([
    ['direct', { 'direct.title': 'Přímé volání' }],
    ['sftp', { 'sftp.title': '  ' }],
  ]),
};

describe('adapterTitle', () => {
  it('names an adapter by its English title until its translation is had', () => {
    expect(adapterTitle(en, names, ENGLISH, 'direct')).toBe('Direct call');
    expect(adapterTitle(cs, names, ENGLISH, 'direct')).toBe('Direct call');
  });

  it("names an adapter by its title's translation, and by its English where that is blank", () => {
    expect(adapterTitle(cs, names, czech, 'direct')).toBe('Přímé volání');
    expect(adapterTitle(cs, names, czech, 'sftp')).toBe('SFTP');
  });

  it('names an adapter without a title, and a scheme the node does not serve, by fixed words, never by the scheme', () => {
    expect(adapterTitle(en, names, ENGLISH, 'legacy')).toBe('An adapter without a name');
    expect(adapterTitle(en, names, ENGLISH, 'older')).toBe('An adapter without a name');
    expect(adapterTitle(en, names, ENGLISH, 'mail')).toBe('An adapter this node does not have');
    expect(adapterTitle(cs, names, czech, 'legacy')).toBe('Adaptér bez názvu');
    expect(adapterTitle(cs, names, czech, 'mail')).toBe('Adaptér, který tento uzel nemá');
  });

  it('names no adapter while the adapters of the node are not known', () => {
    expect(adapterTitle(en, undefined, ENGLISH, 'direct')).toBe('');
    expect(adapterTitle(cs, undefined, czech, 'mail')).toBe('');
  });
});

describe('byTitle', () => {
  it('sorts schemes by their titles in the language shown, those without a title last', () => {
    expect(['legacy', 'sftp', 'direct', 'older'].sort(byTitle(en, names, ENGLISH))).toEqual(['direct', 'sftp', 'legacy', 'older']);
    const titled = adapterNames([
      { scheme: 'a', title: 'Zeta', titleKey: 'a.title' },
      { scheme: 'b', title: 'Alpha', titleKey: 'b.title' },
    ]);
    const renamed: ComponentTexts = { language: 'cs', bundles: new Map([['b', { 'b.title': 'Zulu' }]]) };
    expect(['b', 'a'].sort(byTitle(cs, titled, renamed))).toEqual(['a', 'b']);
    expect(['a', 'b'].sort(byTitle(cs, titled, ENGLISH))).toEqual(['b', 'a']);
  });
});

describe('adapterTranslations', () => {
  it('asks for the texts of each adapter with a title in the language shown, none in English, and skips those it cannot have', async () => {
    expect(titledSchemes(names)).toEqual(['sftp', 'direct']);
    expect(titledSchemes(undefined)).toEqual([]);
    const asked: string[] = [];
    const load = async (scheme: string, language: string) => {
      asked.push(`${scheme}/${language}`);
      if (scheme === 'sftp') throw new Error('no answer');
      return { [`${scheme}.title`]: 'Přímé volání' };
    };
    expect(await adapterTranslations(titledSchemes(names), 'en', load)).toBe(ENGLISH);
    expect(asked).toEqual([]);
    const found = await adapterTranslations(titledSchemes(names), 'cs', load);
    expect(asked).toEqual(['sftp/cs', 'direct/cs']);
    expect(found.language).toBe('cs');
    expect([...found.bundles.keys()]).toEqual(['direct']);
  });
});
