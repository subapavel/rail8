import { httpAdminApi, type AdminApi, type Audited, type Counts, type Listed, type ListQuery, type Observation, type Recording, type Runs, type StepLabel, type StepRecord, type Timeline } from '../../src/messages/admin';

/**
 * The labels of each step here, by the short name the fixtures below write it with: a name as its author wrote it, or
 * none, which the screen shows as its type's title; a step inside a process has the calls before it, outermost first.
 */
const LABELS: Record<string, StepLabel[]> = {
  validate: [{ name: null, type: 'validate' }],
  map: [{ name: 'Map to the partner’s format', type: 'xslt' }],
  send: [{ name: 'Send to ACME', type: 'to' }],
  'check/validate': [{ name: null, type: 'process', process: 'check' }, { name: null, type: 'validate' }],
  'check/normalize': [{ name: null, type: 'process', process: 'check' }, { name: 'Normalize addresses', type: 'jq' }],
  'enrich/customer/lookup': [
    { name: 'Enrich order', type: 'process', process: 'enrich' },
    { name: null, type: 'process', process: 'customer' },
    { name: 'Look up customer', type: 'mapping' },
  ],
};

/** The routers of the orders that go by their currency, and the ways of each, as their labels name them. */
const BY_CURRENCY: StepLabel = { name: 'By currency', type: 'route' };
const BY_CUSTOMER: StepLabel = { name: null, type: 'route' };
const WAYS: Record<string, StepLabel[]> = {
  domestic: [BY_CURRENCY, { name: 'Domestic', way: 'when' }],
  eu: [BY_CURRENCY, { name: 'EU', way: 'when' }],
  other: [BY_CURRENCY, { name: null, way: 'otherwise' }],
  // a second way of the same name as the first
  domestic2: [BY_CURRENCY, { name: 'Domestic', way: 'when' }],
  key: [...[BY_CURRENCY, { name: 'Domestic', way: 'when' } as StepLabel], BY_CUSTOMER, { name: null, way: 'when', when: "/Order/Customer/@tier = 'key' and /Order/Total/@amount > 10000" }],
  standard: [...[BY_CURRENCY, { name: 'Domestic', way: 'when' } as StepLabel], BY_CUSTOMER, { name: null, way: 'otherwise' }],
};
for (const [name, labels] of Object.entries({
  route: [BY_CURRENCY],
  'map domestic': [...WAYS.domestic!, { name: 'Map to the domestic format', type: 'xslt' }],
  'send domestic': [...WAYS.domestic!, { name: 'Send to the domestic ERP', type: 'to' }],
  'skip zero': [...WAYS.eu!, { name: 'Skip zero amounts', type: 'filter' }],
  'map eu': [...WAYS.eu!, { name: 'Map to the EU format', type: 'xslt' }],
  'send eu': [...WAYS.eu!, { name: 'Send to the EU hub', type: 'to' }],
  review: [...WAYS.other!, { name: 'Send for review', type: 'to' }],
  'map regional': [...WAYS.domestic2!, { name: 'Map to the regional format', type: 'xslt' }],
  'send regional': [...WAYS.domestic2!, { name: 'Send to the regional ERP', type: 'to' }],
  customer: [...WAYS.domestic!, BY_CUSTOMER],
  priority: [...WAYS.key!, { name: 'Send to the priority queue', type: 'to' }],
  standard: [...WAYS.standard!, { name: 'Send to the standard queue', type: 'to' }],
  archive: [{ name: 'Archive the order', type: 'to' }],
} satisfies Record<string, StepLabel[]>))
  LABELS[name] = labels;

/** The path and labels of step `n` written `name` here; the arrival, step 0, has neither. */
const labelled = (n: number, name: string): Pick<StepRecord, 'path' | 'labels'> =>
  n === 0 ? { path: '', labels: null } : { path: name.split('/').map((_, i) => `a${n}${i}x7q`).join('/'), labels: LABELS[name]! };

const step = (
  n: number,
  name: string,
  startedAt: string,
  outcome: StepRecord['outcome'] = 'OK',
  error: string | null = null,
  connection?: string,
  extra: Partial<StepRecord> = {},
): StepRecord => ({
  step: n,
  attempt: 1,
  ...labelled(n, name),
  outcome,
  error,
  startedAt,
  wallNanos: 1_800_000 + n * 400_000,
  cpuNanos: n === 0 ? null : 900_000 + n * 100_000,
  body: { hash: `sha256:${'4f1c9a'.repeat(2)}${n}`, size: 412 + n * 37, kept: true },
  versions: connection === undefined ? {} : { connection },
  ...extra,
});

/** The orders flow as the node runs it now, recording at `level`, a version that `attempts` ran. */
const ordersNow = (level: Recording['level'], attempts: number[]): Runs => ({
  packageVersion: '2.4.0',
  commit: '9c4e1d07a2b35f6e8d1c0b9a7f6e5d4c3b2a1908',
  recording: { level, payload: 'keep' },
  steps: ['ingress', 'validate', 'map', 'send'].map((name, n) => ({ step: n, ...labelled(n, name), recording: { level: n === 0 ? 'all' : level, payload: 'keep' } })),
  attempts,
});

/** A way of a router here, whose labels {@link WAYS} holds under `name`, with the numbers of its steps, `first` to `end - 1`. */
const way = (name: string, first: number, end: number) => ({ path: `w${name}9k`, labels: WAYS[name]!, first, end });

/**
 * The orders flow as the node runs it now with a router by currency after its validation, recording at `level`, a version
 * that `attempts` ran: the router's ways, by their names in `ways`, each with the names of its steps, the router at a way's
 * name `customer` holding a router of its own; then the archive.
 */
const routedNow = (level: Recording['level'], attempts: number[], ways: Record<string, string[]>): Runs => {
  const names = ['ingress', 'validate', 'route'];
  const routers: Record<number, Runs['steps'][number]['ways']> = { 2: [] };
  for (const [name, steps] of Object.entries(ways)) {
    const first = names.length;
    for (const step of steps) {
      if (step === 'customer') {
        const at = names.push(step) - 1;
        names.push('priority', 'standard');
        routers[at] = [way('key', at + 1, at + 2), way('standard', at + 2, at + 3)];
      } else names.push(step);
    }
    routers[2]!.push(way(name, first, names.length));
  }
  names.push('archive');
  return {
    ...ordersNow(level, attempts),
    steps: names.map((name, n) => ({ step: n, ...labelled(n, name), recording: { level: n === 0 ? 'all' : level, payload: 'keep' }, ...(routers[n] ? { ways: routers[n] } : {}) })),
  };
};

/** The ways of the router by currency of most orders here: Domestic, EU, which skips an order of no amount, and the otherwise. */
const CURRENCIES = { domestic: ['map domestic', 'send domestic'], eu: ['skip zero', 'map eu', 'send eu'], other: ['review'] };

/** The titles of the flow of every message here, and the names of the connection its sends go through. */
const NAMED = {
  flowTitle: 'Orders to the partner',
  packageTitle: 'Demo',
  connections: { 'acme/erp/rest': { name: 'REST API', removed: false, system: { name: 'ACME ERP', removed: false }, party: { name: 'ACME Corporation' } } },
};

const STOPPED = "connection 'acme/erp/rest' cannot serve the send: stopped by dirk at 2026-11-23T09:48:31Z";

/** The phrase the node recorded beside {@link STOPPED}. */
const stopped: StepRecord['phrase'] = {
  namespace: 'platform',
  code: 'cannot-serve-stopped',
  template: "connection '{connection}' cannot serve the send: stopped by {by} at {at}",
  values: { connection: 'acme/erp/rest', by: 'dirk', at: '2026-11-23T09:48:31Z' },
  refs: { connection: { kind: 'connection', key: 'acme/erp/rest' } },
};

/** What a step that failed without a phrase recorded, as it came. */
const REFUSED = 'java.net.ConnectException: Connection refused: erp.acme.example/10.0.4.17:443\n\tat java.base/sun.nio.ch.Net.pollConnect(Native Method)';

/** An order whose send failed while its connection was stopped, and failed again, its partner refusing the connection, when a technical account retried it. */
const orders: Timeline = {
  id: 'm-7f3a',
  flow: 'demo/orders',
  ...NAMED,
  runs: ordersNow('all', [1, 2]),
  attemptsStartAt: 'arrival',
  names: { 'connection:acme/erp/rest': { name: 'REST API' } },
  steps: [
    step(0, 'ingress', '2026-11-23T09:50:00Z', 'OK', null, undefined, { wallNanos: 0 }),
    step(1, 'validate', '2026-11-23T09:50:00.004Z', 'OK', null, undefined, { wallNanos: 3_100_000 }),
    step(2, 'map', '2026-11-23T09:50:00.0075Z', 'OK', null, undefined, { wallNanos: 6_400_000 }),
    step(3, 'send', '2026-11-23T09:50:00.0142Z', 'FAILED', STOPPED, 'acme/erp/rest', {
      wallNanos: 1_200_000, phrase: stopped,
      headers: { 'Content-Type': 'application/xml', 'X-Order-Id': 'A-7' },
      props: { currency: 'CZK', priority: false },
      log: { lines: [
        { at: '2026-11-23T09:50:00.0142Z', level: 'DEBUG', logger: 'orders.delivery', text: 'Preparing order A-7' },
        { at: '2026-11-23T09:50:00.0151Z', level: 'ERROR', logger: 'orders.delivery', text: 'Delivery failed', thrown: 'Connection stopped' },
      ], dropped: 0 },
    }),
    step(1, 'validate', '2026-11-23T09:52:40.003Z', 'OK', null, undefined, { attempt: 2, wallNanos: 2_900_000 }),
    step(2, 'map', '2026-11-23T09:52:40.0062Z', 'OK', null, undefined, { attempt: 2, wallNanos: 5_800_000 }),
    step(3, 'send', '2026-11-23T09:52:40.0123Z', 'FAILED', REFUSED, 'acme/erp/rest', { attempt: 2, wallNanos: 1_100_000 }),
  ],
};

/** An order that went through every step, which no one has acted on since. */
const delivered: Timeline = {
  id: 'm-7f39',
  flow: 'demo/orders',
  ...NAMED,
  runs: ordersNow('all', [1]),
  attemptsStartAt: 'arrival',
  steps: [
    step(0, 'ingress', '2026-11-23T09:42:10Z', 'OK', null, undefined, { wallNanos: 0 }),
    step(1, 'validate', '2026-11-23T09:42:10.0042Z', 'OK', null, undefined, { wallNanos: 3_000_000 }),
    step(2, 'map', '2026-11-23T09:42:10.0075Z', 'OK', null, undefined, { wallNanos: 6_100_000 }),
    step(3, 'send', '2026-11-23T09:42:10.0141Z', 'OK', null, 'acme/erp/rest', { wallNanos: 38_400_000 }),
  ],
};

/** An order of a flow that records only its arrival and its last step, so its steps in between have no record. */
const sparse: Timeline = {
  id: 'm-7f36',
  flow: 'demo/orders',
  ...NAMED,
  runs: ordersNow('ends', [1]),
  attemptsStartAt: 'arrival',
  steps: [
    step(0, 'ingress', '2026-11-23T09:12:31Z', 'OK', null, undefined, { wallNanos: 0 }),
    step(3, 'send', '2026-11-23T09:12:31.0139Z', 'OK', null, 'acme/erp/rest', { wallNanos: 36_700_000 }),
  ],
};

/**
 * An order checked and enriched in processes its flow calls, one inside another: it was
 * validated and normalised in the process check, and the lookup of its customer failed in the process customer, which
 * the process enrich calls.
 */
const inProcesses: Timeline = {
  id: 'm-7f35',
  flow: 'demo/orders',
  ...NAMED,
  attemptsStartAt: 'arrival',
  steps: [
    step(0, 'ingress', '2026-11-23T09:05:12Z', 'OK', null, undefined, { wallNanos: 0 }),
    step(1, 'check/validate', '2026-11-23T09:05:12.0041Z', 'OK', null, undefined, { wallNanos: 2_800_000 }),
    step(2, 'check/normalize', '2026-11-23T09:05:12.0071Z', 'OK', null, undefined, { wallNanos: 1_900_000 }),
    step(3, 'enrich/customer/lookup', '2026-11-23T09:05:12.0093Z', 'FAILED', 'customer 4711 not found in the customer register', undefined, { wallNanos: 12_600_000 }),
  ],
};

/** Step `n`, named `name` here, of an order through a router, `ms` milliseconds after its arrival at 09:30:00, under `path` when given. */
const routed = (n: number, name: string, ms: number, extra: Partial<StepRecord> = {}): StepRecord =>
  step(n, name, `2026-11-23T09:30:00.${String(ms * 1000).padStart(6, '0')}Z`, 'OK', null, undefined, { wallNanos: n === 0 ? 0 : 1_600_000 + n * 200_000, ...extra });

/** Step 2, the router by currency, recorded under the path of its way `name`. */
const decided = (name: string, ms: number) => routed(2, 'route', ms, { path: way(name, 0, 0).path, labels: WAYS[name]!, wallNanos: 300_000 });

/** An order in the home currency, which took the way Domestic, recorded at every step: the EU's steps and the otherwise's did not run. */
const domestic: Timeline = {
  id: 'm-7f34',
  flow: 'demo/orders',
  ...NAMED,
  runs: routedNow('all', [1], CURRENCIES),
  attemptsStartAt: 'arrival',
  steps: [routed(0, 'ingress', 0), routed(1, 'validate', 1), decided('domestic', 4), routed(3, 'map domestic', 5), routed(4, 'send domestic', 8), routed(9, 'archive', 21)],
};

/** An order in no currency the router knows, which took the otherwise, recorded at every step. */
const otherwise: Timeline = {
  ...domestic,
  id: 'm-7f33',
  steps: [routed(0, 'ingress', 0), routed(1, 'validate', 1), decided('other', 4), routed(8, 'review', 5), routed(9, 'archive', 18)],
};

/** An order in euros of no amount, which the EU's way ended, recorded at the level ends: its arrival, the decision and the step that ended it. */
const ended: Timeline = {
  ...domestic,
  id: 'm-7f32',
  runs: routedNow('ends', [1], CURRENCIES),
  steps: [routed(0, 'ingress', 0), decided('eu', 4), routed(5, 'skip zero', 5, { outcome: 'FILTERED' })],
};

/** An order in the home currency of a key customer: the router of the way Domestic sent it to the priority queue, recorded at every step. */
const nested: Timeline = {
  ...domestic,
  id: 'm-7f31',
  runs: routedNow('all', [1], { domestic: ['map domestic', 'customer'], eu: ['map eu', 'send eu'], other: ['review'] }),
  steps: [
    routed(0, 'ingress', 0),
    routed(1, 'validate', 1),
    decided('domestic', 4),
    routed(3, 'map domestic', 5),
    routed(4, 'customer', 8, { path: way('key', 0, 0).path, labels: WAYS.key!, wallNanos: 200_000 }),
    routed(5, 'priority', 9),
    routed(10, 'archive', 19),
  ],
};

/** An order of the flow whose router has two ways named Domestic, the second for regional orders, which it took; recorded at the level ends. */
const twins: Timeline = {
  ...domestic,
  id: 'm-7f30',
  runs: routedNow('ends', [1], { domestic: ['map domestic', 'send domestic'], domestic2: ['map regional', 'send regional'], other: ['review'] }),
  steps: [routed(0, 'ingress', 0), decided('domestic2', 4), routed(8, 'archive', 19)],
};

/** An order whose archive failed, recorded at the level errors: neither the decision nor a step of a way is recorded. */
const unknownWay: Timeline = {
  ...domestic,
  id: 'm-7f2e',
  runs: routedNow('errors', [1], CURRENCIES),
  steps: [routed(0, 'ingress', 0), routed(9, 'archive', 14, { outcome: 'FAILED', error: 'the archive refused the order: no space left' })],
};

/** An order recorded at the level ends before its flow had a router, by a version of it that the node no longer runs. */
const beforeWays: Timeline = {
  ...domestic,
  id: 'm-7f2f',
  runs: routedNow('ends', [], CURRENCIES),
  steps: [step(0, 'ingress', '2026-11-20T08:12:31Z', 'OK', null, undefined, { wallNanos: 0 }), step(3, 'send', '2026-11-20T08:12:31.0139Z', 'OK', null, 'acme/erp/rest', { wallNanos: 36_700_000 })],
};

const listed = (id: string, status: Listed['status'], startedAt: string, order: string): Listed => ({
  id,
  flow: 'demo/orders',
  status,
  startedAt,
  durationNanos: 16_000_000,
  keys: { order },
});

/** Who acted on the failed order: a holder of the message bodies role viewed a payload, and a technical account retried it once before. */
const audited: Audited[] = [
  { id: 41, at: '2026-11-23T09:58:12Z', action: 'message.body.view', actor: 'dirk', via: 'session', credential: '3f9c0a7d21b84e65', detail: { step: 2 } },
  { id: 37, at: '2026-11-23T09:52:40Z', action: 'message.retry', actor: 'ci-ops', via: 'token', credential: 'a1d27c9e40f3b851', detail: {} },
];

/** The messages of the list, newest first: one in each status. */
const LISTED: Listed[] = [
  listed('m-7f3b', 'running', '2026-11-23T09:51:30Z', 'A-8'),
  listed(orders.id, 'failed', '2026-11-23T09:50:00Z', 'A-7'),
  listed('m-7f39', 'completed', '2026-11-23T09:42:10Z', 'A-6'),
  listed('m-7f38', 'completed', '2026-11-23T09:31:55Z', 'A-5'),
  listed('m-7f37', 'cancelled', '2026-11-23T09:20:04Z', 'A-4'),
];

/** The rows of the list `query` names, its status not applied. */
const rowsOf = (query: ListQuery) => LISTED.filter((row) => query.key === undefined || row.keys[query.key.name] === query.key.value);

/** How the node answers for the counts by status: exactly, past its limit, ended by the database, or not at all, being older than the page. */
export type CountsAnswer = 'exact' | 'bound' | 'ended' | 'no-route';

/** The counts a node of `answer` gives through the page's own client, which reads its refusals. */
function countsOf(answer: CountsAnswer): AdminApi['counts'] {
  const refused = (status: number, body: unknown) => httpAdminApi((async () => new Response(JSON.stringify(body), { status })) as typeof fetch).counts;
  if (answer === 'ended') return refused(503, { error: 'the database ended the count', code: 'counts-ended', values: { seconds: 5 } });
  if (answer === 'no-route') return refused(404, { error: 'no such route', code: 'no-route', values: {} });
  if (answer === 'bound') return async () => ({ completed: 1_998_412, failed: 1_203, running: 385, cancelled: 1, since: '2026-11-23T09:29:59Z' });
  return async (query): Promise<Counts> => {
    const counts: Counts = { completed: 0, failed: 0, running: 0, cancelled: 0, since: null };
    for (const row of rowsOf(query)) counts[row.status]++;
    return counts;
  };
}

/**
 * The messages of the pictures: a few recent orders, one in each status, each with its business key; the failed one
 * failed at its last step twice and has an audit, the others have none; and, opened by their ids, an order of which only
 * the arrival and the last step were recorded, an order whose steps ran in processes its flow calls, and orders through
 * a router by currency: down a named way, the otherwise, a way that ended it, a router nested in a way, one of two ways
 * of one name, one whose way is not recorded, and one recorded before the flow had the router. The counts by status are
 * those rows' unless `answer` says otherwise.
 */
export function pictureMessages(answer: CountsAnswer = 'exact'): AdminApi {
  const start = '2026-11-23T09:42:10Z';
  const completed: Timeline = { ...delivered, id: 'm-order-42', executions: [{
    id: 'run-orders', attempt: 1, level: 'TRACE', startedAt: start, terminal: { outcome: 'returned', at: '2026-11-23T09:42:11Z' },
  }] };
  const input = { role: 'input' as const, message: completed.id, headers: { 'content-type': 'application/xml', 'x-source': 'Orders' },
    properties: { order: { number: 'PO-42', lines: 3 } }, mediaType: 'application/xml', size: 428, incomplete: false, availability: 'policy' };
  const observed: Observation = { id: 'visit-map', ordinal: 3, step: 2, type: 'mapping', path: 'orders/map', startedAt: start,
    durationNanos: 4750000, discarded: false, outcome: 'forwarded', log: { lines: [], dropped: 0 }, input,
    output: { ...input, role: 'first-forwarded', mediaType: 'application/json', headers: { 'content-type': 'application/json' } } };
  return {
    list: async (query) => ({ items: rowsOf(query).filter((row) => query.status === undefined || row.status === query.status), next: null }),
    counts: countsOf(answer),
    flows: async () => [{ id: 'demo/orders', title: 'Orders to the partner', packageTitle: 'Demo' }],
    timeline: async (id) => [orders, delivered, completed, sparse, inProcesses, domestic, otherwise, ended, nested, twins, unknownWay, beforeWays].find((t) => t.id === id) ?? null,
    visits: async () => ({ items: [observed], next: null }),
    observation: async () => observed,
    payload: async () => ({ contentType: 'application/json', text: '{"order":"A-7"}', complete: true }),
    restart: async (id) => ({ id, attempt: 2 }),
    texts: async () => null,
    audit: async (id) => ({ items: id === orders.id ? audited : [], next: null }),
  };
}
