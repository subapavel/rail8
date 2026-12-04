import { currentLanguage, textsIn } from '../language';
import { refusalText } from '../refusal';
import { uiFetch } from '../session';

/** A flow that can reach a connection: its id, qualified by its package, and its step, `from` for the flow's sender. */
export interface ConnectionUse {
  flow: string;
  step: string;
}

/**
 * A connection of a system as `GET /admin/systems` lists it: its key, its adapter, its state in the node's environment
 * (`set`, `mocked`, `stopped` or `missing`), never a value, and the flows that can reach it.
 */
export interface SystemConnection {
  key: string;
  adapter: string;
  state: string;
  flows: ConnectionUse[];
}

/** A system as `GET /admin/systems` lists it: its key, its instance name in the environment, null when none is set, and its connections. */
export interface SystemEntry {
  key: string;
  instanceName: string | null;
  connections: SystemConnection[];
}

/** The answer of `GET /admin/systems`: the node's environment and its systems, sorted by key. */
export interface SystemList {
  environment: string;
  systems: SystemEntry[];
}

/** What the Systems screen asks of the node. */
export interface SystemsApi {
  /** Every system of the environment with its connections; rejects with the node's reason when it refuses. */
  list(): Promise<SystemList>;
}

/** The systems of the node's admin API, through `send`, the page's `fetch` by default. */
export function httpSystemsApi(send: typeof fetch = uiFetch): SystemsApi {
  return {
    list: async () => {
      const res = await send('/admin/systems', { headers: { accept: 'application/json' } });
      if (res.ok) return (await res.json()) as SystemList;
      let body: unknown;
      try {
        body = await res.json();
      } catch {
        // no JSON
      }
      throw new Error(refusalText(body) ?? textsIn(currentLanguage()).t('frame.node.answered', { status: res.status }));
    },
  };
}
