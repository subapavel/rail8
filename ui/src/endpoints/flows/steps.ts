import { msg, say, type Label, type Message, type Texts } from '../../language';
import { exactlyOne, fieldProblem, problemText, type SettingsField, type SettingsRule } from '../settings';
import type { FlowProblem, Path, StepField, StepSettings, ValueField } from './types';

/**
 * A built-in step type as the UI describes it: the fields of its form, its rules, which paths inside it hold lists of steps (`stepLists`, where `*` stands for any
 * key or index), which key its node shows as its detail, and a check of what its fields alone cannot say, given what the
 * form calls each field by its name.
 */
export interface StepType {
  fields: StepField[];
  rules?: SettingsRule[];
  stepLists?: readonly (readonly string[])[];
  detail?: string;
  check?: (values: Record<string, unknown>, labelOf: (name: string) => string) => { key: string; message: Message }[];
}

/** The keys of a step that are the platform's, its id and those on its General and Processing tabs: never the step's own settings. */
export const STEP_KEYS = new Set(['type', 'id', 'name', 'retryable', 'recording']);

/** A key or prop name, as the flow schema writes it: never one that starts with `rail8.`. */
export const KEY_NAME = '(?!rail8\\.)[A-Za-z][A-Za-z0-9_.-]*';
/** A process's name, as the flow schema writes it. */
export const PROCESS_NAME = '[a-z][a-zA-Z0-9_-]*';
/** A key or prop name's pattern, and what it says in words. */
const keyName = { pattern: KEY_NAME, patternText: msg('flows.check.keyName') };

type Extra = Partial<Omit<ValueField, 'name' | 'type'>>;

const field = (name: string, label: Label, type: ValueField['type'], help: Label, extra: Extra = {}): ValueField => ({
  name,
  label,
  type,
  help,
  tab: 'general',
  required: false,
  directions: ['in', 'out'],
  ...extra,
});

/** The expression language of a step: one of those the node has, chosen; `xpath` when the step names none. */
const language = field('language', msg('flows.field.language'), 'choice', msg('flows.help.language'), { default: 'xpath', choices: [], reference: 'language' });

/** The most characters of a value a `setProp` sets, its constant or its default, as the node counts them: code points. */
export const MAX_PROP_VALUE = 256;
/** The most characters of the expression of a `setProp`. */
export const MAX_EXPRESSION = 1024;

/**
 * The built-in steps, described in the UI. The choices of `endpoint`, `process` and `language` are filled from the flow
 * and its context, and so are the props offered for `byProp` and the values offered for the keys of `endpoints`.
 */
export const BUILT_IN: Readonly<Record<string, StepType>> = {
  to: {
    fields: [
      field('endpoint', msg('flows.field.to.endpoint'), 'choice', msg('flows.help.to.endpoint'), { choices: [], reference: 'endpoint' }),
      field('byProp', msg('flows.field.to.byProp'), 'text', msg('flows.help.to.byProp'), keyName),
      {
        ...field('endpoints', msg('flows.field.to.endpoints'), 'text', msg('flows.help.to.endpoints')),
        type: 'map',
        key: {},
        value: field('endpoint', msg('flows.field.to.endpointsValue'), 'choice', msg('flows.help.to.endpointsValue'), { required: true, choices: [], reference: 'endpoint' }),
      },
    ],
    rules: [{ kind: 'exactlyOne', fields: ['endpoint', 'byProp'] }],
    check: (values, labelOf) =>
      values.byProp !== undefined && values.byProp !== null && (values.endpoints === undefined || values.endpoints === null)
        ? [{ key: 'endpoints', message: msg('flows.check.endpointsRequired', { field: labelOf('byProp') }) }]
        : [],
  },
  // a router's ways, each a list of steps, by name and condition: the steps of each are edited in the picture, and its ways
  // are judged by the rules of ways
  route: {
    fields: [
      language,
      {
        ...field('routes', msg('flows.field.ways'), 'text', msg('flows.help.ways'), { required: true }),
        type: 'list',
        item: [
          field('name', msg('flows.field.way.name'), 'text', msg('flows.help.way.name')),
          field('when', msg('flows.field.route.when'), 'text', msg('flows.help.way.when'), { required: true }),
        ],
      },
    ],
    stepLists: [['routes', '*', 'steps'], ['otherwise', 'steps']],
  },
  setProp: {
    fields: [
      field('prop', msg('flows.field.setProp.prop'), 'text', msg('flows.help.setProp.prop'), { required: true, ...keyName }),
      field('set', msg('flows.field.setProp.set'), 'text', msg('flows.help.setProp.set')),
      field('value', msg('flows.field.setProp.value'), 'text', msg('flows.help.setProp.value')),
      { ...language, help: msg('flows.help.setProp.language') },
      field('default', msg('flows.field.setProp.default'), 'text', msg('flows.help.setProp.default')),
    ],
    rules: [{ kind: 'exactlyOne', fields: ['set', 'value'] }],
    check: (values, labelOf) => {
      const found: { key: string; message: Message }[] = [];
      const constant = values.set !== undefined && values.set !== null;
      if (constant) {
        for (const key of ['language', 'default']) {
          if (values[key] !== undefined && values[key] !== null) found.push({ key, message: msg('flows.check.withValue', { field: labelOf('value'), other: labelOf('set') }) });
        }
      }
      for (const [key, max] of [['set', MAX_PROP_VALUE], ['value', MAX_EXPRESSION], ['default', MAX_PROP_VALUE]] as const) {
        const text = values[key];
        if (typeof text === 'string' && Array.from(text).length > max) found.push({ key, message: msg('flows.check.longest', { max }) });
      }
      return found;
    },
    detail: 'prop',
  },
  filter: {
    fields: [field('when', msg('flows.field.filter.when'), 'text', msg('flows.help.filter.when'), { required: true }), language],
    detail: 'when',
  },
  extractKey: {
    fields: [
      field('key', msg('flows.field.extractKey.key'), 'text', msg('flows.help.extractKey.key'), { required: true, ...keyName }),
      field('xpath', msg('flows.field.extractKey.xpath'), 'text', msg('flows.help.extractKey.xpath'), { required: true }),
      language,
    ],
    detail: 'key',
  },
  validate: {
    fields: [field('required', msg('flows.field.validate.required'), 'text', msg('flows.help.validate.required'), { required: true }), language],
    detail: 'required',
  },
  split: {
    fields: [field('xpath', msg('flows.field.split.xpath'), 'text', msg('flows.help.split.xpath'), { required: true }), language],
    detail: 'xpath',
  },
  process: {
    fields: [field('process', msg('flows.field.process.process'), 'choice', msg('flows.help.process.process'), { required: true, choices: [], reference: 'process' })],
    detail: 'process',
  },
};

/** An adapter's name, as the flow schema writes it. */
export const ADAPTER = '[a-z][a-z0-9+.-]{0,31}';
/** A connection key of two or three segments, as the flow schema writes it. */
export const CONNECTION_KEY = '(?!(rail8|subscribers|by-agreement)/)[a-z][a-z0-9-]{0,63}(/[a-z][a-z0-9-]{0,63}){1,2}';

/**
 * The `to` step of a flow of schemaVersion 2: its receiver's adapter and the connection it sends through, or none for the
 * platform's own `direct`, with the settings in the flow.
 */
export const NAMED_TO: StepType = {
  fields: [
    field('adapter', msg('flows.field.to.adapter'), 'text', msg('flows.help.to.adapter'), { required: true, pattern: ADAPTER, patternText: msg('flows.check.adapter') }),
    field('connection', msg('flows.field.to.connection'), 'text', msg('flows.help.to.connection'), { pattern: CONNECTION_KEY, patternText: msg('flows.check.connection') }),
    field('settings', msg('flows.field.to.settings'), 'raw', msg('flows.help.to.settings')),
    field('maxReplyBytes', msg('flows.field.to.maxReplyBytes'), 'integer', msg('flows.help.to.maxReplyBytes'), { min: 1 }),
  ],
};

const duration = { pattern: '\\d+(ms|s|m|h)', patternText: msg('flows.check.duration') };

/**
 * The flow's own settings, every top-level key of a flow file but `schemaVersion`, `kind`, `steps` and `processes`, a
 * key inside a key dotted (`delivery.mode`). The choices of `from.endpoint` are the in endpoints of the package, and
 * those of `partitionBy` the keys that the flow's extractKey steps set. The id is checked but never shown in the form.
 */
export const FLOW_FIELDS: StepField[] = [
  field('title', msg('flows.field.flow.title'), 'text', msg('flows.help.flow.title'), { required: true }),
  field('id', msg('flows.field.flow.id'), 'text', msg('flows.help.flow.id'), { required: true, pattern: '[a-z][a-z0-9-]*', patternText: msg('flows.check.flowId'), hidden: true }),
  field('version', msg('flows.field.flow.version'), 'text', msg('flows.help.flow.version'), { required: true, pattern: '\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.-]+)?', patternText: msg('flows.check.version') }),
  field('description', msg('flows.field.flow.description'), 'text', msg('flows.help.flow.description')),
  field('from.endpoint', msg('flows.field.flow.fromEndpoint'), 'choice', msg('flows.help.flow.from'), { required: true, choices: [], reference: 'endpoint' }),
  field('delivery.mode', msg('flows.field.flow.deliveryMode'), 'choice', msg('flows.help.flow.deliveryMode'), { required: true, choices: ['sync', 'at-least-once', 'at-most-once'] }),
  field('delivery.timeout', msg('flows.field.flow.deliveryTimeout'), 'text', msg('flows.help.flow.deliveryTimeout'), duration),
  field('delivery.saveTimeout', msg('flows.field.flow.saveTimeout'), 'text', msg('flows.help.flow.saveTimeout'), duration),
  field('delivery.queue', msg('flows.field.flow.queue'), 'choice', msg('flows.help.flow.queue'), { choices: ['postgres', 'kafka'] }),
  field('delivery.retries', msg('flows.field.flow.retries'), 'raw', msg('flows.help.flow.retries')),
  field('recording.level', msg('flows.field.flow.recordingLevel'), 'choice', msg('flows.help.flow.recordingLevel'), { choices: ['all', 'ends', 'errors', 'off'] }),
  field('recording.payload', msg('flows.field.flow.recordingPayload'), 'choice', msg('flows.help.flow.recordingPayload'), { choices: ['keep', 'metadata-only'] }),
  field('limits.maxBodyBytes', msg('flows.field.flow.maxBodyBytes'), 'integer', msg('flows.help.flow.maxBodyBytes'), { required: true, min: 1 }),
  field('limits.maxInFlight', msg('flows.field.flow.maxInFlight'), 'integer', msg('flows.help.flow.maxInFlight'), { min: 1 }),
  field('limits.maxInFlightBytes', msg('flows.field.flow.maxInFlightBytes'), 'integer', msg('flows.help.flow.maxInFlightBytes'), { min: 1 }),
  field('partitionBy', msg('flows.field.flow.partitionBy'), 'choice', msg('flows.help.flow.partitionBy'), { choices: [], reference: 'key', ...keyName }),
  field('forwardHeaders', msg('flows.field.flow.forwardHeaders'), 'raw', msg('flows.help.flow.forwardHeaders')),
  field('retry', msg('flows.field.flow.retry'), 'raw', msg('flows.help.flow.retry')),
];

/**
 * The flow's own settings in a flow of schemaVersion 2: its sender is an adapter, the connection it polls or none, the
 * settings in the flow, and the period of its rounds when its adapter receives in rounds, in place of an endpoint.
 */
export const NAMED_FLOW_FIELDS: StepField[] = FLOW_FIELDS.flatMap((f) =>
  f.name === 'from.endpoint'
    ? [
        field('from.adapter', msg('flows.field.flow.fromAdapter'), 'text', msg('flows.help.flow.fromAdapter'), { required: true, pattern: ADAPTER, patternText: msg('flows.check.adapter') }),
        field('from.connection', msg('flows.field.flow.fromConnection'), 'text', msg('flows.help.flow.fromConnection'), { pattern: CONNECTION_KEY, patternText: msg('flows.check.connection') }),
        field('from.settings', msg('flows.field.flow.fromSettings'), 'raw', msg('flows.help.flow.fromSettings')),
        field('from.schedule.every', msg('flows.field.flow.fromScheduleEvery'), 'text', msg('flows.help.flow.fromScheduleEvery'), duration),
      ]
    : [f],
);

/** What a problem's place calls a key that groups fields, of the flow or of a step, when no field holds the place. */
export const GROUPS: ReadonlyMap<string, Message> = new Map([
  ['from', msg('flows.field.group.from')],
  ['delivery', msg('flows.field.group.delivery')],
  ['limits', msg('flows.field.group.limits')],
  ['recording', msg('flows.field.group.recording')],
  ['steps', msg('flows.field.group.steps')],
]);

/** The top-level keys of a flow file that are not among its own settings. */
export const FLOW_PARTS = new Set(['schemaVersion', 'kind', 'steps', 'processes']);

/**
 * The fields of the platform's keys of a step, in `texts`' language: its name, on the General tab, then what the
 * Processing tab holds, each choice in words; a process call takes only the name.
 */
export function stepTabFields(texts: Texts, type: string | undefined): StepField[] {
  const { t } = texts;
  const name = field('name', msg('flows.field.step.name'), 'text', msg('flows.help.step.name'));
  if (type === 'process') return [name];
  const asTheFlow = t('flows.field.step.asTheFlow');
  const words = (key: string, choices: string[]) => Object.fromEntries(choices.map((c) => [c, t(`${key}.${c}`)]));
  const levels = ['all', 'ends', 'errors', 'off'];
  const payloads = ['keep', 'metadata-only'];
  return [
    name,
    field('retryable', msg('flows.field.step.retryable'), 'boolean', msg('flows.help.step.retryable'), {
      unset: t('flows.field.step.retryable.unset'),
      choiceLabels: words('flows.field.step.retryable', ['true', 'false']),
    }),
    field('recording.level', msg('flows.field.step.recordingLevel'), 'choice', msg('flows.help.step.recordingLevel'), {
      choices: levels,
      unset: asTheFlow,
      choiceLabels: words('flows.field.step.recordingLevel', levels),
    }),
    field('recording.payload', msg('flows.field.step.recordingPayload'), 'choice', msg('flows.help.step.recordingPayload'), {
      choices: payloads,
      unset: asTheFlow,
      choiceLabels: words('flows.field.step.recordingPayload', payloads),
    }),
  ];
}

/** A settings description of `fields` and `rules`, on one tab. */
export function settingsOf(fields: StepField[], rules: SettingsRule[] = []): StepSettings {
  return { format: 1, described: true, tabs: [{ id: 'general', label: 'Settings', common: false }], fields, rules }; // untranslated: the panel names its own tabs, so this label is never shown
}

/** A description of no settings: the step's keys go in one raw editor. */
export const UNDESCRIBED: StepSettings = { format: 1, described: false, tabs: [], fields: [], rules: [] };

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** The labels of the settings of the step types of the platform's own modules, by type and key. */
const MODULE_LABELS: ReadonlyMap<string, Readonly<Record<string, Message>>> = new Map<string, Record<string, Message>>([
  ['jq', { filter: msg('flows.field.jq.filter'), maxRecursionDepth: msg('flows.field.jq.maxRecursionDepth') }],
  ['mapping', { mapping: msg('flows.field.mapping.mapping') }],
  ['xsd', { schema: msg('flows.field.xsd.schema') }],
  ['xslt', { stylesheet: msg('flows.field.xslt.stylesheet') }],
]);

/**
 * The form of a step of the `type` of a module or plugin from its `configSchema`: each top-level property but the
 * platform's keys becomes a field (a string text with its pattern, or a choice when it has an `enum`; an integer a whole
 * number with its bounds; a boolean a switch; anything else a raw field), with its `description`, `default` and
 * `required`. A field of one of the platform's own modules is labelled in the UI's texts; any other by its property's
 * `title`, else by its key. Null when the schema has no top-level properties. `closed` is true when the schema refuses
 * other keys.
 */
export function describeSchema(schema: unknown, type?: string): { settings: StepSettings; closed: boolean } | null {
  if (!isRecord(schema) || !isRecord(schema.properties)) return null;
  const required = new Set(Array.isArray(schema.required) ? schema.required.filter((r): r is string => typeof r === 'string') : []);
  const fields: StepField[] = [];
  const labels = type === undefined ? undefined : MODULE_LABELS.get(type);
  for (const [name, property] of Object.entries(schema.properties)) {
    if (STEP_KEYS.has(name)) continue;
    const p = isRecord(property) ? property : {};
    const extra: Extra = { required: required.has(name) };
    if (typeof p.description === 'string') extra.help = p.description;
    if (p.default !== undefined) extra.default = p.default;
    let kind: ValueField['type'] = 'raw';
    if (p.type === 'string' && Array.isArray(p.enum) && p.enum.every((c) => typeof c === 'string')) {
      kind = 'choice';
      extra.choices = p.enum as string[];
    } else if (p.type === 'string') {
      kind = 'text';
      // a schema's pattern may match any part of the value; a field's pattern matches the whole of it
      if (typeof p.pattern === 'string') extra.pattern = `[\\s\\S]*(?:${p.pattern})[\\s\\S]*`;
    } else if (p.type === 'integer') {
      kind = 'integer';
      if (typeof p.minimum === 'number') extra.min = p.minimum;
      if (typeof p.maximum === 'number') extra.max = p.maximum;
    } else if (p.type === 'boolean') kind = 'boolean';
    const { help, ...rest } = extra;
    const own = labels !== undefined && Object.hasOwn(labels, name) ? labels[name] : undefined;
    const label = own ?? (typeof p.title === 'string' ? p.title : name);
    fields.push(field(name, label, kind, help ?? '', rest));
  }
  return { settings: settingsOf(fields), closed: schema.additionalProperties === false };
}

const present = (value: unknown) => value !== null && value !== undefined;

/** What is wrong with `value` for `field`, by path below the field's own, in `texts`' language, or nothing. */
function judge(texts: Texts, field: StepField, value: unknown, at: Path): FlowProblem[] {
  const { t } = texts;
  if (field.type === 'list') {
    if (!Array.isArray(value)) return [{ path: at, message: t('flows.check.list') }];
    return value.flatMap((item, i) =>
      isRecord(item) ? checkFields(texts, field.item, item, [...at, i]) : [{ path: [...at, i], message: t('flows.check.mapping') }],
    );
  }
  if (field.type === 'map') {
    if (!isRecord(value)) return [{ path: at, message: t('flows.check.mapping') }];
    return Object.entries(value).flatMap(([key, v]) => {
      const found: FlowProblem[] = [];
      if (field.key.pattern !== undefined && !new RegExp(`^(?:${field.key.pattern})$`).test(key)) {
        found.push({ path: [...at, key], message: t('flows.check.keyPattern', { pattern: field.key.pattern }) });
      }
      return [...found, ...judge(texts, field.value, v, [...at, key])];
    });
  }
  if ('emptyAllowed' in field && field.emptyAllowed === true && value === '') return [];
  if ('patternText' in field && field.patternText !== undefined && field.pattern !== undefined && typeof value === 'string' && value !== '' && !new RegExp(`^(?:${field.pattern})$`).test(value)) {
    return [{ path: at, message: say(texts, field.patternText) }];
  }
  // what a reference names is judged against the flow and its context, which knows when the working folder was read in part;
  // a language as a text here, and against the node's languages once they are known
  if ('reference' in field && field.reference !== undefined && field.reference !== 'language') return typeof value === 'string' ? [] : [{ path: at, message: t('endpoints.check.text') }];
  const problem = fieldProblem(texts, ('reference' in field && field.reference === 'language' ? { ...field, type: 'text' } : field) as SettingsField, value);
  return problem === null ? [] : [{ path: at, message: problem }];
}

/**
 * What is wrong with `values` for `fields`, each at its path below `at`, a dotted name a key inside a key, in `texts`'
 * language: a value that does not fit, or a required one left out.
 */
export function checkFields(texts: Texts, fields: readonly StepField[], values: Record<string, unknown>, at: Path): FlowProblem[] {
  const problems: FlowProblem[] = [];
  for (const f of fields) {
    const keys = f.name.split('.');
    const value = keys.reduce<unknown>((v, k) => (isRecord(v) ? v[k] : undefined), values);
    if (present(value)) problems.push(...judge(texts, f, value, [...at, ...keys]));
    else if (f.required) problems.push({ path: [...at, ...keys], message: texts.t('endpoints.check.required') });
  }
  return problems;
}

/**
 * What is wrong with the step `values` at `at` for its description, in `texts`' language: its fields, then the rules,
 * then its type's own check, then, when `closed`, each key that no field describes. The platform's keys of a step are
 * judged by {@link checkStepTab}.
 */
export function checkStep(texts: Texts, settings: StepSettings, values: Record<string, unknown>, at: Path, closed: boolean, own?: StepType['check']): FlowProblem[] {
  if (!settings.described) return [];
  const { t } = texts;
  const labelOf = (name: string) => {
    const label = settings.fields.find((f) => f.name === name)?.label;
    return label === undefined ? name : say(texts, label);
  };
  const problems = checkFields(texts, settings.fields, values, at);
  for (const rule of settings.rules) {
    if (rule.kind === 'exactlyOne' && rule.fields.filter((name) => present(values[name])).length !== 1) {
      problems.push({ path: at, message: problemText(texts, exactlyOne(rule.fields), settings.fields) });
    }
  }
  for (const { key, message } of own?.(values, labelOf) ?? []) problems.push({ path: [...at, key], message: say(texts, message) });
  if (closed) {
    const described = new Set(settings.fields.map((f) => f.name));
    for (const key of Object.keys(values)) {
      if (!described.has(key) && !STEP_KEYS.has(key)) problems.push({ path: [...at, key], message: t('endpoints.check.unknown') });
    }
  }
  return problems;
}

/**
 * What is wrong with the platform's keys of the step `values` at `at`, in `texts`' language; a process call's are judged
 * by the rules of calls.
 */
export function checkStepTab(texts: Texts, values: Record<string, unknown>, at: Path): FlowProblem[] {
  if (values.type === 'process') {
    return present(values.name) ? judge(texts, stepTabFields(texts, 'process')[0]!, values.name, [...at, 'name']) : [];
  }
  const [name, retryable, level, payload] = stepTabFields(texts, undefined);
  const problems = checkFields(texts, [name!, retryable!], values, at);
  const recording = values.recording;
  if (present(recording)) {
    if (!isRecord(recording)) problems.push({ path: [...at, 'recording'], message: texts.t('flows.check.recording') });
    else {
      for (const [key, f] of [['level', level!], ['payload', payload!]] as const) {
        if (present(recording[key])) problems.push(...judge(texts, f, recording[key], [...at, 'recording', key]));
      }
      for (const key of Object.keys(recording)) {
        if (key !== 'level' && key !== 'payload') problems.push({ path: [...at, 'recording', key], message: texts.t('endpoints.check.unknown') });
      }
    }
  }
  return problems;
}
