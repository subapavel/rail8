import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test, vi } from 'vitest';
import { page, userEvent } from 'vitest/browser';
import { chooseLanguage, currentLanguage } from '../language';
import { SessionGate } from '../SessionGate';
import { sessionClient, type Me } from '../session';
import { Shell } from '../Shell';
import { AdminError, httpAdminApi, type AdminApi, type Audited, type Counts, type Listed, type ListQuery, type Runs, type StepLabel, type StepRecord, type Timeline } from './admin';
import { messagesScreen } from './screen';
import type { Phrase } from '../phrase';
import { opened } from '../motion-test';

/**
 * The path and labels of step `n`, written `<call>/…/<step>` in `name` here: each call unnamed, by the process it calls,
 * and the step named; none for the arrival, step 0.
 */
function labelled(n: number, name: string): { path: string; labels: StepLabel[] | null } {
  if (n === 0) return { path: '', labels: null };
  const parts = name.split('/');
  const labels = parts.map((part, i): StepLabel => (i < parts.length - 1 ? { name: null, type: 'process', process: part } : { name: part, type: 'xslt' }));
  return { path: parts.map((_, i) => `p${n}c${i}`).join('/'), labels };
}

function step(attempt: number, n: number, name: string, extra: Partial<StepRecord> = {}): StepRecord {
  return {
    step: n,
    attempt,
    ...labelled(n, name),
    outcome: 'OK',
    error: null,
    startedAt: `2026-11-17T10:0${attempt}:0${n}Z`,
    wallNanos: 2_500_000,
    cpuNanos: null,
    body: { hash: `sha256:${attempt}${n}`, size: 11, kept: true },
    ...extra,
  };
}

/** The HTTP adapter's answer of 503 through the connection acme/erp/rest, as the timeline carries it. */
const status503: Phrase = {
  namespace: 'component',
  scheme: 'http',
  code: 'status-from',
  template: 'HTTP {status} from {connection}',
  values: { status: 503, connection: 'acme/erp/rest' },
  refs: { connection: { kind: 'connection', key: 'acme/erp/rest' } },
};

const failedTwice: Timeline = {
  id: 'm-1',
  flow: 'demo/orders',
  flowTitle: 'Orders to the partner',
  packageTitle: 'Demo',
  names: { 'connection:acme/erp/rest': { name: 'REST API' } },
  steps: [
    step(1, 0, 'arrival', { keys: { order: 'A-7' } }),
    step(1, 1, 'send', { outcome: 'FAILED', error: 'HTTP 503 from acme/erp/rest', phrase: status503, cpuNanos: 1_500 }),
    step(2, 0, 'arrival'),
    step(2, 1, 'send', { outcome: 'FAILED', error: 'partner refused: 502', body: { hash: 'sha256:21', size: 4, kept: false } }),
  ],
};

const delivered: Timeline = { id: 'm-2', flow: 'demo/orders', steps: [step(1, 0, 'arrival'), step(1, 1, 'send')] };

/** Saved at its arrival, then 19.6 ms waiting for a worker; 100 µs between its two steps is too short for a row of its own. */
const waited: Timeline = {
  id: 'm-3',
  flow: 'demo/invoice-async',
  steps: [
    step(1, 0, 'ingress', { startedAt: '2026-11-20T09:50:08.535Z', wallNanos: 0 }),
    step(1, 1, 'validate', { startedAt: '2026-11-20T09:50:08.554600Z', wallNanos: 2_200_000, cpuNanos: 1_000_000 }),
    step(1, 2, 'send', { startedAt: '2026-11-20T09:50:08.556900Z', wallNanos: 4_300_000, cpuNanos: 3_000_000 }),
  ],
};

/** Sent through a connection: refused once while the connection was stopped, then delivered by the retry. */
const throughConnection: Timeline = {
  id: 'm-4',
  flow: 'demo/sftp-invoice',
  steps: [
    step(1, 0, 'ingress'),
    step(1, 1, 'partner', {
      outcome: 'FAILED',
      error: "connection 'acme/erp/rest' cannot serve the send: stopped by ops at 2026-11-17T09:58:00Z",
      phrase: {
        namespace: 'platform',
        code: 'cannot-serve-stopped',
        template: "connection '{connection}' cannot serve the send: stopped by {by} at {at}",
        values: { connection: 'acme/erp/rest', by: 'ops', at: '2026-11-17T09:58:00Z' },
        refs: { connection: { kind: 'connection', key: 'acme/erp/rest' } },
      },
      versions: { connection: 'acme/erp/rest' },
    }),
    step(2, 0, 'ingress'),
    step(2, 1, 'partner', { versions: { connection: 'acme/erp/rest' } }),
  ],
  connections: {
    'acme/erp/rest': { name: 'REST API', removed: false, system: { name: 'ACME ERP', removed: false }, party: { name: 'ACME Corporation' } },
  },
  names: { 'connection:acme/erp/rest': { name: 'REST API' } },
};

/** Sent through a connection of a system removed since, through one of a system of no partner, and through one the environment does not hold. */
const throughOthers: Timeline = {
  id: 'm-11',
  flow: 'demo/sftp-invoice',
  steps: [
    step(1, 0, 'ingress'),
    step(1, 1, 'archive', { versions: { connection: 'books/sftp' } }),
    step(1, 2, 'outbox', { versions: { connection: 'billing/sftp' } }),
    step(1, 3, 'crm', { versions: { connection: 'crm/api' } }),
  ],
  connections: {
    'books/sftp': { name: 'Archive', removed: false, system: { name: 'Books', removed: true }, party: null },
    'billing/sftp': { name: 'SFTP outbox', removed: false, system: { name: 'Billing', removed: false }, party: null },
    'crm/api': { name: null, removed: false, system: null, party: null },
  },
};

/** Recorded as a flow of the level ends records it: the arrival and the last step, steps 1 and 2 in between not recorded. */
const ends: Timeline = {
  id: 'm-5',
  flow: 'demo/orders',
  steps: [step(1, 0, 'ingress', { wallNanos: 0 }), step(1, 3, 'send', { startedAt: '2026-11-17T10:01:00.010Z', wallNanos: 4_000_000 })],
};

/** Only its step 2 recorded, as for a flow of the level errors or a message a split made: nothing is known of the steps before it. */
const errorsOnly: Timeline = {
  id: 'm-6',
  flow: 'demo/orders',
  steps: [step(1, 2, 'send', { outcome: 'FAILED', error: 'partner refused: 503' })],
};

/**
 * The flow of m-7 as the node runs it now, deployed from `commit`: three steps after its arrival, which records all of
 * itself, recorded at the level ends, run by `attempts`.
 */
const runsNow = (attempts: number[], commit: string | null = '4f1c2e9'): Runs => ({
  packageVersion: '2.4.0',
  commit,
  recording: { level: 'ends', payload: 'keep' },
  steps: ['ingress', 'validate', 'map', 'send'].map((name, n) => ({ step: n, ...labelled(n, name), recording: { level: n === 0 ? 'all' : 'ends', payload: 'keep' } })),
  attempts,
});

/** Recorded at the level ends, as the node runs it now: the arrival, then send failed; the retry ran from step 1 and delivered it. */
const known: Timeline = {
  id: 'm-7',
  flow: 'demo/orders',
  attemptsStartAt: 'arrival',
  runs: runsNow([1, 2]),
  steps: [
    step(1, 0, 'ingress', { wallNanos: 0 }),
    step(1, 3, 'send', { startedAt: '2026-11-17T10:01:00.010Z', wallNanos: 4_000_000, outcome: 'FAILED', error: 'partner refused: 503' }),
    step(2, 3, 'send', { startedAt: '2026-11-17T10:02:00Z', wallNanos: 3_000_000 }),
  ],
};

/**
 * Run through processes the flow calls, one inside another, as the node records their steps, `<call>/<step>`: step 1
 * validated in the process check, step 2 ran there without a record, and step 3 failed in the process customer, which
 * the process enrich calls.
 */
const inProcesses: Timeline = {
  id: 'm-13',
  flow: 'demo/orders',
  attemptsStartAt: 'arrival',
  runs: {
    ...runsNow([1]),
    steps: ['ingress', 'check/validate', 'check/normalize', 'enrich/customer/lookup'].map((name, n) => ({ step: n, ...labelled(n, name), recording: { level: 'ends', payload: 'keep' } })),
  },
  steps: [
    step(1, 0, 'ingress', { wallNanos: 0 }),
    step(1, 1, 'check/validate', { startedAt: '2026-11-17T10:01:00.001Z' }),
    step(1, 3, 'enrich/customer/lookup', { startedAt: '2026-11-17T10:01:00.010Z', outcome: 'FAILED', error: 'lookup refused' }),
  ],
};

/**
 * Labelled as the flow was when its rows were written: step 1 unnamed, step 2 recorded before the node kept labels, step 3
 * named with a slash in its name, inside a call named by its author.
 */
const byLabels: Timeline = {
  id: 'm-14',
  flow: 'demo/orders',
  steps: [
    step(1, 0, 'ingress', { wallNanos: 0 }),
    step(1, 1, 'xslt', { labels: [{ name: null, type: 'xslt' }] }),
    step(1, 2, 'map', { path: 'map', labels: null }),
    step(1, 3, 'send', { path: 'k3f9x2/q81mzc', labels: [{ name: 'Enrich customer', type: 'process', process: 'enrich' }, { name: 'A/B to Partner', type: 'to' }] }),
  ],
};

/** m-7 as read from a node that now runs another commit of its flow, which none of its attempts ran. */
const otherVersion: Timeline = { ...known, id: 'm-8', runs: runsNow([]) };

/** m-7 as read from a node that runs its flow recording every step: steps it did not record can only have been lost. */
const allLevel: Timeline = {
  ...known,
  id: 'm-10',
  runs: { ...runsNow([1, 2]), recording: { level: 'all', payload: 'keep' }, steps: runsNow([]).steps.map((s) => ({ ...s, recording: { level: 'all', payload: 'keep' } })) },
};

/** m-7 as read from a node that runs its flow deployed from no repository, so no attempt is known to have run it. */
const noCommit: Timeline = { ...known, id: 'm-9', runs: runsNow([], null) };

/** A router with branches, step 1, whose first two ways have one name: only their paths and their numbers tell them apart. */
const router: StepLabel = { name: 'By currency', type: 'route' };
const domestic = (path: string, first: number, end: number) => ({ path, labels: [router, { name: 'Domestic', way: 'when' as const }], first, end });

/**
 * Recorded at the level ends through the router of step 1, as the node runs it now: the decision under the path of the
 * second way named Domestic, whose steps 4 and 5 ran without a record, and the last step after the ways; the first way's
 * steps 2 and 3 did not run, and the otherwise has no steps.
 */
const throughRouter: Timeline = {
  id: 'm-15',
  flow: 'demo/orders',
  attemptsStartAt: 'arrival',
  runs: {
    ...runsNow([1]),
    steps: ['ingress', 'route', 'map home', 'send home', 'map abroad', 'send abroad', 'archive'].map((name, n) => ({
      step: n,
      ...labelled(n, name),
      ...(n === 1 ? { labels: [router], ways: [domestic('w1', 2, 4), domestic('w2', 4, 6), { path: 'w3', labels: [router, { name: null, way: 'otherwise' as const }], first: 6, end: 6 }] } : {}),
      recording: { level: 'ends', payload: 'keep' },
    })),
  },
  steps: [
    step(1, 0, 'ingress', { wallNanos: 0 }),
    step(1, 1, 'route', { path: 'w2', labels: domestic('w2', 4, 6).labels, startedAt: '2026-11-17T10:01:00.001Z' }),
    step(1, 6, 'archive', { startedAt: '2026-11-17T10:01:00.010Z' }),
  ],
};

/** A condition too long for one line, of a branch of the router of step 1 that has no name. */
const condition = "/Invoice/Lines/Line[@currency != /Invoice/Header/@currency and @amount > 0]/@currency = 'EUR'";
const byCondition = { path: 'w2', labels: [router, { name: null, way: 'when' as const, when: condition }], first: 4, end: 6 };

/** m-15 with its second branch unnamed, named by its condition: the decision is recorded under it. */
const throughCondition: Timeline = {
  ...throughRouter,
  id: 'm-16',
  runs: { ...throughRouter.runs!, steps: throughRouter.runs!.steps.map((s) => (s.step === 1 ? { ...s, ways: [domestic('w1', 2, 4), byCondition, s.ways![2]!] } : s)) },
  steps: throughRouter.steps.map((s) => (s.step === 1 ? { ...s, labels: byCondition.labels } : s)),
};

/** m-1's audit, newest first: a view of a payload by a session, a retry by a token, and on the next page a row from before users. */
const audited: Audited[] = [
  { id: 9, at: '2026-11-17T10:05:00Z', action: 'message.body.view', actor: 'anna', via: 'session', credential: '0123456789abcdef', detail: { step: 1, remote: '10.0.0.7' } },
  { id: 8, at: '2026-11-17T10:02:00Z', action: 'message.retry', actor: 'ci-deploy', via: 'token', credential: 'fedcba9876543210', detail: {} },
  { id: 3, at: '2026-11-16T09:00:00Z', action: 'message.cancel', actor: 'ops', via: 'declared', credential: null, detail: { reason: 'stale' } },
];

function row(id: string, extra: Partial<Listed> = {}): Listed {
  return { id, flow: 'demo/orders', status: 'completed', startedAt: '2026-11-19T07:30:00Z', durationNanos: 2_500_000, keys: {}, ...extra };
}

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });

/** When the list's range ends in these tests. */
const NOW = new Date('2026-11-19T08:00:00Z');

/** A step whose time limit passed while the partner's own words were its failure, which the screen shows as they came. */
const timedOut: Timeline = {
  id: 'm-12',
  flow: 'demo/orders',
  names: {},
  steps: [
    step(1, 0, 'arrival'),
    step(1, 1, 'enrich', {
      outcome: 'FAILED',
      error: 'its time limit of PT5S passed',
      phrase: {
        namespace: 'platform',
        code: 'step-timed-out',
        template: 'its time limit of {after} passed',
        values: { after: 'PT5S' },
        refs: {},
        cause: { namespace: 'platform', code: 'failure-text', template: '{text}', values: { text: { quote: 'lookup service: no customer 42' } }, refs: {} },
      },
    }),
  ],
};

/** An admin API over the two messages above, listed newest first a page at a time; every call can be replaced in a test. */
function fakeApi(overrides: Partial<AdminApi> = {}): AdminApi {
  const byId = new Map(
    [failedTwice, delivered, waited, throughConnection, throughOthers, ends, errorsOnly, known, otherVersion, noCommit, allLevel, timedOut, inProcesses, byLabels, throughRouter, throughCondition].map((t) => [t.id, t]),
  );
  return {
    list: vi.fn(async (_query: ListQuery, after?: string) =>
      after === undefined
        ? { items: [row('m-1', { status: 'failed', startedAt: '2026-11-19T07:50:00Z', keys: { order: 'A-7' } })], next: 'page-2' }
        : { items: [row('m-2')], next: null },
    ),
    counts: vi.fn(async (): Promise<Counts> => ({ completed: 12, failed: 2, running: 1, cancelled: 0, since: null })),
    flows: vi.fn(async () => [
      { id: 'demo/invoices', title: 'Invoices to the partner', packageTitle: 'Demo' },
      { id: 'demo/orders', title: 'Orders to the partner', packageTitle: 'Demo' },
    ]),
    timeline: vi.fn(async (id: string) => byId.get(id) ?? null),
    payload: vi.fn(async () => ({ contentType: 'application/json', text: '{"order":7}', complete: true })),
    restart: vi.fn(async (id: string) => ({ id, attempt: 3 })),
    audit: vi.fn(async (id: string, after?: string) =>
      id !== 'm-1' ? { items: [], next: null } : after === undefined ? { items: audited.slice(0, 2), next: 'older' } : { items: audited.slice(2), next: null },
    ),
    texts: vi.fn(async () => null),
    ...overrides,
  };
}

let root: Root | undefined;
let host: HTMLElement | undefined;

function render(api: AdminApi) {
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(<Shell screens={[messagesScreen(api, () => NOW)]} start="messages" />);
}

/** An operator whose session may read messages but neither restart them nor see their bodies. */
const READER: Me = {
  name: 'anna',
  kind: 'person',
  roles: ['viewer'],
  actions: ['message.read'],
  refused: {
    'message.retry': { code: 'not-allowed', needs: ['operator', 'administrator'] },
    'message.body': { code: 'not-allowed', needs: ['operator', 'administrator'] },
  },
  via: 'session',
  firstPassword: false,
  expiresAt: '2026-11-19T20:00:00Z',
  emergencyKey: false,
  session: '0123456789abcdef',
};

/** The screen behind the session gate, for a session that `GET /session` answers with `me`. */
function renderAs(api: AdminApi, me: Me) {
  const client = sessionClient({
    send: (async () => new Response(JSON.stringify(me), { status: 200, headers: { 'content-type': 'application/json' } })) as typeof fetch,
    reload: () => undefined,
    timer: () => new Promise(() => undefined),
  });
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(
    <SessionGate client={client}>
      <Shell screens={[messagesScreen(api, () => NOW)]} start="messages" />
    </SessionGate>,
  );
}

afterEach(async () => {
  root?.unmount();
  host?.remove();
  chooseLanguage('en');
  localStorage.removeItem('rail8.language');
  await page.viewport(1280, 800);
});

/** A window too narrow for the list and a message side by side, where the list shows every column. */
const NARROW = { width: 1100, height: 800 };

const tab = (name: string) => page.getByRole('tab', { name });

/** Opens the message `id` in a tab of its own by typing its id beside Open. */
async function openTab(id: string) {
  await page.getByRole('textbox', { name: 'Message id' }).fill(id);
  await page.getByRole('button', { name: 'Open', exact: true }).click();
  await expect.element(tab(id)).toHaveAttribute('aria-selected', 'true');
}
const lastHour = { from: '2026-11-19T07:00:00.000Z', to: '2026-11-19T08:00:00.000Z' };

describe('Messages', () => {
  test.each([
    ['returned', 'Returned', 'FAILED'],
    ['threw', 'Threw', 'OK'],
    [null, 'Unknown', 'OK'],
  ] as const)('shows the pipeline terminal %s independently of its last step', async (outcome, label, stepOutcome) => {
    const execution: NonNullable<Timeline['executions']>[number] = {
      id: 'run-one', attempt: 1, level: 'TRACE', startedAt: NOW.toISOString(),
      terminal: outcome === null ? null : { outcome, at: NOW.toISOString() },
    };
    const timeline = { ...delivered, executions: [execution], steps: [step(1, 1, 'map', { outcome: stepOutcome })] };
    render(fakeApi({ timeline: async () => timeline }));
    await openTab(timeline.id);
    await expect.element(page.getByRole('region', { name: 'Execution 1' }).getByText(label, { exact: true })).toBeVisible();
  });

  test('inspects the recorded envelope and log of the selected attempt through the admin API', async () => {
    const records = [
      step(1, 0, 'arrival'),
      step(1, 1, 'map'),
      step(2, 1, 'map', {
        outcome: 'FAILED', error: 'invalid quantity', headers: { 'x-source': 'warehouse' },
        props: { quantity: 0, accepted: false },
        log: { lines: [{ at: '2026-11-17T10:02:01Z', level: 'TRACE', logger: 'order.udf', text: 'Reading quantity', thrown: 'InvalidQuantity' }], dropped: 3 },
      }),
      step(2, 2, 'filter', { outcome: 'FILTERED', headers: {}, body: { hash: 'sha256:22', size: 12, kept: false } }),
    ];
    const send = vi.fn(async (url: RequestInfo | URL) =>
      String(url) === '/admin/messages/m-1' ? json(200, { ...failedTwice, steps: records })
        : String(url) === '/admin/messages/m-1/steps/1/body?attempt=2' ? new Response('second attempt input')
        : json(404, {}));
    const { timeline, payload } = httpAdminApi(send);
    render(fakeApi({ timeline, payload }));
    await openTab('m-1');
    const inspect = (n: number, attempt: number) => page.getByRole('button', { name: `Inspect step ${n}, attempt ${attempt}` });
    await inspect(0, 1).click();
    await expect.element(page.getByText('Flow input', { exact: true })).toBeVisible();
    await inspect(1, 1).click();
    await expect.element(page.getByText('Step output', { exact: true })).toBeVisible();
    await expect.element(page.getByText('Unavailable in this record')).toBeVisible();
    await inspect(2, 2).click();
    await expect.element(page.getByText('Step output (filtered)')).toBeVisible();
    await expect.element(page.getByText('No headers recorded')).toBeVisible();
    const filtered = page.getByRole('region', { name: 'Step 2, attempt 2' });
    await filtered.getByRole('tab', { name: 'Payload' }).click();
    await expect.element(filtered.getByText('Payload availability is unknown')).toBeVisible();
    await inspect(1, 2).click();
    const detail = page.getByRole('region', { name: 'Step 1, attempt 2' });
    await expect.element(detail.getByText('Step input')).toBeVisible();
    await expect.element(detail.getByText('warehouse')).toBeVisible();
    await detail.getByRole('tab', { name: 'Properties' }).click();
    await expect.element(detail.getByText('0', { exact: true })).toBeVisible();
    await expect.element(detail.getByText('false', { exact: true })).toBeVisible();
    await detail.getByRole('tab', { name: 'Log' }).click();
    for (const word of ['TRACE', 'order.udf', 'Reading quantity', 'InvalidQuantity', 'Omitted log lines: 3']) {
      await expect.element(detail.getByText(word, { exact: true })).toBeVisible();
    }
    expect(send.mock.calls.map(([url]) => String(url))).toEqual(['/admin/messages/m-1']);
    await detail.getByRole('tab', { name: 'Payload' }).click();
    await expect.element(detail.getByText('Payload provenance is unverified')).toBeVisible();
    expect(send.mock.calls.map(([url]) => String(url))).toEqual(['/admin/messages/m-1']);
  });

  test('opens on the messages of the last hour, newest first a page at a time', async () => {
    const api = fakeApi();
    render(api);
    const list = page.getByRole('table', { name: 'Messages' });
    await expect.element(list.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(api.list).toHaveBeenCalledWith(lastHour);
    await expect.element(list.getByText('Nov 19, 2026, 07:50 UTC')).toBeVisible();
    await expect.element(list.getByText('Failed')).toBeVisible();
    expect(list.getByText('order=A-7').elements()).toHaveLength(0);

    await page.getByRole('button', { name: 'Load more' }).click();
    await expect.element(list.getByRole('button', { name: 'm-2' })).toBeVisible();
    expect(api.list).toHaveBeenLastCalledWith(lastHour, 'page-2');
    await expect.element(list.getByText('Completed')).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'Load more' })).not.toBeInTheDocument();

  });

  test('shows each status as a dot with its word, and its counts each with its dot', async () => {
    render(fakeApi());
    const failed = page.getByRole('table', { name: 'Messages' }).getByText('Failed', { exact: true });
    await expect.element(failed).toBeVisible();
    expect(failed.element().closest('.ant-badge-status')?.querySelector('.ant-badge-status-error')).not.toBeNull();
    const running = page.getByRole('group', { name: 'Messages by status' }).getByRole('button', { name: 'Running 1' });
    await expect.element(running).toBeVisible();
    expect(running.element().querySelector('.ant-badge-status-processing')).not.toBeNull();
  });

  test('Reset goes back to the last hour of every flow, and Refresh reads the list again up to now', async () => {
    const api = fakeApi();
    let now = NOW;
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
    root.render(<Shell screens={[messagesScreen(api, () => now)]} start="messages" />);
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    await page.getByRole('combobox', { name: 'Status' }).click();
    await opened(page.getByRole('option', { name: 'Failed', exact: true }));
    await page.getByRole('option', { name: 'Failed', exact: true }).click();
    await page.getByRole('textbox', { name: 'Key name' }).fill('order');
    await page.getByRole('textbox', { name: 'Key value' }).fill('A-7');
    await page.getByRole('button', { name: 'Search', exact: true }).click();
    const keyed = { status: 'failed', key: { name: 'order', value: 'A-7' } };
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...lastHour, ...keyed }));

    now = new Date('2026-11-19T08:30:00Z');
    await page.getByRole('button', { name: 'Refresh', exact: true }).click();
    const later = { from: '2026-11-19T07:30:00.000Z', to: '2026-11-19T08:30:00.000Z' };
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...later, ...keyed }));
    await vi.waitFor(() => expect(api.counts).toHaveBeenLastCalledWith({ ...later, ...keyed }));

    const calls = vi.mocked(api.list).mock.calls.length;
    await page.getByRole('button', { name: 'Reset', exact: true }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith(later));
    expect(api.list).toHaveBeenCalledTimes(calls + 1);
    await expect.element(page.getByRole('textbox', { name: 'Key name' })).toHaveValue('');
    await expect.element(page.getByRole('form', { name: 'Filters' }).getByText('All statuses', { exact: true })).toBeVisible();
  });

  test('opens, for a link, a tab of one status over one time range, which Reset keeps, or the tab of one message', async () => {
    const api = fakeApi();
    const screen = messagesScreen(api, () => NOW);
    expect(screen.focus?.({ status: 'failed', minutes: '20' })).toBeNull();
    expect(screen.focus?.({ status: 'lost', minutes: '1440' })).toBeNull();
    expect(screen.focus?.({ message: 'm-1' })?.id).toBe('message:m-1');
    const failed = screen.focus?.({ status: 'failed', minutes: '1440' });
    expect(failed?.id).toBe('messages:failed-1440');
    host = document.createElement('div');
    document.body.append(host);
    root = createRoot(host);
    root.render(<Shell screens={[screen, failed!]} start={failed!.id} />);
    const lastDay = { from: '2026-11-18T08:00:00.000Z', to: '2026-11-19T08:00:00.000Z', status: 'failed' };
    await expect.element(tab('Failed messages')).toHaveAttribute('aria-selected', 'true');
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith(lastDay));
    const form = page.getByRole('form', { name: 'Filters' });
    await expect.element(form.getByText('Last 24 hours', { exact: true })).toBeVisible();
    await page.getByRole('combobox', { name: 'Status' }).click();
    await opened(page.getByRole('option', { name: 'Completed', exact: true }));
    await page.getByRole('option', { name: 'Completed', exact: true }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...lastDay, status: 'completed' }));
    await page.getByRole('button', { name: 'Reset', exact: true }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith(lastDay));
  });

  test('names each listed flow by its title and its package title, and a flow no longer deployed as removed', async () => {
    render(fakeApi({ list: async () => ({ items: [row('m-1'), row('m-9', { flow: 'gone/flow' })], next: null }) }));
    const table = page.getByRole('table', { name: 'Messages' });
    await expect.element(table.getByText('Orders to the partner in Demo')).toBeVisible();
    await expect.element(table.getByText('Removed flow')).toBeVisible();
    expect(table.element().textContent).not.toContain('demo/orders');
    expect(table.element().textContent).not.toContain('gone/flow');
  });

  test('narrows the list with each filter: time range, flow and status when chosen, business key with Search', async () => {
    const api = fakeApi();
    render(api);
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(api.flows).toHaveBeenCalledOnce();
    // the form searches by these filters and no other
    const form = page.getByRole('form', { name: 'Filters' });
    await expect.element(form.getByRole('combobox', { name: 'Status' })).toBeVisible();
    expect(form.getByRole('combobox').elements().map((field) => field.getAttribute('aria-label'))).toEqual(['Time range', 'Flow', 'Status']);
    expect(form.getByRole('textbox').elements().map((field) => field.getAttribute('aria-label'))).toEqual(['Key name', 'Key value']);

    await page.getByRole('combobox', { name: 'Time range' }).click();
    await opened(page.getByRole('option', { name: 'Last 24 hours', exact: true }));
    await page.getByRole('option', { name: 'Last 24 hours', exact: true }).click();
    const day = { from: '2026-11-18T08:00:00.000Z', to: lastHour.to };
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith(day));

    await page.getByRole('combobox', { name: 'Flow' }).click();
    await opened(page.getByRole('option', { name: 'Orders to the partner in Demo', exact: true }));
    await page.getByRole('option', { name: 'Orders to the partner in Demo', exact: true }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...day, flow: 'demo/orders' }));

    await page.getByRole('combobox', { name: 'Status' }).click();
    await opened(page.getByRole('option', { name: 'Failed', exact: true }));
    await page.getByRole('option', { name: 'Failed', exact: true }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...day, flow: 'demo/orders', status: 'failed' }));

    await page.getByRole('textbox', { name: 'Key name' }).fill('order');
    await page.getByRole('textbox', { name: 'Key value' }).fill('A-7');
    expect(api.list).toHaveBeenCalledTimes(4);
    await page.getByRole('button', { name: 'Search', exact: true }).click();
    const keyed = { ...day, flow: 'demo/orders', status: 'failed', key: { name: 'order', value: 'A-7' } };
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith(keyed));
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
  });

  test('searches an interval of dates and times in UTC, at most 31 days long, beside the fixed ranges; Reset goes back to the last hour', async () => {
    const api = fakeApi();
    render(api);
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(page.getByPlaceholder('Start date').elements()).toHaveLength(0);

    await page.getByRole('combobox', { name: 'Time range' }).click();
    await opened(page.getByRole('option', { name: 'Interval', exact: true }));
    await page.getByRole('option', { name: 'Interval', exact: true }).click();
    const start = page.getByPlaceholder('Start date');
    await expect.element(start).toBeVisible();
    // an interval is read once both its ends are chosen; until then the list stays as it was
    expect(api.list).toHaveBeenCalledOnce();
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();

    await start.click();
    await expect.element(page.getByText('At most 31 days apart; times in UTC.')).toBeVisible();
    await start.fill('2026-11-01 06:30');
    await userEvent.keyboard('{Enter}');
    // with the start chosen, the end can be a day at most 30 days after it, so the interval is at most 31 days long
    const cells = (day: string) => page.getByTitle(day).elements().map((cell) => cell.classList.contains('ant-picker-cell-disabled'));
    expect(new Set(cells('2026-12-01'))).toEqual(new Set([false]));
    expect(new Set(cells('2026-12-02'))).toEqual(new Set([true]));
    const end = page.getByPlaceholder('End date');
    await end.fill('2026-11-03 18:00');
    await opened(page.getByRole('button', { name: 'OK' }));
    await page.getByRole('button', { name: 'OK' }).click();
    const interval = { from: '2026-11-01T06:30:00.000Z', to: '2026-11-03T18:00:00.000Z' };
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith(interval));
    expect(api.counts).toHaveBeenLastCalledWith(interval);
    // both ends show their date and time whole
    for (const field of [start, end]) expect(field.element().scrollWidth).toBeLessThanOrEqual(field.element().clientWidth);

    // a cleared interval reads nothing, and the list stays as it was
    await start.hover();
    await page.getByRole('button', { name: 'Clear' }).click();
    await expect.element(start).toHaveValue('');
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(api.list).toHaveBeenCalledTimes(2);
    await start.fill('2026-11-01 06:30');
    await userEvent.keyboard('{Enter}');
    await end.fill('2026-11-03 18:00');
    await userEvent.keyboard('{Enter}');
    await vi.waitFor(() => expect(api.list).toHaveBeenCalledTimes(3));
    expect(api.list).toHaveBeenLastCalledWith(interval);

    // Refresh reads the same interval again, which does not move with the clock
    await page.getByRole('button', { name: 'Refresh' }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenCalledTimes(4));
    expect(api.list).toHaveBeenLastCalledWith(interval);

    // a start more than 31 days before the end is refused, and so is an interval that ends where it starts
    const read = () => vi.mocked(api.list).mock.calls.map(([query]) => query);
    await start.click();
    await start.fill('2026-10-01 06:30');
    await userEvent.keyboard('{Enter}');
    await userEvent.keyboard('{Escape}');
    await expect.element(start).toHaveValue('2026-11-01 06:30');
    await start.click();
    await start.fill('2026-11-03 18:00');
    await userEvent.keyboard('{Enter}');
    await userEvent.keyboard('{Enter}');
    await expect.poll(() => start.element().closest('.ant-picker')?.classList.contains('ant-picker-status-error')).toBe(true);
    expect(read()).toContainEqual(interval);
    expect(read().every(({ from }) => from === lastHour.from || from === interval.from)).toBe(true);

    await page.getByRole('button', { name: 'Reset' }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith(lastHour));
    await expect.element(page.getByRole('form', { name: 'Filters' }).getByText('Last hour', { exact: true })).toBeVisible();
    await expect.element(page.getByPlaceholder('Start date')).not.toBeInTheDocument();
  });

  test("counts the list's messages by status above the list, with the list's whole filter; a count narrows the list to its status", async () => {
    const api = fakeApi();
    render(api);
    const strip = page.getByRole('group', { name: 'Messages by status' });
    await expect.element(strip.getByRole('button', { name: 'Completed 12' })).toBeVisible();
    await expect.element(strip.getByRole('button', { name: 'Running 1' })).toBeVisible();
    await expect.element(strip.getByRole('button', { name: 'Cancelled 0' })).toBeVisible();
    expect(api.counts).toHaveBeenCalledWith(lastHour);

    await strip.getByRole('button', { name: 'Failed 2' }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...lastHour, status: 'failed' }));
    await expect.element(strip.getByRole('button', { name: 'Failed 2' })).toHaveAttribute('aria-pressed', 'true');
    await expect.element(page.getByRole('form', { name: 'Filters' }).getByText('Failed', { exact: true })).toBeVisible();
    await expect.element(page.getByRole('table', { name: 'Messages' }).getByRole('button', { name: 'm-1' })).toBeVisible();

    await page.getByRole('combobox', { name: 'Flow' }).click();
    await opened(page.getByRole('option', { name: 'Orders to the partner in Demo', exact: true }));
    await page.getByRole('option', { name: 'Orders to the partner in Demo', exact: true }).click();
    await vi.waitFor(() => expect(api.counts).toHaveBeenLastCalledWith({ ...lastHour, flow: 'demo/orders', status: 'failed' }));
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...lastHour, flow: 'demo/orders', status: 'failed' }));

    await page.getByRole('textbox', { name: 'Key name' }).fill('order');
    await page.getByRole('textbox', { name: 'Key value' }).fill('A-7');
    await strip.getByRole('button', { name: 'Failed 2' }).click();
    await vi.waitFor(() => expect(api.list).toHaveBeenLastCalledWith({ ...lastHour, flow: 'demo/orders', key: { name: 'order', value: 'A-7' } }));
    await expect.element(strip.getByRole('button', { name: 'Failed 2' })).toHaveAttribute('aria-pressed', 'false');
    await expect.element(page.getByText('All statuses', { exact: true })).toBeVisible();
  });

  test("shows the node's error when the messages cannot be counted, and the list still", async () => {
    render(fakeApi({ counts: async () => Promise.reject(new AdminError(400, 'the time range is longer than 31 days')) }));
    await expect.element(page.getByText('The messages could not be counted by status', { exact: false })).toBeVisible();
    await expect.element(page.getByText('the time range is longer than 31 days')).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(page.getByRole('group', { name: 'Messages by status' }).elements()).toHaveLength(0);
  });

  test("shows no numbers when the node ended the count, and the refusal's text with its seconds", async () => {
    const ended = async () => json(503, { error: 'the database ended the count', code: 'counts-ended', values: { seconds: 5 } });
    render(fakeApi({ counts: httpAdminApi(ended as typeof fetch).counts }));
    await expect.element(page.getByText("No counts: the database ended the count. The count's statement timeout is 5 s.")).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(page.getByRole('group', { name: 'Messages by status' }).elements()).toHaveLength(0);
  });

  test('says that the node and the page are of different versions when the node has no address for the counts', async () => {
    const gone = async () => json(404, { error: 'no such route', code: 'no-route', values: {} });
    render(fakeApi({ counts: httpAdminApi(gone as typeof fetch).counts }));
    await expect.element(page.getByText('This node has no address for the counts: the node and the page are of different versions.')).toBeVisible();
    await expect.element(page.getByText('This address has no route.')).not.toBeInTheDocument();
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(page.getByRole('group', { name: 'Messages by status' }).elements()).toHaveLength(0);
  });

  test('a key one message has shows Completed 1 beside that one row', async () => {
    const api = fakeApi({
      list: vi.fn(async (query: ListQuery) => ({ items: query.key === undefined ? [row('m-1'), row('m-2')] : [row('m-2', { keys: { order: 'A-7' } })], next: null })),
      counts: vi.fn(async (query: ListQuery): Promise<Counts> => ({ completed: query.key === undefined ? 1_100_059 : 1, failed: 0, running: 0, cancelled: 0, since: null })),
    });
    render(api);
    const strip = page.getByRole('group', { name: 'Messages by status' });
    await expect.element(strip.getByRole('button', { name: 'Completed 1,100,059' })).toBeVisible();
    await page.getByRole('textbox', { name: 'Key name' }).fill('order');
    await page.getByRole('textbox', { name: 'Key value' }).fill('A-7');
    await page.getByRole('button', { name: 'Search', exact: true }).click();
    await expect.element(strip.getByRole('button', { name: 'Completed 1', exact: true })).toBeVisible();
    expect(api.counts).toHaveBeenLastCalledWith({ ...lastHour, key: { name: 'order', value: 'A-7' } });
    const list = page.getByRole('table', { name: 'Messages' });
    await expect.element(list.getByRole('button', { name: 'm-2' })).toBeVisible();
    await expect.element(list.getByRole('button', { name: 'm-1' })).not.toBeInTheDocument();
  });

  test("an earlier read's answer, numbers or a refusal, does not repaint the strip once a later read has answered", async () => {
    for (const late of ['numbers', 'refusal'] as const) {
      let answerA: () => void = () => undefined;
      let forA: Promise<Counts> = Promise.reject(new Error('key A was not asked for'));
      forA.catch(() => undefined);
      const api = fakeApi({
        counts: vi.fn((query: ListQuery): Promise<Counts> => {
          if (query.key?.value !== 'A') return Promise.resolve({ completed: query.key === undefined ? 9 : 2, failed: 0, running: 0, cancelled: 0, since: null });
          forA = new Promise((resolve, reject) => {
            answerA = () =>
              late === 'numbers' ? resolve({ completed: 7, failed: 0, running: 0, cancelled: 0, since: null }) : reject(new AdminError(400, 'refused for key A'));
          });
          return forA;
        }),
      });
      render(api);
      const strip = page.getByRole('group', { name: 'Messages by status' });
      await expect.element(strip.getByRole('button', { name: 'Completed 9' })).toBeVisible();
      await page.getByRole('textbox', { name: 'Key name' }).fill('order');
      await page.getByRole('textbox', { name: 'Key value' }).fill('A');
      await page.getByRole('button', { name: 'Search', exact: true }).click();
      await vi.waitFor(() => expect(api.counts).toHaveBeenLastCalledWith({ ...lastHour, key: { name: 'order', value: 'A' } }));
      await page.getByRole('textbox', { name: 'Key value' }).fill('B');
      await page.getByRole('button', { name: 'Search', exact: true }).click();
      await expect.element(strip.getByRole('button', { name: 'Completed 2' })).toBeVisible();
      answerA();
      await forA.catch(() => undefined);
      // the page's own handler of the answer ran before this one; a frame later React has painted what it set
      await new Promise((painted) => requestAnimationFrame(painted));
      await expect.element(strip.getByRole('button', { name: 'Completed 2' })).toBeVisible();
      await expect.element(page.getByText('refused for key A')).not.toBeInTheDocument();
      await expect.element(strip.getByRole('button', { name: 'Completed 7' })).not.toBeInTheDocument();
      root?.unmount();
      host?.remove();
    }
  });

  test('shows no numbers from an answer without since, under the limit too', async () => {
    const old = { completed: 3, failed: 0, running: 0, cancelled: 0 } as unknown as Counts;
    render(fakeApi({ counts: async () => old }));
    await expect.element(page.getByText('The messages could not be counted by status')).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(page.getByRole('group', { name: 'Messages by status' }).elements()).toHaveLength(0);
  });

  test('with a time in since, every number, a zero too, reads at least, and a line names the newest counted and the oldest one', async () => {
    render(fakeApi({ counts: async () => ({ completed: 2_000_000, failed: 1, running: 0, cancelled: 0, since: '2026-11-19T07:29:59Z' }) }));
    const strip = page.getByRole('group', { name: 'Messages by status' });
    const bounds: [string, string][] = [
      ['Completed at least 2,000,000', '≥ 2,000,000'],
      ['Failed at least 1', '≥ 1'],
      ['Running at least 0', '≥ 0'],
      ['Cancelled at least 0', '≥ 0'],
    ];
    for (const [name, shown] of bounds) {
      const button = strip.getByRole('button', { name, exact: true });
      await expect.element(button).toBeVisible();
      await expect.element(button.getByText(shown, { exact: true })).toBeVisible();
    }
    await expect.element(page.getByText('The newest 2,000,001 of them; the oldest counted arrived at 07:29:59 UTC.')).toBeVisible();
  });

  test('opens a message by its id, and says so when the node recorded none', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-2');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    await expect.element(page.getByRole('heading', { name: 'Message m-2' })).toBeVisible();

    await tab('Messages').click();
    await page.getByRole('textbox', { name: 'Message id' }).fill('nothing');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    await expect.element(page.getByRole('heading', { name: 'No such message' })).toBeVisible();
  });

  test('says that no message was found, and why a message may not be listed', async () => {
    render(fakeApi({ list: async () => ({ items: [], next: null }) }));
    await expect.element(page.getByRole('heading', { name: 'No messages found' })).toBeVisible();
    await expect.element(page.getByText('(recording level errors or off)', { exact: false })).toBeVisible();
  });

  test("shows the node's error when the flows cannot be listed", async () => {
    render(fakeApi({ flows: async () => Promise.reject(new AdminError(503, 'the node is stopping')) }));
    await expect.element(page.getByText('The deployed flows could not be listed', { exact: false })).toBeVisible();
    await expect.element(page.getByText('the node is stopping')).toBeVisible();
    await expect.element(page.getByRole('combobox', { name: 'Flow' })).toBeDisabled();
  });

  test("shows the node's error when the list is refused", async () => {
    render(fakeApi({ list: async () => Promise.reject(new AdminError(401, 'this route needs Authorization: Bearer <token>')) }));
    await expect.element(page.getByText('The messages could not be listed', { exact: false })).toBeVisible();
    await expect.element(page.getByText('this route needs Authorization: Bearer <token>')).toBeVisible();
  });

  test('shows every attempt step by step, with times, outcomes, errors and the state of the latest attempt', async () => {
    render(fakeApi());
    await openTab('m-1');

    await expect.element(page.getByRole('heading', { name: 'Attempt 1' })).toBeVisible();
    await expect.element(page.getByRole('heading', { name: 'Attempt 2' })).toBeVisible();
    const first = page.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(first.getByText('Nov 17, 2026, 10:01:01.000 UTC')).toBeVisible();
    await expect.element(first.getByText('HTTP 503 from REST API')).toBeVisible();
    await expect.element(first.getByText('1.5 µs')).toBeVisible();
    // the arrival, step 0, times nothing: only its send's wall time
    expect(first.getByText('2.5 ms').elements()).toHaveLength(1);
    const second = page.getByRole('table', { name: 'Steps of attempt 2' });
    await expect.element(second.getByText('4 B, not kept')).toBeVisible();

    await expect.element(page.getByRole('tabpanel', { name: 'm-1' }).getByText('Orders to the partner in Demo')).toBeVisible();
    expect(page.getByRole('tabpanel', { name: 'm-1' }).element().textContent).not.toContain('demo/orders');
    expect(page.getByRole('tabpanel', { name: 'm-1' }).element().textContent).not.toContain('orders in demo');
    await expect.element(page.getByText('Step 1 (send) of attempt 2 failed', { exact: false })).toBeVisible();
  });

  test('draws a bar per step and per wait on one time axis, attempts one under another, each with its words and the failed step marked', async () => {
    render(fakeApi());
    await page.getByRole('button', { name: 'm-1' }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    await expect.element(timeline.getByText('Time since the arrival')).toBeVisible();
    const first = timeline.getByRole('list', { name: 'Timeline of attempt 1', exact: true }).getByRole('listitem');
    expect(first.elements().map((item) => item.getAttribute('aria-label'))).toEqual([
      'Step 0: the arrival, at 0 ns',
      'Saved, waiting for a worker: starts at 2.5 ms, takes 997.5 ms',
      'Step 1 send, Failed: starts at 1.00 s, takes 2.5 ms',
    ]);
    await expect.element(first.nth(2).getByText('Failed', { exact: true })).toBeVisible();
    // a later attempt on an axis of its own, after the wait before it
    await expect.element(timeline.getByText('Waiting to retry: 59.00 s')).toBeVisible();
    await expect.element(timeline.getByText('Time since the attempt started')).toBeVisible();
    const second = timeline.getByRole('list', { name: 'Timeline of attempt 2', exact: true }).getByRole('listitem');
    expect(second.elements().map((item) => item.getAttribute('aria-label'))).toEqual([
      'Step 0: the arrival, at 0 ns',
      'Saved, waiting for a worker: starts at 2.5 ms, takes 997.5 ms',
      'Step 1 send, Failed: starts at 1.00 s, takes 2.5 ms',
    ]);
    // the failed step's bar is the colour of an error, the others the colour of a step
    const bar = (item: Element) => item.querySelector<HTMLElement>('.rail8-timeline-bar')!;
    expect(bar(first.nth(2).element()).dataset.outcome).toBe('FAILED');
    expect(bar(first.nth(0).element()).dataset.outcome).toBe('OK');
    // the later attempt's first step starts its own axis
    expect(parseFloat(bar(second.nth(0).element()).style.left)).toBe(0);
    // each row is reached with the keyboard and says its words in a tooltip
    (first.nth(0).element() as HTMLElement).focus();
    await expect.element(page.getByRole('tooltip').getByText('Step 0: the arrival, at 0 ns')).toBeVisible();
    // the table stays under it
    await expect.element(page.getByRole('table', { name: 'Steps of attempt 1' })).toBeVisible();
  });

  test('places each bar on the time of the message, from the start of its arrival', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-3');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const items = page.getByRole('list', { name: 'Timeline of attempt 1', exact: true }).getByRole('listitem');
    await expect.element(items.nth(2)).toBeVisible();
    // validate starts 19.6 ms into the 26.2 ms of the message and takes 2.2 ms of them
    const bar = items.nth(2).element().querySelector<HTMLElement>('.rail8-timeline-bar')!;
    expect(parseFloat(bar.style.left)).toBeCloseTo((19.6 / 26.2) * 100, 1);
    expect(bar.style.width).toContain(((2.2 / 26.2) * 100).toFixed(3));
  });

  test('says which steps ran without being recorded, in the timeline and the table, and why', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-5');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    await expect.element(timeline.getByText('Steps 1–2 not recorded')).toBeVisible();
    // nothing is known of their own times, only the time between the recorded steps around them
    const between = 'Steps 1–2 not recorded, between step 0 and step 3: 10.0 ms';
    expect(timeline.getByRole('listitem').nth(1).element().getAttribute('aria-label')).toBe(between);
    await expect.element(timeline.getByText("The flow's recording settings leave out the steps marked not recorded.")).toBeVisible();
    const table = page.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(table.getByText(between)).toBeVisible();
    expect(table.getByRole('row').nth(2).getByRole('cell').nth(2).element().textContent).toBe('');
  });

  test('names the steps not recorded and the recording that left them out, from the flow as the node runs it now', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-7');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    const records = 'its arrival, its last step and the steps that fail or filter';
    await expect
      .element(timeline.getByText(`As this node runs the flow now: 3 steps after the arrival; it records ${records}, with their bodies.`))
      .toBeVisible();
    // the arrival records every time while the flow records at the level ends
    await expect.element(timeline.getByText('Step 0 Arrival records by settings of its own.')).toBeVisible();
    const between = 'Steps 1–2 not recorded (validate and map), between step 0 and step 3: 10.0 ms';
    expect(timeline.getByRole('list', { name: 'Timeline of attempt 1', exact: true }).getByRole('listitem').nth(1).element().getAttribute('aria-label')).toBe(between);
    await expect.element(page.getByRole('table', { name: 'Steps of attempt 1' }).getByText(between)).toBeVisible();
    // the retry ran from step 1, so the time between the attempts holds its steps 1 and 2 as well as the wait
    const retry = 'Waiting to retry, then steps 1–2 not recorded (validate and map): 59.99 s';
    await expect.element(timeline.getByText(retry)).toBeVisible();
    await expect.element(page.getByRole('table', { name: 'Steps of attempt 2' }).getByText('Waiting to retry, then steps 1–2 not recorded (validate and map)')).toBeVisible();
    await expect.element(timeline.getByText(`The flow's recording, which records ${records}, leaves out the steps marked not recorded.`)).toBeVisible();
    expect(timeline.element().textContent).not.toContain('ran this version');
  });

  test('names the arrival in words, never by its technical name, in the timeline, the steps of an attempt and the payloads', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-7');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    const arrival = timeline.getByRole('list', { name: 'Timeline of attempt 1', exact: true }).getByRole('listitem').nth(0);
    await expect.element(arrival.getByText('0 Arrival', { exact: true })).toBeVisible();
    expect(arrival.element().getAttribute('aria-label')).toBe('Step 0: the arrival, at 0 ns');
    await expect.element(timeline.getByText('Step 0 Arrival records by settings of its own.')).toBeVisible();
    await expect.element(page.getByRole('table', { name: 'Steps of attempt 1' }).getByRole('row').nth(1).getByText('Arrival', { exact: true })).toBeVisible();
    await expect.element(page.getByRole('table', { name: 'Payloads' }).getByRole('row').nth(1).getByText('Arrival', { exact: true })).toBeVisible();
    await page.getByRole('button', { name: 'Show the payload for step 0 of attempt 1' }).click();
    await expect.element(page.getByRole('region', { name: 'Payload for step 0 (Arrival), attempt 1' })).toBeVisible();
    expect(page.getByRole('tabpanel', { name: 'm-7' }).element().textContent).not.toContain('ingress');
  });

  test('names no step and no setting of a flow whose version the attempts did not run', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-8');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    await expect.element(timeline.getByText('No attempt of this message ran this version of the flow.')).toBeVisible();
    const items = timeline.getByRole('list', { name: 'Timeline of attempt 1', exact: true }).getByRole('listitem');
    await expect.element(items.nth(1)).toBeVisible();
    expect(items.nth(1).element().getAttribute('aria-label')).toBe('Steps 1–2 not recorded, between step 0 and step 3: 10.0 ms');
    await expect.element(timeline.getByText('Waiting to retry, then steps 1–2 not recorded: 59.99 s')).toBeVisible();
    await expect.element(timeline.getByText("The flow's recording settings leave out the steps marked not recorded.")).toBeVisible();
  });

  test('says nothing of which attempts ran a flow deployed from no repository', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-9');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    await expect.element(timeline.getByText(/^As this node runs the flow now: 3 steps after the arrival/)).toBeVisible();
    await expect.element(timeline.getByText("The flow's recording settings leave out the steps marked not recorded.")).toBeVisible();
    expect(timeline.element().textContent).not.toContain('ran this version');
  });

  test('does not put steps missing under a recording of every step down to that recording', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-10');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    await expect.element(timeline.getByText("The flow's recording settings leave out the steps marked not recorded.")).toBeVisible();
    expect(timeline.element().textContent).not.toContain('by settings of');
  });

  test('measures from the first recorded step when it is not the arrival, and claims nothing before it', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-6');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const timeline = page.getByRole('region', { name: 'Timeline', exact: true });
    await expect.element(timeline.getByText('Time since the first recorded step')).toBeVisible();
    expect(timeline.getByRole('listitem').elements().map((item) => item.getAttribute('aria-label'))).toEqual(['Step 2 send, Failed: starts at 0 ns, takes 2.5 ms']);
    expect(timeline.element().textContent).not.toContain('not recorded');
  });

  test('says a failure that carries no phrase as "The step failed.", with what the node recorded behind an expander, as it came', async () => {
    render(fakeApi());
    await page.getByRole('button', { name: 'm-1' }).click();
    const second = page.getByRole('table', { name: 'Steps of attempt 2' });
    await expect.element(second.getByText('The step failed.')).toBeVisible();
    expect(second.element().textContent).not.toContain('partner refused: 502');
    await second.getByRole('button', { name: 'Recorded detail' }).click();
    await expect.element(second.getByText('partner refused: 502')).toBeVisible();
    await expect.element(second.getByText('As the node recorded it, not translated.')).toBeVisible();
    const failed = page.getByRole('alert');
    await expect.element(failed.getByText('The step failed.')).toBeVisible();
    expect(failed.element().textContent).not.toContain('partner refused: 502');
    await failed.getByRole('button', { name: 'Recorded detail' }).click();
    await expect.element(failed.getByText('partner refused: 502')).toBeVisible();
  });

  test("shows a quote within a phrase as it came, marked as another's words", async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-12');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const steps = page.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(steps.getByText("The step's time limit of 5 seconds passed. The step's own failure:", { exact: false })).toBeVisible();
    await expect.element(steps.getByText('lookup service: no customer 42', { exact: true })).toBeVisible();
    await expect.element(steps.getByText('In quotation marks: the words of the other side or of custom code, as they came, not translated.')).toBeVisible();
  });

  test('names the connection a step sent through, and the reason a connection could not serve the send', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-4');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const first = page.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(first.getByText('through REST API of ACME Corporation / ACME ERP')).toBeVisible();
    await expect.element(first.getByText('REST API cannot serve the send: ops stopped it at Nov 17, 2026, 09:58 UTC.')).toBeVisible();
    expect(page.getByRole('tabpanel', { name: 'm-4' }).element().textContent).not.toContain('acme/erp');
    await expect.element(page.getByRole('table', { name: 'Steps of attempt 2' }).getByText('through REST API of ACME Corporation / ACME ERP')).toBeVisible();
    expect(first.getByText('through', { exact: false }).elements()).toHaveLength(1);
  });

  test('names a connection by its names alone: a removed system as removed, a system of no partner, and one the environment does not hold', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-11');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const steps = page.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(steps.getByText('through Archive of Books (removed)')).toBeVisible();
    await expect.element(steps.getByText('through SFTP outbox of Billing')).toBeVisible();
    await expect.element(steps.getByText('through a connection not set in this environment')).toBeVisible();
    const text = page.getByRole('tabpanel', { name: 'm-11' }).element().textContent ?? '';
    for (const key of ['books/sftp', 'billing/sftp', 'crm/api', 'demo/sftp-invoice']) expect(text).not.toContain(key);
    await expect.element(page.getByRole('tabpanel', { name: 'm-11' }).getByText('Removed flow')).toBeVisible();
  });

  test('shows the wait for a worker between two steps, so the rows add up to the duration in the list', async () => {
    const warned = vi.spyOn(console, 'error');
    render(fakeApi({ list: async () => ({ items: [row('m-3', { flow: 'demo/invoice-async', durationNanos: 26_200_000 })], next: null }) }));
    await expect.element(page.getByRole('table', { name: 'Messages' }).getByText('26.2 ms')).toBeVisible();
    await openTab('m-3');

    const steps = page.getByRole('table', { name: 'Steps of attempt 1' });
    const rows = steps.getByRole('row');
    await expect.element(rows.nth(2)).toHaveTextContent('Saved, waiting for a worker19.6 ms');
    expect(rows.elements().slice(1).map((r, index) => r.querySelectorAll('td')[index === 1 ? 2 : 4]?.textContent)).toEqual(['-', '19.6 ms', '2.2 ms', '4.3 ms']);
    expect(rows.nth(1).getByRole('cell').nth(5).element().textContent).toBe('-');
    expect(steps.getByText('Between steps').elements()).toHaveLength(0);

    const header = page.getByRole('tabpanel', { name: 'm-3' });
    await expect.element(header.getByText('Other time between steps')).toBeVisible();
    await expect.element(header.getByText('100.0 µs')).toBeVisible();
    await expect.element(header.getByText('Duration')).toBeVisible();
    expect(header.getByText('Duration').element().closest('.ant-statistic')!.textContent).toContain('26.2 ms');
    // the table of the steps keys its rows without the index antd no longer passes reliably, so it warns of nothing
    expect(warned.mock.calls.map((call) => String(call[0])).filter((text) => text.includes('rowKey'))).toEqual([]);
    warned.mockRestore();
  });

  test('restarts a message whose latest attempt failed, and shows a refusal with its reason', async () => {
    const api = fakeApi();
    render(api);
    await page.getByRole('button', { name: 'm-1' }).click();
    await page.getByRole('button', { name: 'Restart' }).click();
    await expect.element(page.getByText('Restarted as attempt 3', { exact: false })).toBeVisible();
    expect(api.restart).toHaveBeenCalledWith('m-1');

    await page.getByRole('region', { name: 'Chosen message' }).getByRole('button', { name: 'Refresh' }).click();
    await expect.element(page.getByText('Restarted as attempt 3', { exact: false })).not.toBeInTheDocument();
    expect(api.timeline).toHaveBeenCalledTimes(2);

    api.restart = vi.fn(async () => Promise.reject(new AdminError(422, 'flow demo/orders is not at-least-once')));
    await page.getByRole('button', { name: 'Restart' }).click();
    await expect.element(page.getByText('The restart was refused', { exact: false })).toBeVisible();
    await expect.element(page.getByText('flow demo/orders is not at-least-once')).toBeVisible();
  });

  test('disables Restart and the payloads for a session that may not use them', async () => {
    const api = fakeApi();
    renderAs(api, READER);
    await page.getByRole('button', { name: 'm-1' }).click();
    await expect.element(page.getByRole('button', { name: 'Restart' })).toBeDisabled();
    await expect.element(page.getByRole('button', { name: 'Show the payload for step 1 of attempt 1' })).toBeDisabled();
    await page.getByRole('button', { name: 'Inspect step 1, attempt 1' }).click();
    const detail = page.getByRole('region', { name: 'Step 1, attempt 1' });
    await detail.getByRole('tab', { name: 'Payload' }).click();
    await expect.element(detail.getByRole('tabpanel', { name: 'Payload' })).toBeVisible();
    expect(api.payload).not.toHaveBeenCalled();
    expect(page.getByRole('table', { name: 'Payloads' }).getByRole('button', { name: /expand row/i }).elements()).toHaveLength(0);
  });

  test('offers no restart when the latest attempt went through', async () => {
    render(fakeApi());
    await page.getByRole('button', { name: 'Load more' }).click();
    await page.getByRole('button', { name: 'm-2' }).click();
    await expect.element(page.getByRole('heading', { name: 'Attempt 1' })).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'Restart' })).not.toBeInTheDocument();
  });

  test("lists the message's audit newest first, with who and how, and loads the older rows", async () => {
    const api = fakeApi();
    render(api);
    await page.getByRole('button', { name: 'm-1' }).click();

    const audit = page.getByRole('table', { name: 'Audit of the message' });
    const rows = audit.getByRole('row');
    await expect.element(rows.nth(1)).toHaveTextContent('Nov 17, 2026, 10:05 UTCViewed the payload for step 1annaSession');
    expect(rows.nth(1).element().textContent).not.toContain('0123456789abcdef');
    await expect.element(rows.nth(2)).toHaveTextContent('Nov 17, 2026, 10:02 UTCRetriedci-deployToken');
    expect(rows.nth(2).element().textContent).not.toContain('fedcba9876543210');
    expect(api.audit).toHaveBeenCalledWith('m-1');

    await page.getByRole('button', { name: 'Show older' }).click();
    await expect.element(rows.nth(3)).toHaveTextContent('Nov 16, 2026, 09:00 UTCCancelledopsName declared, before users');
    expect(api.audit).toHaveBeenLastCalledWith('m-1', 'older');
    await expect.element(page.getByRole('button', { name: 'Show older' })).not.toBeInTheDocument();
  });

  test('says when no one acted on a message, and shows why its audit could not be read', async () => {
    render(fakeApi());
    await page.getByRole('button', { name: 'Load more' }).click();
    await page.getByRole('button', { name: 'm-2' }).click();
    await expect.element(page.getByText('No one has retried, cancelled or viewed a payload of this message.')).toBeVisible();

    const api = fakeApi({ audit: vi.fn(async () => Promise.reject(new AdminError(503, 'the node is stopping'))) });
    root?.unmount();
    host?.remove();
    render(api);
    await page.getByRole('button', { name: 'm-1' }).click();
    await expect.element(page.getByText('The audit could not be read', { exact: false })).toBeVisible();
    await expect.element(page.getByText('the node is stopping')).toBeVisible();
    api.audit = vi.fn(async () => ({ items: audited.slice(1, 2), next: null }));
    await page.getByRole('button', { name: 'Try again' }).click();
    await expect.element(page.getByRole('table', { name: 'Audit of the message' }).getByText('Retried')).toBeVisible();
  });

  test('lists the payload after every step, and opens a kept one in its row when it is chosen there or in its step', async () => {
    const api = fakeApi();
    render(api);
    await page.getByRole('button', { name: 'm-1' }).click();

    const payloads = page.getByRole('table', { name: 'Payloads' });
    const rows = payloads.getByRole('row');
    await expect.element(rows.nth(1)).toHaveTextContent('10Arrival11 B');
    await expect.element(rows.nth(4)).toHaveTextContent('21send4 B, not kept');
    expect(rows.nth(4).getByRole('button', { name: /expand row/i }).elements()).toHaveLength(0);
    expect(api.payload).not.toHaveBeenCalled();

    await page.getByRole('button', { name: 'Show the payload for step 1 of attempt 1' }).click();
    const shown = page.getByRole('region', { name: 'Payload for step 1 (send), attempt 1' });
    await expect.element(shown.getByText('{"order":7}')).toBeVisible();
    await expect.element(shown.getByText('JSON, 11 B', { exact: true })).toBeVisible();
    expect(shown.element().textContent).not.toContain('sha256');
    expect(api.payload).toHaveBeenCalledExactlyOnceWith('m-1', 1, 1);

    await rows.nth(1).getByRole('button', { name: /expand row/i }).click();
    await expect.element(page.getByRole('region', { name: 'Payload for step 0 (Arrival), attempt 1' }).getByText('{"order":7}')).toBeVisible();
    expect(api.payload).toHaveBeenLastCalledWith('m-1', 0, 1);

    await rows.nth(3).getByRole('button', { name: /collapse row/i }).click();
    await expect.element(shown).not.toBeInTheDocument();
  });

  test('shows the facts of a message in its header, the state of its latest attempt with its dot, and its outcomes as dots', async () => {
    render(fakeApi());
    await openTab('m-1');
    const header = page.getByRole('tabpanel', { name: 'm-1' });
    await expect.element(header.getByRole('heading', { level: 1, name: 'Message m-1' })).toBeVisible();
    await expect.element(header.getByText('Attempts')).toBeVisible();
    const facts = header.element().querySelector('.ant-page-header .ant-descriptions');
    expect(facts?.textContent).toBe('FlowOrders to the partner in DemoStarted atNov 17, 2026, 10:01 UTCAttempts2Routesend (failed)');
    const state = header.getByText('State').element().closest('.ant-statistic');
    expect(state?.textContent).toBe('StateFailed');
    expect(state?.querySelector('.ant-badge-status-error')).not.toBeNull();

    const failed = page.getByRole('table', { name: 'Steps of attempt 1' }).getByText('Failed', { exact: true });
    expect(failed.element().closest('.ant-badge-status')?.querySelector('.ant-badge-status-error')).not.toBeNull();
    const ok = page.getByRole('table', { name: 'Steps of attempt 1' }).getByText('OK', { exact: true });
    expect(ok.element().closest('.ant-badge-status')?.querySelector('.ant-badge-status-success')).not.toBeNull();
  });

  test('draws in its header the steps its latest attempt ran after its arrival, the failed one marked, and the steps it did not record', async () => {
    render(fakeApi());
    /** The titles of the route of the message `id`'s attempt `attempt`. */
    const route = async (id: string, attempt: number) => {
      await page.getByRole('textbox', { name: 'Message id' }).fill(id);
      await page.getByRole('button', { name: 'Open', exact: true }).click();
      const picture = page.getByRole('tabpanel', { name: id }).getByRole('list', { name: `Route of attempt ${attempt}` });
      await expect.element(picture).toBeVisible();
      const titles = picture.getByRole('listitem').elements().map((e) => e.textContent);
      await tab('Messages').click();
      return titles;
    };
    expect(await route('m-1', 2)).toEqual(['send (failed)']);
    // the retry ran steps 1 and 2 without recording them, which the flow as the node runs it now names
    expect(await route('m-7', 2)).toEqual(['validate', 'map', 'send']);
    expect(await route('m-5', 1)).toEqual(['Steps 1–2 not recorded', 'send']);
  });

  test("names a router's row by the router and the branch it took, and the steps of the branches not taken as such, never as not recorded", async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-15');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const panel = page.getByRole('tabpanel', { name: 'm-15' });
    const timeline = panel.getByRole('list', { name: 'Timeline of attempt 1' });
    await expect.element(timeline).toBeVisible();
    expect(timeline.getByRole('listitem').elements().map((item) => item.getAttribute('aria-label'))).toEqual([
      'Step 0: the arrival, at 0 ns',
      'Saved, waiting for a worker: starts at 0 ns, takes 1.0 ms',
      'Step 1 By currency › Domestic, OK: starts at 1.0 ms, takes 2.5 ms',
      'Steps 2–3: branch Domestic, not taken by this message',
      'Steps 4–5 not recorded (map abroad and send abroad), between step 1 and step 6: 6.5 ms',
      'Step 6 archive, OK: starts at 10.0 ms, takes 2.5 ms',
    ]);
    const table = panel.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(table.getByText('Steps 2–3: branch Domestic, not taken by this message')).toBeVisible();
    // the steps of a branch not taken have no bar: their words take the room they need, never cut
    const untaken = timeline.getByRole('listitem', { name: 'Steps 2–3: branch Domestic, not taken by this message' }).element();
    const words = untaken.querySelector<HTMLElement>('.rail8-timeline-name > span')!;
    expect(words.textContent).toBe('Steps 2–3: branch Domestic, not taken by this message');
    expect(words.scrollWidth).toBeLessThanOrEqual(words.clientWidth);
    expect(words.getBoundingClientRect().height, 'on one line, across the room of the bars').toBeLessThan(parseFloat(getComputedStyle(words).lineHeight) * 1.5);
    await expect.element(table.getByText('By currency › Domestic')).toBeVisible();
    // the route draws what ran: the ways not taken are not on it
    expect(panel.getByRole('list', { name: 'Route of attempt 1' }).getByRole('listitem').elements().map((e) => e.textContent)).toEqual([
      'By currency › Domestic',
      'map abroad',
      'send abroad',
      'archive',
    ]);
    const text = panel.element().textContent ?? '';
    for (const wrong of ['2–3 not recorded', '2–5', 'map home', 'w1', 'w2']) expect(text).not.toContain(wrong);
  });

  test("cuts the condition that names a router's branch to its room in the timeline and the table, and gives it whole when pointed at", async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-16');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const panel = page.getByRole('tabpanel', { name: 'm-16' });
    const timeline = panel.getByRole('list', { name: 'Timeline of attempt 1' });
    await expect.element(timeline.getByRole('listitem', { name: `Step 1 By currency › ${condition}, OK: starts at 1.0 ms, takes 2.5 ms` })).toBeVisible();
    const table = panel.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(table).toBeVisible();
    const cut = [timeline.element(), table.element()].map((e) => e.querySelector<HTMLElement>('.rail8-condition'));
    expect(cut[0]!.closest('.rail8-ellipsis')!.textContent, 'after the number of its step').toMatch(/^1\s?By currency ›/);
    for (const e of cut) {
      expect(e?.textContent).toBe(condition);
      expect(e?.title).toBe(condition);
      expect(getComputedStyle(e!).textOverflow).toBe('ellipsis');
      expect(e!.scrollWidth).toBeGreaterThan(e!.clientWidth);
      // it ends inside its room, so what is cut is its own end, and a part of it shows, not only an ellipsis
      const box = e!.getBoundingClientRect();
      expect(box.right).toBeLessThanOrEqual(e!.closest('.rail8-ellipsis, td')!.getBoundingClientRect().right + 0.5);
      expect(box.width).toBeGreaterThan(100);
    }
  });

  test('names a step of a process the flow calls by its own name and the process, outermost first, never as call/step', async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-13');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const panel = page.getByRole('tabpanel', { name: 'm-13' });
    // one line where there is no room for two: the route, the failure, the timeline
    const route = panel.getByRole('list', { name: 'Route of attempt 1' });
    await expect.element(route).toBeVisible();
    expect(route.getByRole('listitem').elements().map((e) => e.textContent)).toEqual([
      'validate (in process check)',
      'normalize (in process check)',
      'lookup (in process enrich › customer) (failed)',
    ]);
    await expect.element(panel.getByText('Step 3 (lookup, in process enrich › customer) of attempt 1 failed')).toBeVisible();
    const timeline = panel.getByRole('list', { name: 'Timeline of attempt 1' });
    const validated = timeline.getByRole('listitem', { name: /^Step 1 validate \(in process check\), OK:/ });
    await expect.element(validated).toBeVisible();
    expect(validated.element().textContent).toContain('1 validate (in process check)');
    await expect.element(timeline.getByRole('listitem', { name: /^Step 2 not recorded \(normalize \(in process check\)\), between step 1 and step 3:/ })).toBeVisible();
    // two lines in the tables: the step's own name, and beneath it the process
    for (const table of [panel.getByRole('table', { name: 'Steps of attempt 1' }), panel.getByRole('table', { name: 'Payloads' })]) {
      await expect.element(table.getByRole('cell', { name: 'validate in process check', exact: true })).toBeVisible();
      await expect.element(table.getByText('in process check', { exact: true })).toBeVisible();
      await expect.element(table.getByRole('cell', { name: 'lookup in process enrich › customer', exact: true })).toBeVisible();
    }
    const text = panel.element().textContent ?? '';
    for (const recorded of ['check/', 'enrich/', 'customer/']) expect(text).not.toContain(recorded);
  });

  test("names each step by the labels its row was written with: a type's title, its number, or a name holding a slash", async () => {
    render(fakeApi());
    await page.getByRole('textbox', { name: 'Message id' }).fill('m-14');
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const panel = page.getByRole('tabpanel', { name: 'm-14' });
    const route = panel.getByRole('list', { name: 'Route of attempt 1' });
    await expect.element(route).toBeVisible();
    expect(route.getByRole('listitem').elements().map((e) => e.textContent)).toEqual([
      'XSLT transformation',
      'Step 2',
      'A/B to Partner (in process Enrich customer)',
    ]);
    const table = panel.getByRole('table', { name: 'Steps of attempt 1' });
    await expect.element(table.getByRole('cell', { name: 'Arrival', exact: true })).toBeVisible();
    await expect.element(table.getByRole('cell', { name: 'A/B to Partner in process Enrich customer', exact: true })).toBeVisible();
    const text = panel.element().textContent ?? '';
    for (const handle of ['k3f9x2', 'q81mzc', 'xslt', 'enrich']) expect(text).not.toContain(handle);
  });

  test('marks Messages in the menu while a message is shown', async () => {
    render(fakeApi());
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    await openTab('m-1');
    await expect.element(page.getByRole('navigation', { name: 'Screens' }).getByRole('menuitem', { name: 'Messages' })).toHaveAttribute('aria-current', 'page');
  });

  test('says when the node recorded no message with the id of a tab', async () => {
    render(fakeApi({ list: async () => ({ items: [row('gone')], next: null }) }));
    await page.getByRole('button', { name: 'gone' }).click();
    await expect.element(page.getByRole('heading', { name: 'No such message' })).toBeVisible();
  });
});

/** The messages of a list longer than the window: m-1 first, failed, then completed ones, m-2 last. */
const longList = () => ({
  items: [
    row('m-1', { status: 'failed', startedAt: '2026-11-19T07:50:00Z' }),
    ...Array.from({ length: 38 }, (_, i) => row(`f-${i + 3}`)),
    row('m-2', { startedAt: '2026-11-19T07:10:00Z' }),
  ],
  next: 'page-2',
});

describe('the Messages screen with the chosen message beside its list', () => {
  const chosen = () => page.getByRole('region', { name: 'Chosen message' });
  const list = () => page.getByRole('table', { name: 'Messages' });
  const headers = () => list().getByRole('columnheader').elements().map((cell) => cell.textContent);
  const EVERY_COLUMN = ['Message id', 'Started at', 'Flow', 'Status', 'Duration'];

  test('opens on the list across the screen with every column, and nothing beside it', async () => {
    render(fakeApi());
    await expect.element(list().getByRole('button', { name: 'm-1' })).toBeVisible();
    expect(headers()).toEqual(EVERY_COLUMN);
    await expect.element(chosen()).not.toBeInTheDocument();
    await expect.element(list().getByRole('button', { name: 'm-1' })).toHaveAttribute('aria-pressed', 'false');
  });

  test('narrows the list to one column of each row\'s parts beside the message chosen, and another chosen replaces it, in the same tab', async () => {
    const api = fakeApi();
    render(api);
    await list().getByRole('button', { name: 'm-1' }).click();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-1' })).toBeVisible();
    await expect.element(chosen().getByRole('heading', { name: 'Attempt 2' })).toBeVisible();
    await expect.element(chosen().getByText('Step 1 (send) of attempt 2 failed', { exact: false })).toBeVisible();
    await expect.element(list().getByRole('button', { name: 'm-1' })).toHaveAttribute('aria-pressed', 'true');
    // the list's one column holds whole rows, under the card's title that says how they are sorted: it has no header
    expect(headers()).toEqual([]);
    const first = list().getByRole('row').first();
    await expect.element(chosen().getByText('order=A-7')).toBeVisible();
    expect(list().getByText('order=A-7').elements()).toHaveLength(0);
    for (const part of ['m-1', 'Orders to the partner in Demo', 'Failed', 'Nov 19, 2026, 07:50 UTC', '2.5 ms'])
      await expect.element(first.getByText(part, { exact: true })).toBeVisible();
    // the flow stays a filter while its column is left out
    await expect.element(page.getByRole('form', { name: 'Filters' }).getByRole('combobox', { name: 'Flow' })).toBeVisible();
    expect(page.getByRole('tab').elements()).toHaveLength(1);

    await page.getByRole('button', { name: 'Load more' }).click();
    // a click anywhere in a row chooses it
    await list().getByText('Completed', { exact: true }).click();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-2' })).toBeVisible();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-1' })).not.toBeInTheDocument();
    await expect.element(list().getByRole('button', { name: 'm-1' })).toHaveAttribute('aria-pressed', 'false');
    await expect.element(list().getByRole('button', { name: 'm-2' })).toHaveAttribute('aria-pressed', 'true');
    expect(api.timeline).toHaveBeenLastCalledWith('m-2');
    expect(page.getByRole('tab').elements()).toHaveLength(1);
  });

  test('keeps the row chosen in view as the list narrows, and the list where it was, its filters and its pages, while another is chosen', async () => {
    const api = fakeApi({ list: vi.fn(async (_query: ListQuery, after?: string) => (after === undefined ? longList() : { items: [row('m-41')], next: null })) });
    render(api);
    await page.getByRole('textbox', { name: 'Key name' }).fill('order');
    await page.getByRole('button', { name: 'Load more' }).click();
    const last = list().getByRole('button', { name: 'm-2' });
    last.element().scrollIntoView({ block: 'center' });
    await last.click();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-2' })).toBeInViewport();
    await expect.element(last).toBeInViewport();

    const column = last.element().closest('.ant-splitter-panel')!;
    const scrolled = column.scrollTop;
    expect(scrolled).toBeGreaterThan(0);
    const reads = vi.mocked(api.list).mock.calls.length;
    await list().getByRole('button', { name: 'f-40' }).click();
    await expect.element(chosen().getByRole('heading', { name: 'Message f-40' })).toBeInViewport();
    expect(column.scrollTop).toBe(scrolled);
    await expect.element(list().getByRole('button', { name: 'm-41' })).toBeInTheDocument();
    await expect.element(page.getByRole('textbox', { name: 'Key name' })).toHaveValue('order');
    expect(api.list).toHaveBeenCalledTimes(reads);
  });

  test.each([
    { width: 1440, height: 900 },
    { width: 1280, height: 800 },
  ])('fits the list and the message under the search form at $width×$height, each scrolling on its own and the tab not at all', async ({ width, height }) => {
    await page.viewport(width, height);
    render(fakeApi({ list: async () => longList() }));
    await list().getByRole('button', { name: 'm-1' }).click();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-1' })).toBeVisible();
    const tabPanel = list().element().closest('.rail8-panel')!;
    const [listPane, messagePane] = [list().element().closest('.ant-splitter-panel')!, chosen().element().closest('.ant-splitter-panel')!];
    await expect.poll(() => tabPanel.scrollHeight).toBeLessThanOrEqual(tabPanel.clientHeight);
    await expect.element(page.getByRole('form', { name: 'Filters' })).toBeInViewport({ ratio: 1 });
    for (const pane of [listPane, messagePane]) {
      expect(pane.getBoundingClientRect().bottom).toBeLessThanOrEqual(window.innerHeight);
      expect(pane.scrollHeight).toBeGreaterThan(pane.clientHeight);
    }
    // the end of the list is reached by scrolling its pane alone
    listPane.scrollTop = listPane.scrollHeight;
    await expect.element(page.getByRole('button', { name: 'Load more' })).toBeInViewport();
    expect(tabPanel.scrollTop).toBe(0);
    await expect.element(page.getByRole('form', { name: 'Filters' })).toBeInViewport({ ratio: 1 });
  });

  test('moves the line between the list and the message with the arrow keys once its grip has the focus, within its bounds', async () => {
    render(fakeApi());
    await list().getByRole('button', { name: 'm-1' }).click();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-1' })).toBeVisible();
    const share = () => {
      const pane = list().element().closest('.ant-splitter-panel')!;
      return Math.round((100 * pane.getBoundingClientRect().width) / pane.parentElement!.getBoundingClientRect().width);
    };
    expect(share()).toBe(35);
    const grip = page.getByRole('button', { name: 'Resize the list with arrow keys' });
    grip.element().focus();
    await userEvent.keyboard('{ArrowRight}');
    await expect.poll(share).toBe(40);
    await userEvent.keyboard('{ArrowLeft}{ArrowLeft}');
    await expect.poll(share).toBe(30);
    await userEvent.keyboard('{End}{ArrowRight}');
    await expect.poll(share).toBe(60);
    await userEvent.keyboard('{Home}{ArrowLeft}');
    await expect.poll(share).toBe(25);
    expect(document.activeElement).toBe(grip.element());
  });

  test('chooses a message from the keyboard: Tab reaches its id after the list\'s Refresh, and Enter chooses it', async () => {
    render(fakeApi());
    const id = list().getByRole('button', { name: 'm-1' });
    await expect.element(id).toBeVisible();
    page.getByRole('button', { name: 'Refresh', exact: true }).element().focus();
    for (let presses = 0; presses < 5 && document.activeElement !== id.element(); presses++) await userEvent.tab();
    expect(document.activeElement).toBe(id.element());
    await userEvent.keyboard('{Enter}');
    await expect.element(chosen().getByRole('heading', { name: 'Message m-1' })).toBeVisible();
  });

  test('opens the chosen message in a tab of its own, and the list still shows it beside', async () => {
    render(fakeApi());
    await list().getByRole('button', { name: 'm-1' }).click();
    await chosen().getByRole('button', { name: 'Open in its tab' }).click();
    await expect.element(tab('m-1')).toHaveAttribute('aria-selected', 'true');
    const own = page.getByRole('tabpanel', { name: 'm-1' });
    await expect.element(own.getByRole('heading', { level: 1, name: 'Message m-1' })).toBeVisible();
    await expect.element(own.getByRole('heading', { name: 'Attempt 2' })).toBeVisible();
    await expect.element(own.getByRole('button', { name: 'Open in its tab' })).not.toBeInTheDocument();
    await expect.element(own.getByRole('button', { name: 'Close' })).not.toBeInTheDocument();

    await tab('Messages').click();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-1' })).toBeVisible();
  });

  test('closes the chosen message, which gives the list the whole screen and every column again, the closed row in view', async () => {
    render(fakeApi({ list: async () => longList() }));
    const last = list().getByRole('button', { name: 'm-2' });
    await expect.element(last).toBeInTheDocument();
    last.element().scrollIntoView({ block: 'center' });
    await last.click();
    await expect.element(chosen().getByRole('heading', { name: 'Message m-2' })).toBeVisible();
    await chosen().getByRole('button', { name: 'Close' }).click();
    await expect.element(chosen()).not.toBeInTheDocument();
    expect(headers()).toEqual(EVERY_COLUMN);
    await expect.element(last).toHaveAttribute('aria-pressed', 'false');
    await expect.element(last).toBeInViewport();
    expect(page.getByRole('tab').elements()).toHaveLength(1);
  });

  test('in a window too narrow for two panes, shows the list alone and opens a message in a tab of its own', async () => {
    await page.viewport(NARROW.width, NARROW.height);
    render(fakeApi());
    await expect.element(list().getByRole('button', { name: 'm-1' })).toBeVisible();
    await expect.element(list().getByRole('button', { name: 'm-1' })).not.toHaveAttribute('aria-pressed');
    await list().getByRole('button', { name: 'm-1' }).click();
    await expect.element(tab('m-1')).toHaveAttribute('aria-selected', 'true');
    await expect.element(page.getByRole('tabpanel', { name: 'm-1' }).getByRole('heading', { level: 1, name: 'Message m-1' })).toBeVisible();
    await tab('Messages').click();
    await expect.element(chosen()).not.toBeInTheDocument();
  });
});

describe('the Messages screen in another language', () => {
  test('names the chosen message, its tab, its closing and the grip between it and the list in the language chosen', async () => {
    render(fakeApi());
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    await page.getByRole('button', { name: 'Language: English' }).click();
    await opened(page.getByRole('menuitem', { name: 'Čeština' }));
    await page.getByRole('menuitem', { name: 'Čeština' }).click();
    await page.getByRole('button', { name: 'm-1' }).click();
    const chosen = page.getByRole('region', { name: 'Vybraná zpráva' });
    await expect.element(chosen.getByRole('button', { name: 'Otevřít ve vlastní kartě' })).toBeVisible();
    await expect.element(chosen.getByRole('button', { name: 'Zavřít' })).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'Změnit šířku seznamu šipkami' })).toBeInTheDocument();
  });
  test("shows a failure's phrase in the language chosen, an adapter's in its own texts, and no key", async () => {
    const texts = vi.fn(async (scheme: string, language: string) => (scheme === 'http' && language === 'cs' ? { 'http.phrase.status-from': 'HTTP {status} od {connection}' } : null));
    render(fakeApi({ texts }));
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    await page.getByRole('button', { name: 'Language: English' }).click();
    await opened(page.getByRole('menuitem', { name: 'Čeština' }));
    await page.getByRole('menuitem', { name: 'Čeština' }).click();
    await page.getByRole('textbox', { name: 'Id zprávy' }).fill('m-1');
    await page.getByRole('button', { name: 'Otevřít', exact: true }).click();

    await expect.element(page.getByRole('table', { name: 'Kroky pokusu 1' }).getByText('HTTP 503 od REST API')).toBeVisible();
    await expect.element(page.getByRole('table', { name: 'Kroky pokusu 2' }).getByText('Krok selhal.')).toBeVisible();
    expect(texts).toHaveBeenCalledWith('http', 'cs');
    expect(page.getByRole('tabpanel', { name: 'm-1' }).element().textContent).not.toContain('acme/erp');
  });

  test('names the arrival in the language chosen', async () => {
    render(fakeApi());
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    await page.getByRole('button', { name: 'Language: English' }).click();
    await opened(page.getByRole('menuitem', { name: 'Čeština' }));
    await page.getByRole('menuitem', { name: 'Čeština' }).click();
    await page.getByRole('textbox', { name: 'Id zprávy' }).fill('m-7');
    await page.getByRole('button', { name: 'Otevřít', exact: true }).click();

    const arrival = page.getByRole('list', { name: 'Časová osa pokusu 1', exact: true }).getByRole('listitem').nth(0);
    await expect.element(arrival.getByText('0 Příchod', { exact: true })).toBeVisible();
    expect(arrival.element().getAttribute('aria-label')).toBe('Krok 0: příchod, v 0 ns');
    await expect.element(page.getByRole('table', { name: 'Kroky pokusu 1' }).getByRole('row').nth(1).getByText('Příchod', { exact: true })).toBeVisible();
    expect(page.getByRole('tabpanel', { name: 'm-7' }).element().textContent).not.toContain('ingress');
  });

  test('shows its texts, its ranges with their plurals, its counts and durations, and Ant Design in the language chosen in the header', async () => {
    render(fakeApi());
    await expect.element(page.getByRole('button', { name: 'm-1' })).toBeVisible();
    await page.getByRole('button', { name: 'Language: English' }).click();
    await opened(page.getByRole('menuitem', { name: 'Русский' }));
    await page.getByRole('menuitem', { name: 'Русский' }).click();
    expect(currentLanguage()).toBe('ru');

    const list = page.getByRole('table', { name: 'Сообщения' });
    await expect.element(list.getByText('Сбой')).toBeVisible();
    await expect.element(list.getByText('2,5 ms')).toBeVisible();
    await expect.element(page.getByRole('button', { name: 'Загрузить ещё' })).toBeVisible();
    await expect.element(page.getByText('Завершено 12')).toBeVisible();
    await page.getByRole('combobox', { name: 'Период' }).click();
    await expect.element(page.getByRole('option', { name: 'Последние 15 минут' })).toBeInTheDocument();
    await expect.element(page.getByRole('option', { name: 'Последние 24 часа' })).toBeInTheDocument();
    await expect.element(page.getByRole('option', { name: 'Последние 7 дней' })).toBeInTheDocument();
    await userEvent.keyboard('{Escape}');

    await list.getByRole('button', { name: 'm-1' }).click();
    await expect.element(page.getByRole('heading', { name: 'Сообщение m-1' })).toBeVisible();
    await expect.element(page.getByText('Сбой шага 1 (send) в попытке 2', { exact: false })).toBeVisible();
    await expect.element(page.getByRole('table', { name: 'Шаги попытки 2' }).getByText('4 Б, не хранится')).toBeVisible();
    await page.getByRole('button', { name: 'Показать содержимое шага 1 попытки 1' }).click();
    const shown = page.getByRole('region', { name: 'Содержимое шага 1 (send), попытка 1' });
    await expect.element(shown.getByText('{"order":7}')).toBeVisible();
  });
});
