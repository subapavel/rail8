import { adapterNames, type AdapterNames } from '../adapterTitles';
import { bundleLoader, type TextBundle } from '../componentTexts';
import { currentLanguage, msg, textsIn, type Message } from '../language';
import { ownRefusalText, refusalOf, refusalText } from '../refusal';
import { uiFetch } from '../session';
import type { StepLabel } from '../stepLabels';

/**
 * A flow that can reach a connection: the flow by its id, a handle the screen never shows, and its title, null once the
 * node runs it no more; its package by its name, also a handle, its title, null likewise, and the repository it was
 * deployed from, the folder of its clone in the working folder, null for none; and its step: its path, a handle the
 * screen never shows, `from` for the flow's sender, and its labels as the flow the node runs has them, from the outermost
 * call of a local process to the step, null when it has none for it.
 */
export interface ConnectionUse {
  flow: { id: string; title: string | null };
  package: { name: string; title: string | null; repository: string | null };
  path: string;
  labels: StepLabel[] | null;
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

/** A party of the environment: its key, a handle the screen never shows, its name and its description. */
export interface Partner {
  key: string;
  name: string;
  description: string | null;
}

/**
 * A system as `GET /admin/systems` lists it: its key, a handle the screen keeps and never shows; its name and description,
 * the name null when the environment holds no such system; its party by key and name, null for a system of no party;
 * its instance name in the environment, null when none is set; and its connections.
 */
export interface SystemEntry {
  key: string;
  name: string | null;
  description: string | null;
  party: { key: string; name: string } | null;
  instanceName: string | null;
  connections: SystemConnection[];
}

/** The answer of `GET /admin/systems`: the node's environment, its parties, and its systems sorted by party name and name. */
export interface SystemList {
  environment: string;
  parties: Partner[];
  systems: SystemEntry[];
}

/** A kind of object of the environment's configuration that has a name. */
export type NamedKind = 'party' | 'system' | 'connection';

/** An object of the configuration as a write needs it: its etag, which a write states as `expect`, and its name and description, null for one the environment lacks. */
export interface NamedObject {
  etag: string;
  name: string | null;
  description: string | null;
}

/**
 * A change of an object's name and description, and of a system's party by its key, null for none; a change without
 * `party` leaves it as it is.
 */
export interface Naming {
  expect: string;
  name: string;
  description: string | null;
  party?: string | null;
}

/** A refusal of the node: its HTTP status, its code, its body, and its text in the UI's words, which name no key. */
export class SystemsError extends Error {
  constructor(
    readonly status: number,
    readonly code: string | undefined,
    message: string,
    readonly body: unknown,
  ) {
    super(message);
    this.name = 'SystemsError';
  }
}

/** What the Systems and Partners screens ask of the node. Every write rejects with a {@link SystemsError} when the node refuses it. */
export interface SystemsApi {
  /** Every system of the environment with its connections; rejects with the node's reason when it refuses. */
  list(): Promise<SystemList>;
  /** How each adapter the node serves names itself, by scheme; rejects when the node does not list them. */
  adapters(): Promise<AdapterNames>;
  /** The translations of the texts of the adapter of `scheme` into `language`; null when it has none. */
  texts(scheme: string, language: string): Promise<TextBundle | null>;
  /** The object `key` of `kind` as a write needs it; one the environment lacks has a name of null and the etag a write that creates it states. */
  read(kind: NamedKind, key: string): Promise<NamedObject>;
  /** Creates a party; the node makes its key from its name. A party with no description leaves it out: the node takes it only as text. */
  createPartner(party: { name: string; description?: string }): Promise<void>;
  /** Renames, describes, and for a system moves, the object `key` of `kind`. */
  name(kind: NamedKind, key: string, naming: Naming): Promise<void>;
  /**
   * Creates the system `key` that a flow uses and the environment lacks, as a draft with its name and instance name, and
   * under the party of the key `party`, when it has one.
   */
  saveSystem(key: string, draft: { expect: string; name: string; instanceName: string; party?: string }): Promise<void>;
  /** Creates the connection `key` that a flow uses and the environment lacks, as a draft of its adapter with its name and no value yet. */
  saveConnection(key: string, draft: { expect: string; name: string; adapter: string }): Promise<void>;
}

/**
 * The UI's words for the refusals of the configuration's writes, by code, where the shared words would name a key or
 * another kind of object; the screens word `system-in-use` themselves, with the flows' titles.
 */
const WORDS: Readonly<Record<string, Message>> = {
  changed: msg('systems.refusal.changed'),
  invalid: msg('systems.refusal.invalid'),
  'not-found': msg('systems.refusal.notFound'),
};

/** The UI's words for the refusal `body` of status `status`: never the node's English, which names keys. */
function refusalWords(status: number, body: unknown): string {
  const texts = textsIn(currentLanguage());
  const code = refusalOf(body).code;
  return (
    ownRefusalText(body, WORDS) ?? (code === undefined ? texts.t('frame.node.answered', { status }) : texts.t('systems.refusal.other', { code }))
  );
}

/** What a POST of `body` to `path` answers; rejects with a {@link SystemsError} when the node refuses. */
async function post(send: typeof fetch, path: string, body: unknown): Promise<unknown> {
  const res = await send(path, {
    method: 'POST',
    headers: { accept: 'application/json', 'content-type': 'application/json' },
    body: JSON.stringify(body),
  });
  const answer = await res.json().catch(() => undefined);
  if (!res.ok) throw new SystemsError(res.status, refusalOf(answer).code, refusalWords(res.status, answer), answer);
  return answer;
}

/** The route of the objects of `kind`. */
const base = (kind: NamedKind) => `/admin/config/${kind === 'party' ? 'parties' : `${kind}s`}`;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/**
 * The systems of the node's admin API, and its adapters at `/admin/components` with their texts at
 * `/admin/components/<scheme>/texts/<language>`, through `send`, the page's `fetch` by default. The texts of a scheme in a
 * language are read once while the API lives.
 */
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
    adapters: async () => {
      const res = await send('/admin/components', { headers: { accept: 'application/json' } });
      if (!res.ok) throw new Error(textsIn(currentLanguage()).t('frame.node.answered', { status: res.status }));
      const body = (await res.json()) as { items: { scheme: string; title?: string | null; titleKey?: string | null }[] };
      return adapterNames(body.items);
    },
    texts: bundleLoader(async (url) => {
      const res = await send(url, { headers: { accept: 'application/json' } });
      if (res.status === 404) return null;
      if (!res.ok) throw new Error(textsIn(currentLanguage()).t('frame.node.answered', { status: res.status }));
      return res.json();
    }),
    read: async (kind, key) => {
      const res = await send(`${base(kind)}/${key}`, { headers: { accept: 'application/json' } });
      const answer: unknown = await res.json().catch(() => undefined);
      const object = res.ok ? answer : res.status === 404 && isRecord(answer) ? answer.object : undefined;
      if (!isRecord(object) || typeof object.etag !== 'string') throw new SystemsError(res.status, refusalOf(answer).code, refusalWords(res.status, answer), answer);
      return {
        etag: object.etag,
        name: typeof object.name === 'string' ? object.name : null,
        description: typeof object.description === 'string' ? object.description : null,
      };
    },
    createPartner: async (party) => {
      await post(send, `${base('party')}/-/create`, party);
    },
    name: async (kind, key, naming) => {
      await post(send, `${base(kind)}/${key}/-/name`, naming);
    },
    saveSystem: async (key, draft) => {
      await post(send, `${base('system')}/${key}/-/save`, draft);
    },
    saveConnection: async (key, draft) => {
      await post(send, `${base('connection')}/${key}/-/save`, { ...draft, values: {} });
    },
  };
}
