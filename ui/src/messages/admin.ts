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
  /** The recorded envelope's payload: its hash, its size in bytes, and whether its bytes were kept. */
  body: { hash: string; size: number; kept: boolean };
  headers?: Record<string, string>;
  props?: Record<string, string | number | boolean>;
  /** Lines emitted while this step ran and the number beyond the capture limit. */
  log?: { lines: { at: string; level: string; logger: string; text: string; thrown?: string }[]; dropped: number };
  /** What the step ran with, by name: a send through a connection names its key under `connection`. */
  versions?: Record<string, string>;
  /** Present when the row belongs to an inspection record visible for this message. */
  observation?: { execution: string; visit: string };
  keys?: Record<string, string>;
}

export interface Execution {
  id: string;
  attempt: number;
  level: string;
  startedAt: string;
  terminal: { outcome: 'returned' | 'threw'; at: string; cause?: string } | null;
}

export interface Visit {
  id: string;
  ordinal: number;
  step: number;
  type: string;
  outcome: string;
  durationNanos: number;
  discarded: boolean;
  path?: string;
  startedAt?: string;
}

export interface ObservedSide {
  role: 'input' | 'first-forwarded' | 'returned-result';
  message: string;
  headers: Record<string, unknown>;
  properties: Record<string, unknown>;
  mediaType: string;
  size: number;
  incomplete: boolean;
  availability: string;
}

export interface Observation extends Visit {
  input?: ObservedSide;
  output?: ObservedSide;
  log: StepRecord['log'];
  cause?: string;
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
  executions?: Execution[];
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
  /** The recorded payload of step `step` of attempt `attempt`, its first {@link PAYLOAD_SHOWN} bytes at most. */
  payload(id: string, step: number, attempt: number): Promise<Payload>;
  visits?(id: string, execution: string, after?: string): Promise<Page<Visit>>;
  observation?(id: string, execution: string, visit: string): Promise<Observation>;
  sidePayload?(id: string, execution: string, visit: string, side: 'input' | 'output'): Promise<Payload>;
  executions?(query: { from: string; to: string; flow: string }, after?: string): Promise<Page<Execution & { message: string }>>;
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

/** Preserve numeric literals that rounding or reformatting would change in user properties. */
function exactNumbers(source: string) {
  return source.replace(/"(?:[^"\\]|\\.)*"|-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/g, token =>
    token.startsWith('"') || String(Number(token)) === token ? token : JSON.stringify(token));
}

async function readTimeline(response: Response): Promise<Timeline> {
  const source = await response.text();
  const timeline: Timeline = JSON.parse(source);
  if (!timeline.steps?.some(step => step.props && Object.values(step.props).some(value => typeof value === 'number'))) return timeline;
  const quoted = exactNumbers(source);
  if (quoted !== source) {
    const exact: { steps: Pick<StepRecord, 'props'>[] } = JSON.parse(quoted);
    for (const [i, step] of timeline.steps.entries()) {
      if (step.props) step.props = exact.steps[i]!.props;
    }
  }
  return timeline;
}

async function readObservation(response: Response): Promise<Observation> {
  const source = await response.text();
  const row: Observation = JSON.parse(source);
  const quoted = exactNumbers(source);
  if (quoted !== source) {
    const exact: Observation = JSON.parse(quoted);
    for (const side of ['input', 'output'] as const) {
      if (row[side] && exact[side]) row[side].properties = exact[side].properties;
    }
  }
  return row;
}

/**
 * The admin API at `/admin` of the server that serves the UI, through `send` (the page's `uiFetch` by default). In
 * development, that server passes the requests on to the node.
 */
export function httpAdminApi(send: typeof fetch = uiFetch): AdminApi {
  const message = (id: string) => `/admin/messages/${encodeURIComponent(id)}`;
  const visits = (id: string, execution: string) => `${message(id)}/executions/${encodeURIComponent(execution)}/visits`;
  const observation = (id: string, execution: string, visit: string) => `${visits(id, execution)}/${encodeURIComponent(visit)}`;

  async function payload(url: string, init?: RequestInit): Promise<Payload> {
    const res = await send(url, init);
    if (!res.ok) throw await refusal(res);
    const { bytes, complete } = await readStart(res, PAYLOAD_SHOWN);
    return { contentType: res.headers.get('content-type') ?? 'application/octet-stream', text: new TextDecoder().decode(bytes), complete };
  }

  // the browser neither answers a JSON read from its cache nor keeps the answer: a node may answer differently a moment later
  async function json<T>(url: string, init?: RequestInit, read: (response: Response) => Promise<T> = (response) => response.json()) {
    const res = await send(url, { ...init, cache: 'no-store', headers: { accept: 'application/json' } });
    if (!res.ok) throw await refusal(res);
    return read(res);
  }

  return {
    list(query, after) {
      const params = listed(query);
      if (after !== undefined) params.set('after', after);
      return json<Page<Listed>>(`/admin/messages?${params}`);
    },

    executions(query, after) {
      const params = listed(query);
      if (after !== undefined) params.set('after', after);
      return json<Page<Execution & { message: string }>>(`/admin/executions?${params}`);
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
        return await json(message(id), undefined, readTimeline);
      } catch (refused) {
        if (refused instanceof AdminError && refused.status === 404) return null;
        throw refused;
      }
    },

    payload: (id, step, attempt) => payload(`${message(id)}/steps/${step}/body?attempt=${attempt}`),
    visits: (id, execution, after) => json<Page<Visit>>(visits(id, execution) + (after === undefined ? '' : `?${new URLSearchParams({ after })}`)),
    observation: (id, execution, visit) => json<Observation>(observation(id, execution, visit), undefined, readObservation),
    sidePayload: (id, execution, visit, side) => payload(`${observation(id, execution, visit)}/${side}/body`, { cache: 'no-store' }),

    restart(id) {
      return json<Restarted>(`/admin/dlq/${encodeURIComponent(id)}/retry`, { method: 'POST' });
    },

    audit(id, after) {
      return json<Page<Audited>>(`${message(id)}/audit${after === undefined ? '' : `?${new URLSearchParams({ after })}`}`);
    },

    texts: textsLoader(send),
  };
}
