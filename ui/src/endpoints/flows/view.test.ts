import { readdirSync, readFileSync } from 'node:fs';
import { createServer, request, type Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { join } from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { stringify } from 'yaml';
import { workingFolderWrites } from '../../../server/workingFolder';
import { flowFiles, type FlowFile } from '../files/flowFiles';
import { BUILT_IN, type StepType } from './steps';
import type { FlowContext, FlowNode, FlowView, Path, StepField, ValueField } from './types';
import type { RetryCondition } from '../api';
import { MAX_NODES, onLine, pointer, problemPlace, view } from './view';
import { cutCondition } from './ways';
import { textsIn } from '../../language';
import { DIRECT_FORMS, HTTP_FORMS, NAMES, SFTP_FORMS } from '../fake/forms';

const en = textsIn('en');

const repo = join(__dirname, '..', '..', '..', '..');
const fixtures = join(__dirname, 'fixtures');

/** The step types of the node's own modules, with the settings each one describes. */
const moduleSteps: FlowContext['steps'] = [
  { type: 'jq', configSchema: { type: 'object', required: ['filter'], properties: { filter: { type: 'string', minLength: 1 }, maxRecursionDepth: { type: 'integer', minimum: 1, maximum: 4194304 } } } },
  { type: 'mapping', configSchema: { type: 'object', required: ['mapping'], additionalProperties: false, properties: { mapping: { type: 'string', minLength: 1 } } } },
  { type: 'xsd', configSchema: { type: 'object', required: ['schema'], properties: { schema: { type: 'string', minLength: 1 } } } },
  { type: 'xslt', configSchema: { type: 'object', required: ['stylesheet'], properties: { stylesheet: { type: 'string', minLength: 1 } } } },
];

/** Where the node takes requests, as far as it names the platform's adapters. */
const NAMING = { environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, names: NAMES };

/** The demo package's endpoints and flows, as the development server gives them for a flow of the demo, and the platform's adapters' names. */
const demo: FlowContext = {
  endpoints: [
    { id: 'http-in', path: 'demo/endpoints/http-in.yaml', scheme: 'http', direction: 'in' },
    { id: 'order-partner-call', path: 'demo/endpoints/order-partner-call.yaml', scheme: 'direct', direction: 'out', address: '/orders/partner' },
    { id: 'partner-domestic', path: 'demo/endpoints/partner-domestic.yaml', scheme: 'http', direction: 'out' },
    { id: 'partner-foreign', path: 'demo/endpoints/partner-foreign.yaml', scheme: 'http', direction: 'out' },
  ],
  flows: [
    { path: 'demo/flows/invoice-sync.yaml', id: 'invoice-sync', mode: 'sync' },
    { path: 'demo/flows/order-partner.yaml', id: 'order-partner', title: 'Order to partner', mode: 'sync', address: '/orders/partner' },
  ],
  partial: false,
  steps: moduleSteps,
  ingress: NAMING,
};

/** The view as a golden file holds it: each node on one line, so that a change shows where it is. */
const golden = (v: FlowView) =>
  [
    `readable: ${v.readable}`,
    'nodes:',
    ...v.nodes.map(
      (n) =>
        `  ${JSON.stringify({
          ...n,
          form: n.form === undefined ? undefined : { path: n.form.path, fields: n.form.settings.fields.map((f) => f.name), missing: n.form.missing },
          line: n.line === undefined ? undefined : { adapter: n.line.adapter, at: n.line.at, fields: n.line.form.settings.fields.map((f) => f.name) },
        })}`,
    ),
    'edges:',
    ...v.edges.map((e) => `  ${JSON.stringify(e)}`),
    'problems:',
    ...v.problems.map((p) => `  ${JSON.stringify(p)}`),
    '',
  ].join('\n');

describe('view of the flows under examples', () => {
  // the webhook plugin's adapter names itself too
  const EXAMPLE_NAMES = new Map([...NAMES, ['webhook', { title: 'Webhook', titleKey: 'webhook.title' }]]);
  let server: Server;
  let base: string;

  beforeAll(async () => {
    const middleware = flowFiles({ workspace: join(repo, 'examples'), editable: false, origins: ['http://localhost:5173'], writes: workingFolderWrites() });
    server = createServer((req, res) => middleware(req, res, () => res.writeHead(404).end()));
    await new Promise<void>((done) => server.listen(0, '127.0.0.1', done));
    base = `http://127.0.0.1:${(server.address() as AddressInfo).port}/files/flows`;
  });

  afterAll(() => new Promise<void>((done) => server.close(() => done())));

  const get = (url: string) =>
    new Promise<unknown>((done, failed) => {
      request(url, { headers: { 'sec-fetch-site': 'same-origin' } }, (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (c: Buffer) => chunks.push(c));
        res.on('end', () => done(JSON.parse(Buffer.concat(chunks).toString('utf8'))));
      })
        .on('error', failed)
        .end();
    });

  it('draws every flow as its golden view says, with no problem', async () => {
    const { items } = (await get(base)) as { items: { path: string; id?: string }[] };
    expect(items.map((i) => i.path)).toEqual([
      'demo/flows/invoice-async.yaml',
      'demo/flows/invoice-sync.yaml',
      'demo/flows/order-jq.yaml',
      'demo/flows/order-partner.yaml',
      'demo/flows/sftp-invoice.yaml',
      'demo/greeting/greet.yaml',
      'webhook-plugin/package/flows/relay.yaml',
    ]);
    for (const item of items) {
      const file = (await get(`${base}/${item.path}`)) as FlowFile;
      const drawn = view(file.text, { ...file.context, steps: moduleSteps, ingress: { ...NAMING, names: EXAMPLE_NAMES } }, en);
      expect(drawn.problems, item.path).toEqual([]);
      await expect(golden(drawn)).toMatchFileSnapshot(join('golden', `${item.path.split('/').at(-1)!.replace(/\.ya?ml$/, '')}.txt`));
    }
  });
});

describe('view of awkward files', () => {
  const names = readdirSync(fixtures).filter((f) => f.endsWith('.yaml'));

  it.each(names)('draws %s as its golden view says', async (name) => {
    const drawn = view(readFileSync(join(fixtures, name), 'utf8'), demo, en);
    await expect(golden(drawn)).toMatchFileSnapshot(join('golden', name.replace('.yaml', '.txt')));
  });

  it('gives the same view of a file with CRLF line ends', () => {
    const text = readFileSync(join(fixtures, 'comments.yaml'), 'utf8');
    expect(view(text.replaceAll('\n', '\r\n'), demo, en)).toEqual(view(text, demo, en));
  });

  it('gives the same view every time', () => {
    const text = readFileSync(join(fixtures, 'processes.yaml'), 'utf8');
    expect(view(text, demo, en)).toEqual(view(text, demo, en));
  });

  it('locks what the editor cannot change, and says why', () => {
    const drawn = view(readFileSync(join(fixtures, 'anchors.yaml'), 'utf8'), demo, en);
    const locked = Object.fromEntries(drawn.nodes.filter((n) => n.locked !== undefined).map((n) => [n.id, n.locked]));
    expect(locked).toEqual({
      '/steps/0': 'The file holds an anchor (&check) here, which the editor does not change.',
      '/steps/1': 'The file holds a merge key (<<) here, which the editor does not change.',
      '/steps/2': 'The file holds a tag (!!str) here, which the editor does not change.',
    });
  });

  it('finds the problems of each awkward file, each at its path', () => {
    const problems = (name: string) => view(readFileSync(join(fixtures, name), 'utf8'), demo, en).problems;
    expect(problems('comments.yaml')).toEqual([]);
    expect(problems('anchors.yaml')).toEqual([
      { path: ['steps', 1, '<<'], message: 'the node does not merge keys: it reads << as a key of its own' },
      { path: ['steps', 1, '<<'], message: 'the node reads the alias *check as the text check, not as what &check holds' },
      { path: ['steps', 1], message: 'a step is a mapping with a text type' },
    ]);
    expect(view(readFileSync(join(fixtures, 'one-line.yaml'), 'utf8'), demo, en).readOnly).toBe('the steps of the flow are written on one line ([ … ])');
    expect(view(readFileSync(join(fixtures, 'comments.yaml'), 'utf8'), demo, en).readOnly).toBeUndefined();
    expect(problems('one-line.yaml')).toEqual([
      { path: ['steps'], message: 'the list is written on one line ([ … ]): the editor shows this flow read-only', warning: true },
    ]);
    expect(problems('unknown.yaml')).toEqual([
      { path: ['steps', 1, 'extra'], message: 'no such setting' },
      { path: ['steps', 2, 'type'], message: 'the node serves no step of the type sign', warning: true },
      { path: ['steps', 4, 'endpoint'], message: "'nowhere' names no endpoint of the package" },
    ]);
    expect(problems('values.yaml')).toEqual([
      { path: ['limits', 'maxBodyBytes'], message: 'the node reads 1_000 otherwise than the editor: write it in quotes' },
      { path: ['limits', 'maxInFlight'], message: 'the node reads 0o17 otherwise than the editor: write it in quotes' },
      { path: ['steps', 1, 'schema'], message: 'the key schema is used twice in one mapping' },
    ]);
    expect(problems('processes.yaml')).toEqual([]);
  });

  it('shows above the choices of a to by prop the expression the setProp before it sets the prop to, and labels no choice', () => {
    const drawn = view(readFileSync(join(fixtures, 'processes.yaml'), 'utf8'), demo, en);
    // the expression is cut as a condition that names a way is: at most 100 characters
    expect(drawn.nodes.find((n) => n.id === '/steps/2')?.detail).toBe("PARTNER = if (/Invoice/Currency = 'CZK') then 'domestic' else if (/Invoice/Currency = 'EUR') then 'euro' else…");
    expect(drawn.nodes.find((n) => n.id === '/steps/2')?.above).toBe(drawn.nodes.find((n) => n.id === '/steps/2')?.detail);
    expect(drawn.edges.filter((e) => e.kind === 'choice').map((e) => e.label)).toEqual(['domestic', 'foreign', 'spare']);
  });

  it('counts the paths of ids a process step runs under, and frames what a split in a process repeats', () => {
    const drawn = view(readFileSync(join(fixtures, 'processes.yaml'), 'utf8'), demo, en);
    const byId = new Map(drawn.nodes.map((n) => [n.id, n]));
    expect(byId.get('/processes/lines/steps/1')).toMatchObject({ runs: 2, runsAs: ['a00001/a00007/a00009', 'a00004/a00007/a00009'] });
    expect(byId.get('/processes/enrich/steps/0')).toMatchObject({ runs: 2, runsAs: ['a00001/a00006', 'a00004/a00006'] });
    expect(byId.get('/steps/2')).toMatchObject({ runs: 1, runsAs: ['a00003'] });
    expect(byId.get('/processes/spare/steps/0')).toMatchObject({ runs: 0, runsAs: [] });
    expect(byId.get('/steps/0#each')).toMatchObject({ kind: 'group', label: 'each part of /Invoice/Line' });
    expect(byId.get('/steps/4#calls')).toMatchObject({ kind: 'flow', label: 'Order to partner', opens: { flow: 'demo/flows/order-partner.yaml' } });
  });

  it('warns, and does not refuse, what is not found in a working folder read in part', () => {
    const drawn = view(readFileSync(join(fixtures, 'unknown.yaml'), 'utf8'), { ...demo, partial: true }, en);
    expect(drawn.problems).toContainEqual({ path: ['steps', 4, 'endpoint'], message: "'nowhere' names no endpoint of the package: not found in the working folder", warning: true });
  });

  it('shows the steps of modules undescribed when the node cannot say what it serves', () => {
    const drawn = view(readFileSync(join(fixtures, 'comments.yaml'), 'utf8'), { ...demo, steps: { missing: 'the node is not running' } }, en);
    expect(drawn.nodes.find((n) => n.id === '/steps/0')?.form?.missing).toBe("The node's step types could not be read: the node is not running");
    expect(drawn.problems).toEqual([]);
  });
});

describe('view of a file it cannot draw', () => {
  it('is not readable, with the reason', () => {
    expect(view('kind: flow\nid: [unclosed\n', demo, en)).toMatchObject({ readable: false, nodes: [], problems: [{ path: [], message: expect.stringContaining('the file is not YAML') }] });
    expect(view('kind: flow\nid: x\nsteps: {}\n', demo, en)).toMatchObject({ readable: false, problems: [{ path: [], message: 'the flow has no list of steps under steps' }] });
    expect(view('kind: endpoint\nid: x\n', demo, en)).toMatchObject({ readable: false, problems: [{ path: [], message: 'the file is not a flow' }] });
  });

  it(`draws no flow of more than ${MAX_NODES} nodes`, () => {
    const steps = Array.from({ length: MAX_NODES }, (_, i) => ({ type: 'xsd', id: `s${String(i).padStart(5, '0')}`, name: `s${i}`, schema: 'flows/invoice.xsd' }));
    const drawn = view(stringify({ schemaVersion: 1, kind: 'flow', title: 'Big', id: 'big', version: '0.1.0', from: { endpoint: 'http-in' }, delivery: { mode: 'sync' }, limits: { maxBodyBytes: 1024 }, steps }), demo, en);
    expect(drawn).toMatchObject({ readable: false, nodes: [], problems: [{ path: [], message: `the flow would be drawn with ${MAX_NODES + 2} nodes, more than the ${MAX_NODES} the editor draws` }] });
  });

  it('draws a file of another schemaVersion, with the problem', () => {
    const drawn = view('schemaVersion: 3\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - type: to\n    id: a00003\n    endpoint: partner-domestic\n', demo, en);
    expect(drawn.readable).toBe(true);
    expect(drawn.problems).toEqual([{ path: ['schemaVersion'], message: 'schemaVersion is 3, not 1 or 2: the editor shows this flow read-only' }]);
    expect(drawn.readOnly).toBe('schemaVersion is 3, not 1 or 2');
  });

  it('draws a flow of schemaVersion 2 to be edited, its sender and receivers by adapter and connection, with no problem', () => {
    const drawn = view(readFileSync(join(fixtures, 'named.yaml'), 'utf8'), demo, en);
    expect(drawn.problems).toEqual([]);
    expect(drawn.readOnly).toBeUndefined();
    const at = (id: string) => drawn.nodes.find((n) => n.id === id);
    expect(at('/from')).toMatchObject({ label: 'A connection not read', detail: 'SFTP' });
    expect(at('/from')).not.toHaveProperty('opens');
    expect(at('/steps/1')).toMatchObject({ label: 'partner', detail: 'A connection not read · HTTP' });
    expect(at('/steps/1')!.form!.settings.fields.map((f) => f.name)).toEqual(['adapter', 'connection', 'settings', 'maxReplyBytes']);
    expect(at('/steps/2')).toMatchObject({ label: 'order', detail: 'Direct call · /orders/partner' });
    expect(at('/steps/2#calls')).toMatchObject({ kind: 'flow', label: 'Order to partner', opens: { flow: 'demo/flows/order-partner.yaml' } });
    const flowFields = drawn.settings!.settings.fields.map((f) => f.name);
    expect(flowFields).toEqual(expect.arrayContaining(['from.adapter', 'from.connection', 'from.settings', 'from.schedule.every']));
    expect(flowFields).not.toContain('from.endpoint');
  });

  it('draws a sender of schemaVersion 2 without a connection by its adapter and address, and finds what is wrong in it', () => {
    const flow = (from: string, to: string) =>
      `schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: ${from}\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - ${to}\n`;
    const direct = view(flow('{ adapter: direct, settings: { address: /orders } }', '{ type: to, id: a00013, adapter: http, connection: acme/erp/rest }'), demo, en);
    expect(direct.problems).toEqual([]);
    expect(direct.nodes.find((n) => n.id === '/from')).toMatchObject({ label: 'Direct call', detail: 'Direct call · /orders' });
    const wrong = view(flow('{ connection: Billing }', '{ type: to, id: a00014, connection: acme/erp/rest }'), demo, en);
    expect(wrong.problems.map((p) => pointer(p.path))).toEqual(['/from/adapter', '/from/connection', '/steps/0/adapter']);
  });

  it("requires a sender's schedule exactly when the node says its adapter receives in rounds", () => {
    const flow = (from: string) =>
      `schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: ${from}\ndelivery: { mode: at-most-once }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - { type: to, id: a00015, adapter: http, connection: acme/erp/rest }\n`;
    const names = new Map([...NAMES, ['tick', { title: 'Tick', titleKey: 'tick.title' }], ['feed', { title: null, titleKey: null }]]);
    const ingress = { names, environment: 'dev', httpOrigin: null, prefixes: {}, modes: { tick: 'rounds', feed: 'connection', http: 'listens', legacy: null } as const };
    const problems = (from: string, context: FlowContext = { ...demo, ingress }) => view(flow(from), context, en).problems;
    expect(problems('{ adapter: tick, connection: acme/erp/inbox }')).toEqual([{ path: ['from', 'schedule', 'every'], message: "the adapter 'Tick' receives in rounds: give the sender a schedule" }]);
    expect(problems('{ adapter: tick, connection: acme/erp/inbox, schedule: { every: soon } }').map((p) => pointer(p.path))).toEqual(['/from/schedule/every']);
    expect(problems('{ adapter: tick, connection: acme/erp/inbox, schedule: { every: 30s } }')).toEqual([]);
    expect(problems('{ adapter: feed, connection: acme/erp/inbox, schedule: { every: 30s } }')).toEqual([
      { path: ['from', 'schedule'], message: "the adapter 'An adapter without a name' does not receive in rounds: only a sender whose adapter does takes a schedule" },
    ]);
    expect(problems('{ adapter: http, schedule: { every: 30s } }').map((p) => pointer(p.path))).toEqual(['/from/schedule']);
    expect(problems('{ adapter: feed, connection: acme/erp/inbox }')).toEqual([]);
    expect(problems('{ adapter: legacy, connection: acme/erp/inbox, schedule: { every: 30s } }').map((p) => pointer(p.path)), 'a component that does not tell how it receives')
      .toEqual(['/from/schedule']);
    expect(problems('{ adapter: legacy, connection: acme/erp/inbox }')).toEqual([]);
    expect(problems('{ adapter: other, connection: acme/erp/inbox, schedule: { every: 30s } }'), 'an adapter the node does not name').toEqual([]);
    expect(problems('{ adapter: tick, connection: acme/erp/inbox }', demo), 'without the node').toEqual([]);
  });

  it("shows the sender's schedule unless the node says its adapter does not receive in rounds and the flow sets none", () => {
    const flow = (from: string) =>
      `schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: ${from}\ndelivery: { mode: at-most-once }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - { type: to, id: a00016, adapter: http, connection: acme/erp/rest }\n`;
    const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: { tick: 'rounds', http: 'listens' } as const };
    const every = (from: string, context: FlowContext = { ...demo, ingress }) =>
      view(flow(from), context, en).nodes.find((n) => n.id === '/from')!.line!.form.settings.fields.find((f) => f.name === 'from.schedule.every');
    expect(every('{ adapter: tick }')).toMatchObject({ type: 'text', label: { id: 'flows.field.flow.fromScheduleEvery' } });
    expect(every('{ adapter: tick }')).not.toHaveProperty('hidden');
    expect(every('{ adapter: http }')).toMatchObject({ hidden: true });
    expect(every('{ adapter: http, schedule: { every: 30s } }'), 'a schedule set is shown to be taken out').not.toHaveProperty('hidden');
    expect(every('{ adapter: other }'), 'an adapter the node does not name').not.toHaveProperty('hidden');
    expect(every('{ adapter: http }', demo), 'without the node').not.toHaveProperty('hidden');
    // a schedule written by its times is kept as the file holds it: a period beside its times would be refused
    expect(every("{ adapter: tick, schedule: { at: ['06:00'], zone: Europe/Prague } }"), 'a schedule by its times').toMatchObject({ hidden: true });
    expect(every("{ adapter: tick, schedule: { at: ['06:00'], zone: Europe/Prague } }", demo), 'a schedule by its times, without the node').toMatchObject({ hidden: true });
  });

  it("offers the environment's connections by name, each with its state in the environment, and names one it lacks in words, never by its key", () => {
    const flow = (to: string) =>
      `schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { adapter: sftp, connection: billing/sftp }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - { type: to, id: a00040, name: a, adapter: http, connection: ${to} }\n`;
    const systems = [
      { key: 'acme/erp', name: 'ERP', party: { key: 'acme', name: 'ACME' }, connections: [{ key: 'acme/erp/rest', name: 'Invoices', adapter: 'http', state: 'set' }] },
      { key: 'shop', name: 'Shop', party: null, connections: [{ key: 'shop/rest', name: 'Orders', adapter: 'http', state: 'stopped' }, { key: 'shop/old', name: 'Old API', adapter: 'http', state: 'gone' }] },
      { key: 'crm', name: null, party: null, connections: [{ key: 'crm/api', name: null, adapter: 'http', state: 'missing' }] },
      { key: 'billing', name: 'Billing', party: null, connections: [{ key: 'billing/sftp', name: 'Outbox', adapter: 'sftp', state: 'mocked' }] },
    ];
    type Pick = StepField & { choices: string[]; choiceLabels: Record<string, string>; choiceNotes?: Record<string, string>; pick: object };
    const connection = (drawn: FlowView, id: string | null, name = 'connection') =>
      drawn.nodes.find((n) => n.id === (id ?? '/from'))!.line!.form.settings.fields.find((f) => f.name === name) as Pick;
    const drawn = view(flow('acme/erp/rest'), { ...demo, systems }, en);
    const http = connection(drawn, '/steps/0');
    expect(http.choices.map((c) => http.choiceLabels[c])).toEqual(['ERP (ACME) › Invoices', 'Not set in this environment › Not set in this environment', 'Shop › Old API', 'Shop › Orders']);
    expect(http.choices.map((c) => http.choiceNotes![c])).toEqual(['Set in this environment', 'Not set in this environment', undefined, 'Stopped in this environment']);
    const sender = connection(drawn, null, 'from.connection');
    expect(sender.choices.map((c) => [sender.choiceLabels[c], sender.choiceNotes![c]])).toEqual([['Billing › Outbox', 'Mocked in this environment']]);
    expect(drawn.nodes.find((n) => n.id === '/from')).toMatchObject({ label: 'Billing › Outbox' });
    // a connection the environment lacks: marked in words on the canvas and in the form, with no key and no problem
    const lacking = view(flow('globex/erp/rest'), { ...demo, systems }, en);
    expect(lacking.problems).toEqual([]);
    expect(lacking.nodes.find((n) => n.id === '/steps/0')).toMatchObject({ detail: 'A connection this environment lacks · HTTP', connection: 'A connection this environment lacks' });
    expect(connection(lacking, '/steps/0').choiceLabels['globex/erp/rest']).toBe('A connection this environment lacks');
    // while the connections are read, and once they could not be, a connection is one not read
    for (const context of [demo, { ...demo, systems: { missing: 'no node' } }]) {
      const unread = view(flow('acme/erp/rest'), context, en);
      expect(unread.nodes.find((n) => n.id === '/steps/0')).toMatchObject({ detail: 'A connection not read · HTTP' });
      expect(unread.nodes.find((n) => n.id === '/from')).toMatchObject({ label: 'A connection not read' });
      expect(connection(unread, '/steps/0').choiceLabels).toEqual({ 'acme/erp/rest': 'A connection not read' });
    }
    for (const drawn of [lacking, view(flow('globex/erp/rest'), demo, en)]) {
      const shown = drawn.nodes.flatMap((n) => [n.label, n.detail, n.connection]).join(' ');
      expect(shown).not.toMatch(/globex|billing|acme|\//);
    }
  });

  it('finds a connection of another adapter, and an adapter that does not connect in the way the flow uses it', () => {
    const flow = (from: string, to: string) =>
      `schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: ${from}\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - ${to}\n`;
    const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['http', 'sftp'], out: ['direct', 'http', 'sftp'] } };
    const systems = [
      { key: 'billing', name: 'Billing', party: null, instanceName: null, connections: [{ key: 'billing/sftp', name: 'Invoice drop', adapter: 'sftp', state: 'set', flows: [] }] },
      { key: 'acme/erp', name: 'erp', party: { key: 'acme', name: 'acme' }, instanceName: null, connections: [{ key: 'acme/erp/rest', name: 'rest', adapter: 'http', state: 'set', flows: [] }] },
    ];
    const problems = (from: string, to: string, context: FlowContext = { ...demo, ingress, systems }) => view(flow(from, to), context, en).problems;
    expect(problems('{ adapter: sftp, connection: billing/sftp }', '{ type: to, id: a00017, adapter: http, connection: acme/erp/rest }')).toEqual([]);
    expect(problems('{ adapter: http, connection: billing/sftp }', '{ type: to, id: a00018, adapter: sftp, connection: acme/erp/rest }')).toEqual([
      { path: ['from', 'connection'], message: "the connection Billing › Invoice drop is one of the adapter 'SFTP', not of 'HTTP'" },
      { path: ['steps', 0, 'connection'], message: "the connection erp (acme) › rest is one of the adapter 'HTTP', not of 'SFTP'" },
    ]);
    expect(problems('{ adapter: direct, settings: { address: /x } }', '{ type: to, id: a00019, adapter: ftp }')).toEqual([
      { path: ['from', 'adapter'], message: "the adapter 'Direct call' does not receive messages: it cannot be the sender" },
      { path: ['steps', 0, 'adapter'], message: 'the node does not have this adapter' },
    ]);
    expect(problems('{ adapter: direct, settings: { address: /x } }', '{ type: to, id: a00020, adapter: ftp }', { ...demo, systems }), 'without the node').toEqual([]);
    expect(problems('{ adapter: Sftp }', '{ type: to, id: a00021, adapter: FTP }').map((p) => pointer(p.path)), 'an adapter that is no adapter name has that one problem').toEqual(['/from/adapter', '/steps/0/adapter']);
    expect(problems('{ adapter: http, connection: billing/sftp }', '{ type: to, id: a00022, adapter: sftp, connection: acme/erp/rest }', { ...demo, ingress }), 'while the connections are unread').toEqual([]);
    expect(problems('{ adapter: http, connection: elsewhere/x }', '{ type: to, id: a00023, adapter: http }'), 'a connection the environment does not hold').toEqual([]);
    const names = new Map([...NAMES, ['mail', { title: 'Mail', titleKey: 'mail.title' }]]);
    const outOnly = { ...demo, ingress: { ...ingress, adapters: { in: ['http'], out: ['http', 'mail'] }, names }, systems };
    expect(problems('{ adapter: mail }', '{ type: to, id: a00024, adapter: http, connection: acme/erp/rest }', outOnly)).toEqual([
      { path: ['from', 'adapter'], message: "the adapter 'Mail' does not receive messages: it cannot be the sender" },
    ]);
    const inOnly = { ...demo, ingress: { ...ingress, adapters: { in: ['http', 'mail'], out: ['http'] }, names }, systems };
    expect(problems('{ adapter: http }', '{ type: to, id: a00025, adapter: mail }', inOnly)).toEqual([
      { path: ['steps', 0, 'adapter'], message: "the adapter 'Mail' does not send messages: a step cannot send with it" },
    ]);
  });

  it('puts the adapter of the sender and of each send of schemaVersion 2 on its line, with the keys and the problems that line holds', () => {
    const ingress = { ...NAMING, modes: { sftp: 'rounds' as const }, adapters: { in: ['sftp'], out: ['direct', 'http'] }, forms: { http: HTTP_FORMS, sftp: SFTP_FORMS, direct: DIRECT_FORMS } };
    const text = readFileSync(join(fixtures, 'named.yaml'), 'utf8').replace('settings: { path: /invoices }', 'settings: { path: /invoices, verb: POST }');
    const drawn = view(text, { ...demo, ingress }, en);
    const at = (id: string) => drawn.nodes.find((n) => n.id === id)!;
    const fields = (form: { settings: { fields: StepField[] } }, shown: boolean) =>
      form.settings.fields.filter((f) => (f.type === 'list' || f.type === 'map' || f.hidden !== true) === shown).map((f) => f.name);
    // a send: its line holds the adapter, the connection, the adapter's settings and the largest reply, labelled by the adapter
    const send = at('/steps/1');
    expect(send.line).toMatchObject({ adapter: 'HTTP', at: [['steps', 1, 'adapter'], ['steps', 1, 'connection'], ['steps', 1, 'settings'], ['steps', 1, 'maxReplyBytes']] });
    expect(fields(send.line!.form, true)).toEqual(['adapter', 'connection', 'settings.path', 'maxReplyBytes']);
    expect(send.line!.form.strays).toEqual({ path: ['steps', 1, 'settings'], values: { verb: 'POST' } });
    expect(drawn.problems.filter((p) => onLine(send, p)).map((p) => pointer(p.path))).toEqual(['/steps/1/settings/verb']);
    // the sender: its line holds the sender's keys, which the flow's own settings keep hidden
    const sender = at('/from');
    expect(sender.line).toMatchObject({ adapter: 'SFTP', at: [['from']], form: { path: [] } });
    expect(fields(sender.line!.form, true)).toEqual(['from.adapter', 'from.connection', 'from.settings.dir', 'from.settings.glob', 'from.settings.maxFilesPerPoll', 'from.settings.minAgeMs', 'from.settings.afterSuccess', 'from.settings.errorDir', 'from.schedule.every']);
    expect(fields(drawn.settings!, true).filter((name) => name.startsWith('from'))).toEqual([]);
    expect(drawn.settings!.strays).toBeUndefined();
    expect(drawn.problems.filter((p) => onLine(sender, p)).map((p) => pointer(p.path))).toEqual(['/from/schedule/every']);
    // a flow of schemaVersion 1 names its receivers by endpoint files, which hold their adapters
    expect(view(readFileSync(join(fixtures, 'processes.yaml'), 'utf8'), demo, en).nodes.filter((n) => n.line !== undefined)).toEqual([]);
  });

  it('tells a send that hands the message over to a flow that does not reply from one that waits for the reply', () => {
    const flows = [
      { path: 'demo/flows/order-partner.yaml', id: 'order-partner', mode: 'sync' as const, address: '/orders/partner' },
      { path: 'demo/flows/archive.yaml', id: 'archive', mode: 'at-least-once' as const, address: '/archive' },
      { path: 'demo/flows/audit.yaml', id: 'audit', mode: 'at-most-once' as const, address: '/audit' },
    ];
    const named = view(
      'schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { adapter: http }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n' +
        '  - { type: to, id: a00050, name: partner, adapter: direct, settings: { address: /orders/partner } }\n' +
        '  - { type: to, id: a00051, name: archive, adapter: direct, settings: { address: /archive } }\n' +
        '  - { type: to, id: a00052, name: audit, adapter: direct, settings: { address: /audit } }\n' +
        '  - { type: to, id: a00053, name: erp, adapter: http, connection: acme/erp/rest }\n',
      { ...demo, flows },
      en,
    );
    expect(named.nodes.filter((n) => n.kind === 'step').map((n) => [n.label, n.handsOver ?? false])).toEqual([['partner', false], ['archive', true], ['audit', true], ['erp', false]]);
    const endpoints = [...demo.endpoints, { id: 'archive-call', path: 'demo/endpoints/archive-call.yaml', scheme: 'direct', direction: 'out' as const, address: '/archive' }];
    const old = view(
      'schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n' +
        '  - { type: to, id: a00054, name: call, endpoint: order-partner-call }\n' +
        '  - { type: to, id: a00055, name: archive, byProp: WHERE, endpoints: { keep: archive-call, send: partner-domestic } }\n',
      { ...demo, endpoints, flows },
      en,
    );
    expect(old.nodes.filter((n) => n.kind === 'step' || n.kind === 'destination').map((n) => [n.label, n.handsOver ?? false])).toEqual([
      ['call', false],
      ['archive', false],
      ['archive-call', true],
      ['partner-domestic', false],
    ]);
  });

  it('draws a call of schemaVersion 2 to an address no flow serves, with the problem', () => {
    const text = 'schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { adapter: http }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - { type: to, id: a00041, adapter: direct, settings: { address: /nowhere } }\n';
    const drawn = view(text, demo, en);
    expect(drawn.problems).toEqual([{ path: ['steps', 0, 'settings', 'address'], message: 'no flow serves the direct address /nowhere' }]);
    // the address is the adapter's setting: its problem marks the line to the receiver, not the step
    expect(onLine(drawn.nodes.find((n) => n.id === '/steps/0')!, drawn.problems[0]!)).toBe(true);
  });

  it('draws a step that is no mapping in its place, locked', () => {
    const drawn = view('schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - just text\n', demo, en);
    expect(drawn.problems).toEqual([{ path: ['steps', 0], message: 'a step is a mapping with a text type' }]);
    expect(drawn.nodes.find((n) => n.id === '/steps/0')).toMatchObject({ label: 'step 1', locked: expect.stringContaining('no mapping') });
  });

  it.each([
    ['', 'is required'],
    ["title: ' Orders'\n", 'the title starts or ends with a space'],
    ['title: "Orders\\u200Bin"\n', 'the title holds a control or format character'],
    [`title: ${'x'.repeat(101)}\n`, 'the title is longer than 100 characters'],
  ])('draws a flow whose title is %j, with the problem at its title', (title, message) => {
    const drawn = view(`schemaVersion: 1\nkind: flow\n${title}id: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - type: to\n    id: a00004\n    endpoint: partner-domestic\n`, demo, en);
    expect(drawn.readable).toBe(true);
    expect(drawn.problems).toEqual([{ path: ['title'], message }]);
  });
});

describe('the rules of names and processes, shared with the node', () => {
  const file = join(repo, 'platform', 'core', 'src', 'test', 'resources', 'dev', 'rail8', 'core', 'flow', 'flow-rule-cases.json');
  const { cases, cuts, forks } = JSON.parse(readFileSync(file, 'utf8')) as {
    cases: { name: string; steps: unknown[]; processes?: Record<string, unknown>; problems: { path: (string | number)[]; message: string }[]; run?: string[] }[];
    cuts: { name: string; condition: string; cut: string }[];
    forks: {
      name: string;
      steps: unknown[];
      processes?: Record<string, unknown>;
      send: (string | number)[];
      choices: Record<string, 'never' | { set: string } | { when: string[]; otherwise: boolean }>;
      uncovered: string[];
      shown?: string;
      notice: boolean;
    }[];
  };
  const context: FlowContext = {
    endpoints: [{ id: 'in', path: 'p/endpoints/in.yaml', scheme: 'http', direction: 'in' }],
    flows: [],
    steps: [{ type: 'xsd', configSchema: { type: 'object', required: ['schema'], properties: { schema: { type: 'string' } } } }],
  };

  it.each(cases)('$name', ({ steps, processes, problems }) => {
    const text = stringify({ schemaVersion: 1, kind: 'flow', title: 'Cases', id: 'cases', version: '0.1.0', from: { endpoint: 'in' }, delivery: { mode: 'sync' }, limits: { maxBodyBytes: 1024 }, steps, ...(processes === undefined ? {} : { processes }) });
    const order = (p: { path: readonly (string | number)[] }) => pointer(p.path);
    const found = view(text, context, en).problems.filter((p) => p.warning !== true);
    expect([...found].sort((a, b) => order(a).localeCompare(order(b)))).toEqual([...problems].sort((a, b) => order(a).localeCompare(order(b))));
  });

  it('leaves to the node the numbering, paths and labels of steps in ways, and only those', () => {
    expect(cases.filter((c) => c.run !== undefined).map((c) => c.name)).toEqual([
      'the steps of ways are numbered depth first, and a way adds no element to a path',
      'a process in a way runs at its place, and a router in a process called twice has a path for each call',
      'a router nests in a way',
    ]);
  });

  it.each(cuts)('cuts a condition: $name', ({ condition, cut }) => {
    expect(cutCondition(condition)).toBe(cut);
  });

  it.each(forks)('labels a fork: $name', ({ steps, processes, send, choices, uncovered, shown, notice }) => {
    const receivers = steps.flatMap((s) => (typeof s === 'object' && s !== null && 'endpoints' in s ? Object.values(s.endpoints as Record<string, string>) : []));
    const endpoints = [...context.endpoints, ...receivers.map((id) => ({ id, path: `p/endpoints/${id}.yaml`, scheme: 'http', direction: 'out' as const }))];
    const text = stringify({ schemaVersion: 1, kind: 'flow', title: 'Forks', id: 'forks', version: '0.1.0', from: { endpoint: 'in' }, delivery: { mode: 'sync' }, limits: { maxBodyBytes: 1024 }, steps, ...(processes === undefined ? {} : { processes }) });
    const drawn = view(text, { ...context, endpoints }, en);
    expect(drawn.problems.filter((p) => p.warning !== true && pointer(p.path) !== pointer([...send, 'endpoints']))).toEqual([]);
    const at = pointer(send);
    const to = steps[send.at(-1) as number] as { byProp: string; endpoints: Record<string, string> };
    // each receiver's edge: its key, and what the file makes certain of it, in the words of the view
    const words = (key: string) => {
      const choice = choices[key];
      if (choice === undefined) return key;
      if (choice === 'never') return `${key} · never taken`;
      if ('set' in choice) return `${key} · set by ${choice.set}`;
      const when = en.intl.formatList(choice.when, { type: 'disjunction' });
      return choice.when.length === 0 ? `${key} · otherwise` : choice.otherwise ? `${key} · when ${when}, otherwise` : `${key} · when ${when}`;
    };
    expect(drawn.edges.filter((e) => e.source === at && e.kind === 'choice').map((e) => e.label)).toEqual(Object.keys(to.endpoints).map(words));
    const covered = drawn.problems.filter((p) => pointer(p.path) === pointer([...send, 'endpoints'])).map((p) => / to (.*), which no entry of endpoints covers$/.exec(p.message)?.[1]);
    expect(covered).toEqual(uncovered);
    expect(drawn.nodes.find((n) => n.id === at)?.above).toBe(shown);
    expect(drawn.nodes.find((n) => n.id === at)?.detail).toBe(shown ?? `by ${to.byProp}`);
    const noted = drawn.problems.filter((p) => p.warning === true && pointer(p.path) === pointer([...send, 'byProp']));
    expect(noted).toEqual(notice ? [{ path: [...send, 'byProp'], message: `no step of this flow sets ${to.byProp}: a Set prop step before the send sets it`, warning: true }] : []);
  });
});

describe('a route with ways', () => {
  const text = [
    'schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n',
    '  - type: route\n    id: r00001\n    routes:\n',
    '      - id: w00001\n        when: /a\n        steps:\n          - { type: to, id: a00001, endpoint: partner-domestic }\n',
    '      - id: w00002\n        when: /b\n        steps: []\n',
    '  - { type: to, id: a00002, endpoint: partner-domestic }\n',
  ].join('');

  it('is judged by the rules of ways, and its ways and their steps are drawn', () => {
    const drawn = view(text, demo, en);
    expect(drawn.problems).toEqual([]);
    expect(drawn.readOnly).toBeUndefined();
    expect(drawn.nodes.filter((n) => n.kind === 'step').map((n) => n.id)).toEqual(['/steps/0', '/steps/0/routes/0/steps/0', '/steps/1']);
  });

  const head = 'schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\n';
  const long = "/Invoice/Buyer/Address/Country = 'DE'\n  or /Invoice/Buyer/Address/Country = 'AT'\n  or /Invoice/Buyer/Address/Country = 'CH'";
  /** A router named By currency: a named way, an unnamed way with a long condition, and an unnamed otherwise; then a send. */
  const forked = `${head}steps:
  - type: route
    id: r00001
    name: By currency
    routes:
      - id: w00001
        name: Domestic
        when: "/Invoice/Currency = 'CZK'"
        steps:
          - { type: xsd, id: a00001, schema: flows/invoice.xsd }
          - { type: to, id: a00002, endpoint: partner-domestic }
      - id: w00002
        when: ${JSON.stringify(long)}
        steps:
          - { type: to, id: a00003, endpoint: partner-foreign }
    otherwise:
      id: w00003
      steps:
        - { type: xsd, id: a00004, schema: flows/invoice.xsd }
  - { type: to, id: a00005, endpoint: partner-domestic }
`;

  it('draws a fork below the router: a column per way in order, then the otherwise, each entered by its name, else its cut condition, else Otherwise', async () => {
    const drawn = view(forked, demo, en);
    expect(drawn.problems).toEqual([]);
    await expect(golden(drawn)).toMatchFileSnapshot(join('golden', 'ways.txt'));
    expect(drawn.nodes.find((n) => n.id === '/steps/0')).toMatchObject({ label: 'By currency', type: 'route' });
    const entered = drawn.edges.filter((e) => e.source === '/steps/0');
    expect(entered).toEqual([
      { id: '/steps/0->/steps/0/routes/0/steps/0', source: '/steps/0', target: '/steps/0/routes/0/steps/0', kind: 'choice', label: 'Domestic', insertAt: ['steps', 0, 'routes', 0, 'steps', 0] },
      { id: '/steps/0->/steps/0/routes/1/steps/0', source: '/steps/0', target: '/steps/0/routes/1/steps/0', kind: 'choice', label: cutCondition(long), insertAt: ['steps', 0, 'routes', 1, 'steps', 0] },
      { id: '/steps/0->/steps/0/otherwise/steps/0', source: '/steps/0', target: '/steps/0/otherwise/steps/0', kind: 'choice', label: 'Otherwise', insertAt: ['steps', 0, 'otherwise', 'steps', 0] },
    ]);
    expect(cutCondition(long)).toHaveLength(100);
    const x = (id: string) => drawn.nodes.find((n) => n.id === id)!.x;
    expect(x('/steps/0/routes/0/steps/0')).toBeLessThan(x('/steps/0/routes/1/steps/0'));
    expect(x('/steps/0/routes/1/steps/0')).toBeLessThan(x('/steps/0/otherwise/steps/0'));
  });

  it('joins the columns at one point before the step after the router: each adding at the end of its way, the point after the router', () => {
    const drawn = view(forked, demo, en);
    expect(drawn.edges.filter((e) => e.target === '/steps/0#join')).toEqual([
      { id: '/steps/0/routes/0/steps/1->/steps/0#join', source: '/steps/0/routes/0/steps/1', target: '/steps/0#join', kind: 'join', insertAt: ['steps', 0, 'routes', 0, 'steps', 2] },
      { id: '/steps/0/routes/1/steps/0->/steps/0#join', source: '/steps/0/routes/1/steps/0', target: '/steps/0#join', kind: 'join', insertAt: ['steps', 0, 'routes', 1, 'steps', 1] },
      { id: '/steps/0/otherwise/steps/0->/steps/0#join', source: '/steps/0/otherwise/steps/0', target: '/steps/0#join', kind: 'join', insertAt: ['steps', 0, 'otherwise', 'steps', 1] },
    ]);
    expect(drawn.edges.filter((e) => e.target === '/steps/1')).toEqual([
      { id: '/steps/0#join->/steps/1', source: '/steps/0#join', target: '/steps/1', kind: 'next', insertAt: ['steps', 1] },
    ]);
    const at = (id: string) => drawn.nodes.find((n) => n.id === id)!;
    const point = at('/steps/0#join');
    expect(point).toMatchObject({ kind: 'join', path: ['steps', 0] });
    // on the line of the router, below every column and above the step after it
    const centre = (n: FlowNode) => n.x + n.width / 2;
    expect(centre(point)).toBe(centre(at('/steps/0')));
    for (const id of ['/steps/0/routes/0/steps/1', '/steps/0/routes/1/steps/0', '/steps/0/otherwise/steps/0']) expect(point.y).toBeGreaterThan(at(id).y + at(id).height);
    expect(point.y + point.height).toBeLessThan(at('/steps/1').y);
    expect(drawn.nodes.filter((n) => n.kind === 'end').map((n) => n.id)).toEqual(['/steps#end']);
  });

  it('joins the columns of a router last in its list where that list goes on: the end of the flow, back to the call, the step after the outer router', () => {
    const last = view(forked.replace('  - { type: to, id: a00005, endpoint: partner-domestic }\n', ''), demo, en);
    expect(last.problems).toEqual([]);
    expect(last.edges.filter((e) => e.target === '/steps#end').map((e) => e.source)).toEqual(['/steps/0/routes/0/steps/1', '/steps/0/routes/1/steps/0', '/steps/0/otherwise/steps/0']);

    const called = view(`${head}steps:\n  - { type: process, id: c00001, process: p }\nprocesses:\n  p:\n    steps:\n      - type: route\n        id: r00001\n        routes:\n          - { id: w00001, when: /a, steps: [{ type: to, id: a00001, endpoint: partner-domestic }] }\n        otherwise: { id: w00002, steps: [{ type: to, id: a00002, endpoint: partner-foreign }] }\n`, demo, en);
    expect(called.problems.filter((p) => p.warning !== true)).toEqual([]);
    expect(called.edges.filter((e) => e.target === '/processes/p/steps#end').map((e) => e.source)).toEqual(['/processes/p/steps/0/routes/0/steps/0', '/processes/p/steps/0/otherwise/steps/0']);

    const nested = view(`${head}steps:
  - type: route
    id: r00001
    routes:
      - id: w00001
        name: Foreign
        when: /a
        steps:
          - type: route
            id: r00002
            name: By region
            routes:
              - { id: w00002, name: North, when: /b, steps: [{ type: to, id: a00001, endpoint: partner-foreign }] }
            otherwise: { id: w00003, steps: [{ type: to, id: a00002, endpoint: partner-domestic }] }
    otherwise: { id: w00004, steps: [{ type: xsd, id: a00003, schema: flows/invoice.xsd }] }
  - { type: to, id: a00004, endpoint: partner-domestic }
`, demo, en);
    expect(nested.problems.filter((p) => p.warning !== true)).toEqual([]);
    expect(nested.edges.filter((e) => e.source === '/steps/0/routes/0/steps/0').map((e) => [e.target, e.label])).toEqual([
      ['/steps/0/routes/0/steps/0/routes/0/steps/0', 'North'],
      ['/steps/0/routes/0/steps/0/otherwise/steps/0', 'Otherwise'],
    ]);
    expect(nested.nodes.map((n) => n.id)).not.toContain('/steps/0/routes/0/steps/0#join');
    expect(nested.edges.filter((e) => e.target === '/steps/0#join').map((e) => [e.source, e.insertAt])).toEqual([
      ['/steps/0/routes/0/steps/0/routes/0/steps/0', ['steps', 0, 'routes', 0, 'steps', 0, 'routes', 0, 'steps', 1]],
      ['/steps/0/routes/0/steps/0/otherwise/steps/0', ['steps', 0, 'routes', 0, 'steps', 0, 'otherwise', 'steps', 1]],
      ['/steps/0/otherwise/steps/0', ['steps', 0, 'otherwise', 'steps', 1]],
    ]);
  });

  it('draws a column that ends with an end to its end: no join leaves it, nor a router all of whose ways end', () => {
    const ends = view(`${head}steps:
  - type: route
    id: r00001
    routes:
      - { id: w00001, name: Test, when: /t, steps: [{ type: end, id: a00001, name: Stop }] }
      - id: w00002
        when: /n
        steps:
          - type: route
            id: r00002
            routes:
              - { id: w00003, when: /b, steps: [{ type: end, id: a00002, name: Stop too }] }
    otherwise: { id: w00004, steps: [{ type: xsd, id: a00003, schema: flows/invoice.xsd }] }
  - { type: to, id: a00004, endpoint: partner-domestic }
`, demo, en);
    expect(ends.nodes.find((n) => n.id === '/steps/0/routes/0/steps/0')).toMatchObject({ kind: 'step', type: 'end', label: 'Stop' });
    expect(ends.edges.filter((e) => e.source === '/steps/0/routes/0/steps/0' || e.source === '/steps/0/routes/1/steps/0/routes/0/steps/0')).toEqual([]);
    expect(ends.edges.filter((e) => e.target === '/steps/0#join').map((e) => e.source)).toEqual(['/steps/0/otherwise/steps/0']);
    // a flow whose last router ends in every way has no end of its own: nothing would lead into it
    const last = view(`${head}steps:
  - type: route
    id: r00001
    routes:
      - { id: w00001, name: Test, when: /t, steps: [{ type: end, id: a00001, name: Stop }] }
    otherwise: { id: w00002, steps: [{ type: end, id: a00002, name: Stop too }] }
`, demo, en);
    expect(last.nodes.map((n) => n.id)).not.toContain('/steps#end');
    expect(last.nodes.map((n) => n.id)).toContain('/steps/0/otherwise/steps/0');
  });

  it('draws an empty way as a straight edge in a column of its own, as long as the fork, with an insert point', () => {
    const empty = view(forked.replace('    otherwise:\n      id: w00003\n      steps:\n        - { type: xsd, id: a00004, schema: flows/invoice.xsd }\n', '    otherwise: { id: w00003, steps: [] }\n'), demo, en);
    expect(empty.problems).toEqual([]);
    const pass = empty.nodes.find((n) => n.id === '/steps/0/otherwise/steps#pass');
    expect(pass).toMatchObject({ kind: 'pass', path: ['steps', 0, 'otherwise', 'steps'], label: 'Otherwise' });
    expect(empty.edges.filter((e) => e.source === pass?.id || e.target === pass?.id)).toEqual([
      { id: '/steps/0->/steps/0/otherwise/steps#pass', source: '/steps/0', target: '/steps/0/otherwise/steps#pass', kind: 'choice', label: 'Otherwise', insertAt: ['steps', 0, 'otherwise', 'steps', 0] },
      { id: '/steps/0/otherwise/steps#pass->/steps/0#join', source: '/steps/0/otherwise/steps#pass', target: '/steps/0#join', kind: 'join' },
    ]);
    const at = (id: string) => empty.nodes.find((n) => n.id === id)!;
    expect(pass!.x).toBeGreaterThan(at('/steps/0/routes/1/steps/0').x);
    // from where the ways start to where the longest one ends
    expect(pass!.y).toBe(at('/steps/0/routes/0/steps/0').y);
    expect(pass!.y + pass!.height).toBe(at('/steps/0/routes/0/steps/1').y + at('/steps/0/routes/0/steps/1').height);
  });

  it('gives a router with ways a form of its own: its language, and its ways by name and condition, never a prop or what a rule sets', () => {
    const drawn = view(forked, demo, en);
    const form = drawn.nodes.find((n) => n.id === '/steps/0')?.form;
    expect(form?.settings.fields.map((f) => f.name)).toEqual(['language', 'routes']);
    const routes = form?.settings.fields.find((f) => f.name === 'routes');
    expect(routes?.type === 'list' ? routes.item.map((f) => [f.name, f.required]) : undefined).toEqual([['name', false], ['when', true]]);
    expect(drawn.problems).toEqual([]);
  });

  it('names a way with neither a name nor a condition by its number, and its empty condition is a problem at its place', () => {
    const fresh = view(`${head}steps:\n  - type: route\n    id: r00001\n    routes:\n      - id: w00001\n        when: ""\n        steps: []\n      - { id: w00002, name: Named, when: "", steps: [] }\n    otherwise:\n      id: w00003\n      steps: []\n`, demo, en);
    expect(fresh.edges.filter((e) => e.source === '/steps/0').map((e) => e.label)).toEqual(['Branch 1', 'Named', 'Otherwise']);
    expect(fresh.nodes.find((n) => n.id === '/steps/0/routes/0/steps#pass')?.label).toBe('Branch 1');
    expect(fresh.problems.map((p) => p.path)).toEqual([
      ['steps', 0, 'routes', 0, 'when'],
      ['steps', 0, 'routes', 1, 'when'],
    ]);
  });

  it('labels the choices of a send by a prop from a setProp before it only when no router stands between them: a way of the router may set the prop', () => {
    const send = '  - type: to\n    id: a00009\n    byProp: P\n    endpoints: { x: partner-domestic, z: partner-foreign }\n';
    const set = `${head}steps:\n  - { type: setProp, id: a00001, name: Pick, prop: P, set: x }\n`;
    const plain = view(`${set}${send}`, demo, en);
    expect(plain.edges.filter((e) => e.source === '/steps/1').map((e) => e.label)).toEqual(['x · set by Pick', 'z · never taken']);
    const between = view(`${set}  - type: route\n    id: r00002\n    routes:\n      - { id: w00001, when: /b, steps: [] }\n${send}`, demo, en);
    expect(between.edges.filter((e) => e.source === '/steps/2').map((e) => e.label)).toEqual(['x', 'z']);
    // every step of the flow that sets P sets x
    expect(between.problems).toEqual([{ path: ['steps', 2, 'endpoints', 'z'], message: 'no step of this flow sets P to z', warning: true, entryKey: true }]);
  });

  it('marks a route with a prop at its prop, with no form, no list of steps inside it, and no other problem from inside it', () => {
    const old = `${head}steps:\n  - type: route\n    id: r00001\n    name: " Router"\n    retryable: maybe\n    prop: P\n    routes:\n      - { when: /a, set: x, steps: [{ type: to, id: a00001, endpoint: partner-domestic }] }\n    otherwise: { id: w00001, steps: [] }\n  - { type: to, id: a00002, byProp: P, endpoints: { x: partner-domestic } }\n`;
    const drawn = view(old, demo, en);
    expect(drawn.problems).toEqual([
      { path: ['steps', 0, 'prop'], message: 'a router no longer sets a prop: delete this one, then give a router branches, each with its own steps, or set the prop with a Set prop step before the send by prop' },
      { path: ['steps', 1, 'byProp'], message: 'no step of this flow sets P: a Set prop step before the send sets it', warning: true },
    ]);
    expect(drawn.nodes.filter((n) => n.kind === 'step').map((n) => [n.id, n.form])).toEqual([['/steps/0', undefined], ['/steps/1', expect.anything()]]);
    // nothing before the send sets its prop the editor can tell
    expect(drawn.edges.filter((e) => e.source === '/steps/1').map((e) => e.label)).toEqual(['x']);
  });
});

describe('the names of steps', () => {
  const flow = (steps: string, processes = '') =>
    `schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n${steps}${processes}`;

  it('warns of a name two steps of the flow have, in its list or in a process, and never refuses it', () => {
    const drawn = view(
      flow('  - { type: to, id: a00001, name: Send to ERP, endpoint: partner-domestic }\n  - { type: process, id: a00002, process: p }\n', 'processes:\n  p:\n    steps:\n      - { type: to, id: a00003, name: Send to ERP, endpoint: partner-domestic }\n'),
      demo,
      en,
    );
    expect(drawn.problems).toEqual([
      { path: ['processes', 'p', 'steps', 0, 'name'], message: 'another step of the flow has this name too', warning: true },
      { path: ['steps', 0, 'name'], message: 'another step of the flow has this name too', warning: true },
    ]);
  });

  it('labels a step by its name, an unnamed call by its process, and another unnamed step by its kind, never by its type or id', () => {
    const drawn = view(flow('  - { type: xsd, id: a00001, schema: flows/invoice.xsd }\n  - { type: xsd, id: a00002, name: Check the invoice, schema: flows/invoice.xsd }\n  - { type: process, id: a00003, process: p }\n', 'processes:\n  p:\n    steps:\n      - { type: to, id: a00004, endpoint: partner-domestic }\n'), demo, en);
    const label = (id: string) => drawn.nodes.find((n) => n.id === id)?.label;
    expect([label('/steps/0'), label('/steps/1'), label('/steps/2'), label('/processes/p/steps/0')]).toEqual(['XSD validation', 'Check the invoice', 'p', 'Send to an endpoint']);
  });

  it('labels an unnamed step that sends by an adapter by the title of the adapter', () => {
    const text = flow('  - { type: to, id: a00001, adapter: http, connection: acme/erp/rest }\n').replace('schemaVersion: 1', 'schemaVersion: 2').replace('{ endpoint: http-in }', '{ adapter: http, settings: { address: /in } }');
    const drawn = view(text, { ...demo, ingress: { ...NAMING, adapters: { in: ['http'], out: ['http'] } } }, en);
    expect(drawn.nodes.find((n) => n.id === '/steps/0')?.label).toBe('Send with HTTP');
  });

  it.each([
    ["''", 'must not be empty'],
    ['"Send\\u200Bnow"', 'the name holds a control or format character'],
  ])('refuses the name %s', (name, message) => {
    const drawn = view(flow(`  - { type: xsd, id: a00001, name: ${name}, schema: flows/invoice.xsd }\n`), demo, en);
    expect(drawn.problems).toEqual([{ path: ['steps', 0, 'name'], message }]);
  });
});

describe('steps inside a step', () => {
  /** A made-up branching step: one list of steps for each condition. */
  const types: Record<string, StepType> = {
    ...BUILT_IN,
    choose: {
      fields: [],
      stepLists: [['when', '*', 'steps']],
      detail: 'prop',
    },
  };
  const text = `schemaVersion: 1
kind: flow
title: Branching
id: branching
version: 0.1.0
from: { endpoint: http-in }
delivery: { mode: sync }
limits: { maxBodyBytes: 1048576 }
steps:
  - type: choose
    id: a00001
    when:
      - test: "/Invoice/Currency = 'CZK'"
        steps:
          - type: xsd
            schema: flows/invoice.xsd
          - type: xsd
            schema: flows/invoice.xsd
      - test: "true()"
        steps:
          - type: to
            endpoint: partner-foreign
  - type: to
    id: a00002
    endpoint: partner-domestic
`;

  it('places a problem in the innermost step it is in', () => {
    const drawn = view(text, demo, en, types);
    expect(problemPlace(drawn, ['steps', 0, 'when', 1, 'steps', 0, 'endpoint'], en)).toBe('Step Send to an endpoint, Endpoint');
    expect(problemPlace(drawn, ['steps', 0, 'prop'], en)).toBe('Step choose, prop');
  });

  it('draws a fork of one column per list, each joining the step after it', async () => {
    const drawn = view(text, demo, en, types);
    await expect(golden(drawn)).toMatchFileSnapshot(join('golden', 'branching.txt'));
    expect(drawn.edges.filter((e) => e.source === '/steps/0')).toEqual([
      { id: '/steps/0->/steps/0/when/0/steps/0', source: '/steps/0', target: '/steps/0/when/0/steps/0', kind: 'choice', label: 'when 0' },
      { id: '/steps/0->/steps/0/when/1/steps/0', source: '/steps/0', target: '/steps/0/when/1/steps/0', kind: 'choice', label: 'when 1' },
    ]);
    expect(drawn.edges.filter((e) => e.target === '/steps/1').map((e) => e.source)).toEqual(['/steps/0/when/0/steps#end', '/steps/0/when/1/steps#end']);
    // a list that ends joins nothing, and every edge leads to a node drawn
    const ending = view(text.replace('          - type: to\n            endpoint: partner-foreign\n', '          - type: end\n'), demo, en, types);
    expect(ending.edges.filter((e) => e.target === '/steps/1').map((e) => e.source)).toEqual(['/steps/0/when/0/steps#end']);
    const ids = new Set(ending.nodes.map((n) => n.id));
    expect(ending.edges.filter((e) => !ids.has(e.source) || !ids.has(e.target))).toEqual([]);
  });

  it('asks no id of a step inside a step', () => {
    expect(view(text, demo, en, types).problems).toEqual([]);
  });
});

describe('where messages arrive', () => {
  const flow = 'schemaVersion: 1\nkind: flow\ntitle: X\nid: invoice\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nsteps:\n  - type: log\n    id: a00005\n';
  const httpIn = { id: 'http-in', path: 'demo/endpoints/http-in.yaml', scheme: 'http', direction: 'in' as const, address: '/in' };
  const ingress = { names: NAMES, environment: 'dev', httpOrigin: 'http://localhost:8080', prefixes: { http: '/http' }, modes: {} };
  const from = (context: Partial<FlowContext>) => view(flow, { ...demo, ...context }, en).nodes.find((n) => n.kind === 'from')?.detail;

  it("shows a preview of the URL senders call, the node's origin, prefix and the endpoint's address", () => {
    expect(from({ endpoints: [httpIn], ingress })).toBe('HTTP · preview · http://localhost:8080/http/in');
  });

  it('shows the path alone when the node names no origin', () => {
    expect(from({ endpoints: [httpIn], ingress: { ...ingress, httpOrigin: null } })).toBe('HTTP · preview · /http/in');
  });

  it("takes the address the node's environment sets, and the endpoint's own in an environment that sets none", () => {
    const overlaid = { ...httpIn, overlaid: true as const, addressIn: { prod: '/orders' } };
    expect(from({ endpoints: [overlaid], ingress: { ...ingress, environment: 'prod' } })).toBe('HTTP · preview · http://localhost:8080/http/orders');
    expect(from({ endpoints: [overlaid], ingress })).toBe('HTTP · preview · http://localhost:8080/http/in');
  });

  it("shows the adapter's title alone without the node's prefixes, for a scheme with no prefix, or without an address", () => {
    expect(from({ endpoints: [httpIn] })).toBe('HTTP');
    expect(from({ endpoints: [httpIn], ingress: undefined })).toBe('');
    expect(from({ endpoints: [httpIn], ingress: { ...ingress, prefixes: {} } })).toBe('HTTP');
    expect(from({ endpoints: [{ ...httpIn, address: undefined }], ingress })).toBe('HTTP');
  });
});

describe('names, never paths', () => {
  const flow = (steps: string, rest = '') =>
    `schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:${steps}${rest}`;
  const named = readFileSync(join(fixtures, 'named.yaml'), 'utf8');

  it('names a list of steps written on one line by what holds it: the flow, a process or a step', () => {
    expect(view(flow(' [ { type: to, id: a00026, endpoint: partner-domestic } ]\n'), demo, en).readOnly).toBe('the steps of the flow are written on one line ([ … ])');
    const process = flow('\n  - { type: process, id: a00027, process: enrich }\n', 'processes:\n  enrich:\n    steps: [ { type: to, id: a00028, endpoint: partner-domestic } ]\n');
    expect(view(process, demo, en).readOnly).toBe('the steps of the process enrich are written on one line ([ … ])');
    const types: Record<string, StepType> = { ...BUILT_IN, choose: { fields: [], stepLists: [['when', '*', 'steps']] } };
    const inside = flow('\n  - type: choose\n    id: a00006\n    name: pick\n    when:\n      - steps: [ { type: to, id: a00029, endpoint: partner-domestic } ]\n');
    expect(view(inside, demo, en, types).readOnly).toBe('the steps inside the step pick are written on one line ([ … ])');
    const deeper = flow('\n  - type: choose\n    id: a00007\n    name: outer\n    when:\n      - steps:\n          - type: choose\n            id: a00008\n            name: inner\n            when:\n              - steps: [ { type: to, id: a00030, endpoint: partner-domestic } ]\n');
    expect(view(deeper, demo, en, types).readOnly).toBe('the steps inside the step inner are written on one line ([ … ])');
  });

  it('labels a flow called by its title, and one without a title as untitled', () => {
    const drawn = view(named, demo, en);
    expect(drawn.nodes.find((n) => n.id === '/steps/2#calls')).toMatchObject({ label: 'Order to partner' });
    expect(drawn.edges.find((e) => e.target === '/steps/2#calls')).toMatchObject({ label: 'calls Order to partner' });
    const untitled = view(named, { ...demo, flows: [{ path: 'demo/flows/order-partner.yaml', id: 'order-partner', mode: 'sync', address: '/orders/partner' }] }, en);
    expect(untitled.nodes.find((n) => n.id === '/steps/2#calls')).toMatchObject({ label: 'Untitled flow' });
    expect(untitled.edges.find((e) => e.target === '/steps/2#calls')).toMatchObject({ label: 'calls Untitled flow' });
  });

  it('places a problem in the step, the process or the flow it is in, by name, with the field it is in', () => {
    const text = flow(
      '\n  - type: process\n    id: a00009\n    process: enrich\n  - type: route\n    id: a00010\n    routes:\n      - id: w00001\n        when: a\n        steps: []\n',
      'processes:\n  enrich:\n    steps:\n      - type: to\n        id: a00011\n        name: partner\n        byProp: P\n        endpoints: { a: partner-domestic }\n',
    );
    const drawn = view(text, demo, en);
    const place = (path: Path) => problemPlace(drawn, path, en);
    expect(place([])).toBe('Flow');
    expect(place(['title'])).toBe('Flow, Title');
    expect(place(['delivery', 'timeout'])).toBe('Flow, Run timeout');
    expect(place(['from', 'endpoint'])).toBe('Flow, Inbound endpoint');
    expect(place(['from'])).toBe('Flow, Sender');
    expect(place(['steps'])).toBe('Flow, Steps');
    expect(place(['steps', 0])).toBe('Step enrich');
    expect(place(['steps', 1, 'name'])).toBe('Step Router, Name');
    expect(place(['steps', 1, 'routes', 0, 'when'])).toBe('Step Router, Branches');
    expect(place(['processes', 'enrich', 'steps', 0, 'endpoints', 'a'])).toBe('Step partner, Endpoints by value');
    expect(place(['processes', 'enrich', 'steps'])).toBe('Process enrich');
    expect(place(['processes', 'gone'])).toBe('Process gone');
    expect(place(['steps', 1, 'recording'])).toBe('Step Router, Recording');
    expect(place(['delivery', 'colour'])).toBe('Flow, Delivery');
    expect(place(['colour', 'red'])).toBe('Flow, colour.red');
    // a field is named by its label when it has one, as the form names it
    const labelled = { ...drawn, settings: { ...drawn.settings!, settings: { ...drawn.settings!.settings, fields: [{ name: 'title', type: 'text', label: 'Title of the flow', help: '', tab: 'general', required: false, directions: [] } satisfies StepField] } } };
    expect(problemPlace(labelled, ['title'], en)).toBe('Flow, Title of the flow');
  });

  it("keeps the flow's id out of its settings form, and checks it all the same", () => {
    const drawn = view(flow('\n  - type: to\n    id: a00012\n    endpoint: partner-domestic\n').replace('id: x', 'id: X'), demo, en);
    expect(drawn.settings!.settings.fields.find((f) => f.name === 'id')).toMatchObject({ hidden: true });
    expect(drawn.problems).toEqual([{ path: ['id'], message: 'start with a small letter, then use only small letters, digits and -' }]);
  });

  const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['http', 'sftp'], out: ['direct', 'http'] } };
  const systems = [
    { key: 'billing', name: 'Billing', party: null, instanceName: null, connections: [{ key: 'billing/sftp', name: 'Invoice drop', adapter: 'sftp', state: 'set', flows: [] }] },
    {
      key: 'acme/erp',
      name: 'erp',
      party: { key: 'acme', name: 'acme' },
      instanceName: null,
      connections: [
        { key: 'acme/erp/rest', name: 'rest', adapter: 'http', state: 'set', flows: [] },
        { key: 'acme/erp/files', name: 'files', adapter: 'sftp', state: 'set', flows: [] },
      ],
    },
  ];
  // the fields of the line of the sender (null) or of the send `id`
  const fieldsOf = (drawn: FlowView, id: string | null) => drawn.nodes.find((n) => n.id === (id ?? '/from'))!.line!.form.settings.fields;
  const fieldOf = (drawn: FlowView, id: string | null, name: string) => fieldsOf(drawn, id).find((f) => f.name === name);

  it('lets the sender and each receiver of schemaVersion 2 choose an adapter the node serves and a connection of it, by name', () => {
    const drawn = view(named, { ...demo, ingress, systems }, en);
    expect(fieldOf(drawn, null, 'from.adapter')).toMatchObject({ type: 'choice', choices: ['http', 'sftp'], pick: {} });
    expect(fieldOf(drawn, null, 'from.connection')).toMatchObject({
      type: 'choice',
      choices: ['billing/sftp', 'acme/erp/files'],
      choiceLabels: { 'billing/sftp': 'Billing › Invoice drop', 'acme/erp/files': 'erp (acme) › files' },
      pick: {},
    });
    expect(fieldOf(drawn, '/steps/1', 'adapter')).toMatchObject({ type: 'choice', choices: ['direct', 'http'], pick: {} });
    expect(fieldOf(drawn, '/steps/1', 'connection')).toMatchObject({ type: 'choice', choices: ['acme/erp/rest'], choiceLabels: { 'acme/erp/rest': 'erp (acme) › rest' }, pick: {} });
    // a connection of another adapter than the one set is not offered, but still named
    expect(fieldOf(drawn, '/steps/1', 'connection')).toMatchObject({ choiceLabels: { 'billing/sftp': 'Billing › Invoice drop' } });
    expect(drawn.problems).toEqual([]);
  });

  it('labels the sender and each receiver of schemaVersion 2 by the name of its connection, in words while the connections are unread or do not hold it', () => {
    const at = (drawn: FlowView, id: string) => drawn.nodes.find((n) => n.id === id);
    const drawn = view(named, { ...demo, ingress, systems }, en);
    expect(at(drawn, '/from')).toMatchObject({ label: 'Billing › Invoice drop', detail: 'SFTP' });
    expect(at(drawn, '/steps/1')).toMatchObject({ label: 'partner', detail: 'erp (acme) › rest · HTTP', connection: 'erp (acme) › rest' });
    const unread = view(named, { ...demo, ingress }, en);
    expect(at(unread, '/from')).toMatchObject({ label: 'A connection not read' });
    expect(at(unread, '/steps/1')).toMatchObject({ detail: 'A connection not read · HTTP', connection: 'A connection not read' });
    const elsewhere = view(named, { ...demo, ingress, systems: systems.filter((s) => s.key !== 'billing') }, en);
    expect(at(elsewhere, '/from')).toMatchObject({ label: 'A connection this environment lacks' });
    expect(at(elsewhere, '/steps/1')).toMatchObject({ connection: 'erp (acme) › rest' });
    expect(at(view(named, { ...demo, ingress, systems: { missing: 'not allowed' } }, en), '/from')).toMatchObject({ label: 'A connection not read' });
  });

  it('says why there is no adapter or connection to choose', () => {
    const asked = view(named, demo, en);
    expect(fieldOf(asked, null, 'from.adapter')).toMatchObject({ choices: [], pick: { none: 'The node could not be asked for its adapters.' } });
    expect(fieldOf(asked, null, 'from.connection')).toMatchObject({ choices: [], pick: { loading: true } });
    const unread = view(named, { ...demo, ingress, systems: { missing: 'not allowed' } }, en);
    expect(fieldOf(unread, '/steps/1', 'connection')).toMatchObject({ choices: [], pick: { none: 'The connections could not be read: not allowed' } });
    const none = view(named, { ...demo, ingress: { ...ingress, adapters: { in: [], out: [] } }, systems: [] }, en);
    expect(fieldOf(none, null, 'from.adapter')).toMatchObject({ choices: [], pick: { none: 'The node has no adapter that receives messages: add a module with one to the node first.' } });
    expect(fieldOf(none, '/steps/1', 'adapter')).toMatchObject({ choices: [], pick: { none: 'The node has no adapter that sends messages: add a module with one to the node first.' } });
    expect(fieldOf(none, '/steps/1', 'connection')).toMatchObject({ choices: [], pick: { none: 'The environment has no connection of the adapter HTTP: add one to a system first.' } });
    expect(none.problems.map((p) => p.message)).toEqual(Array(3).fill('the node does not have this adapter'));
  });
});

describe("the settings of a sender's and a receiver's adapter", () => {
  const forms = { http: HTTP_FORMS, sftp: SFTP_FORMS, direct: DIRECT_FORMS };
  const ingress = { names: NAMES, environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, adapters: { in: ['direct', 'http', 'sftp'], out: ['direct', 'http'] }, forms };
  const context: FlowContext = { ...demo, ingress };
  const flow = (from: string, to: string) =>
    `schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: ${from}\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - ${to}\n`;
  // the fields of the line of the sender (null) or of the send `id`
  const fieldsOf = (drawn: FlowView, id: string | null) => drawn.nodes.find((n) => n.id === (id ?? '/from'))!.line!.form.settings.fields;
  const shownOf = (drawn: FlowView, id: string | null) => fieldsOf(drawn, id).filter((f) => !('hidden' in f && f.hidden === true)).map((f) => f.name);

  it("puts the fields of the adapter's flow form, of its direction, in place of the raw settings, with no problem in the demo", () => {
    const drawn = view(readFileSync(join(repo, 'examples', 'demo', 'flows', 'sftp-invoice.yaml'), 'utf8'), context, en);
    expect(drawn.problems).toEqual([]);
    const sender = shownOf(drawn, null).filter((name) => name.startsWith('from.'));
    expect(sender).toEqual(['from.adapter', 'from.connection', 'from.settings.dir', 'from.settings.glob', 'from.settings.maxFilesPerPoll', 'from.settings.minAgeMs', 'from.settings.afterSuccess', 'from.settings.errorDir', 'from.schedule.every']);
    expect(fieldsOf(drawn, null).find((f) => f.name === 'from.settings.dir')).toMatchObject({ type: 'text', label: 'Directory', help: 'The directory polled; none: the login directory.' });
    expect(fieldsOf(drawn, null).find((f) => f.name === 'from.settings.afterSuccess')).toMatchObject({ type: 'choice', choiceLabels: { delete: 'Delete', move: 'Move' } });
    // a field shown only for some value of another is hidden while that one has none of them
    expect(fieldsOf(drawn, null).find((f) => f.name === 'from.settings.moveTo')).toMatchObject({ hidden: true });
    expect(shownOf(drawn, '/steps/3')).toEqual(['adapter', 'connection', 'settings.path', 'maxReplyBytes']);
    expect(drawn.nodes.find((n) => n.id === '/steps/3')!.line!.form).not.toHaveProperty('strays');
  });

  it("shows the adapter's texts in the UI's language, in English where they have none", () => {
    const cs = textsIn('cs');
    const adapterTexts = { language: 'cs', bundles: new Map([['sftp', { 'sftp.field.dir.label': 'Adresář', 'sftp.field.afterSuccess.choice.delete': 'Smazat' }]]) };
    const text = flow('{ adapter: sftp, connection: billing/sftp }', '{ type: to, id: a00031, adapter: http, connection: acme/erp/rest }');
    const field = (drawn: FlowView, name: string) => fieldsOf(drawn, null).find((f) => f.name === name);
    const translated = view(text, { ...context, adapterTexts }, cs);
    expect(field(translated, 'from.settings.dir')).toMatchObject({ label: 'Adresář', help: 'The directory polled; none: the login directory.' });
    expect(field(translated, 'from.settings.afterSuccess')).toMatchObject({ choiceLabels: { delete: 'Smazat', move: 'Move' } });
    expect(field(view(text, { ...context, adapterTexts }, en), 'from.settings.dir'), 'texts of another language than the one shown').toMatchObject({ label: 'Directory' });
  });

  it('keeps the raw settings while the forms are unread, for an adapter the node does not describe, or one whose flow form describes nothing', () => {
    const text = flow('{ adapter: sftp, connection: billing/sftp, settings: { dir: /inbox } }', '{ type: to, id: a00042, adapter: http, connection: acme/erp/rest, settings: { path: /x } }');
    const raw = (drawn: FlowView) => [shownOf(drawn, null).filter((n) => n.startsWith('from.settings')), shownOf(drawn, '/steps/0').filter((n) => n.startsWith('settings'))];
    expect(raw(view(text, demo, en)), 'without the node').toEqual([['from.settings'], ['settings']]);
    expect(raw(view(text, { ...demo, ingress: { ...ingress, forms: { sftp: SFTP_FORMS } } }, en)), 'an adapter the node does not describe').toEqual([['from.settings.dir', 'from.settings.glob', 'from.settings.maxFilesPerPoll', 'from.settings.minAgeMs', 'from.settings.afterSuccess', 'from.settings.errorDir'], ['settings']]);
    const undescribed = { ...HTTP_FORMS, described: { connection: true, flow: false }, flow: [] };
    expect(raw(view(text, { ...demo, ingress: { ...ingress, forms: { ...forms, http: undescribed } } }, en))[1], 'a flow form that describes nothing').toEqual(['settings']);
    expect(raw(view(flow('{ adapter: sftp, settings: inbox }', '{ type: to, id: a00032, adapter: http }'), context, en))[0], 'settings that are no mapping').toEqual(['from.settings']);
    expect(view(text, demo, en).problems).toEqual([]);
  });

  it('keeps the keys no field describes apart, each with its problem, and judges the fields and the rules of the form', () => {
    const drawn = view(flow('{ adapter: http, settings: { adress: /orders } }', '{ type: to, id: a00043, adapter: http, connection: acme/erp/rest, settings: { path: orders, address: /x } }'), context, en);
    expect(drawn.problems).toEqual([
      { path: ['from', 'settings', 'address'], message: 'is required' },
      { path: ['from', 'settings', 'adress'], message: "a sender with the adapter 'HTTP' takes no such setting" },
      { path: ['steps', 0, 'settings', 'path'], message: 'must match /.*' },
      { path: ['steps', 0, 'settings', 'address'], message: "a send with the adapter 'HTTP' takes no such setting" },
    ]);
    expect(drawn.nodes.find((n) => n.id === '/from')!.line!.form.strays).toEqual({ path: ['from', 'settings'], values: { adress: '/orders' } });
    expect(drawn.nodes.find((n) => n.id === '/steps/0')!.line!.form.strays).toEqual({ path: ['steps', 0, 'settings'], values: { address: '/x' } });
    expect(problemPlace(drawn, ['from', 'settings', 'adress'], en)).toBe('Flow, Sender settings');

    const sftp = (settings: string) => view(flow(`{ adapter: sftp, connection: billing/sftp, settings: ${settings} }`, '{ type: to, id: a00033, adapter: http, connection: acme/erp/rest }'), context, en);
    expect(sftp('{ maxFilesPerPoll: many, afterSuccess: keep }').problems.map((p) => pointer(p.path))).toEqual(['/from/settings/maxFilesPerPoll', '/from/settings/afterSuccess']);
    const moving = sftp('{ afterSuccess: move }');
    expect(moving.problems).toEqual([{ path: ['from', 'settings', 'moveTo'], message: 'is required' }]);
    expect(fieldsOf(moving, null).find((f) => f.name === 'from.settings.moveTo')).not.toHaveProperty('hidden');

    const address = { ...DIRECT_FORMS.flow[0]! };
    delete address.pattern;
    const ruled = {
      ...DIRECT_FORMS,
      flow: [...DIRECT_FORMS.flow, { ...address, name: 'flow', label: 'Flow', required: false }],
      rules: [{ kind: 'exactlyOne', fields: ['address', 'flow'] }],
    };
    const rules = (to: string) => view(flow('{ adapter: http, settings: { address: /in } }', to), { ...demo, ingress: { ...ingress, forms: { ...forms, direct: ruled } } }, en).problems;
    expect(rules('{ type: to, id: a00044, adapter: direct, settings: { address: /orders/partner, flow: order-partner } }')).toEqual([{ path: ['steps', 0, 'settings'], message: 'set exactly one of Address or Flow' }]);
    expect(rules('{ type: to, id: a00045, adapter: direct, settings: { flow: order-partner } }').map((p) => pointer(p.path))).toEqual(['/steps/0/settings/address']);
    expect(rules('{ type: to, id: a00034, adapter: direct }')).toContainEqual({ path: ['steps', 0, 'settings'], message: 'set exactly one of Address or Flow' });
  });

  it('calls each adapter by its title, sorted, one without a title and one the node does not have by fixed words, never by its scheme', () => {
    const systems = [
      {
        key: 'acme/erp',
        name: 'erp',
        party: { key: 'acme', name: 'acme' },
        instanceName: null,
        connections: [{ key: 'acme/erp/rest', name: 'rest', adapter: 'http', state: 'set', flows: [] }, { key: 'acme/erp/mail', name: 'mail', adapter: 'mail', state: 'set', flows: [] }],
      },
    ];
    const names = new Map([...NAMES, ['mail', { title: null, titleKey: null }]]);
    const titled = { ...demo, ingress: { ...ingress, adapters: { in: ['direct', 'http', 'mail', 'sftp'], out: ['direct', 'http', 'mail'] }, names }, systems };
    const drawn = view(readFileSync(join(fixtures, 'named.yaml'), 'utf8'), titled, en);
    expect(fieldsOf(drawn, null).find((f) => f.name === 'from.adapter')).toMatchObject({
      choices: ['direct', 'http', 'sftp', 'mail'],
      choiceLabels: { direct: 'Direct call', http: 'HTTP', mail: 'An adapter without a name', sftp: 'SFTP' },
    });
    expect(drawn.nodes.find((n) => n.id === '/from')).toMatchObject({ detail: 'SFTP' });
    expect(drawn.nodes.find((n) => n.id === '/steps/1')).toMatchObject({ detail: 'erp (acme) › rest · HTTP' });
    expect(drawn.nodes.find((n) => n.id === '/steps/2')).toMatchObject({ detail: 'Direct call · /orders/partner' });
    const sender = view(flow('{ adapter: direct, settings: { address: /x } }', '{ type: to, id: a00035, adapter: http, connection: acme/erp/mail }'), { ...titled, ingress: { ...titled.ingress, adapters: { in: ['http'], out: ['direct', 'http'] } } }, en);
    expect(sender.problems.map((p) => p.message)).toEqual([
      "the adapter 'Direct call' does not receive messages: it cannot be the sender",
      "the connection erp (acme) › mail is one of the adapter 'An adapter without a name', not of 'HTTP'",
    ]);
    expect(sender.nodes.find((n) => n.id === '/from')).toMatchObject({ label: 'Direct call', detail: 'Direct call · /x' });
    const none = view(flow('{ adapter: sftp }', '{ type: to, id: a00036, adapter: http }'), { ...titled, systems: [] }, en);
    expect(fieldsOf(none, '/steps/0').find((f) => f.name === 'connection')).toMatchObject({ pick: { none: 'The environment has no connection of the adapter HTTP: add one to a system first.' } });
    const rounds = view(flow('{ adapter: sftp, connection: billing/sftp }', '{ type: to, id: a00037, adapter: http }'), { ...titled, ingress: { ...titled.ingress, modes: { sftp: 'rounds' } } }, en);
    expect(rounds.problems.map((p) => p.message)).toContain("the adapter 'SFTP' receives in rounds: give the sender a schedule");
    const lacking = view(flow('{ adapter: mail }', '{ type: to, id: a00038, adapter: ftp }'), titled, en);
    expect(lacking.nodes.find((n) => n.id === '/from')).toMatchObject({ label: 'An adapter without a name' });
    expect(lacking.nodes.find((n) => n.id === '/steps/0')).toMatchObject({ detail: 'An adapter this node does not have' });
    expect(JSON.stringify(lacking.nodes.map(({ label, detail }) => ({ label, detail })))).not.toMatch(/mail|ftp/);
    const czech = { language: 'cs', bundles: new Map([['direct', { 'direct.title': 'Přímé volání' }]]) };
    const translated = view(flow('{ adapter: direct, settings: { address: /x } }', '{ type: to, id: a00039, adapter: sftp }'), { ...titled, adapterTexts: czech }, textsIn('cs'));
    expect(translated.nodes.map((n) => n.detail)).toEqual(['Přímé volání · /x', 'SFTP', undefined]);
  });
});

describe('which faults of a send are retried', () => {
  const condition = (name: string, label: string, extra: Partial<RetryCondition> = {}): RetryCondition => ({
    name, label, labelKey: `http.retry.${name}`, coded: false, min: null, max: null, byDefault: true, defaultCodes: null, ...extra,
  });
  const offered = [
    condition('connection', 'Connection failed'),
    condition('timeout', 'Timed out'),
    condition('status', 'Status code', { coded: true, min: 100, max: 599, defaultCodes: '429,500-599' }),
  ];
  const ingress = { ...NAMING, adapters: { in: ['http'], out: ['direct', 'http'] }, forms: { http: HTTP_FORMS, direct: DIRECT_FORMS }, retryOn: { http: offered, direct: [] } };
  const context: FlowContext = { ...demo, ingress };
  const flow = (to: string, version = 2) =>
    version === 2
      ? `schemaVersion: 2\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { adapter: http, settings: { address: /in } }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - ${to}\n`
      : `schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n  - ${to}\n`;
  const send = (drawn: FlowView) => drawn.nodes.find((n) => n.id === '/steps/0')!;
  const field = (drawn: FlowView, name: string) => send(drawn).form!.settings.fields.find((f) => f.name === name) as ValueField;
  const listed = '[{ on: connection }, { on: timeout }, { on: status, codes: "429,500-599" }]';

  it("offers the adapter's conditions, labelled in the UI's language, and sums the list up on the node", () => {
    const drawn = view(flow(`{ type: to, id: a00050, adapter: http, connection: acme/erp/rest, retryOn: ${listed} }`), context, en);
    expect(drawn.problems).toEqual([]);
    expect(send(drawn).form!.retry!.offered.map((c) => [c.name, c.label])).toEqual([['connection', 'Connection failed'], ['timeout', 'Timed out'], ['status', 'Status code']]);
    expect(send(drawn).form!.retry!.summary).toBe('Retries on: Connection failed, Timed out, and Status code 429,500-599');
    const czech = { language: 'cs', bundles: new Map([['http', { 'http.retry.timeout': 'Vypršel čas' }]]) };
    const translated = view(flow('{ type: to, id: a00051, adapter: http, connection: acme/erp/rest, retryOn: [{ on: timeout }] }'), { ...context, adapterTexts: czech }, textsIn('cs'));
    expect(send(translated).form!.retry!.offered.map((c) => c.label)).toEqual(['Connection failed', 'Vypršel čas', 'Status code']);
  });

  it('sums up a send without a list as the earlier rules and an empty list as retrying nothing, and gives a send whose adapter offers none no chips', () => {
    const earlier = view(flow('{ type: to, id: a00052, adapter: http, connection: acme/erp/rest }'), context, en);
    expect(earlier.problems).toEqual([]);
    expect(send(earlier).form!.retry).toEqual({ offered, summary: 'Retries by the earlier rules' });
    expect(send(view(flow('{ type: to, id: a00053, adapter: http, connection: acme/erp/rest, retryOn: [] }'), context, en)).form!.retry!.summary).toBe('Retries no fault');
    const direct = send(view(flow('{ type: to, id: a00054, adapter: direct, settings: { address: /orders/partner } }'), context, en));
    expect(direct.form!.retry).toBeUndefined();
  });

  it('judges the list as the node does, and leaves one that cannot be chips to the raw editor', () => {
    const unknown = view(flow('{ type: to, id: a00055, adapter: http, connection: acme/erp/rest, retryOn: [{ on: reset }] }'), context, en);
    expect(unknown.problems).toEqual([{ path: ['steps', 0, 'retryOn', 0, 'on'], message: 'the adapter HTTP offers no condition reset' }]);
    expect(send(unknown).form!.retry).toBeUndefined();
    const direct = view(flow('{ type: to, id: a00056, adapter: direct, settings: { address: /orders/partner }, retryOn: [] }'), context, en);
    expect(direct.problems).toEqual([{ path: ['steps', 0, 'retryOn'], message: 'the adapter Direct call offers no retry condition' }]);
    const codes = view(flow('{ type: to, id: a00057, adapter: http, connection: acme/erp/rest, retryOn: [{ on: status, codes: "600" }] }'), context, en);
    expect(codes.problems).toEqual([{ path: ['steps', 0, 'retryOn', 0, 'codes'], message: 'takes codes from 100 to 599, not 600' }]);
    expect(send(codes).form!.retry).toBeDefined();
  });

  it('leaves retryOn to the raw editor, unjudged, while the node does not tell the conditions', () => {
    const untold = { ...ingress, retryOn: undefined };
    const drawn = view(flow('{ type: to, id: a00058, adapter: http, connection: acme/erp/rest, retryOn: [{ on: reset }] }'), { ...demo, ingress: untold }, en);
    expect(drawn.problems).toEqual([]);
    expect(send(drawn).form!.retry).toBeUndefined();
  });

  it('takes the conditions of the endpoints a send of schemaVersion 1 names', () => {
    expect(send(view(flow('{ type: to, id: a00059, endpoint: partner-domestic }', 1), context, en)).form!.retry).toEqual({ offered, summary: 'Retries by the earlier rules' });
    const byProp = view(flow('{ type: to, id: a00060, byProp: P, endpoints: { a: partner-domestic, b: order-partner-call } }', 1), context, en);
    expect(send(byProp).form!.retry).toBeUndefined();
    const listedByProp = view(flow('{ type: to, id: a00061, byProp: P, endpoints: { a: partner-domestic, b: order-partner-call }, retryOn: [] }', 1), context, en);
    expect(listedByProp.problems.filter((p) => p.warning !== true)).toEqual([{ path: ['steps', 0, 'retryOn'], message: 'the adapter Direct call offers no retry condition' }]);
  });

  it("gives a send the default list of the adapter first chosen for it, and keeps a list the new adapter takes", () => {
    const defaults = [{ on: 'connection' }, { on: 'timeout' }, { on: 'status', codes: '429,500-599' }];
    const fresh = view(flow('{ type: to, id: a00062 }'), context, en);
    expect(field(fresh, 'adapter').alsoChanges!['http']).toEqual([{ op: 'add', path: ['steps', 0, 'retryOn'], value: defaults }]);
    expect(field(fresh, 'adapter').alsoChanges!['direct']).toBeUndefined();
    const listing = view(flow('{ type: to, id: a00063, adapter: http, retryOn: [] }'), context, en);
    expect(field(listing, 'adapter').alsoChanges!['http']).toBeUndefined();
    expect(field(listing, 'adapter').alsoChanges!['direct']).toEqual([{ op: 'remove', path: ['steps', 0, 'retryOn'] }]);
    const v1 = view(flow('{ type: to, id: a00064 }', 1), context, en);
    expect(field(v1, 'endpoint').alsoChanges!['partner-domestic']).toEqual([{ op: 'add', path: ['steps', 0, 'retryOn'], value: defaults }]);
    expect(field(v1, 'endpoint').alsoChanges!['order-partner-call']).toBeUndefined();
    // another endpoint of the same adapter keeps the send's own list
    const own = view(flow('{ type: to, id: a00065, endpoint: partner-domestic, retryOn: [{ on: status, codes: "503" }] }', 1), context, en);
    expect(field(own, 'endpoint').alsoChanges!['partner-foreign']).toBeUndefined();
    expect(field(own, 'endpoint').alsoChanges!['order-partner-call']).toEqual([{ op: 'remove', path: ['steps', 0, 'retryOn'] }]);
  });
});

describe('the lines that say what is wrong', () => {
  it('are written to follow the place they name: from a small letter, with no full stop', () => {
    const route = [
      '  - type: route',
      '    id: r00001',
      '    retryable: true',
      '    routes:',
      '      - { name: " x", set: a, steps: [] }',
      '      - { id: w00002, id2: 1, steps: [] }',
      '    otherwise: { id: w00003, when: /b, steps: [] }',
    ].join('\n');
    const steps = `  - { type: filter, when: /a }\n  - { type: filter, id: bad, when: /a }\n  - { type: filter, id: a00001, name: " lead", when: /a }\n  - { type: filter, id: a00001, name: twin, when: /a }\n  - { type: filter, id: a00002, name: twin, when: /a }\n${route}\n`;
    const drawn = view(`schemaVersion: 1\nkind: flow\ntitle: " X"\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: sync }\nlimits: { maxBodyBytes: 1 }\nsteps:\n${steps}`, demo, en);
    expect(drawn.problems.length).toBeGreaterThan(10);
    for (const { message } of drawn.problems) expect(message, message).toMatch(/^[^A-Z].*[^.]$/s);
  });
});

describe('a value that a step of the same flow sets', () => {
  const head = 'schemaVersion: 1\nkind: flow\ntitle: X\nid: x\nversion: 0.1.0\nfrom: { endpoint: http-in }\ndelivery: { mode: at-least-once }\nlimits: { maxBodyBytes: 1 }\n';
  const flowField = (v: FlowView, name: string) => v.settings!.settings.fields.find((f) => f.name === name) as ValueField;
  const stepField = (v: FlowView, at: string, name: string) => v.nodes.find((n) => n.id === at)!.form!.settings.fields.find((f) => f.name === name)!;
  const keys = 'processes:\n  enrich:\n    steps:\n      - { type: extractKey, id: a00009, key: customer, xpath: /c }\n';
  const send = (byProp: string, endpoints: string) => `  - { type: to, id: a00008, name: dispatch, byProp: ${byProp}, endpoints: ${endpoints} }\n`;

  it('offers as the ordering key the keys that the extractKey steps of the flow set, those of its processes too, as a choice', () => {
    const drawn = view(`${head}partitionBy: orderId\nsteps:\n  - { type: extractKey, id: a00001, key: orderId, xpath: /o }\n  - { type: process, id: a00002, process: enrich }\n${keys}`, demo, en);
    const field = flowField(drawn, 'partitionBy');
    expect(field.type).toBe('choice');
    expect(field.choices).toEqual(['customer', 'orderId']);
    expect(field.pick).toEqual({});
    expect(drawn.problems).toEqual([]);
  });

  it('gives no ordering key to choose while no extractKey step sets one, and says what to add', () => {
    const drawn = view(`${head}steps:\n  - { type: filter, id: a00001, when: /a }\n`, demo, en);
    expect(flowField(drawn, 'partitionBy').choices).toEqual([]);
    expect(flowField(drawn, 'partitionBy').pick).toEqual({ none: 'No step of this flow extracts a key: add an Extract a key step first.' });
  });

  it('keeps an ordering key that no extractKey step sets, and warns of it', () => {
    const drawn = view(`${head}partitionBy: invoiceId\nsteps:\n  - { type: extractKey, id: a00001, key: orderId, xpath: /o }\n`, demo, en);
    expect(drawn.problems).toEqual([{ path: ['partitionBy'], message: 'no step of this flow extracts the key invoiceId', warning: true }]);
    expect(drawn.settings!.values.partitionBy).toBe('invoiceId');
  });

  it('offers the keys that the node would refuse as the ordering key, each with why, and warns of one the file names', () => {
    const extract = (id: string, key: string) => `{ type: extractKey, id: ${id}, key: ${key}, xpath: /k }`;
    const router = `  - type: route\n    id: r00001\n    routes:\n      - id: w00001\n        when: /a\n        steps:\n          - ${extract('a00002', 'inWay')}\n    otherwise: { id: w00002, steps: [] }`;
    const processes = `processes:\n  twice:\n    steps:\n      - ${extract('a00009', 'called')}\n  never:\n    steps:\n      - ${extract('a00010', 'unrun')}\n`;
    const steps = [
      `  - ${extract('a00001', 'orderId')}`,
      router,
      `  - ${extract('a00003', 'two')}`,
      `  - ${extract('a00004', 'two')}`,
      '  - { type: process, id: a00005, process: twice }',
      '  - { type: process, id: a00006, process: twice }',
      '  - { type: split, id: a00007, xpath: /o }',
      `  - ${extract('a00008', 'late')}`,
    ].join('\n');
    const drawn = view(`${head}partitionBy: late\nsteps:\n${steps}\n${processes}`, demo, en);
    const field = flowField(drawn, 'partitionBy');
    expect(field.choices).toEqual(['called', 'inWay', 'late', 'orderId', 'two', 'unrun']);
    expect(field.refusedChoices).toEqual({
      called: 'Extracted by 2 steps the flow runs: one step extracts the ordering key',
      inWay: 'Extracted inside a branch, which not every message takes',
      late: 'Extracted after a split or a send: the key is read from the message as it arrived',
      two: 'Extracted by 2 steps the flow runs: one step extracts the ordering key',
      unrun: 'Extracted only by steps the flow never runs, such as those in a process nothing calls',
    });
    expect(drawn.problems).toEqual([
      { path: ['partitionBy'], message: 'the node refuses the key late as the ordering key: it is extracted after a split or a send, but the key is read from the message as it arrived', warning: true },
    ]);
  });

  it('reads the ordering key of a flow whose processes each call the next one twice, following a bounded number of calls', () => {
    const depth = 30;
    const processes = Array.from({ length: depth }, (_, i) =>
      i === depth - 1 ? `  p${i}:\n    steps: [1]\n` : `  p${i}:\n    steps:\n      - { type: process, id: b${String(2 * i).padStart(5, '0')}, process: p${i + 1} }\n      - { type: process, id: b${String(2 * i + 1).padStart(5, '0')}, process: p${i + 1} }\n`,
    ).join('');
    const drawn = view(`${head}partitionBy: orderId\nsteps:\n  - { type: extractKey, id: a00001, key: orderId, xpath: /o }\n  - { type: process, id: a00002, process: p0 }\nprocesses:\n${processes}`, demo, en);
    expect(flowField(drawn, 'partitionBy').refusedChoices).toEqual({});
  }, 2_000);

  it('takes as the ordering key one extracted once in a process the flow calls once, before any send', () => {
    const drawn = view(`${head}partitionBy: customer\nsteps:\n  - { type: process, id: a00002, process: enrich }\n  - { type: to, id: a00003, endpoint: partner-domestic }\n${keys}`, demo, en);
    expect(flowField(drawn, 'partitionBy').refusedChoices).toEqual({});
    expect(drawn.problems).toEqual([]);
  });

  it("offers as a send's prop the props that the setProp steps of the flow set, and takes any other, which may arrive with the message", () => {
    const steps = `steps:\n  - { type: setProp, id: a00001, prop: PARTNER, set: domestic }\n  - { type: setProp, id: a00002, prop: COUNTRY, value: /c }\n`;
    const offered = view(`${head}${steps}${send('PARTNER', '{ domestic: partner-domestic }')}`, demo, en);
    const field = stepField(offered, '/steps/2', 'byProp') as ValueField;
    expect(field.type).toBe('text');
    expect(field.offer).toEqual({ values: ['COUNTRY', 'PARTNER'] });
    // a prop that the http adapter sets when the message arrives: no error, only the notice that no step of the flow sets it
    const arrived = view(`${head}${steps}${send('http.method', '{ POST: partner-domestic }')}`, demo, en);
    expect(arrived.problems).toEqual([{ path: ['steps', 2, 'byProp'], message: 'no step of this flow sets http.method: a Set prop step before the send sets it', warning: true }]);
  });

  it("says, while no setProp step sets a prop, that the send's prop is typed or a step added", () => {
    const drawn = view(`${head}steps:\n${send('PARTNER', '{ domestic: partner-domestic }')}`, demo, en);
    expect((stepField(drawn, '/steps/0', 'byProp') as ValueField).offer).toEqual({
      values: [],
      none: 'No step of this flow sets a prop: add a Set prop step before the send, or type a prop that comes with the message.',
    });
  });

  it('offers as the values of a send by prop the constants that the setProp steps of its prop set, in the ways of a router too', () => {
    const router = '  - type: route\n    id: r00001\n    routes:\n      - { id: w00001, when: /a, steps: [{ type: setProp, id: a00001, prop: P, set: x }] }\n    otherwise: { id: w00002, steps: [{ type: setProp, id: a00002, prop: P, set: y }] }\n';
    const drawn = view(`${head}steps:\n${router}  - { type: setProp, id: a00003, prop: Q, set: z }\n${send('P', '{ x: partner-domestic }')}`, demo, en);
    const field = stepField(drawn, '/steps/2', 'endpoints');
    expect(field.type === 'map' && field.key.offers).toEqual(['x', 'y']);
  });

  it('says why the values of a send by prop are not offered while every step that sets its prop reads it from the message', () => {
    const read = view(`${head}steps:\n  - { type: setProp, id: a00001, prop: P, value: /p }\n${send('P', '{ x: partner-domestic }')}`, demo, en);
    const field = stepField(read, '/steps/1', 'endpoints');
    expect(field.type === 'map' && field.key).toEqual({ offers: [], none: 'Each step that sets P reads it from the message: type the values it may take.' });
    // with no step that sets the prop, the prop's own field says so, and the table nothing more
    const unset = view(`${head}steps:\n${send('P', '{ x: partner-domestic }')}`, demo, en);
    const bare = stepField(unset, '/steps/0', 'endpoints');
    expect(bare.type === 'map' && bare.key.none).toBeUndefined();
  });

  it('warns at its key of a value that no step sets the prop to, only while every step that sets the prop sets a constant', () => {
    const constant = `${head}steps:\n  - { type: setProp, id: a00001, prop: P, set: x }\n`;
    const drawn = view(`${constant}${send('P', '{ x: partner-domestic, w: partner-foreign }')}`, demo, en);
    expect(drawn.problems).toEqual([{ path: ['steps', 1, 'endpoints', 'w'], message: 'no step of this flow sets P to w', warning: true, entryKey: true }]);
    // an expression may set the prop to any value the body holds
    const read = view(`${constant}  - { type: setProp, id: a00002, prop: P, value: /p }\n${send('P', '{ x: partner-domestic, w: partner-foreign }')}`, demo, en);
    expect(read.problems).toEqual([]);
  });
});
