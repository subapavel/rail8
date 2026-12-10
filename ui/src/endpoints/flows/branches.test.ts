import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { parse, stringify } from 'yaml';
import { textsIn } from '../../language';
import { branchesOffer } from './branches';
import { edit } from './edit';
import type { Draw } from './stepIds';
import type { FlowContext, Path } from './types';
import { view } from './view';

const en = textsIn('en');

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** Draws that make the ids baaaaa, caaaaa, … in turn. */
const counting = (): Draw => {
  let n = 0;
  return (bound) => (bound === 26 ? ++n % 26 : 0);
};

/** Every id of `value`, in the order of the file. */
const idsIn = (value: unknown): string[] =>
  Array.isArray(value) ? value.flatMap(idsIn) : isRecord(value) ? Object.entries(value).flatMap(([k, v]) => (k === 'id' && typeof v === 'string' ? [v] : idsIn(v))) : [];

/** `value` with each id `names` holds replaced by its name there. */
const renamed = (value: unknown, names: Map<string, string>): unknown =>
  Array.isArray(value)
    ? value.map((v) => renamed(v, names))
    : isRecord(value)
      ? Object.fromEntries(Object.entries(value).map(([k, v]) => [k, k === 'id' && typeof v === 'string' ? (names.get(v) ?? v) : renamed(v, names)]))
      : value;

/** The endpoints a flow of the cases sends to. */
const RECEIVERS = ['audit', 'partner-domestic', 'partner-eu', 'partner-foreign', 'archive-domestic', 'archive-foreign'];

const context: FlowContext = {
  endpoints: [
    { id: 'http-in', path: 'p/endpoints/http-in.yaml', scheme: 'http', direction: 'in' },
    ...RECEIVERS.map((id) => ({ id, path: `p/endpoints/${id}.yaml`, scheme: 'http', direction: 'out' as const })),
  ],
  flows: [],
  steps: undefined,
};

const head = 'schemaVersion: 1\nkind: flow\ntitle: Invoices\nid: invoices\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1024 }\n';

/** The flow file of `steps` and `processes`. */
const fileOf = (steps: unknown, processes?: unknown) => `${head}${stringify(processes === undefined ? { steps } : { steps, processes })}`;

/** The offer for the step at `at` of the flow `text`. */
const offerAt = (text: string, at: Path) => branchesOffer(view(text, context, en), parse(text) as Record<string, unknown>, at, en);

/** The text of the flow `text` once the step at `at` is turned into branches with `draw`. */
const turned = (text: string, at: Path, draw: Draw = counting()) => {
  const offer = offerAt(text, at);
  if (offer === null || 'why' in offer) throw new Error(`not offered: ${offer === null ? 'no route with a prop' : offer.why}`);
  return edit(text, ...offer.turn(draw));
};

describe('turn into branches, by the cases the node runs', () => {
  const file = join(__dirname, '..', '..', '..', '..', 'platform', 'core', 'src', 'test', 'resources', 'dev', 'rail8', 'core', 'flow', 'flow-rule-cases.json');
  const { turns } = JSON.parse(readFileSync(file, 'utf8')) as {
    turns: { name: string; steps: unknown[]; processes?: Record<string, unknown>; route: Path; refused?: string; turned?: { steps: unknown[]; processes?: Record<string, unknown> } }[];
  };

  it.each(turns)('$name', ({ steps, processes, route, refused, turned: expected }) => {
    const text = fileOf(steps, processes);
    if (refused !== undefined) {
      expect(offerAt(text, route)).toEqual({ why: refused });
      return;
    }
    expect(view(text, context, en).problems.filter((p) => p.warning !== true)).toEqual([]);
    const after = turned(text, route);
    const value = parse(after) as Record<string, unknown>;
    // each id the turn adds is one the file did not hold, and they are told apart; they are named as the case names them
    const before = new Set(idsIn(parse(text)));
    const added = idsIn(value).filter((id) => !before.has(id));
    const named = idsIn(expected).filter((id) => !before.has(id));
    expect(new Set(added).size).toBe(added.length);
    expect(added).toHaveLength(named.length);
    const names = new Map(added.map((id, i) => [id, named[i]!]));
    expect(renamed({ steps: value.steps, ...(value.processes === undefined ? {} : { processes: value.processes }) }, names)).toEqual(expected);
    // the flow it leaves is one the node takes, with no warning the flow before it did not have
    const warnings = (at: string) => view(at, context, en).problems.map((p) => p.message);
    expect(warnings(after)).toEqual(warnings(text));
  });
});

describe('turn into branches', () => {
  const route = (more = '') =>
    `  - type: route\n    id: r00001\n    name: By currency\n    prop: partner${more}\n    routes:\n      - { when: "/Invoice/Currency = 'CZK'", set: domestic }\n      - { when: "/Invoice/Currency = 'EUR'", set: foreign }\n    otherwise: foreign\n`;
  const send = '  - type: to\n    id: a00002\n    name: Partner\n    byProp: partner\n    endpoints: { domestic: partner-domestic, foreign: partner-foreign }\n';

  it('keeps every line it does not change, writes each rule as a branch over lines, and leaves no prop and no send by it', () => {
    const text = [
      `${head}# the invoices of one day\nsteps:\n`,
      '  # where it goes\n',
      `  - type: route\n    id: r00001 # the decision\n    name: By currency\n    prop: partner\n    routes:\n`,
      "      # Czech crowns\n      - { when: \"/Invoice/Currency = 'CZK'\", set: domestic }\n",
      "      - when: '/Invoice/Currency = ''EUR''' # euro\n        set: foreign\n",
      '    otherwise: foreign # the rest\n',
      '  # the send it chose\n',
      send,
      '\n  - type: to # last\n    id: a00003\n    endpoint: audit\n',
    ].join('');
    expect(turned(text, ['steps', 0])).toBe(
      [
        `${head}# the invoices of one day\nsteps:\n`,
        '  # where it goes\n',
        `  - type: route\n    id: r00001 # the decision\n    name: By currency\n    routes:\n`,
        "      # Czech crowns\n      - when: /Invoice/Currency = 'CZK'\n        name: domestic\n        id: baaaaa\n        steps:\n          - type: to\n            id: caaaaa\n            name: domestic\n            endpoint: partner-domestic\n",
        "      - when: '/Invoice/Currency = ''EUR''' # euro\n        name: foreign\n        id: daaaaa\n        steps:\n          - type: to\n            id: eaaaaa\n            name: foreign\n            endpoint: partner-foreign\n",
        '    otherwise: # the rest\n      name: foreign\n      id: faaaaa\n      steps:\n        - type: to\n          id: gaaaaa\n          endpoint: partner-foreign\n',
        '\n  - type: to # last\n    id: a00003\n    endpoint: audit\n',
      ].join(''),
    );
  });

  it('names each branch after the value its rule set, and its send after it where no other step has that name', () => {
    const named = '  - type: to\n    id: a00003\n    name: domestic\n    endpoint: audit\n';
    const text = `${head}steps:\n${route()}${send}${named}`;
    const after = turned(text, ['steps', 0]);
    const router = (parse(after) as { steps: { routes: { name?: string; steps: { name?: string }[] }[]; otherwise: { name?: string; steps: { name?: string }[] } }[] }).steps[0]!;
    expect([...router.routes, router.otherwise].map((w) => [w.name, w.steps[0]!.name])).toEqual([
      ['domestic', undefined],
      ['foreign', 'foreign'],
      ['foreign', undefined],
    ]);
    expect(view(after, context, en).problems).toEqual(view(text, context, en).problems);
  });

  it('gives a new send the name of the send it replaces, which goes', () => {
    const after = parse(turned(`${head}steps:\n${route()}${send.replace('name: Partner', 'name: domestic')}`, ['steps', 0])) as { steps: { routes: { steps: { name?: string }[] }[] }[] };
    expect(after.steps[0]!.routes[0]!.steps[0]!.name).toBe('domestic');
  });

  it('names no branch and no send after a value that is no name', () => {
    const long = 'x'.repeat(101);
    const text = `${head}steps:\n${route().replace('set: domestic', `set: ${long}`)}${send.replace('domestic: partner-domestic', `${long}: partner-domestic`)}`;
    const after = parse(turned(text, ['steps', 0])) as { steps: { routes: { name?: string; steps: { name?: string }[] }[] }[] };
    expect(after.steps[0]!.routes[0]!.name).toBeUndefined();
    expect(after.steps[0]!.routes[0]!.steps[0]!.name).toBeUndefined();
    expect(after.steps[0]!.routes[1]!.name).toBe('foreign');
  });

  it('removes the retry of the route, which a router with branches refuses', () => {
    const after = turned(`${head}steps:\n${route('\n    retryable: true')}${send}`, ['steps', 0]);
    expect(after).not.toContain('retryable');
    expect(view(after, context, en).problems).toEqual([]);
  });

  it('is offered for no step but a route with a prop', () => {
    const ways = `${head}steps:\n  - type: route\n    id: r00001\n    routes:\n      - id: w00001\n        when: /a\n        steps: []\n${send.replace('byProp: partner\n    endpoints: { domestic: partner-domestic, foreign: partner-foreign }', 'endpoint: audit')}`;
    expect(offerAt(ways, ['steps', 0])).toBeNull();
    expect(offerAt(ways, ['steps', 1])).toBeNull();
  });

  it('says to fix the problems of the route and its send first, when they have some', () => {
    const noWhen = `${head}steps:\n${route().replace(`{ when: "/Invoice/Currency = 'EUR'", set: foreign }`, '{ set: foreign }')}${send}`;
    expect(offerAt(noWhen, ['steps', 0])).toEqual({ why: 'Fix the problems of this router and its send first' });
    const noEndpoints = `${head}steps:\n${route()}${send.replace('    endpoints: { domestic: partner-domestic, foreign: partner-foreign }\n', '')}`;
    expect(offerAt(noEndpoints, ['steps', 0])).toEqual({ why: 'Fix the problems of this router and its send first' });
  });

  it('says that a router holds at most 64 branches, for a route with more rules', () => {
    const rules = Array.from({ length: 65 }, (_, i) => `      - { when: /a${i}, set: domestic }\n`).join('');
    const text = `${head}steps:\n  - type: route\n    id: r00001\n    prop: partner\n    routes:\n${rules}${send}`;
    expect(offerAt(text, ['steps', 0])).toEqual({ why: 'A router holds at most 64 branches; this router has 65 rules' });
  });

  it('says why in the language shown', () => {
    const text = `${head}steps:\n${route()}`;
    const cs = textsIn('cs');
    expect(branchesOffer(view(text, context, cs), parse(text) as Record<string, unknown>, ['steps', 0], cs)).toEqual({ why: cs.t('flows.turn.noSend') });
    expect(cs.t('flows.turn.noSend')).not.toBe(en.t('flows.turn.noSend'));
  });
});
