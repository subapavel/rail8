import { refusalText } from './refusal';
import { uiFetch } from './session';

/** A message's status as the node's list of messages names it. */
export type MessageStatus = 'completed' | 'failed' | 'running' | 'cancelled';

/**
 * How many messages that arrived in a stretch of time are in each status, and `since`: null when every number is exact,
 * else each number counts only the newest messages and is a lower bound.
 */
export type StatusCounts = Record<MessageStatus, number> & { since: string | null };

/** A failed message: its id, which opens it, its flow's key, its arrival as an ISO-8601 instant and its business keys. */
export interface Failure {
  id: string;
  flow: string;
  startedAt: string;
  keys: Record<string, string>;
}

/** A package or a flow the node runs, by its name, and whether it runs, restarts or failed to start. */
export interface Deployed {
  name: string;
  state: 'RUNNING' | 'RESTARTING' | 'FAILED';
}

/** A key pair whose leaf certificate ends within 30 days of the node's clock (`ending`), or has ended (`ended`), with its end. */
export interface EndingCertificate {
  name: string;
  notAfter: string;
  certificate: 'ending' | 'ended';
}

/** A live token that expires soon: its name, its user and its expiry as an ISO-8601 instant. */
export interface ExpiringToken {
  name: string;
  user: string;
  expiresAt: string;
}

/** A package a node runs other than the pool records it: the version the pool records (null: it no longer records the
 * package), the version the node runs (null: it does not run it) and why the node's last install of the record was
 * refused, one line each. */
export interface Behind {
  package: string;
  version: string | null;
  runs: string | null;
  why: string[];
}

/** A node of the pool: up while its lease holds, with the packages it runs other than the pool's records; or its lease
 * ended and nobody released it, so it has stopped its own sends and completions. */
export type PoolNode = { node: string; state: 'up'; behind: Behind[] } | { node: string; state: 'lease-ended'; behind: null };

/** How many rows a list of work holds, counted up to the node's limit: `more` says there are more than `rows`. */
export interface WorkCount {
  rows: number;
  more: boolean;
}

/** The work an operator has to resolve: messages held, keys stopped behind a parked message, and messages whose body was lost. */
export type WorkCounts = Record<'held' | 'stopped' | 'lost', WorkCount>;

/** How many hours the overview counts, and how many failures it lists. */
export const HOURS = 24;
export const FAILURES = 5;
/** The tokens listed are those that expire within this many days, as the Tokens screen lists them. */
const TOKEN_DAYS = 14;

/** What Home asks of the node, each read rejecting with the node's reason when it refuses. */
export interface OverviewApi {
  /** How many messages that arrived from `from` and before `to` (ISO-8601 instants) are in each status. */
  counts(from: string, to: string): Promise<StatusCounts>;
  /** The newest failed messages that arrived from `from` and before `to`, at most {@link FAILURES}. */
  failures(from: string, to: string): Promise<Failure[]>;
  /** The packages the node runs. */
  packages(): Promise<Deployed[]>;
  /** The flows the node runs. */
  flows(): Promise<Deployed[]>;
  /** How many connections of the node's environment have no value set. */
  unsetConnections(): Promise<number>;
  /** The live tokens that expire within {@link TOKEN_DAYS} days, soonest first. */
  tokens(): Promise<ExpiringToken[]>;
  /** The key pairs whose certificate ends within 30 days or has ended. */
  certificates(): Promise<EndingCertificate[]>;
  /** The nodes of the pool, sorted by id; a node that left is not listed. */
  nodes(): Promise<PoolNode[]>;
  /** How many held, stopped and lost rows of work there are. */
  work(): Promise<WorkCounts>;
}

/** The starts of the hours the overview counts, oldest first: {@link HOURS} hours that end at `now`, and `now` itself last. */
export function hourStarts(now: Date): Date[] {
  return Array.from({ length: HOURS + 1 }, (_, n) => new Date(now.getTime() - (HOURS - n) * 3_600_000));
}

/** The counts of `hours` added up: each status's sum, and the oldest `since` of any of them, null when all are exact. */
export function total(hours: readonly StatusCounts[]): StatusCounts {
  const sum: StatusCounts = { completed: 0, failed: 0, running: 0, cancelled: 0, since: null };
  for (const hour of hours) {
    sum.completed += hour.completed;
    sum.failed += hour.failed;
    sum.running += hour.running;
    sum.cancelled += hour.cancelled;
    if (hour.since !== null && (sum.since === null || hour.since < sum.since)) sum.since = hour.since;
  }
  return sum;
}

/** The node's admin API at `/admin` of the server that serves the UI, through `send` (the page's `uiFetch` by default). */
export function httpOverviewApi(send: typeof fetch = uiFetch): OverviewApi {
  // the browser neither answers from its cache nor keeps the answer: the node may answer differently a moment later
  async function json<T>(url: string): Promise<T> {
    const res = await send(url, { cache: 'no-store', headers: { accept: 'application/json' } });
    if (res.ok) return (await res.json()) as T;
    let body: unknown;
    try {
      body = await res.json();
    } catch {
      // not JSON: the status line stands
    }
    throw new Error(refusalText(body) ?? `${res.status} ${res.statusText}`.trim());
  }
  return {
    counts: (from, to) => json<StatusCounts>(`/admin/message-status-counts?${new URLSearchParams({ from, to })}`),
    async failures(from, to) {
      const page = await json<{ items: Failure[] }>(`/admin/messages?${new URLSearchParams({ from, to, status: 'failed', limit: String(FAILURES) })}`);
      return page.items.slice(0, FAILURES);
    },
    async packages() {
      return (await json<{ items: Deployed[] }>('/admin/packages')).items.map(({ name, state }) => ({ name, state }));
    },
    async flows() {
      return (await json<{ items: { id: string; state: Deployed['state'] }[] }>('/admin/flows')).items.map(({ id, state }) => ({ name: id, state }));
    },
    async unsetConnections() {
      const list = await json<{ systems: { connections: { state: string }[] }[] }>('/admin/systems');
      return list.systems.flatMap((system) => system.connections).filter((connection) => connection.state === 'missing').length;
    },
    async tokens() {
      const list = await json<{ tokens: ExpiringToken[] }>(`/admin/tokens?expiringWithin=P${TOKEN_DAYS}D`);
      return list.tokens.map(({ name, user, expiresAt }) => ({ name, user, expiresAt }));
    },
    async certificates() {
      const list = await json<{ secrets?: { name: string; keyPair?: { notAfter?: string; certificate?: 'ending' | 'ended' } }[] }>('/admin/secrets');
      return (list.secrets ?? []).flatMap(({ name, keyPair }) =>
        keyPair?.certificate !== undefined && keyPair.notAfter !== undefined ? [{ name, notAfter: keyPair.notAfter, certificate: keyPair.certificate }] : [],
      );
    },
    async nodes() {
      return (await json<{ items: PoolNode[] }>('/admin/nodes')).items;
    },
    async work() {
      const { held, stopped, lost } = await json<WorkCounts>('/admin/work/counts');
      return { held, stopped, lost };
    },
  };
}
