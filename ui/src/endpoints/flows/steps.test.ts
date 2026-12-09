import { readdirSync, readFileSync } from 'node:fs';
import { join, sep } from 'node:path';
import { describe, expect, it } from 'vitest';
import { STEP_ID } from './stepIds';
import { BUILT_IN, checkFields, checkStep, checkStepTab, describeSchema, FLOW_FIELDS, FLOW_PARTS, KEY_NAME, NAMED_FLOW_FIELDS, NAMED_TO, settingsOf, PROCESS_NAME, stepTabFields } from './steps';
import type { StepField } from './types';
import { LANGUAGES, textsIn, textsOf, type Message } from '../../language';

const en = textsIn('en');

const platform = join(__dirname, '..', '..', '..', '..', 'platform');
const schema = JSON.parse(readFileSync(join(platform, 'schemas', 'src', 'main', 'resources', 'schemas', 'flow.schema.json'), 'utf8')) as {
  required: string[];
  properties: Record<string, Record<string, unknown> & { required?: string[]; properties?: Record<string, Record<string, unknown>> }>;
  $defs: Record<string, { pattern?: string; required?: string[]; properties?: Record<string, unknown>; allOf?: unknown[]; then?: unknown }>;
};

type Then = { required?: string[]; properties?: Record<string, Record<string, unknown>>; anyOf?: Then[]; propertyNames?: { enum: string[] } };

/** The keys of a `to` the editor writes on a tab of their own, outside its fields. */
const ownTab = ['retryOn'];

/** What the flow schema says of a step type: its keys, but those edited on a tab of their own, and those it requires. */
const known = (then: Then) => {
  const parts = [then, ...(then.anyOf ?? [])];
  return {
    keys: new Set(parts.flatMap((p) => Object.keys(p.properties ?? {})).filter((k) => !ownTab.includes(k))),
    required: new Set(then.required ?? []),
    properties: Object.assign({}, ...parts.map((p) => p.properties ?? {})) as Record<string, Record<string, unknown>>,
    propertyNames: then.propertyNames?.enum,
  };
};

/** A type of two forms, told apart by an `if`, as the editor describes it: `route`'s form with a prop. */
const form = (then: Then & { if?: unknown; then?: Then }): Then => (then.if === undefined ? then : then.then!);

/** What the flow schema says of each step type it knows; `to` as a flow of schemaVersion 1 writes it. */
const typed = new Map([
  ...(schema.$defs.step!.allOf as { if: { properties: { type: { const: string } } }; then: Then }[]).map(({ if: when, then }) => [when.properties.type.const, known(form(then))] as const),
  ['to', known(schema.$defs.endpointStep!.then as Then)] as const,
]);

/** The kinds of field that hold what a schema property takes: text or a choice for a string, a list for an array, a map for an object. */
const kindOf = (property: Record<string, unknown> | undefined): string[] => {
  const ref = property?.$ref;
  const type = typeof ref === 'string' ? (schema.$defs[ref.replace('#/$defs/', '')] as { type?: unknown }).type : property?.type;
  return type === 'array' ? ['list'] : type === 'object' ? ['map'] : type === 'boolean' ? ['boolean'] : ['text', 'choice'];
};

const patternOf = (property: Record<string, unknown> | undefined): string | undefined => {
  const ref = property?.$ref;
  if (typeof ref === 'string') return schema.$defs[ref.replace('#/$defs/', '')]!.pattern;
  return typeof property?.pattern === 'string' ? property.pattern : undefined;
};

describe('the built-in steps the UI describes', () => {
  it('are the node’s built-in steps', () => {
    const builder = readFileSync(join(platform, 'core', 'src', 'main', 'java', 'dev', 'rail8', 'core', 'flow', 'FlowBuilder.java'), 'utf8');
    const line = /BUILT_INS = Set\.of\(([^)]*)\)/.exec(builder)![1]!;
    const types = [...line.matchAll(/"([^"]+)"/g)].map((m) => m[1]);
    if (line.includes('FlowDefinition.PROCESS')) types.push('process');
    expect(Object.keys(BUILT_IN).sort()).toEqual(types.sort());
  });

  it.each(Object.keys(BUILT_IN).filter((t) => typed.has(t)))('describe %s as the flow schema does', (type) => {
    const known = typed.get(type)!;
    const fields = new Map(BUILT_IN[type]!.fields.map((f) => [f.name, f]));
    // every key the schema knows has a field, and every field the schema knows is required as it says
    for (const key of known.keys) expect(fields.has(key), `${type}.${key}`).toBe(true);
    for (const [name, f] of fields) {
      if (!known.keys.has(name)) continue;
      if (BUILT_IN[type]!.rules === undefined) expect(f.required, `${type}.${name} required`).toBe(known.required.has(name));
      expect(kindOf(known.properties[name]), `${type}.${name} type`).toContain(f.type);
      const pattern = patternOf(known.properties[name]);
      if (pattern !== undefined && f.type === 'text') expect(`^${f.pattern}$`, `${type}.${name} pattern`).toBe(pattern);
    }
  });

  it('describe the to of a flow of schemaVersion 2 as the flow schema does, but the keys refused until they ship', () => {
    const named = known(schema.$defs.sendStep!.then as Then);
    const refused = ['agreement', 'by', 'connections'];
    expect(NAMED_TO.fields.map((f) => f.name).sort()).toEqual([...named.keys].filter((k) => !refused.includes(k)).sort());
    for (const f of NAMED_TO.fields) {
      expect(f.required, `${f.name} required`).toBe(named.required.has(f.name));
      const pattern = patternOf(named.properties[f.name]);
      if (pattern !== undefined && f.type === 'text') expect(`^${f.pattern}$`, `${f.name} pattern`).toBe(pattern);
      if (named.properties[f.name]!.type === 'integer') expect(f).toMatchObject({ type: 'integer', min: named.properties[f.name]!.minimum });
    }
  });

  it('let a process call take the keys the flow schema lets it take, and no other', () => {
    const keys = typed.get('process')!.propertyNames!;
    expect(['type', 'id', 'name', ...BUILT_IN.process!.fields.map((f) => f.name)].sort()).toEqual([...keys].sort());
  });

  it('write key names, process names and step ids as the flow schema does', () => {
    expect(`^${KEY_NAME}$`).toBe(schema.$defs.keyName!.pattern);
    expect(`^${PROCESS_NAME}$`).toBe(schema.$defs.stepName!.pattern);
    expect(STEP_ID.source).toBe(schema.$defs.stepId!.pattern);
  });

  it('take empty text where the node does', () => {
    const route = BUILT_IN.route!.fields;
    const set = (route.find((f) => f.name === 'routes') as Extract<StepField, { type: 'list' }>).item.find((f) => f.name === 'set')!;
    expect(set).toMatchObject({ emptyAllowed: true });
    expect(route.find((f) => f.name === 'otherwise')).toMatchObject({ emptyAllowed: true });
  });
});

describe('the flow’s own settings', () => {
  /** The schema's property of a dotted name, and whether the schema requires it; `from` as `sender` describes it. */
  const property = (name: string, sender: 'endpointSender' | 'sender') => {
    const [top, inner] = name.split('.') as [string, string | undefined];
    const outer = top === 'from' ? (schema.$defs[sender] as (typeof schema.properties)[string]) : schema.properties[top]!;
    const resolved = typeof outer.$ref === 'string' ? (schema.$defs[outer.$ref.replace('#/$defs/', '')] as typeof outer) : outer;
    if (inner === undefined) return { at: outer, required: schema.required.includes(top) };
    return { at: resolved.properties![inner]!, required: schema.required.includes(top) && (resolved.required ?? []).includes(inner) };
  };

  it('describe every key of the flow schema but its parts', () => {
    const tops = new Set(FLOW_FIELDS.map((f) => f.name.split('.')[0]));
    expect([...tops, ...FLOW_PARTS].sort()).toEqual(Object.keys(schema.properties).sort());
  });

  it.each([
    ...FLOW_FIELDS.map((f) => [f.name, f, 'endpointSender'] as const),
    ...NAMED_FLOW_FIELDS.filter((f) => f.name.startsWith('from.')).map((f) => [`${f.name} of schemaVersion 2`, f, 'sender'] as const),
  ])('describe %s as the flow schema does', (_, f, sender) => {
    const name = f.name;
    const { at, required } = property(name, sender);
    expect(at, name).toBeDefined();
    expect(f.required, `${name} required`).toBe(required);
    const pattern = patternOf(at);
    // the title field has no pattern: its rule is checked on its own
    if (pattern !== undefined && f.type === 'text' && name !== 'title') expect(`^${f.pattern}$`, `${name} pattern`).toBe(pattern);
    if (Array.isArray(at.enum)) expect(f).toMatchObject({ type: 'choice', choices: at.enum });
    if (at.type === 'integer') expect(f).toMatchObject({ type: 'integer', min: at.minimum });
  });

  it('are judged key inside key, a required one left out at its own path', () => {
    expect(checkFields(en, FLOW_FIELDS, { title: 'A', id: 'a', version: '1.0.0', from: { endpoint: 'in' }, delivery: { mode: 'sync', timeout: '30 s' }, limits: {} }, [])).toEqual([
      { path: ['delivery', 'timeout'], message: 'Write a whole number followed by ms, s, m or h, such as 30s.' },
      { path: ['limits', 'maxBodyBytes'], message: 'is required' },
    ]);
  });
});

describe('checkStep', () => {
  const to = BUILT_IN.to!;
  const settings = settingsOf(to.fields, to.rules);

  it('asks for exactly one of endpoint and byProp, and for endpoints with byProp', () => {
    expect(checkStep(en, settings, { type: 'to', endpoint: 'a' }, ['steps', 0], false, to.check)).toEqual([]);
    expect(checkStep(en, settings, { type: 'to' }, ['steps', 0], false, to.check)).toEqual([{ path: ['steps', 0], message: 'set exactly one of Endpoint or Chosen by prop' }]);
    expect(checkStep(en, settings, { type: 'to', byProp: 'P' }, ['steps', 0], false, to.check)).toEqual([{ path: ['steps', 0, 'endpoints'], message: 'is required when Chosen by prop is set' }]);
  });

  it('judges a list field item by item and a map field entry by entry', () => {
    const route = settingsOf(BUILT_IN.route!.fields);
    expect(checkStep(en, route, { type: 'route', prop: 'P', routes: [{ when: 'x', set: '' }, { set: 'b' }, 'c'] }, ['steps', 1], false)).toEqual([
      { path: ['steps', 1, 'routes', 1, 'when'], message: 'is required' },
      { path: ['steps', 1, 'routes', 2], message: 'must be a mapping' },
    ]);
    expect(checkStep(en, settings, { type: 'to', byProp: 'P', endpoints: { a: 1 } }, ['steps', 0], false, to.check)).toEqual([
      { path: ['steps', 0, 'endpoints', 'a'], message: 'must be text' },
    ]);
  });

  it('names a key no field describes only when the step is closed', () => {
    const route = settingsOf(BUILT_IN.route!.fields);
    const values = { type: 'route', prop: 'P', routes: [{ when: 'x', set: 'a' }], colour: 'red', name: 'r' };
    expect(checkStep(en, route, values, ['steps', 0], false)).toEqual([]);
    expect(checkStep(en, route, values, ['steps', 0], true)).toEqual([{ path: ['steps', 0, 'colour'], message: 'no such setting' }]);
  });
});

describe('checkStepTab', () => {
  it('judges the name, retryable and recording', () => {
    expect(checkStepTab(en, { type: 'xsd', name: 7, retryable: 'yes', recording: { level: 'loud', extra: 1 } }, ['steps', 0])).toEqual([
      { path: ['steps', 0, 'name'], message: expect.any(String) },
      { path: ['steps', 0, 'retryable'], message: expect.any(String) },
      { path: ['steps', 0, 'recording', 'level'], message: expect.any(String) },
      { path: ['steps', 0, 'recording', 'extra'], message: 'no such setting' },
    ]);
    expect(checkStepTab(en, { type: 'xsd', name: 'Check the invoice / Přijato', retryable: true, recording: { level: 'ends', payload: 'keep' } }, ['steps', 0])).toEqual([]);
  });

  it('names the choices of a field by their words, as the form calls them', () => {
    expect(checkStepTab(en, { type: 'xsd', recording: { level: 'loud' } }, ['steps', 0])).toEqual([
      { path: ['steps', 0, 'recording', 'level'], message: 'must be one of Every step, Arrival, last step and failures, Failures only, or Off' },
    ]);
  });

});

describe('describeSchema', () => {
  it('makes a field of each top-level property but the platform’s keys', () => {
    const described = describeSchema({
      type: 'object',
      required: ['filter'],
      additionalProperties: false,
      properties: {
        name: { type: 'string' },
        filter: { type: 'string', pattern: '^\\.', description: 'The jq filter.' },
        depth: { type: 'integer', minimum: 1, maximum: 9, default: 4 },
        strict: { type: 'boolean' },
        mode: { type: 'string', enum: ['a', 'b'] },
        shape: { type: 'object' },
      },
    });
    expect(described?.closed).toBe(true);
    expect(described?.settings.fields.map((f) => [f.name, f.type, f.required])).toEqual([
      ['filter', 'text', true],
      ['depth', 'integer', false],
      ['strict', 'boolean', false],
      ['mode', 'choice', false],
      ['shape', 'raw', false],
    ]);
    expect(described?.settings.fields[0]).toMatchObject({ help: 'The jq filter.' });
    expect(described?.settings.fields[1]).toMatchObject({ min: 1, max: 9, default: 4 });
    expect(described?.settings.fields[3]).toMatchObject({ choices: ['a', 'b'] });
  });

  it('takes a value that a part of matches the schema’s pattern, as JSON Schema does', () => {
    const [code] = describeSchema({ type: 'object', properties: { code: { type: 'string', pattern: '^[A-Z]' } } })!.settings.fields;
    const settings = settingsOf([code!]);
    expect(checkStep(en, settings, { type: 'x', code: 'ABC' }, ['steps', 0], false)).toEqual([]);
    expect(checkStep(en, settings, { type: 'x', code: 'abc' }, ['steps', 0], false)).toHaveLength(1);
  });

  it('describes nothing of a schema without properties', () => {
    expect(describeSchema({ type: 'object' })).toBeNull();
    expect(describeSchema(null)).toBeNull();
  });
});

/** Every field of `fields`, with the fields of a list's item and a map's value, to any depth. */
const everyField = (fields: readonly StepField[]): StepField[] =>
  fields.flatMap((f) => [f, ...(f.type === 'list' ? everyField(f.item) : f.type === 'map' ? everyField([f.value]) : [])]);

/** The step factories of the platform's modules, under platform/steps: their step types' fields must each have a label. */
const FACTORIES = [
  'jq/src/main/java/dev/rail8/steps/jq/JqStepFactory.java',
  'mapping/src/main/java/dev/rail8/steps/mapping/MappingStepFactory.java',
  'validate/src/main/java/dev/rail8/steps/validate/XsdStepFactory.java',
  'xslt/src/main/java/dev/rail8/steps/xslt/XsltStepFactory.java',
];

/** The step type and the configSchema of each of the {@link FACTORIES}, as its source writes them. */
const moduleSchemas = (() => {
  const steps = join(platform, 'steps');
  return FACTORIES.map((file) => {
    const source = readFileSync(join(steps, file), 'utf8');
    const type = /String type\(\) \{ return "([^"]+)"; \}/.exec(source)?.[1];
    const block = /CONFIG_SCHEMA = """\s*([\s\S]*?)""";/.exec(source)?.[1];
    if (type === undefined || block === undefined) throw new Error(`${file}: no type or CONFIG_SCHEMA`);
    // a backslash at a line's end joins it to the next one, as in a Java text block
    return [type, JSON.parse(block.replace(/\\\n\s*/g, '')) as unknown] as const;
  });
})();

describe('the labels of the fields', () => {
  const forms: (readonly [string, readonly StepField[]])[] = [
    ...Object.entries(BUILT_IN).map(([type, t]) => [type, t.fields] as const),
    ['to of schemaVersion 2', NAMED_TO.fields],
    ["the flow's own settings", FLOW_FIELDS],
    ["the flow's own settings of schemaVersion 2", NAMED_FLOW_FIELDS],
    ['the General and Processing tabs', stepTabFields(en, 'to')],
    ['the General tab of a process call', stepTabFields(en, 'process')],
    ...moduleSchemas.map(([type, configSchema]) => [`the module step ${type}`, describeSchema(configSchema, type)!.settings.fields] as const),
  ];

  it('cover every step factory of the platform’s modules', () => {
    const found = readdirSync(join(platform, 'steps'), { recursive: true, encoding: 'utf8' }).filter((file) => file.includes(join('src', 'main')) && file.endsWith('StepFactory.java'));
    expect(found.map((file) => file.split(sep).join('/')).sort()).toEqual(FACTORIES);
    expect(moduleSchemas.map(([type]) => type)).toEqual(['jq', 'mapping', 'xsd', 'xslt']);
  });

  it.each(forms)('name every field of %s in every language', (_, fields) => {
    for (const f of everyField(fields)) {
      expect(f.label, `${f.name} has no label`).toMatchObject({ id: expect.stringMatching(/^flows\.field\./) });
      for (const language of LANGUAGES) expect(textsOf(language)[(f.label as Message).id], `${f.name} in ${language}`).toBeDefined();
    }
  });

  it('name a plugin’s field by its schema’s title, else by its key', () => {
    const fields = describeSchema({ type: 'object', properties: { depth: { type: 'integer', title: 'Depth' }, code: { type: 'string' } } }, 'plugin')!.settings.fields;
    expect(fields.map((f) => f.label)).toEqual(['Depth', 'code']);
  });
});
