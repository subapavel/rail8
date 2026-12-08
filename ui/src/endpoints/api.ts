import { currentLanguage, textsIn } from '../language';
import { bundleLoader, type TextBundle } from '../componentTexts';
import type { NodeIngress } from './inbound';
import type { ComponentForms, Options } from './settings';
import { refusalOf, refusalText } from '../refusal';
import { uiFetch } from '../session';

/** One endpoint file of the working folder: its path relative to the folder, and its envelope or why it cannot be read. */
export type EndpointItem = { path: string; id: string; scheme: string; direction: 'in' | 'out' } | { path: string; problem: string };

/** The working folder's endpoint files, and whether they may be edited. `configured` is false when no folder is set. */
export interface EndpointList {
  configured: boolean;
  editable: boolean;
  items: EndpointItem[];
  /** True when the folder holds more YAML files than are looked at. */
  truncated: boolean;
}

/** One endpoint file as the form shows it. */
export interface EndpointFile {
  path: string;
  editable: boolean;
  id: string;
  scheme: string;
  direction: 'in' | 'out';
  description: string | null;
  config: Options;
  /** Each environment that overrides options, with the names of the options it overrides and the options it sets. */
  environments: { name: string; options: string[]; config: Options }[];
}

/** An endpoint file and the version it was read at, sent back when it is saved. */
export interface StoredEndpoint {
  file: EndpointFile;
  etag: string;
}

/** How an adapter's receive side takes messages: on every node, over one lasting connection, or in rounds on a schedule. */
export type ReceiveMode = 'listens' | 'connection' | 'rounds';

/**
 * A retry condition a send step of an adapter may list in `retryOn`: its name, its English label and the key of its
 * translations, whether it takes codes and their bounds (null when it takes none), whether it is on the adapter's default
 * list, and the codes it has there (null when none).
 */
export interface RetryCondition {
  name: string;
  label: string;
  labelKey: string;
  coded: boolean;
  min: number | null;
  max: number | null;
  byDefault: boolean;
  defaultCodes: string | null;
}

/**
 * A component the node serves, with the path its in endpoints are served under on the node's HTTP port, if any, how it
 * receives (null for a legacy component and an adapter that does not receive; absent from a node that does not tell), its
 * two forms, its title in English and that title's key among its texts (null for a component that gives no title;
 * absent from a node that does not tell), and the retry conditions a send with it may list, in the order declared
 * (absent from a node that does not tell).
 */
export interface ComponentSettings {
  scheme: string;
  title?: string | null;
  titleKey?: string | null;
  httpPrefix: string | null;
  receiveMode?: ReceiveMode | null;
  settings: ComponentForms;
  retryOn?: RetryCondition[];
}

/** What `GET /admin/components` answers: where the node takes requests, and every component it serves. */
export interface NodeComponents extends NodeIngress {
  items: ComponentSettings[];
}

/** What the endpoint screens ask of the server. Every call rejects with an {@link EndpointsError} when it is refused. */
export interface EndpointsApi {
  list(): Promise<EndpointList>;
  read(path: string): Promise<StoredEndpoint>;
  /** Writes `config` into the file, on condition that it is still at `etag`; a 412 refusal means it changed since. */
  save(path: string, config: Options, etag: string): Promise<StoredEndpoint>;
  /** Creates the file at `path` holding `text`; a 412 refusal means a file of that name exists. */
  create(path: string, text: string): Promise<StoredEndpoint>;
  /** The components the node serves, and where it takes requests, from its admin API. */
  components(): Promise<NodeComponents>;
  /**
   * The translations of the texts of the component of `scheme`, or of the platform's own for `rail8`, into `language`:
   * null when the node has none in that language, or knows no such scheme.
   */
  texts(scheme: string, language: string): Promise<TextBundle | null>;
}

/** A refusal: its HTTP status (0 when the server did not answer), the error text it gave and its code, if any. */
export class EndpointsError extends Error {
  readonly status: number;
  readonly code: string | undefined;

  constructor(status: number, message: string, code?: string) {
    super(message);
    this.name = 'EndpointsError';
    this.status = status;
    this.code = code;
  }
}

async function refusal(res: Response): Promise<EndpointsError> {
  let text = `${res.status} ${res.statusText}`.trim();
  let code: string | undefined;
  try {
    const body: unknown = await res.json();
    text = refusalText(body) ?? text;
    code = refusalOf(body).code;
  } catch {
    // not JSON: the status line stands
  }
  return new EndpointsError(res.status, text, code);
}

/**
 * The working folder's endpoint files at `/files/endpoints`, and the node's components at `/admin/components` with their
 * texts at `/admin/components/<scheme>/texts/<language>`, of the server that serves the UI, through `send` (the page's
 * `uiFetch` by default). The texts of a scheme in a language are asked for once while the API lives, and again only
 * after they failed to come.
 */
export function httpEndpointsApi(send: typeof fetch = uiFetch): EndpointsApi {
  const fileUrl = (path: string) => `/files/endpoints/${path.split('/').map(encodeURIComponent).join('/')}`;

  async function call(url: string, init: RequestInit = {}): Promise<Response> {
    let res: Response;
    try {
      res = await send(url, { ...init, headers: { accept: 'application/json', ...init.headers } });
    } catch (failed) {
      throw new EndpointsError(0, textsIn(currentLanguage()).t('endpoints.api.noAnswer', { reason: String(failed) }));
    }
    if (!res.ok) throw await refusal(res);
    return res;
  }

  async function stored(res: Response): Promise<StoredEndpoint> {
    const etag = res.headers.get('etag');
    if (etag === null) throw new EndpointsError(res.status, textsIn(currentLanguage()).t('endpoints.api.noEtag'));
    return { file: (await res.json()) as EndpointFile, etag };
  }

  return {
    async list() {
      return (await (await call('/files/endpoints')).json()) as EndpointList;
    },
    async read(path) {
      return stored(await call(fileUrl(path)));
    },
    async save(path, config, etag) {
      const init = { method: 'PUT', headers: { 'content-type': 'application/json', 'if-match': etag }, body: JSON.stringify({ config }) };
      return stored(await call(fileUrl(path), init));
    },
    async create(path, text) {
      const init = { method: 'PUT', headers: { 'content-type': 'application/json', 'if-none-match': '*' }, body: JSON.stringify({ text }) };
      return stored(await call(fileUrl(path), init));
    },
    async components() {
      return (await (await call('/admin/components')).json()) as NodeComponents;
    },
    texts: bundleLoader(async (url) => {
      let res: Response;
      try {
        res = await call(url);
      } catch (refused) {
        if (refused instanceof EndpointsError && refused.status === 404) return null;
        throw refused;
      }
      return res.json();
    }),
  };
}
