import type { Failure, OverviewApi, PoolNode, StatusCounts, WorkCounts } from '../../src/overview';
import { NOW } from './world';

/** What Home reads in the pictures: a busy node, a node that runs nothing yet, or a node that has not answered yet. */
export type OverviewAnswer = 'busy' | 'empty' | 'loading';

/** The messages that arrived in each hour of the day before {@link NOW}, oldest first: few at night, most in the morning. */
const COMPLETED = [42, 31, 24, 18, 15, 17, 26, 48, 95, 160, 214, 236, 228, 205, 190, 176, 150, 122, 98, 76, 61, 88, 172, 241];
/** The failures of the same hours: a partner refused orders in the morning. */
const FAILED = [0, 0, 1, 0, 0, 0, 0, 0, 2, 1, 0, 0, 0, 0, 3, 1, 0, 0, 0, 0, 0, 0, 4, 7];

const hourOf = (at: string) => 23 - Math.floor((NOW.getTime() - Date.parse(at) - 1) / 3_600_000);

/**
 * The overview of the pictures, at {@link NOW}: the busy node counts its messages hour by hour, the newest still running,
 * lists its latest failures, runs three packages, one of whose flows failed to start, lacks the value of a connection,
 * and has a certificate that ends soon, one that ended and two tokens that expire within 14 days, as the pictures of the
 * Secrets and Tokens screens show them; its pool has three nodes, one of which runs an older commit of orders, as the
 * Packages pictures show them, and it holds two messages and a stopped key. The empty node is alone in its pool and
 * answers each other read with nothing; the loading one never answers.
 */
export function pictureOverview(answer: OverviewAnswer): OverviewApi {
  const wait = <T>(value: T): Promise<T> => (answer === 'loading' ? new Promise(() => undefined) : Promise.resolve(value));
  const busy = answer === 'busy';
  return {
    counts: (from) => {
      const hour = hourOf(from);
      const counts: StatusCounts = busy
        ? { completed: COMPLETED[hour] ?? 0, failed: FAILED[hour] ?? 0, running: hour === 23 ? 3 : 0, cancelled: hour === 14 ? 1 : 0, since: null }
        : { completed: 0, failed: 0, running: 0, cancelled: 0, since: null };
      return wait(counts);
    },
    failures: (): Promise<Failure[]> =>
      wait<Failure[]>(
        busy
          ? [
              { id: 'm-7f3a', flow: 'demo/orders', startedAt: '2026-11-23T09:50:00Z', keys: { order: 'A-7' } },
              { id: 'm-7f2e', flow: 'demo/orders', startedAt: '2026-11-23T09:41:12Z', keys: { order: 'A-3' } },
              { id: 'm-7e91', flow: 'billing/credit-notes', startedAt: '2026-11-23T09:17:40Z', keys: { note: 'CN-2211' } },
              { id: 'm-7e40', flow: 'orders/customer-sync', startedAt: '2026-11-23T08:58:03Z', keys: {} },
              { id: 'm-7d02', flow: 'demo/orders', startedAt: '2026-11-23T08:22:31Z', keys: { order: 'A-1' } },
            ]
          : [],
      ),
    packages: () =>
      wait(
        busy
          ? [
              { name: 'billing', state: 'RUNNING' as const },
              { name: 'customers', state: 'RUNNING' as const },
              { name: 'orders', state: 'RUNNING' as const },
            ]
          : [],
      ),
    flows: () =>
      wait(
        busy
          ? [
              { name: 'billing/credit-notes', state: 'RUNNING' as const },
              { name: 'billing/invoices', state: 'RUNNING' as const },
              { name: 'customers/match', state: 'RUNNING' as const },
              { name: 'orders/orders', state: 'RUNNING' as const },
              { name: 'orders/invoices', state: 'RUNNING' as const },
              { name: 'orders/customer-sync', state: 'FAILED' as const },
            ]
          : [],
      ),
    unsetConnections: () => wait(busy ? 1 : 0),
    tokens: () =>
      wait(
        busy
          ? [
              { name: 'cli', user: 'anna', expiresAt: '2026-11-28T07:00:00Z' },
              { name: 'nightly', user: 'ci-deploy', expiresAt: '2026-12-02T21:00:00Z' },
            ]
          : [],
      ),
    certificates: () =>
      wait(
        busy
          ? [
              { name: 'bank.tls', notAfter: '2026-12-09T00:00:00Z', certificate: 'ending' as const },
              { name: 'old-partner.tls', notAfter: '2026-11-18T00:00:00Z', certificate: 'ended' as const },
            ]
          : [],
      ),
    nodes: () =>
      wait<PoolNode[]>(
        busy
          ? [
              { node: 'node-a', state: 'up', behind: [] },
              {
                node: 'node-b',
                state: 'up',
                behind: [{ package: 'orders', version: '2.4.0', runs: '2.4.0', why: ['the commit could not be fetched from the git host: connection timed out'] }],
              },
              { node: 'node-c', state: 'up', behind: [] },
            ]
          : [{ node: 'node-a', state: 'up', behind: [] }],
      ),
    work: () =>
      wait<WorkCounts>({
        held: { rows: busy ? 2 : 0, more: false },
        stopped: { rows: busy ? 1 : 0, more: false },
        lost: { rows: 0, more: false },
      }),
  };
}
