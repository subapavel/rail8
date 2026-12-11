import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page, userEvent } from 'vitest/browser';
import { homeScreen } from './Home';
import { opened } from './motion-test';
import { HOURS, type Failure, type OverviewApi, type PoolNode, type StatusCounts, type WorkCounts } from './overview';
import { RegisteredScreens, type Screen } from './screens';
import { SessionGate } from './SessionGate';
import { sessionClient, type Me } from './session';

const NOW = new Date('2026-11-23T10:00:00Z');
const hosts: HTMLElement[] = [];

afterEach(() => {
  for (const host of hosts.splice(0)) host.remove();
});

const counts = (completed: number, failed: number, running = 0, cancelled = 0, since: string | null = null): StatusCounts => ({ completed, failed, running, cancelled, since });

/** A node with messages in every hour, failures, two packages, a flow that failed, connections not set and things that expire soon. */
function busy(): OverviewApi & { asked: string[] } {
  const asked: string[] = [];
  return {
    asked,
    counts: async (from, to) => {
      asked.push(`counts ${from} ${to}`);
      // the newest hour holds 3 failures, every hour 10 completed
      return to === NOW.toISOString() ? counts(10, 3, 2, 1) : counts(10, 0);
    },
    failures: async (): Promise<Failure[]> => [
      { id: 'm-7f3a', flow: 'demo/orders', startedAt: '2026-11-23T09:50:00Z', keys: { order: 'A-7' } },
      { id: 'm-7f30', flow: 'demo/invoices', startedAt: '2026-11-23T09:12:00Z', keys: {} },
    ],
    packages: async () => [
      { name: 'demo', state: 'RUNNING' },
      { name: 'orders', state: 'RUNNING' },
    ],
    flows: async () => [
      { name: 'demo/orders', state: 'RUNNING' },
      { name: 'demo/invoices', state: 'RUNNING' },
      { name: 'orders/returns', state: 'FAILED' },
    ],
    unsetConnections: async () => 2,
    tokens: async () => [{ name: 'release', user: 'ci-deploy', expiresAt: '2026-11-30T08:00:00Z' }],
    certificates: async () => [{ name: 'bank.tls', notAfter: '2026-11-18T00:00:00Z', certificate: 'ended' }],
    nodes: async (): Promise<PoolNode[]> => [
      { node: 'node-a', state: 'up', behind: [] },
      {
        node: 'node-b',
        state: 'up',
        behind: [
          { package: 'orders', version: '1.3.0', runs: '1.2.0', why: ['the commit could not be fetched'] },
          { package: 'billing', version: '2.0.0', runs: null, why: [] },
          { package: 'legacy', version: null, runs: '0.9.0', why: [] },
          { package: 'customers', version: '1.0.0', runs: '1.0.0', why: [] },
        ],
      },
      { node: 'node-c', state: 'lease-ended', behind: null },
    ],
    work: async (): Promise<WorkCounts> => ({ held: { rows: 2, more: false }, stopped: { rows: 1, more: false }, lost: { rows: 10_000, more: true } }),
  };
}

/** A node that runs nothing and has seen no message. */
const quiet = (): OverviewApi => ({
  counts: async () => counts(0, 0),
  failures: async () => [],
  packages: async () => [],
  flows: async () => [],
  unsetConnections: async () => 0,
  tokens: async () => [],
  certificates: async () => [],
  nodes: async () => [{ node: 'node-a', state: 'up', behind: [] }],
  work: async () => ({ held: { rows: 0, more: false }, stopped: { rows: 0, more: false }, lost: { rows: 0, more: false } }),
});

/** A screen of the navigation whose tab says its id, and opens the focus its links ask for as a tab named after it. */
const plain = (id: string): Screen => ({
  id,
  title: id,
  render: () => <p>{id}</p>,
  focus: (focus) => ({ id: `${id}:${JSON.stringify(focus)}`, title: JSON.stringify(focus), render: () => null }),
});

/** Home over `api`, among the screens Home links to, with the ids of the screens it opened; inside a gate when `me` is given. */
async function show(api: OverviewApi, me?: Me) {
  const opened: string[] = [];
  const host = document.createElement('div');
  document.body.append(host);
  hosts.push(host);
  const home = homeScreen(api, () => NOW);
  const screens = [home, ...['messages', 'packages', 'systems', 'secrets', 'tokens'].map(plain)];
  const content = <RegisteredScreens.Provider value={screens}>{home.render((screen) => opened.push(screen.id))}</RegisteredScreens.Provider>;
  const client =
    me &&
    sessionClient({
      send: (async () => new Response(JSON.stringify(me), { status: 200, headers: { 'content-type': 'application/json' } })) as typeof fetch,
      reload: () => undefined,
      timer: () => new Promise(() => undefined),
    });
  await act(async () => createRoot(host).render(client ? <SessionGate client={client}>{content}</SessionGate> : content));
  return opened;
}

const region = (name: string) => page.getByRole('region', { name, exact: true });

describe('Home', () => {
  test('counts the messages of the last 24 hours in each status, each count opening the messages it counts', async () => {
    const api = busy();
    const opened = await show(api);
    const messages = region('Messages in the last 24 hours');
    await expect.element(messages.getByRole('button', { name: 'Completed 240', exact: true })).toBeVisible();
    await expect.element(messages.getByRole('button', { name: 'Failed 3', exact: true })).toBeVisible();
    await expect.element(messages.getByRole('button', { name: 'Running 2', exact: true })).toBeVisible();
    await expect.element(messages.getByRole('button', { name: 'Cancelled 1', exact: true })).toBeVisible();
    // one count per hour, back to back, the last ending now
    const hours = api.asked.map((line) => line.split(' ').slice(1));
    expect(hours).toHaveLength(HOURS);
    expect(hours[0]![0]).toBe('2026-11-22T10:00:00.000Z');
    expect(hours.at(-1)![1]).toBe(NOW.toISOString());
    expect(hours.every(([, to], n) => n === hours.length - 1 || hours[n + 1]![0] === to)).toBe(true);
    await messages.getByRole('button', { name: 'Failed 3', exact: true }).click();
    expect(opened).toEqual(['messages:{"status":"failed","minutes":"1440"}']);
  });

  test('asks the node for at most two counts at a time, the size of its pool for counts', async () => {
    let open = 0;
    let most = 0;
    const answers: (() => void)[] = [];
    const api = {
      ...quiet(),
      counts: async () => {
        most = Math.max(most, ++open);
        await new Promise<void>((done) => answers.push(done));
        open--;
        return counts(1, 0);
      },
    };
    await show(api);
    for (let n = 0; n < HOURS; n++) {
      await expect.poll(() => answers.length).toBeGreaterThan(0);
      answers.shift()!();
    }
    await expect.element(region('Messages in the last 24 hours').getByRole('button', { name: 'Completed 24', exact: true })).toBeVisible();
    expect(most).toBe(2);
  });

  test('draws a bar per hour, which names its hour and its counts', async () => {
    await show(busy());
    const chart = region('Messages in the last 24 hours').getByRole('list', { name: 'Messages per hour', exact: true });
    await expect.element(chart).toBeVisible();
    const bars = chart.getByRole('listitem').elements();
    expect(bars).toHaveLength(HOURS);
    expect(bars.at(-1)!.getAttribute('aria-label')).toBe('09:00–10:00 UTC: Completed 10, Failed 3, Running 2, Cancelled 1');
  });

  test("opens a bar's tooltip below the bars, where it covers no count and lets the pointer through", async () => {
    const screens = await show(busy());
    const messages = region('Messages in the last 24 hours');
    const failed = messages.getByRole('button', { name: 'Failed 3', exact: true });
    await expect.element(failed).toBeVisible();
    // the bar under the count, as a person passes over it on the way to the count
    const number = failed.element().getBoundingClientRect();
    const bar = messages
      .getByRole('listitem')
      .elements()
      .find((item) => {
        const { left, right } = item.getBoundingClientRect();
        return left <= number.right && right >= number.left;
      })!;
    await userEvent.hover(bar);
    const tooltip = page.getByRole('tooltip');
    // measured once placed and zoomed in, at its own size and place
    await opened(tooltip);
    const shown = tooltip.element().getBoundingClientRect();
    expect(shown.top).toBeGreaterThanOrEqual(bar.getBoundingClientRect().bottom);
    for (const count of messages.getByRole('button').elements()) {
      const { top, bottom, left, right } = count.getBoundingClientRect();
      expect(shown.top >= bottom || shown.bottom <= top || shown.left >= right || shown.right <= left).toBe(true);
    }
    expect(getComputedStyle(tooltip.element().closest('.ant-tooltip')!).pointerEvents).toBe('none');
    await failed.click();
    expect(screens).toEqual(['messages:{"status":"failed","minutes":"1440"}']);
  });

  test('marks each count as a lower bound when the node counted only the newest messages', async () => {
    const api = { ...quiet(), counts: async () => counts(2_000_000, 5, 0, 0, '2026-11-23T09:29:59Z') };
    await show(api);
    await expect.element(region('Messages in the last 24 hours').getByRole('button', { name: 'Completed at least 48,000,000', exact: true })).toBeVisible();
  });

  test('lists the latest failures by flow and business keys, each opening its message, and never shows its id', async () => {
    const opened = await show(busy());
    const failures = region('Latest failures');
    const table = failures.getByRole('table');
    // the time a message started, named as the Messages list names it
    await expect.element(table.getByRole('columnheader', { name: 'Started at', exact: true })).toBeVisible();
    await expect.element(table.getByText('orders in demo')).toBeVisible();
    await expect.element(table.getByText('order=A-7')).toBeVisible();
    expect(failures.element().textContent).not.toContain('m-7f3a');
    await table.getByRole('button', { name: 'Nov 23, 2026, 09:50 UTC', exact: true }).click();
    expect(opened).toEqual(['messages:{"message":"m-7f3a"}']);
  });

  test('counts what the node runs and the connections not set, each opening the screen that shows it', async () => {
    const opened = await show(busy());
    const deployed = region('Deployed');
    await expect.element(deployed.getByRole('button', { name: 'Packages 2', exact: true })).toBeVisible();
    await expect.element(deployed.getByRole('button', { name: 'Flows 3', exact: true })).toBeVisible();
    await expect.element(deployed.getByText('1 flow failed to start')).toBeVisible();
    await expect.element(deployed.getByRole('button', { name: 'Connections not set 2', exact: true })).toBeVisible();
    await deployed.getByRole('button', { name: 'Packages 2', exact: true }).click();
    await deployed.getByRole('button', { name: 'Connections not set 2', exact: true }).click();
    await deployed.getByRole('button', { name: '1 flow failed to start', exact: true }).click();
    expect(opened).toEqual(['packages', 'systems', 'packages']);
  });

  test('lists what expires soon, each opening the screen where it is renewed', async () => {
    const opened = await show(busy());
    const expires = region('Expires soon');
    await expect.element(expires.getByText('Ended')).toBeVisible();
    await expect.element(expires.getByText('ci-deploy')).toBeVisible();
    await expires.getByRole('button', { name: 'bank.tls', exact: true }).click();
    await expires.getByRole('button', { name: 'release', exact: true }).click();
    expect(opened).toEqual(['secrets', 'tokens']);
  });

  test('counts the nodes up and those whose lease ended, and names each node that is not as the pool records', async () => {
    await show(busy());
    const nodes = region('Nodes');
    await expect.element(nodes.getByText('Up', { exact: true })).toBeVisible();
    const text = () => nodes.element().textContent;
    expect(text()).toContain('Up2');
    expect(text()).toContain('Lease ended1');
    // a node that is up and runs what the pool records is only counted
    expect(text()).not.toContain('node-a');
    const ended = nodes.getByRole('listitem').filter({ hasText: 'node-c' });
    await expect.element(ended.getByText('Its lease ended: it stopped its own sends and completions')).toBeVisible();
    const behind = nodes.getByRole('listitem').filter({ hasText: 'node-b' });
    await expect.element(behind.getByText('Runs other packages than the pool records')).toBeVisible();
    await expect.element(behind.getByText('orders: runs 1.2.0, the pool records 1.3.0')).toBeVisible();
    await expect.element(behind.getByText('the commit could not be fetched')).toBeVisible();
    await expect.element(behind.getByText('billing: does not run it, the pool records 2.0.0')).toBeVisible();
    await expect.element(behind.getByText('legacy: runs 0.9.0, the pool no longer records it')).toBeVisible();
    // the same version from another commit
    await expect.element(behind.getByText('customers: runs another commit of 1.0.0 than the pool records')).toBeVisible();
  });

  test('counts the held, stopped and lost work, each as a lower bound past the limit of the count', async () => {
    await show(busy());
    const work = region('Work to resolve');
    await expect.element(work.getByText('Held', { exact: true })).toBeVisible();
    const text = work.element().textContent;
    expect(text).toContain('Held2');
    expect(text).toContain('Stopped keys1');
    expect(text).toContain('Lost bodiesmore than 10,000');
    // no screen lists them yet, so the numbers open nothing
    expect(work.getByRole('button').elements()).toHaveLength(0);
  });

  test('says what is empty on a node that runs nothing', async () => {
    await show(quiet());
    await expect.element(region('Messages in the last 24 hours').getByText('No message arrived in the last 24 hours')).toBeVisible();
    await expect.element(region('Latest failures').getByText('No message failed in the last 24 hours')).toBeVisible();
    await expect.element(region('Deployed').getByText('No package is deployed')).toBeVisible();
    await expect.element(region('Expires soon').getByText('Nothing expires soon')).toBeVisible();
    await expect.element(region('Nodes').getByText('Every node that is up runs what the pool records')).toBeVisible();
    await expect.element(region('Work to resolve').getByText('Nothing is held, stopped or lost')).toBeVisible();
  });

  test('shows a part the node refused with its reason, and the rest', async () => {
    await show({ ...busy(), flows: async () => Promise.reject(new Error('the node is busy')) });
    await expect.element(page.getByRole('alert')).toBeVisible();
    expect(page.getByRole('alert').element().textContent).toContain('The flows could not be read: the node is busy');
    await expect.element(region('Deployed').getByRole('button', { name: 'Packages 2', exact: true })).toBeVisible();
    await expect.element(region('Latest failures').getByText('orders in demo')).toBeVisible();
  });

  test('names the nodes and the work among the parts the node refused', async () => {
    const refused = async () => Promise.reject(new Error('the node is busy'));
    await show({ ...busy(), nodes: refused, work: refused });
    await expect.element(page.getByRole('alert')).toBeVisible();
    expect(page.getByRole('alert').element().textContent).toContain('The nodes could not be read: the node is busy');
    expect(page.getByRole('alert').element().textContent).toContain('The work to resolve could not be read: the node is busy');
  });

  test('says the overview could not be read when the node refuses every part', async () => {
    const refused = async () => Promise.reject(new Error('the node is busy'));
    await show({ counts: refused, failures: refused, packages: refused, flows: refused, unsetConnections: refused, tokens: refused, certificates: refused, nodes: refused, work: refused });
    await expect.element(page.getByRole('alert')).toBeVisible();
    expect(page.getByRole('alert').element().textContent).toContain('The overview could not be read');
    expect(page.getByRole('alert').element().closest('.ant-alert-error')).not.toBeNull();
  });

  test('reads and shows only what the caller may read', async () => {
    const asked: string[] = [];
    const api = Object.fromEntries(
      Object.entries(busy()).map(([name, read]) => [name, typeof read === 'function' ? (...args: never[]) => (asked.push(name), (read as (...a: never[]) => unknown)(...args)) : read]),
    ) as unknown as OverviewApi;
    const me: Me = {
      name: 'dana',
      kind: 'person',
      roles: ['developer'],
      actions: ['self.read', 'deployment.read', 'secret.list'],
      refused: { 'message.read': { code: 'not-allowed', needs: ['operator'] }, 'token.read': { code: 'not-allowed', needs: ['administrator'] } },
      via: 'session',
      firstPassword: false,
      expiresAt: '2026-11-24T23:00:00Z',
      emergencyKey: false,
      session: '0123456789abcdef',
    };
    await show(api, me);
    await expect.element(region('Deployed')).toBeVisible();
    await expect.element(region('Expires soon').getByRole('button', { name: 'bank.tls', exact: true })).toBeVisible();
    expect(region('Messages in the last 24 hours').query()).toBeNull();
    expect(region('Latest failures').query()).toBeNull();
    expect(region('Work to resolve').query()).toBeNull();
    await expect.element(region('Nodes')).toBeVisible();
    expect([...new Set(asked)].sort()).toEqual(['certificates', 'flows', 'nodes', 'packages', 'unsetConnections']);
  });

  test('says so when the caller may read none of it', async () => {
    const me: Me = {
      name: 'bob',
      kind: 'person',
      roles: [],
      actions: ['self.read'],
      refused: {},
      via: 'session',
      firstPassword: false,
      expiresAt: '2026-11-24T23:00:00Z',
      emergencyKey: false,
      session: '0123456789abcdef',
    };
    await show(busy(), me);
    await expect.element(page.getByRole('heading', { level: 2, name: 'Nothing to show for your roles' })).toBeVisible();
  });
});
