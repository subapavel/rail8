import { currentLanguage, textsIn } from '../../language';
import type { FlowFile, FlowItem, FlowsUnder } from '../files/flowFiles';
import type { NodeComponents } from '../api';
import { adapterNames } from '../../adapterTitles';
import type { FlowIngress, ServedLanguages, ServedSteps, ServedSystem, ServedSystems } from './types';
import { refusalOf, refusalText } from '../../refusal';
import { uiFetch } from '../../session';

export type { FlowFile, FlowItem };

/** The working folder's flow files, and whether they may be edited. `configured` is false when no folder is set. */
export interface FlowList {
  configured: boolean;
  editable: boolean;
  items: FlowItem[];
  /** True when the folder holds more YAML files than are looked at. */
  truncated: boolean;
}

/** A flow file and the version it was read at. */
export interface StoredFlow {
  file: FlowFile;
  etag: string;
}

/** A flow file's text and what it refers to, as a read of the file gives them. */
export type FlowText = Pick<FlowFile, 'path' | 'text' | 'context'>;

/** What the flow screens ask of the server. Every call rejects with an {@link FlowsError} when it is refused. */
export interface FlowsApi {
  list(signal?: AbortSignal): Promise<FlowList>;
  read(path: string, signal?: AbortSignal): Promise<StoredFlow>;
  /** The flow files under `folder`, '' for the whole working folder, each with its context, in one request. */
  readUnder(folder: string): Promise<FlowText[]>;
  /**
   * Writes `text` over the file, on condition that it is still at `etag`; a 412 refusal means it changed since. With
   * `etag` null it creates the file, and a 412 refusal means a file of that name exists.
   */
  save(path: string, text: string, etag: string | null): Promise<StoredFlow>;
  /** The step types of the node's modules and plugins, from its admin API, or why they could not be read. */
  steps(signal?: AbortSignal): Promise<ServedSteps>;
  /** Where the node takes requests and the settings its components describe, from its admin API, or undefined when it could not be asked. */
  ingress(signal?: AbortSignal): Promise<FlowIngress | undefined>;
  /** The systems of the node's environment with their connections, from its admin API, or why they could not be read. */
  systems(signal?: AbortSignal): Promise<ServedSystems>;
  /** The expression languages the node's modules and plugins bring, from its admin API, or why they could not be read. */
  languages(signal?: AbortSignal): Promise<ServedLanguages>;
}

/** A refusal: its HTTP status (0 when the server did not answer), the error text it gave and its code, if any. */
export class FlowsError extends Error {
  readonly status: number;
  readonly code: string | undefined;

  constructor(status: number, message: string, code?: string) {
    super(message);
    this.name = 'FlowsError';
    this.status = status;
    this.code = code;
  }
}

async function refusal(res: Response): Promise<FlowsError> {
  let text = `${res.status} ${res.statusText}`.trim();
  let code: string | undefined;
  try {
    const body: unknown = await res.json();
    text = refusalText(body) ?? text;
    code = refusalOf(body).code;
  } catch {
    // not JSON: the status line stands
  }
  return new FlowsError(res.status, text, code);
}

/**
 * The working folder's flow files at `/files/flows`, and the node's step types at `/admin/steps`, components at
 * `/admin/components`, systems at `/admin/systems` and modules at `/admin/modules`, of the server that serves the UI,
 * through `send` (the page's `uiFetch` by default).
 */
export function httpFlowsApi(send: typeof fetch = uiFetch): FlowsApi {
  async function call(url: string, init: RequestInit = {}): Promise<Response> {
    let res: Response;
    try {
      res = await send(url, { ...init, headers: { accept: 'application/json', ...(init.headers as Record<string, string> | undefined) } });
    } catch (failed) {
      throw new FlowsError(0, textsIn(currentLanguage()).t('flows.api.noAnswer', { reason: String(failed) }));
    }
    if (!res.ok) throw await refusal(res);
    return res;
  }

  const fileUrl = (path: string) => `/files/flows/${path.split('/').map(encodeURIComponent).join('/')}`;

  async function stored(res: Response): Promise<StoredFlow> {
    const etag = res.headers.get('etag');
    if (etag === null) throw new FlowsError(res.status, textsIn(currentLanguage()).t('flows.api.noEtag'));
    return { file: (await res.json()) as FlowFile, etag };
  }

  return {
    async list(signal) {
      return (await (await call('/files/flows', { signal })).json()) as FlowList;
    },
    async read(path, signal) {
      return stored(await call(fileUrl(path), { signal }));
    },
    async readUnder(folder) {
      const { flows, packages } = (await (await call(`/files/flows?folder=${encodeURIComponent(folder)}`)).json()) as FlowsUnder;
      return packages.flatMap(({ endpoints, partial, files }) => {
        const context = { endpoints, flows, partial };
        return files.map((file) => ({ ...file, context }));
      });
    },
    async save(path, text, etag) {
      const precondition: Record<string, string> = etag === null ? { 'if-none-match': '*' } : { 'if-match': etag };
      return stored(await call(fileUrl(path), { method: 'PUT', headers: { 'content-type': 'application/json', ...precondition }, body: JSON.stringify({ text }) }));
    },
    async steps(signal) {
      try {
        return ((await (await call('/admin/steps', { signal })).json()) as { items: { type: string; configSchema: unknown }[] }).items;
      } catch (failed) {
        return { missing: failed instanceof Error ? failed.message : String(failed) };
      }
    },
    async ingress(signal) {
      try {
        const { environment, httpOrigin, items } = (await (await call('/admin/components', { signal })).json()) as NodeComponents;
        const prefixes = Object.fromEntries(items.flatMap((c) => (c.httpPrefix === null ? [] : [[c.scheme, c.httpPrefix]])));
        const modes = Object.fromEntries(items.flatMap((c) => (c.receiveMode === undefined ? [] : [[c.scheme, c.receiveMode]])));
        const serving = (direction: 'in' | 'out') => items.filter((c) => c.settings.reach[direction] !== undefined).map((c) => c.scheme).sort();
        const forms = Object.fromEntries(items.map((c) => [c.scheme, c.settings]));
        const retryOn = Object.fromEntries(items.flatMap((c) => (c.retryOn === undefined ? [] : [[c.scheme, c.retryOn]])));
        return { environment, httpOrigin, prefixes, modes, adapters: { in: serving('in'), out: serving('out') }, names: adapterNames(items), forms, retryOn };
      } catch {
        return undefined;
      }
    },
    async systems(signal) {
      try {
        return ((await (await call('/admin/systems', { signal })).json()) as { systems: ServedSystem[] }).systems;
      } catch (failed) {
        return { missing: failed instanceof Error ? failed.message : String(failed) };
      }
    },
    async languages(signal) {
      try {
        const { items } = (await (await call('/admin/modules', { signal })).json()) as { items: { brings: { languages: string[] } }[] };
        return [...new Set(items.flatMap((item) => item.brings.languages))].sort();
      } catch (failed) {
        return { missing: failed instanceof Error ? failed.message : String(failed) };
      }
    },
  };
}
