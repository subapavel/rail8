import { currentLanguage, textsIn } from '../language';
import { refusalText } from '../refusal';
import { uiFetch } from '../session';

/**
 * A flow that can reach a connection: the flow by its id, a handle the screen never shows, and its title, null once the
 * node runs it no more; its package by its name, also a handle, and its title, null likewise; and its step, `from` for the
 * flow's sender.
 */
export interface ConnectionUse {
  flow: { id: string; title: string | null };
  package: { name: string; title: string | null };
  step: string;
}

/**
 * A connection of a system as `GET /admin/systems` lists it: its key, a handle the screen keeps and never shows; its name
 * and description, the name null when the environment holds no such connection; its type (the adapter it is of); its state
 * in the node's environment (`set`, `mocked`, `stopped` or `missing`), never a value; and the flows that can reach it.
 */
export interface SystemConnection {
  key: string;
  name: string | null;
  description: string | null;
  adapter: string;
  state: string;
  flows: ConnectionUse[];
}

/** A partner of the environment: its key, a handle the screen never shows, its name and its description. */
export interface Partner {
  key: string;
  name: string;
  description: string | null;
}

/**
 * A system as `GET /admin/systems` lists it: its key, a handle the screen keeps and never shows; its name and description,
 * the name null when the environment holds no such system; its partner by key and name, null for a system of no partner;
 * its instance name in the environment, null when none is set; and its connections.
 */
export interface SystemEntry {
  key: string;
  name: string | null;
  description: string | null;
  partner: { key: string; name: string } | null;
  instanceName: string | null;
  connections: SystemConnection[];
}

/** The answer of `GET /admin/systems`: the node's environment, its partners, and its systems sorted by partner name and name. */
export interface SystemList {
  environment: string;
  partners: Partner[];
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
