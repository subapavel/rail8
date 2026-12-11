import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { edit, EditRefused } from './edit';
import { addEntry, addOtherwise, addProcess, addStep, addWay, callable, callOf, copyStep, copyWay, deleteProcess, insertPlace, listName, moveRow, moveToList, removeRow, removeWay, renameEntry, renameProcess, repairIds, setPropKind, stepListsOf, stepsHeld } from './ops';
import type { FlowContext } from './types';
import { view } from './view';
import { textsIn } from '../../language';

const en = textsIn('en');

const context: FlowContext = {
  endpoints: [
    { id: 'http-in', path: 'demo/endpoints/http-in.yaml', scheme: 'http', direction: 'in' },
    { id: 'order-partner-call', path: 'demo/endpoints/order-partner-call.yaml', scheme: 'direct', direction: 'out', address: '/orders/partner' },
    { id: 'partner-domestic', path: 'demo/endpoints/partner-domestic.yaml', scheme: 'http', direction: 'out' },
    { id: 'partner-foreign', path: 'demo/endpoints/partner-foreign.yaml', scheme: 'http', direction: 'out' },
  ],
  flows: [
    { path: 'demo/flows/processes.yaml', id: 'processes', mode: 'at-least-once', address: '/self' },
    { path: 'demo/flows/order-partner.yaml', id: 'order-partner', mode: 'sync', address: '/orders/partner' },
    { path: 'demo/flows/invoice.yaml', id: 'invoice', mode: 'sync', address: '/invoices' },
    { path: 'demo/flows/plain.yaml', id: 'plain', mode: 'sync' },
  ],
  partial: false,
  steps: [{ type: 'xslt', configSchema: { type: 'object', properties: { stylesheet: { type: 'string' } } } }],
};

const text = readFileSync(join(__dirname, 'fixtures', 'processes.yaml'), 'utf8');
const drawn = view(text, context, en);
const flow = parse(text) as Record<string, unknown>;
/** The draws of a new step id: always the id naaaaa. */
const fixed = (bound: number) => (bound === 26 ? 13 : 0);

const refusal = (f: () => unknown) => {
  try {
    f();
  } catch (failed) {
    if (failed instanceof EditRefused) return failed.message;
    throw failed;
  }
  return null;
};

describe('the operations on processes', () => {
  it('rename a process in place and in every call of it, the calls inside processes too', () => {
    const ops = renameProcess(drawn, flow, 'lines', 'parts');
    expect(ops).toEqual([
      { op: 'move', from: ['processes', 'lines'], path: ['processes', 'parts'] },
      { op: 'replace', path: ['processes', 'enrich', 'steps', 1, 'process'], value: 'parts' },
    ]);
    const out = edit(text, ...ops);
    expect(out).toBe(text.replace('        process: lines\n', '        process: parts\n').replace('  lines:\n', '  parts:\n'));
    expect(view(out, context, en).problems).toEqual(drawn.problems);
  });

  it('refuse a rename to a name another process has or of another form, and let a call without a name take any', () => {
    expect(renameProcess(drawn, flow, 'lines', 'extractKey')).toHaveLength(2);
    expect(refusal(() => renameProcess(drawn, flow, 'lines', 'spare'))).toBe('the flow has a process spare already');
    expect(refusal(() => renameProcess(drawn, flow, 'lines', 'Lines'))).toContain('a process name matches');
    // a call with a name keeps it
    expect(renameProcess(drawn, flow, 'enrich', 'first')).toHaveLength(3);
  });

  it('add a process with one step, and processes itself to a flow that has none', () => {
    expect(addProcess(drawn, flow, 'audit', 'validate', fixed)).toEqual([{ op: 'add', path: ['processes', 'audit'], value: { steps: [{ type: 'validate', id: 'naaaaa' }] } }]);
    const plain = 'schemaVersion: 1\nkind: flow\nid: plain\nsteps:\n  - type: to\n    id: a00001\n    endpoint: partner-domestic\n';
    const ops = addProcess(view(plain, context, en), parse(plain) as Record<string, unknown>, 'audit', 'validate', fixed);
    expect(edit(plain, ...ops)).toBe(`${plain}processes:\n  audit:\n    steps:\n      - type: validate\n        id: naaaaa\n`);
    expect(refusal(() => addProcess(drawn, flow, 'enrich', 'validate'))).toBe('the flow has a process enrich already');
  });

  it("gives a new process's step an id no step of the file has", () => {
    const plain = 'schemaVersion: 1\nkind: flow\nid: plain\nsteps:\n  - type: to\n    id: aaaaaa\n    endpoint: partner-domestic\n';
    let call = 0;
    // the first 6 draws make aaaaaa, which the flow's step has
    const draws = (bound: number) => (call++ >= 6 && bound === 26 ? 1 : 0);
    expect(addProcess(view(plain, context, en), parse(plain) as Record<string, unknown>, 'audit', 'validate', draws)).toEqual([
      { op: 'add', path: ['processes'], value: { audit: { steps: [{ type: 'validate', id: 'baaaaa' }] } } },
    ]);
  });

  it('delete a process no step calls, and processes with the last one; a called one is refused by edit', () => {
    expect(edit(text, ...deleteProcess(flow, 'spare'))).toBe(text.replace(/ {2}spare:\n[\s\S]*$/, ''));
    expect(refusal(() => edit(text, ...deleteProcess(flow, 'lines')))).toBe('process lines is still called by processes.enrich.steps[1]');
    const one = 'schemaVersion: 1\nkind: flow\nid: one\nsteps:\n  - type: to\n    id: a00003\n    endpoint: a\nprocesses:\n  spare:\n    steps:\n      - type: to\n        id: a00004\n        endpoint: b\n';
    expect(edit(one, ...deleteProcess(parse(one) as Record<string, unknown>, 'spare'))).toBe('schemaVersion: 1\nkind: flow\nid: one\nsteps:\n  - type: to\n    id: a00003\n    endpoint: a\n');
  });

  it('move a step to the end of another lane', () => {
    expect(stepListsOf(drawn)).toEqual([['steps'], ['processes', 'enrich', 'steps'], ['processes', 'lines', 'steps'], ['processes', 'spare', 'steps']]);
    const ops = moveToList(drawn, ['steps', 4], ['processes', 'spare', 'steps']);
    expect(ops).toEqual([{ op: 'move', from: ['steps', 4], path: ['processes', 'spare', 'steps', 1] }]);
    expect(parse(edit(text, ...ops)).processes.spare.steps[1]).toEqual({ type: 'to', id: 'a00005', name: 'hand-over', endpoint: 'order-partner-call' });
  });
});

describe('the operations on the rows of a list or a map field', () => {
  const route = flow.steps as Record<string, unknown>[];

  it('move and remove a row of a list field', () => {
    const rules = text.replace('        xpath: /Invoice/Id\n', "        xpath: /Invoice/Id\n        rules:\n          - when: \"/Invoice/Currency = 'CZK'\"\n            set: domestic\n          - when: \"/Invoice/Currency = 'EUR'\"\n            set: euro\n        tail: 1\n");
    const at = ['processes', 'enrich', 'steps', 0];
    const moved = edit(rules, ...moveRow([...at, 'rules'], 1, 0));
    expect((parse(moved).processes.enrich.steps[0].rules as { set: string }[]).map((r) => r.set)).toEqual(['euro', 'domestic']);
    const removed = edit(rules, ...removeRow([...at, 'rules'], 0));
    expect(removed).toBe(rules.replace(`          - when: "/Invoice/Currency = 'CZK'"\n            set: domestic\n`, ''));
  });

  it('add a map field with its first entry when it is not set', () => {
    expect(addEntry(['steps', 4], route[4]!, 'endpoints', '')).toEqual([{ op: 'add', path: ['steps', 4, 'endpoints'], value: { value: '' } }]);
  });

  it('add an entry under the first offered key that no entry has, else under a free key', () => {
    const at = ['steps', 2, 'endpoints'];
    expect(addEntry(['steps', 2], route[2]!, 'endpoints', '', ['domestic', 'neighbour', 'spare-2'])).toEqual([{ op: 'add', path: [...at, 'neighbour'], value: '' }]);
    expect(addEntry(['steps', 2], route[2]!, 'endpoints', '', ['domestic'])).toEqual([{ op: 'add', path: [...at, 'value'], value: '' }]);
  });

  it('add an entry under a free key, rename its key in place and remove it', () => {
    const at = ['steps', 2, 'endpoints'];
    expect(addEntry(['steps', 2], route[2]!, 'endpoints', 'partner-domestic')).toEqual([{ op: 'add', path: [...at, 'value'], value: 'partner-domestic' }]);
    const renamed = edit(text, ...renameEntry(at, 'spare', 'other'));
    expect(renamed).toBe(text.replace('      spare: partner-foreign\n', '      other: partner-foreign\n'));
    expect(edit(text, ...removeRow(at, 'spare'))).toBe(text.replace('      spare: partner-foreign\n', ''));
    expect(renameEntry(at, 'spare', 'spare')).toEqual([]);
  });
});

describe('the kind of a setProp', () => {
  const at = ['steps', 1];

  it('turns a constant into an expression, and an expression with its language and default into a constant, the new one empty', () => {
    expect(setPropKind(at, { type: 'setProp', prop: 'P', set: 'x' }, 'value')).toEqual([
      { op: 'remove', path: [...at, 'set'] },
      { op: 'add', path: [...at, 'value'], value: '' },
    ]);
    expect(setPropKind(at, { type: 'setProp', prop: 'P', value: '/a', language: 'xpath', default: 'd' }, 'set')).toEqual([
      { op: 'remove', path: [...at, 'value'] },
      { op: 'remove', path: [...at, 'language'] },
      { op: 'remove', path: [...at, 'default'] },
      { op: 'add', path: [...at, 'set'], value: '' },
    ]);
    expect(setPropKind(at, { type: 'setProp', prop: 'P' }, 'value')).toEqual([{ op: 'add', path: [...at, 'value'], value: '' }]);
  });

  it('changes nothing when the setProp is of that kind already', () => {
    expect(setPropKind(at, { type: 'setProp', prop: 'P', set: 'x' }, 'set')).toEqual([]);
    expect(setPropKind(at, { type: 'setProp', prop: 'P', value: '' }, 'value')).toEqual([]);
    // a step with both is made a constant by removing its expression, and keeps its constant
    expect(setPropKind(at, { type: 'setProp', prop: 'P', set: 'x', value: '/a' }, 'set')).toEqual([{ op: 'remove', path: [...at, 'value'] }]);
    // and is made an expression by removing its constant, and keeps its expression
    expect(setPropKind(at, { type: 'setProp', prop: 'P', set: 'x', value: '/a' }, 'value')).toEqual([{ op: 'remove', path: [...at, 'set'] }]);
  });
});

describe('a call of another flow', () => {
  it('can call the flows that serve a direct address, but the flow itself', () => {
    expect(callable(context, 'demo/flows/processes.yaml').map((f) => f.id)).toEqual(['order-partner', 'invoice']);
  });

  it('goes through the direct out endpoint of the package that the flow called serves', () => {
    expect(callOf(context, 'demo/flows/processes.yaml', { id: 'order-partner', address: '/orders/partner' })).toEqual({ endpoint: 'order-partner-call' });
  });

  it('goes through a new endpoint file beside the out endpoints when there is none', () => {
    expect(callOf(context, 'demo/flows/processes.yaml', { id: 'invoice', address: '/invoices' })).toEqual({
      endpoint: 'call-invoice',
      create: {
        path: 'demo/endpoints/call-invoice.yaml',
        text: 'schemaVersion: 1\nkind: endpoint\nid: call-invoice\nscheme: direct\ndirection: out\nconfig:\n  address: /invoices\n',
      },
    });
    const taken = { endpoints: [...context.endpoints, { id: 'call-invoice', path: 'demo/endpoints/x.yaml', scheme: 'http', direction: 'out' as const }] };
    expect(callOf(taken, 'demo/flows/processes.yaml', { id: 'invoice', address: '/invoices' }).create?.path).toBe('demo/endpoints/call-invoice-2.yaml');
    expect(callOf({ endpoints: [] }, 'demo/flows/processes.yaml', { id: 'invoice', address: '/invoices' }).create?.path).toBe('demo/flows/call-invoice.yaml');
  });
});

describe('the repair of ids when a file is opened', () => {
  /** The draws of the ids naaaaa, naaaab, naaaac and on. */
  const sequence = () => {
    let call = 0;
    return (bound: number) => {
      const i = call++;
      return i % 6 === 5 ? Math.floor(i / 6) : bound === 26 ? 13 : 0;
    };
  };
  const file = (steps: string, processes: string) =>
    `schemaVersion: 1\nkind: flow\nid: x\nfrom: { endpoint: http-in }\n${processes}steps:\n${steps}`;

  it('changes nothing when every step has its own id', () => {
    expect(repairIds(flow, sequence())).toEqual([]);
  });

  it('gives a new id to a step without one, one of another form, and the later of two steps with one id in the file', () => {
    const text = file(
      '  - type: to\n    id: a00001\n    endpoint: a\n  - type: to\n    endpoint: b\n  - type: to\n    id: A00001\n    endpoint: c\n',
      'processes:\n  p:\n    steps:\n      - type: to\n        id: a00001\n        endpoint: d\n',
    );
    const ops = repairIds(parse(text) as Record<string, unknown>, sequence());
    expect(ops).toEqual([
      { op: 'add', path: ['steps', 0, 'id'], value: 'naaaaa' },
      { op: 'add', path: ['steps', 1, 'id'], value: 'naaaab' },
      { op: 'add', path: ['steps', 2, 'id'], value: 'naaaac' },
    ]);
    const repaired = edit(text, ...ops);
    expect(repaired).toContain('      - type: to\n        id: a00001\n        endpoint: d\n');
    expect(repaired).toContain('  - type: to\n    endpoint: b\n    id: naaaab\n');
    expect(view(repaired, context, en).problems.filter((p) => p.path.includes('id') || p.message.includes('id'))).toEqual([]);
  });

  it("gives a new id to a way and to a step in a way as to any step, in the order of the file", () => {
    const text = file(
      [
        '  - type: to\n    id: a00001\n    endpoint: a\n',
        '  - type: route\n    id: r00001\n    routes:\n',
        '      - when: /a\n        steps:\n          - type: to\n            endpoint: b\n',
        '      - id: a00001\n        when: /b\n        steps: []\n',
        '    otherwise:\n      id: w00001\n      steps:\n        - type: to\n          id: r00001\n          endpoint: c\n',
      ].join(''),
      '',
    );
    expect(repairIds(parse(text) as Record<string, unknown>, sequence())).toEqual([
      { op: 'add', path: ['steps', 1, 'routes', 0, 'id'], value: 'naaaaa' },
      { op: 'add', path: ['steps', 1, 'routes', 0, 'steps', 0, 'id'], value: 'naaaab' },
      { op: 'add', path: ['steps', 1, 'routes', 1, 'id'], value: 'naaaac' },
      { op: 'add', path: ['steps', 1, 'otherwise', 'steps', 0, 'id'], value: 'naaaad' },
    ]);
  });
});

describe('where a new step goes', () => {
  it('is said by the name of the step before it, or as the first step of the flow or of its process, never by its path', () => {
    expect(insertPlace(drawn, ['steps', 0], en)).toBe('First step of the flow');
    expect(insertPlace(drawn, ['steps', 2], en)).toBe('After the step Set prop');
    expect(insertPlace(drawn, ['steps', 5], en)).toBe('After the step hand-over');
    expect(insertPlace(drawn, ['processes', 'lines', 'steps', 0], en)).toBe('First step of the process lines');
    expect(insertPlace(drawn, ['processes', 'lines', 'steps', 1], en)).toBe('After the step Split');
  });

  const routed = view(
    'schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nfrom: { endpoint: http-in }\nsteps:\n  - type: route\n    id: r00001\n    routes:\n      - { id: w00001, name: Domestic, when: /a, steps: [{ type: to, id: a00001, name: partner, endpoint: partner-domestic }] }\n    otherwise: { id: w00002, steps: [] }\n',
    context,
    en,
  );

  it('is said as the first step of a branch by the branch, or by the name of the step before it in the branch', () => {
    expect(insertPlace(routed, ['steps', 0, 'routes', 0, 'steps', 0], en)).toBe('First step of the branch Domestic');
    expect(insertPlace(routed, ['steps', 0, 'routes', 0, 'steps', 1], en)).toBe('After the step partner');
    expect(insertPlace(routed, ['steps', 0, 'otherwise', 'steps', 0], en)).toBe('First step of the branch Otherwise');
  });

  it('gives a step added in a branch a new id, as in the flow', () => {
    expect(addStep(routed, ['steps', 0, 'otherwise', 'steps', 0], 'xslt', {}, [], fixed)).toEqual([{ op: 'add', path: ['steps', 0, 'otherwise', 'steps', 0], value: { type: 'xslt', id: 'naaaaa' } }]);
  });
});

describe('the ways of a router, edited', () => {
  /** The draws of the ids naaaaa, naaaab, naaaac and on. */
  const sequence = () => {
    let call = 0;
    return (bound: number) => {
      const i = call++;
      return i % 6 === 5 ? Math.floor(i / 6) : bound === 26 ? 13 : 0;
    };
  };
  const head = 'schemaVersion: 1\nkind: flow\ntitle: Ways\nid: ways\nfrom: { endpoint: http-in }\nsteps:\n';
  const text = `${head}  - type: route
    id: r00001
    name: By currency
    routes:
      - id: w00001
        name: Domestic
        when: /a
        steps:
          - type: to
            id: a00001
            endpoint: partner-domestic
          - type: route
            id: r00002
            routes:
              - id: w00004
                when: /c
                steps:
                  - type: to
                    id: a00003
                    endpoint: partner-foreign
      - id: w00002
        when: /b
        steps: []
    otherwise:
      id: w00003
      steps: []
  - type: to
    id: a00002
    endpoint: partner-domestic
`;
  const routed = view(text, context, en);
  const value = parse(text) as { steps: Record<string, unknown>[] };
  const router = value.steps[0]!;
  const ids = routed.ids ?? new Set<string>();

  it('adds a router from the palette with one way whose condition is still to be written, and an otherwise, each with no steps and an id of its own', () => {
    const ops = addStep(routed, ['steps', 2], 'route', {}, [], sequence());
    expect(ops).toEqual([
      { op: 'add', path: ['steps', 2], value: { type: 'route', id: 'naaaaa', routes: [{ id: 'naaaab', when: '', steps: [] }], otherwise: { id: 'naaaac', steps: [] } } },
    ]);
    const added = edit(text, ...ops);
    expect(added.endsWith('  - type: route\n    id: naaaaa\n    routes:\n      - id: naaaab\n        when: ""\n        steps: []\n    otherwise:\n      id: naaaac\n      steps: []\n')).toBe(true);
    const drawn = view(added, context, en);
    expect(drawn.problems.filter((p) => p.path[1] === 2).map((p) => [p.path, p.message])).toEqual([[['steps', 2, 'routes', 0, 'when'], 'a branch needs its when: the condition under which a message takes it']]);
    expect(drawn.nodes.find((n) => n.id === '/steps/2')?.locked).toBeUndefined();
  });

  it('adds a way at the end of the routes, with a new id, an empty condition and no steps, and an otherwise when there is none', () => {
    expect(addWay(ids, ['steps', 0], router, sequence())).toEqual([{ op: 'add', path: ['steps', 0, 'routes', 2], value: { id: 'naaaaa', when: '', steps: [] } }]);
    const added = edit(text, ...addWay(ids, ['steps', 0], router, sequence()));
    expect(added).toContain('      - id: w00002\n        when: /b\n        steps: []\n      - id: naaaaa\n        when: ""\n        steps: []\n    otherwise:\n');
    const full = { ...router, routes: Array.from({ length: 64 }, (_, i) => ({ id: `w${String(i).padStart(5, '0')}`, when: '/a', steps: [] })) };
    expect(refusal(() => addWay(ids, ['steps', 0], full, sequence()))).toBe('A router holds at most 64 branches');
    expect(refusal(() => copyWay(ids, full, ['steps', 0, 'routes', 0], full.routes[0], sequence()))).toBe('A router holds at most 64 branches');
    const { otherwise, ...bare } = router;
    expect(otherwise).toBeDefined();
    expect(addOtherwise(ids, ['steps', 0], bare, sequence())).toEqual([{ op: 'add', path: ['steps', 0, 'otherwise'], value: { id: 'naaaaa', steps: [] } }]);
    expect(refusal(() => addOtherwise(ids, ['steps', 0], router, sequence()))).toBe('The router has its otherwise already');
  });

  it('removes a way with its steps and the otherwise, but never the last way with a condition', () => {
    expect(removeWay(router, ['steps', 0, 'routes', 0])).toEqual([{ op: 'remove', path: ['steps', 0, 'routes', 0] }]);
    const removed = edit(text, ...removeWay(router, ['steps', 0, 'routes', 0]));
    expect(removed).not.toContain('a00003');
    expect(edit(text, ...removeWay(router, ['steps', 0, 'otherwise']))).not.toContain('otherwise');
    const one = { ...router, routes: [(router.routes as unknown[])[1]] };
    expect(refusal(() => removeWay(one, ['steps', 0, 'routes', 0]))).toBe('A router keeps at least one branch with a condition: remove the router instead');
  });

  it('counts the steps a way, or a router, takes with it', () => {
    expect(stepsHeld((router.routes as unknown[])[0])).toBe(3);
    expect(stepsHeld((router.routes as unknown[])[1])).toBe(0);
    expect(stepsHeld(router)).toBe(3);
  });

  it('moves a way among the routes', () => {
    const moved = edit(text, ...moveRow(['steps', 0, 'routes'], 1, 0));
    expect((parse(moved).steps[0].routes as { id: string }[]).map((r) => r.id)).toEqual(['w00002', 'w00001']);
  });

  it('copies a way, or a router, right after it with new ids for it, its ways and every step in them', () => {
    const way = (router.routes as unknown[])[0];
    const ops = copyWay(ids, router, ['steps', 0, 'routes', 0], way, sequence());
    expect(ops).toEqual([
      { op: 'copy', from: ['steps', 0, 'routes', 0], path: ['steps', 0, 'routes', 1] },
      { op: 'add', path: ['steps', 0, 'routes', 1, 'id'], value: 'naaaaa' },
      { op: 'add', path: ['steps', 0, 'routes', 1, 'steps', 0, 'id'], value: 'naaaab' },
      { op: 'add', path: ['steps', 0, 'routes', 1, 'steps', 1, 'id'], value: 'naaaac' },
      { op: 'add', path: ['steps', 0, 'routes', 1, 'steps', 1, 'routes', 0, 'id'], value: 'naaaad' },
      { op: 'add', path: ['steps', 0, 'routes', 1, 'steps', 1, 'routes', 0, 'steps', 0, 'id'], value: 'naaaae' },
    ]);
    const copied = edit(text, ...ops);
    expect(view(copied, context, en).problems.filter((p) => p.message.includes('id'))).toEqual([]);
    const step = copyStep(ids, ['steps', 0], router, sequence());
    expect(step[0]).toEqual({ op: 'copy', from: ['steps', 0], path: ['steps', 1] });
    expect(step.slice(1).map((op) => (op as { path: readonly unknown[] }).path.join('.'))).toEqual([
      'steps.1.id',
      'steps.1.routes.0.id',
      'steps.1.routes.0.steps.0.id',
      'steps.1.routes.0.steps.1.id',
      'steps.1.routes.0.steps.1.routes.0.id',
      'steps.1.routes.0.steps.1.routes.0.steps.0.id',
      'steps.1.routes.1.id',
      'steps.1.otherwise.id',
    ]);
    const twice = edit(text, ...step);
    const drawn = view(twice, context, en);
    expect(drawn.problems.filter((p) => p.message.includes('id'))).toEqual([]);
    expect(drawn.ids?.size).toBe(ids.size + step.length - 1);
  });

  it('lists the ways as lists a step can move to, by the way and its router, and moves a step there keeping its id', () => {
    expect(stepListsOf(routed)).toEqual([
      ['steps'],
      ['steps', 0, 'routes', 0, 'steps'],
      ['steps', 0, 'routes', 0, 'steps', 1, 'routes', 0, 'steps'],
      ['steps', 0, 'routes', 1, 'steps'],
      ['steps', 0, 'otherwise', 'steps'],
    ]);
    expect(stepListsOf(routed).map((l) => listName(routed, l, en))).toEqual([
      'the flow’s steps',
      'branch Domestic of By currency',
      'branch /c of Router',
      'branch /b of By currency',
      'branch Otherwise of By currency',
    ]);
    const ops = moveToList(routed, ['steps', 1], ['steps', 0, 'routes', 1, 'steps']);
    expect(ops).toEqual([{ op: 'move', from: ['steps', 1], path: ['steps', 0, 'routes', 1, 'steps', 0] }]);
    expect(parse(edit(text, ...ops)).steps[0].routes[1].steps).toEqual([{ type: 'to', id: 'a00002', endpoint: 'partner-domestic' }]);
  });

  it('says where a step goes in a way without a name or a condition by its number, and after a router', () => {
    const fresh = view(edit(text, ...addWay(ids, ['steps', 0], router, sequence())), context, en);
    expect(insertPlace(fresh, ['steps', 0, 'routes', 2, 'steps', 0], en)).toBe('First step of branch 3, which has no condition yet');
    // a condition of spaces is none
    const spaced = view(edit(text, { op: 'replace', path: ['steps', 0, 'routes', 1, 'when'], value: '  ' }), context, en);
    expect(insertPlace(spaced, ['steps', 0, 'routes', 1, 'steps', 0], en)).toBe('First step of branch 2, which has no condition yet');
    expect(insertPlace(routed, ['steps', 1], en)).toBe('After the step By currency');
  });
});
