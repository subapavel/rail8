import { messagesOf, msg, say, type Label, type Texts } from '../language';
import { nameKey, phraseText, type Named, type PhraseRef } from '../phrase';

/** A tab of an endpoint's settings form: the platform's common ones and the adapter's own, in the order shown. */
export interface SettingsTab {
  id: string;
  label: string;
  /** The key of the tab's label among the texts of its component, or of the platform for a common tab. */
  labelKey?: string;
  common: boolean;
}

/**
 * One option an endpoint may set, as the admin API describes it. A `type` the form does not know gets a raw editor. Its
 * `help` is the node's text, or a message of the UI's own for a field the UI describes, such as a built-in step's.
 */
export interface SettingsField {
  name: string;
  type: 'text' | 'secret' | 'integer' | 'boolean' | 'choice' | (string & {});
  /** What the form calls the field; its name when it has none. */
  label?: Label;
  /** The key of the label among its component's texts, for a field a component describes. */
  labelKey?: string;
  help: Label;
  /** The key of the help text among its component's texts, for a field a component describes. */
  helpKey?: string;
  tab: string;
  required: boolean;
  directions: ('in' | 'out')[];
  pattern?: string;
  default?: unknown;
  min?: number;
  max?: number;
  choices?: string[];
  /** What the form calls each of the choices, by value; a choice without one is called by its value. */
  choiceLabels?: Record<string, string>;
  /** The key of each choice's label among its component's texts, by value. */
  choiceKeys?: Record<string, string>;
  visibleWhen?: { field: string; values: unknown[] };
  /** What leaving the option out means, in words, said in place of "Not set" where the form offers to leave it out. */
  unset?: string;
  /** The form of the adapter the field belongs to, on an endpoint's form. */
  group?: Group;
}

/** The two forms of an adapter: what reaches the partner, and what one use of it in a flow sets. */
export type Group = 'connection' | 'flow';

/** A rule over several options; `exactlyOne` is the only kind so far, and the form passes over any other. */
export interface SettingsRule {
  kind: string;
  fields: string[];
}

/** One form's settings description: a step's, or an endpoint's as {@link endpointSettings} reads it. */
export interface SettingsDescription {
  format: number;
  /** False for a component that describes nothing: the form offers a raw editor of all its options. */
  described: boolean;
  tabs: SettingsTab[];
  fields: SettingsField[];
  rules: SettingsRule[];
}

/** A field as the node describes it: with its label, its texts' keys, and its choices each with its label. */
export interface DescribedField extends Omit<SettingsField, 'label' | 'help' | 'choices' | 'choiceLabels' | 'choiceKeys' | 'group'> {
  label: string;
  help: string;
  choices?: { value: string; label: string; labelKey?: string }[];
  /** How a value written as an expression is escaped, on a field of the flow's form that takes one. */
  expression?: string;
}

/** One of an adapter's forms as the node describes it, such as `Settings.toJson` gives it. */
export interface DescribedForm {
  /** False for a form that describes nothing: it takes what the other form does not describe. */
  described: boolean;
  tabs: SettingsTab[];
  fields: DescribedField[];
  rules: SettingsRule[];
}

/**
 * A component's settings, as `GET /admin/components` serves them (format 2): which directions it serves and whether
 * each reaches a connection, whether each of its two forms is described, the tabs, the fields of the connection's form
 * and of the flow's, and the rules over both.
 */
export interface ComponentForms {
  format: number;
  reach: Partial<Record<'in' | 'out', 'connection' | 'none'>>;
  described: { connection: boolean; flow: boolean };
  tabs: SettingsTab[];
  connection: DescribedField[];
  flow: DescribedField[];
  rules: SettingsRule[];
}

/**
 * The settings of an endpoint of one direction, as the form shows them and the check judges them: the fields of both
 * forms, each with its group, in that order. `described` is false when the form has nothing to draw, so it offers a raw
 * editor of all the options.
 */
export interface EndpointSettings extends SettingsDescription {
  /** False when the component does not serve the endpoint's direction. */
  served: boolean;
  /** The group a key that no field describes belongs to: the one whose form describes nothing, or null when such a key is refused. */
  stray: Group | null;
}

/** An endpoint's options, the endpoint file's `config`. A key whose value is null or undefined is absent. */
export type Options = Record<string, unknown>;

/**
 * What a problem says, as the platform's check says it: its text code, one per wording (`required`, `requiredWhen`,
 * `choice` and the like), the values of its placeholders, and the settings and choices it names, by their keys.
 */
export interface Said {
  text: string;
  /** Each placeholder's value: a number, a text, or the keys of the settings or choices it names. */
  values: Record<string, unknown>;
  /** The placeholders that name a setting (`setting`, `settings`) or a choice (`choice`, `choices`, with the setting it belongs to). */
  refs: Record<string, PhraseRef>;
}

/**
 * One broken rule: the option's JSON pointer within the options (`/port`), or `''` for a rule over several; never the
 * value. Its message is the words of the language asked for with each setting and choice by its key, as the node's
 * check words it in English; a screen shows {@link problemText} instead.
 */
export interface Problem extends Said {
  path: string;
  /** What kind of problem it is, as the node names it: `required`, `unknown`, `pattern`, `direction` and the like. */
  code: string;
  message: string;
}

/** The types the form draws a control for; a field of any other type gets a raw editor and its value is not judged. */
export const KNOWN_TYPES = new Set(['text', 'secret', 'integer', 'boolean', 'choice']);

/** What the node sets on every in endpoint: neither is the description's business there. */
const NODE_KEYS = new Set(['flow', 'maxBodyBytes']);
/** The reply's limit of an out endpoint that reaches a connection: the platform's, never a field of either form. */
const REPLY = 'maxBodyBytes';
const REFERENCE = /^secret:\/\/[a-z0-9][a-z0-9._-]*$/;

const present = (value: unknown) => value !== null && value !== undefined;
const serves = (field: SettingsField, direction: 'in' | 'out') => field.directions.includes(direction);
const pointer = (key: string) => `/${key.replaceAll('~', '~0').replaceAll('/', '~1')}`;

/**
 * The names of the fields shown for `options`: a field without `visibleWhen` always, one with it while the field it
 * names is shown and has, set or by default, one of its values. Visibility is transitive.
 */
export function shownFields(description: SettingsDescription, options: Options): Set<string> {
  const shown = new Set<string>();
  const values = new Map<string, unknown>();
  for (const field of description.fields) {
    const value = options[field.name];
    if (present(value)) values.set(field.name, value);
    else if (present(field.default)) values.set(field.name, field.default);
    const when = field.visibleWhen;
    const control = when === undefined ? undefined : values.get(when.field);
    if (when === undefined || (shown.has(when.field) && present(control) && when.values.includes(control))) shown.add(field.name);
  }
  return shown;
}

/** A whole number as the check takes one: an integer a 64-bit signed number holds. */
function wholeNumber(value: unknown): number | null {
  if (typeof value !== 'number' || !Number.isInteger(value)) return null;
  return value >= -(2 ** 63) && value < 2 ** 63 ? value : null;
}

const said = (text: string, values: Record<string, unknown> = {}, refs: Record<string, PhraseRef> = {}): Said => ({ text, values, refs });

/** That exactly one of `fields` must be set, as the check says it: the fields as a list of settings. */
export const exactlyOne = (fields: readonly string[]): Said => said('exactlyOne', { fields: [...fields] }, { fields: { kind: 'settings', keys: [...fields] } });

/** `problem` found at `path`, with its message in `texts`' language: its values as they are, a list of keys joined by commas. */
function found({ t }: Texts, path: string, code: string, problem: Said): Problem {
  const values = Object.fromEntries(Object.entries(problem.values).map(([name, value]) => [name, Array.isArray(value) ? value.join(', ') : String(value)]));
  return { path, code, message: t(`endpoints.check.${problem.text}`, values), ...problem };
}

/** The English words of the check, the templates of its phrases. */
const ENGLISH = messagesOf('en');

/**
 * What `problem` says in `texts`' language, as the shared rendering of phrases shows a phrase of the check: each setting
 * and choice it names as the form calls it among `fields`, by its label, or by its name or value when it has none; one
 * that is not among them reads as "a setting" or "a choice".
 */
export function problemText(texts: Texts, problem: Said, fields: readonly Pick<SettingsField, 'name' | 'label' | 'choices' | 'choiceLabels'>[]): string {
  const names: Record<string, Named> = {};
  for (const field of fields) {
    names[nameKey({ kind: 'setting' }, field.name)] = { label: field.label === undefined ? field.name : say(texts, field.label) };
    for (const value of field.choices ?? []) names[nameKey({ kind: 'choice', field: field.name }, value)] = { choiceLabel: field.choiceLabels?.[value] ?? value };
  }
  const template = ENGLISH[`endpoints.check.${problem.text}`] ?? problem.text;
  return phraseText({ namespace: 'check', code: problem.text, template, values: problem.values, refs: problem.refs }, { names, language: texts.language });
}

/** Why a value is no whole number `field` takes: the bounds it lies within, when it has any. */
function notWhole(field: SettingsField): Said {
  if (field.min !== undefined && field.max !== undefined) return said('wholeFromTo', { min: field.min, max: field.max });
  if (field.min !== undefined) return said('wholeAtLeast', { min: field.min });
  if (field.max !== undefined) return said('wholeAtMost', { max: field.max });
  return said('whole');
}

/** Whether `text` matches `pattern` whole; true when the pattern is no JavaScript regular expression, as the node judges it. */
function matches(pattern: string, text: string): boolean {
  try {
    return new RegExp(`^(?:${pattern})$`).test(text);
  } catch {
    return true;
  }
}

/** What is wrong with `value` for `field`: its code and what it says, or null when it fits. */
function wrong(field: SettingsField, value: unknown): ({ code: string } & Said) | null {
  switch (field.type) {
    case 'text':
    case 'secret':
      if (typeof value !== 'string') return { code: 'type', ...said('text') };
      if (value === '') return { code: 'type', ...said('empty') };
      if (field.pattern === undefined || REFERENCE.test(value)) return null;
      return matches(field.pattern, value) ? null : { code: 'pattern', ...said('pattern', { pattern: field.pattern }) };
    case 'integer': {
      const n = wholeNumber(value);
      if (n !== null && (field.min === undefined || n >= field.min) && (field.max === undefined || n <= field.max)) return null;
      return { code: n === null ? 'type' : field.min !== undefined && n < field.min ? 'min' : 'max', ...notWhole(field) };
    }
    case 'boolean':
      return typeof value === 'boolean' ? null : { code: 'type', ...said('boolean') };
    case 'choice': {
      if (typeof value === 'string' && (field.choices ?? []).includes(value)) return null;
      const choices = [...(field.choices ?? [])];
      return { code: 'choice', ...said('choice', { choices }, { choices: { kind: 'choices', keys: choices, field: field.name } }) };
    }
    default:
      return null;
  }
}

/**
 * What is wrong with `value` for `field`, in `texts`' language with its choices by their labels, or null when it fits.
 * A well-formed `secret://` reference fits any text or secret.
 */
export function fieldProblem(texts: Texts, field: SettingsField, value: unknown): string | null {
  const problem = wrong(field, value);
  return problem === null ? null : problemText(texts, problem, [field]);
}

/** `form` as the form takes it: each choice by its value, with its label and its label's key beside it, and each field in `group`. */
export function readForm(form: DescribedForm, group?: Group): SettingsDescription {
  return { format: 2, described: form.described, tabs: form.tabs, fields: form.fields.map((f) => readField(f, group)), rules: form.rules };
}

function readField(described: DescribedField, group?: Group): SettingsField {
  const { choices, ...field } = described;
  const read: SettingsField = { ...field, ...(group === undefined ? {} : { group }) };
  // the expression is the description's, no business of the form yet
  delete (read as Partial<DescribedField>).expression;
  if (choices !== undefined) {
    read.choices = choices.map((c) => c.value);
    read.choiceLabels = Object.fromEntries(choices.map((c) => [c.value, c.label]));
    const keyed = choices.filter((c) => c.labelKey !== undefined);
    if (keyed.length > 0) read.choiceKeys = Object.fromEntries(keyed.map((c) => [c.value, c.labelKey!]));
  }
  return read;
}

/**
 * The settings of an endpoint of `direction` over the component's `forms`, split as the node splits an endpoint file:
 * the connection's fields, which take no pattern here because a file may still hold what a connection of an
 * environment may not, such as a user name in a URL; on an out endpoint that reaches a described connection the reply's
 * limit `maxBodyBytes`, optional (the flow's limit holds without it), of at least 1; then the flow's fields.
 */
export function endpointSettings(forms: ComponentForms, direction: 'in' | 'out'): EndpointSettings {
  const connects = forms.reach[direction] === 'connection';
  const connection = forms.connection.map((f): SettingsField => {
    const field = readField(f, 'connection');
    delete field.pattern;
    return field;
  });
  const reply: SettingsField[] =
    direction === 'out' && connects && forms.described.connection
      ? [{ name: REPLY, type: 'integer', label: msg('endpoints.field.replyLimit'), help: msg('endpoints.field.replyLimit.help'), tab: 'general', required: false, directions: ['out'], min: 1, group: 'connection' }]
      : [];
  return {
    format: forms.format,
    served: forms.reach[direction] !== undefined,
    described: (connects && forms.described.connection) || forms.described.flow,
    stray: connects && !forms.described.connection ? 'connection' : !forms.described.flow ? 'flow' : null,
    tabs: forms.tabs.map(({ id, label, labelKey, common }) => ({ id, label, ...(labelKey === undefined ? {} : { labelKey }), common })),
    fields: [...connection, ...reply, ...forms.flow.map((f) => readField(f, 'flow'))],
    rules: forms.rules,
  };
}

/**
 * What is wrong with `options` for one form, judged as the node's check of a form judges them, in `texts`' language: the
 * fields in their order (one of the other direction set, a value that does not fit, a required one left out while
 * shown), then keys no field has in name order unless `strays` is false, then the rules. A form that describes nothing
 * has no problem here.
 */
export function checkForm(texts: Texts, description: SettingsDescription, options: Options, direction: 'in' | 'out', strays = true): Problem[] {
  if (!description.described) return [];
  const problems: Problem[] = [];
  const shown = shownFields(description, options);
  const byName = new Map(description.fields.map((f) => [f.name, f]));
  const value = (name: string) => (present(options[name]) ? options[name] : byName.get(name)?.default);
  for (const field of description.fields) {
    if (direction === 'in' && NODE_KEYS.has(field.name)) continue;
    const set = options[field.name];
    const path = pointer(field.name);
    if (!serves(field, direction)) {
      if (present(set)) problems.push(found(texts, path, 'direction', said(direction === 'in' ? 'outOnly' : 'inOnly')));
    } else if (present(set)) {
      const problem = wrong(field, set);
      if (problem !== null) problems.push(found(texts, path, problem.code, problem));
    } else if (field.required && shown.has(field.name)) {
      const by = field.visibleWhen?.field;
      const when = by === undefined ? '' : String(value(by));
      problems.push(
        found(texts, path, 'required', by === undefined ? said('required') : said('requiredWhen', { field: by, value: when }, { field: { kind: 'setting', key: by }, value: { kind: 'choice', key: when, field: by } })),
      );
    }
  }
  if (strays) problems.push(...unknownKeys(texts, Object.keys(options).filter((key) => present(options[key]) && !byName.has(key) && !(direction === 'in' && NODE_KEYS.has(key)))));
  for (const rule of description.rules) {
    if (rule.kind !== 'exactlyOne') continue;
    const first = byName.get(rule.fields[0] ?? '');
    if (first === undefined || !serves(first, direction)) continue;
    if (rule.fields.filter((name) => present(options[name])).length !== 1) {
      problems.push(found(texts, '', 'exactlyOne', exactlyOne(rule.fields)));
    }
  }
  return problems;
}

function unknownKeys(texts: Texts, keys: string[]): Problem[] {
  return [...keys].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0)).map((key) => found(texts, pointer(key), 'unknown', said('unknown')));
}

/** The group of the form a key of an endpoint's options belongs to, as the node splits them; null for one the node sets, or one no form takes. */
export function groupOf(settings: EndpointSettings, key: string, direction: 'in' | 'out'): Group | null {
  if (direction === 'in' && NODE_KEYS.has(key)) return null;
  const field = settings.fields.find((f) => f.name === key);
  return field?.group ?? settings.stray;
}

/**
 * What is wrong with an endpoint's `options`, judged as the node judges them when it deploys, in `texts`' language: the
 * connection's form, then the flow's, each with its rules, then the reply's limit, then the keys no form takes in name
 * order. An endpoint whose component serves its direction no other way has that one problem; one whose settings have
 * nothing to draw has none.
 */
export function checkOptions(texts: Texts, settings: EndpointSettings, options: Options, direction: 'in' | 'out'): Problem[] {
  if (!settings.served) return [found(texts, '', 'direction', said('direction', { direction }))];
  if (!settings.described) return [];
  const share: Record<Group | 'reply', Options> = { connection: {}, flow: {}, reply: {} };
  const unknown: string[] = [];
  for (const [key, value] of Object.entries(options)) {
    if (!present(value)) continue;
    if (direction === 'out' && key === REPLY && settings.fields.some((f) => f.name === REPLY)) share.reply[key] = value;
    else {
      const group = groupOf(settings, key, direction);
      if (group !== null) share[group][key] = value;
      else if (!(direction === 'in' && NODE_KEYS.has(key))) unknown.push(key);
    }
  }
  // a rule is judged with the form its first field is in: the other form has no such field and passes over it
  const form = (group: Group): SettingsDescription => ({ ...settings, described: true, fields: settings.fields.filter((f) => f.group === group && f.name !== REPLY) });
  const reply = settings.fields.filter((f) => f.name === REPLY);
  return [
    ...checkForm(texts, form('connection'), share.connection, direction, false),
    ...checkForm(texts, form('flow'), share.flow, direction, false),
    ...(reply.length === 0 ? [] : checkForm(texts, { ...settings, described: true, fields: reply, rules: [] }, share.reply, direction, false)),
    ...unknownKeys(texts, unknown),
  ];
}
