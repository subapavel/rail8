import { describe, expect, test } from 'vitest';
import { phraseOf, phraseParts, phraseText, schemesOf, type Names, type Phrase } from './phrase';

const connection = (key: string) => ({ kind: 'connection', key });

/** The HTTP adapter's answer of 503 through the connection acme/erp/rest, as the timeline carries it. */
const status: Phrase = {
  namespace: 'component',
  scheme: 'http',
  code: 'status-from',
  template: 'HTTP {status} from {connection}',
  values: { status: 503, connection: 'acme/erp/rest' },
  refs: { connection: connection('acme/erp/rest') },
};

const names: Names = { 'connection:acme/erp/rest': { name: 'ERP orders' } };

const unset: Phrase = {
  namespace: 'platform',
  code: 'cannot-serve-unset',
  template: "connection '{connection}' cannot serve the send: not set",
  values: { connection: 'acme/erp/rest' },
  refs: { connection: connection('acme/erp/rest') },
};

describe('phraseText', () => {
  test("a platform phrase shows the UI's words for its code in the language shown, each reference by its name", () => {
    expect(phraseText(unset, { names, language: 'en' })).toBe('ERP orders cannot serve the send: it is not set in this environment.');
    expect(phraseText(unset, { names, language: 'cs' })).toBe('ERP orders nemůže obsloužit odeslání: v tomto prostředí není nastavené.');
  });

  test('an object whose name is not known reads as its noun, one not set in the environment says so, a removed one keeps its last name', () => {
    expect(phraseText(unset, { names: {}, language: 'en' })).toBe('a connection cannot serve the send: it is not set in this environment.');
    expect(phraseText(unset, { names: { 'connection:acme/erp/rest': { name: null, state: 'missing' } }, language: 'en' })).toBe(
      'a connection that is not set in this environment cannot serve the send: it is not set in this environment.',
    );
    expect(phraseText(unset, { names: { 'connection:acme/erp/rest': { name: 'ERP orders', state: 'removed' } }, language: 'en' })).toBe(
      'ERP orders (removed) cannot serve the send: it is not set in this environment.',
    );
  });

  test('a party, the kind the node names party, reads by its name, as its noun, or as not set; a system also by its party', () => {
    const quoted: Phrase = { namespace: 'component', code: 'x', template: '{party} through {system}', values: { party: 'acme', system: 'acme/erp' },
      refs: { party: { kind: 'party', key: 'acme' }, system: { kind: 'system', key: 'acme/erp' } } };
    const named: Names = { 'party:acme': { name: 'ACME' }, 'system:acme/erp': { name: 'ERP', party: 'ACME' } };
    expect(phraseText(quoted, { names: named, language: 'en' })).toBe('ACME through ACME / ERP');
    expect(phraseText(quoted, { names: {}, language: 'en' })).toBe('a party through a system');
    expect(phraseText(quoted, { names: { 'party:acme': { name: null, state: 'missing' } }, language: 'en' })).toBe(
      'a party that is not set in this environment through a system',
    );
  });

  test('a key the node cut reads as its noun even when the names hold it', () => {
    const cut = { ...unset, refs: { connection: connection('acme/erp/re…') } };
    expect(phraseText(cut, { names: { 'connection:acme/erp/re…': { name: 'ERP orders' } }, language: 'en' })).toBe('a connection cannot serve the send: it is not set in this environment.');
  });

  test("an adapter's phrase shows its adapter's words in the language shown, else its English template, and never a key", () => {
    const http = new Map([['http', { 'http.phrase.status-from': 'HTTP {status} od {connection}' }]]);
    expect(phraseText(status, { names, bundles: http, language: 'cs' })).toBe('HTTP 503 od ERP orders');
    expect(phraseText(status, { names, language: 'cs' })).toBe('HTTP 503 from ERP orders');
    expect(phraseText(status, { language: 'en' })).not.toContain('acme');
  });

  test("an adapter's or a custom step's code never takes the platform's words: busy stays its own", () => {
    const busy: Phrase = { namespace: 'component', code: 'busy', template: 'the partner is busy', values: {}, refs: {} };
    expect(phraseText(busy, { language: 'en' })).toBe('the partner is busy');
  });

  test("a check's phrase takes the endpoint form's words, and its settings and choices their labels in the adapter's texts", () => {
    const requiredWhen: Phrase = {
      namespace: 'check',
      code: 'requiredWhen',
      template: 'is required when {field} is {value}',
      values: { field: 'afterSuccess', value: 'move' },
      refs: { field: { kind: 'setting', key: 'afterSuccess', scheme: 'sftp', form: 'flow' }, value: { kind: 'choice', key: 'move', field: 'afterSuccess', scheme: 'sftp', form: 'flow' } },
    };
    const labels: Names = {
      'setting:sftp:flow:afterSuccess': { label: 'After success', labelKey: 'sftp.field.afterSuccess.label' },
      'choice:sftp:flow:afterSuccess:move': { label: 'After success', labelKey: 'sftp.field.afterSuccess.label', choiceLabel: 'Move', choiceLabelKey: 'sftp.field.afterSuccess.choice.move' },
    };
    expect(phraseText(requiredWhen, { names: labels, language: 'en' })).toBe('is required when After success is Move');
    const sftp = new Map([['sftp', { 'sftp.field.afterSuccess.label': 'Po úspěchu', 'sftp.field.afterSuccess.choice.move': 'Přesunout' }]]);
    expect(phraseText(requiredWhen, { names: labels, bundles: sftp, language: 'cs' })).toBe('je povinné, když Po úspěchu má hodnotu Přesunout');
    expect(phraseText(requiredWhen, { language: 'en' })).toBe('is required when a setting is a choice');
  });

  test('a choice of true or false without a label reads on or off', () => {
    const archive: Phrase = { namespace: 'component', code: 'x', template: 'when {value}', values: {}, refs: { value: { kind: 'choice', key: 'true', field: 'archive' } } };
    expect(phraseText(archive, { language: 'en' })).toBe('when on');
  });

  test('a list of settings reads as a list of the language', () => {
    const exactlyOne: Phrase = { namespace: 'component', code: 'x', template: 'set one of {fields}', values: {}, refs: { fields: { kind: 'settings', keys: ['password', 'privateKey'], scheme: 'sftp', form: 'connection' } } };
    const labels: Names = { 'setting:sftp:connection:password': { label: 'Password' }, 'setting:sftp:connection:privateKey': { label: 'Private key' } };
    expect(phraseText(exactlyOne, { names: labels, language: 'en' })).toBe('set one of Password or Private key');
  });

  test('the settings a phrase names one by one are also one list', () => {
    const incomplete: Phrase = {
      namespace: 'platform',
      code: 'cannot-serve-incomplete',
      template: "connection '{connection}' cannot serve the send: incomplete for the {direction} direction: {field1} ({code1}), {field2} ({code2})",
      values: { connection: 'acme/erp/rest', direction: 'out', field1: 'url', code1: 'required', field2: 'timeoutMs', code2: 'min' },
      refs: { connection: connection('acme/erp/rest'), field1: { kind: 'setting', key: 'url', scheme: 'http', form: 'connection' }, field2: { kind: 'setting', key: 'timeoutMs', scheme: 'http', form: 'connection' } },
    };
    const labels: Names = { ...names, 'setting:http:connection:url': { label: 'URL' }, 'setting:http:connection:timeoutMs': { label: 'Timeout' } };
    expect(phraseText(incomplete, { names: labels, language: 'en' })).toBe('ERP orders cannot serve the send: these settings for sending are not complete: URL and Timeout.');
  });

  test('an instant and a duration the node wrote read in the language shown', () => {
    const stopped: Phrase = { ...unset, code: 'cannot-serve-stopped', values: { ...unset.values, by: 'Anna', at: '2026-11-20T09:00:00Z' } };
    expect(phraseText(stopped, { names, language: 'en' })).toBe('ERP orders cannot serve the send: Anna stopped it at Nov 20, 2026, 09:00 UTC.');
    const timedOut: Phrase = { namespace: 'platform', code: 'step-timed-out', template: 'its time limit of {after} passed', values: { after: 'PT1M30S' }, refs: {} };
    expect(phraseText(timedOut, { language: 'en' })).toBe("The step's time limit of 1 minute, 30 seconds passed.");
  });
});

describe('phraseParts', () => {
  test("a quote stands apart as it came, and a cause follows its phrase", () => {
    const timedOut: Phrase = {
      namespace: 'platform',
      code: 'step-timed-out',
      template: 'its time limit of {after} passed',
      values: { after: 'PT5S' },
      refs: {},
      cause: { namespace: 'platform', code: 'failure-text', template: '{text}', values: { text: { quote: 'java.io.IOException: {status} is no code' } }, refs: {} },
    };
    expect(phraseParts(timedOut, { language: 'en' })).toEqual(["The step's time limit of 5 seconds passed. The step's own failure: ", { quote: 'java.io.IOException: {status} is no code' }]);
    expect(phraseText(timedOut, { language: 'cs' })).toContain('„java.io.IOException: {status} is no code“');
  });
});

describe('phraseOf', () => {
  test('reads a phrase with its cause, and nothing else as one', () => {
    expect(phraseOf({ ...status, cause: unset })).toEqual({ ...status, cause: { ...unset, cause: null } });
    expect(phraseOf({ code: 'x', template: 'y' })).toBeNull();
    expect(phraseOf(null)).toBeNull();
  });
});

describe('schemesOf', () => {
  test("names the adapters whose texts a phrase needs: its own, its cause's, and its settings'", () => {
    const named: Phrase = { ...unset, refs: { setting: { kind: 'setting', key: 'url', scheme: 'rail8', form: 'flow' } }, cause: status };
    expect([...schemesOf(named)].sort()).toEqual(['http', 'rail8']);
    expect(schemesOf(null).size).toBe(0);
  });
});
