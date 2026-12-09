import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { edit, EditRefused } from './edit';
import { addEntry, addProcess, addRow, addStep, callable, callOf, deleteProcess, insertPlace, moveRow, moveToList, removeRow, renameEntry, renameProcess, repairIds, stepListsOf } from './ops';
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

  it('add, move and remove a rule of a route', () => {
    const added = edit(text, ...addRow(['steps', 1], route[1]!, 'routes', { when: 'true()', set: '' }));
    expect(added).toContain(`        set: euro\n      - when: true()\n        set: ""\n    otherwise: foreign\n`);
    const moved = edit(text, ...moveRow(['steps', 1, 'routes'], 1, 0));
    expect((parse(moved).steps[1].routes as { set: string }[]).map((r) => r.set)).toEqual(['euro', 'domestic']);
    const removed = edit(text, ...removeRow(['steps', 1, 'routes'], 0));
    expect(removed).toBe(text.replace(`      - when: "/Invoice/Currency = 'CZK'"\n        set: domestic\n`, ''));
  });

  it('add a field with its first row when it is not set', () => {
    expect(addRow(['steps', 4], route[4]!, 'routes', { when: '', set: '' })).toEqual([{ op: 'add', path: ['steps', 4, 'routes'], value: [{ when: '', set: '' }] }]);
    expect(addEntry(['steps', 4], route[4]!, 'endpoints', '')).toEqual([{ op: 'add', path: ['steps', 4, 'endpoints'], value: { value: '' } }]);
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
    expect(insertPlace(drawn, ['steps', 2], en)).toBe('After the step Route');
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
