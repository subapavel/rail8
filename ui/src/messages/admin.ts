import type { AuditRow } from '../audit';
import type { TextBundle } from '../componentTexts';
import type { Names, Phrase } from '../phrase';
import { refusalOf, refusalText, type RefusalValues } from '../refusal';
import { textsLoader } from '../phraseTexts';
import { uiFetch } from '../session';
import type { StepLabel } from '../stepLabels';

export type { StepLabel };

/** How a recorded step ended: it handed a message on, it handed nothing on, or it threw. */
export type Outcome = 'OK' | 'FILTERED' | 'FAILED';

/**
 * One recorded step of one attempt of a message, as the node's admin API returns it: its number, its path, a handle no
 * screen shows, and its labels, from the outermost call of a local process to the step, as the flow had them when the
 * row was written; null when the node keeps none for it, as for the arrival.
 */
export interface StepRecord {
  step: number;
  attempt: number;
  path: string;
  labels: StepLabel[] | null;
  outcome: Outcome;
  /** The error message of a step that failed, else null: English, with keys, as logs and the command line show it. */
  error: string | null;
  /** What a step that failed said, as a screen translates it; null or left out when it said nothing a screen can translate. */
  phrase?: Phrase | null;
  /** When the step started, as an ISO-8601 instant. */
  startedAt: string;
  wallNanos: number;
  /** Null when the CPU time is not known. */
  cpuNanos: number | null;
  /** The payload after the step: its hash, its size in bytes, and whether its bytes were kept. */
  body: { hash: string; size: number; kept: boolean };
  /** What the step ran with, by name: a send through a connection names its key under `connection`. */
  versions?: Record<string, string>;
}

/** A recording setting as a flow file writes it: which steps are recorded, and whether their bodies are kept. */
export interface Recording {
  level: 'all' | 'ends' | 'errors' | 'off';
  payload: 'keep' | 'metadata-only';
}

/**
 * The flow as the node runs it now: its package version, the commit it was deployed from (null when it was deployed from no
 * repository), its recording, each step with its number, path, labels and the recording it runs under (step 0 is the arrival), and
 * the message's attempts whose rows name this version and its commit, the attempts these settings ran; with no commit no
 * attempt is known to have run them, so `attempts` is empty. A router with branches also gives its ways, each with its path,
 * its labels and the numbers of its steps, `first` to `end - 1` (`first` equals `end` for a way of no steps), in order, the
 * otherwise last: its row is written under the path of the way it took.
 */
export interface Runs {
  packageVersion: string;
  commit: string | null;
  recording: Recording;
  steps: { step: number; path: string; labels: StepLabel[] | null; recording: Recording; ways?: Way[] }[];
  attempts: number[];
}

/** A way of a router with branches in {@link Runs}: its path, its labels and the numbers of its steps, `first` to `end - 1`. */
export interface Way {
  path: string;
  labels: StepLabel[];
  first: number;
  end: number;
}

/** A deployed flow: its id, a handle no screen shows, its title, and its package's title, null for a package installed with none. */
export interface FlowTitle {
  id: string;
  title: string;
  packageTitle: string | null;
}

/**
 * A connection a message's step sent through, by name: its own, null when the environment holds no such connection, its
 * system's and the system's party's, null when there is none; a removed connection or system keeps its last name.
 */
export interface ConnectionNames {
  name: string | null;
  removed: boolean;
  system: { name: string; removed: boolean } | null;
  party: { name: string } | null;
}

/**
 * A message's recorded steps, every attempt in order and the steps of each in order; the titles of its flow and package as
 * the node runs them, null when it runs no such flow; the flow as the node runs it now, null when it is not deployed
 * there; where a later attempt starts: from the arrival, or, for a message a split made, from the split; and the
 * connections its steps sent through, by key, each by name. A node that does not tell one of these leaves it out.
 */
export interface Timeline {
  id: string;
  flow: string;
  flowTitle?: string | null;
  packageTitle?: string | null;
  connections?: Record<string, ConnectionNames>;
  /** The names of what the steps' phrases refer to. */
  names?: Names;
  steps: StepRecord[];
  runs?: Runs | null;
  attemptsStartAt?: 'arrival' | 'split';
}

/** Where a message stands: done, parked or failed, still going, or ended by an operator. */
export type Status = 'completed' | 'failed' | 'running' | 'cancelled';

/** One message of the list of recent messages. */
export interface Listed {
  id: string;
  flow: string;
  status: Status;
  /** When its arrival started, as an ISO-8601 instant. */
  startedAt: string;
  /** From its arrival to the end of its latest recorded step. */
  durationNanos: number;
  keys: Record<string, string>;
}

/**
 * What the list of recent messages shows: the messages whose arrival started at `from` or later and before `to` (ISO-8601
 * instants, at most 31 days apart), narrowed by each filter that is given.
 */
export interface ListQuery {
  from: string;
  to: string;
  flow?: string;
  status?: Status;
  /** A business key the message carries. */
  key?: { name: string; value: string };
}

/**
 * How many of the list's messages are in each status, and `since`: null when every number is exact, else the arrival of
 * the oldest message counted (an ISO-8601 instant), each number then counting only the newest messages and so a lower bound.
 */
export type Counts = Record<Status, number> & { since: string | null };

/** One page of a list, and the cursor of the next page, or null on the last one. */
export interface Page<T> {
  items: T[];
  next: string | null;
}

/** The start of a recorded payload as text, and whether that is all of it. */
export interface Payload {
  contentType: string;
  text: string;
  complete: boolean;
}

/** The new attempt a restart started. */
export interface Restarted {
  id: string;
  attempt: number;
}

/** One row of a message's audit: a retry, a cancel or a view of a body. */
export type Audited = AuditRow;

/** What the message screens ask of a node. Every call rejects with an {@link AdminError} when the node refuses it. */
export interface AdminApi {
  /** The messages `query` names, newest first, a page at a time from `after`. */
  list(query: ListQuery, after?: string): Promise<Page<Listed>>;
  /** How many of the messages `query` names are in each status, its status not applied: the list's own rows over all its pages. */
  counts(query: ListQuery): Promise<Counts>;
  /** The flows deployed on the node, sorted by id, each with its title and its package's. */
  flows(): Promise<FlowTitle[]>;
  /** The message's recorded steps, or null when the node recorded no message with that id. */
  timeline(id: string): Promise<Timeline | null>;
  /** The payload after step `step` of attempt `attempt`, its first {@link PAYLOAD_SHOWN} bytes at most. */
  payload(id: string, step: number, attempt: number): Promise<Payload>;
  /** Runs a failed message again from its arrival, as its next attempt. */
  restart(id: string): Promise<Restarted>;
  /** Who retried the message, cancelled it or viewed its bodies, newest first, a page at a time from `after`. */
  audit(id: string, after?: string): Promise<Page<Audited>>;
  /**
   * The translations of the texts of the adapter of `scheme`, or of the platform's own for `rail8`, into `language`: null
   * when the node has none, or does not answer them.
   */
  texts(scheme: string, language: string): Promise<TextBundle | null>;
}

/**
 * A refusal by the node: its HTTP status, its text in the language the UI showed when it came, and as the node gave them
 * its code (undefined: none) and the values its text names.
 */
export class AdminError extends Error {
  readonly status: number;
  readonly code: string | undefined;
  readonly values: RefusalValues;

  constructor(status: number, message: string, code?: string, values: RefusalValues = {}) {
    super(message);
    this.name = 'AdminError';
    this.status = status;
    this.code = code;
    this.values = values;
  }
}

/** How much of a payload is read and shown, in bytes. */
export const PAYLOAD_SHOWN = 1024 * 1024;

async function refusal(res: Response): Promise<AdminError> {
  const line = `${res.status} ${res.statusText}`.trim();
  let body: unknown;
  try {
    body = await res.json();
  } catch {
    return new AdminError(res.status, line); // not JSON: the status line stands
  }
  const { code, values } = refusalOf(body);
  return new AdminError(res.status, refusalText(body) ?? line, code, values);
}

/** The parameters of `query`: its range and each of its filters that is given, as the list and the counts take them. */
function listed({ from, to, flow, status, key }: ListQuery): URLSearchParams {
  const query = new URLSearchParams({ from, to });
  if (flow !== undefined) query.set('flow', flow);
  if (status !== undefined) query.set('status', status);
  if (key !== undefined) query.set('key', `${key.name}:${key.value}`);
  return query;
}

/** Reads at most `limit` bytes of `res`'s body, then stops reading. */
async function readStart(res: Response, limit: number): Promise<{ bytes: Uint8Array; complete: boolean }> {
  if (res.body === null) return { bytes: new Uint8Array(), complete: true };
  const reader = res.body.getReader();
  const chunks: Uint8Array[] = [];
  let read = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value);
    read += value.length;
    if (read > limit) {
      await reader.cancel();
      break;
    }
  }
  const bytes = new Uint8Array(await new Blob(chunks as BlobPart[]).arrayBuffer());
  return { bytes: bytes.subarray(0, limit), complete: read <= limit };
}

/**
 * The admin API at `/admin` of the server that serves the UI, through `send` (the page's `uiFetch` by default). In
 * development, that server passes the requests on to the node.
 */
export function httpAdminApi(send: typeof fetch = uiFetch): AdminApi {
  const message = (id: string) => `/admin/messages/${encodeURIComponent(id)}`;

  // the browser neither answers a JSON read from its cache nor keeps the answer: a node may answer differently a moment later
  async function json<T>(url: string, init?: RequestInit): Promise<T> {
    const res = await send(url, { ...init, cache: 'no-store', headers: { accept: 'application/json' } });
    if (!res.ok) throw await refusal(res);
    return (await res.json()) as T;
  }

  return {
    list(query, after) {
      const params = listed(query);
      if (after !== undefined) params.set('after', after);
      return json<Page<Listed>>(`/admin/messages?${params}`);
    },

    counts(query) {
      return json<Counts>(`/admin/message-status-counts?${listed(query)}`);
    },

    async flows() {
      const listed = await json<{ items: FlowTitle[] }>('/admin/flows');
      return listed.items.map(({ id, title, packageTitle }) => ({ id, title, packageTitle }));
    },

    async timeline(id) {
      try {
        return await json<Timeline>(message(id));
      } catch (refused) {
        if (refused instanceof AdminError && refused.status === 404) return null;
        throw refused;
      }
    },

    async payload(id, step, attempt) {
      const res = await send(`${message(id)}/steps/${step}/body?attempt=${attempt}`);
      if (!res.ok) throw await refusal(res);
      const { bytes, complete } = await readStart(res, PAYLOAD_SHOWN);
      return { contentType: res.headers.get('content-type') ?? 'application/octet-stream', text: new TextDecoder().decode(bytes), complete };
    },

    restart(id) {
      return json<Restarted>(`/admin/dlq/${encodeURIComponent(id)}/retry`, { method: 'POST' });
    },

    audit(id, after) {
      return json<Page<Audited>>(`${message(id)}/audit${after === undefined ? '' : `?${new URLSearchParams({ after })}`}`);
    },

    texts: textsLoader(send),
  };
}
