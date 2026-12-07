import { parse } from 'yaml';
import { readFlow, saysFlow } from '../flows/flowYaml.ts';
import { EndpointFileError, readEndpoint } from './endpointYaml.ts';

/** One flow file of the working folder: its path relative to the folder, with `/`, and its id or why it cannot be read. */
export type FlowItem = { path: string; id: string } | { path: string; problem: string };

/**
 * What a flow refers to in the working folder. `endpoints` are those of the flow's package, the nearest folder above the
 * file that holds `package.yaml`; `address` is the endpoint's own, `overlaid` says an environment changes it, and `addressIn`
 * holds what each environment that changes it sets it to.
 * `flows` are every flow of the working folder, with the `title` people choose it by when it has one; `address` the one
 * their inbound `direct` endpoint serves, or their `direct` sender of schemaVersion 2. `partial` is
 * true when the walk stopped at its limit or a file of the package could not be read, so that what is not found may still
 * exist. `packageSystems` are the systems the files of the flow's package define (`kind: system`), in the order of their
 * paths, each by its key with its description and its connections, each by its key with its adapter and description.
 */
export interface FlowContext {
  endpoints: { id: string; path: string; scheme: string; direction: 'in' | 'out'; address?: string; overlaid?: true; addressIn?: Record<string, unknown> }[];
  flows: { path: string; id: string; title?: string; mode?: 'sync' | 'at-least-once' | 'at-most-once'; address?: string }[];
  packageSystems: PackageSystem[];
  partial: boolean;
}

/** A system a file of a package defines: its key, `<name>` or `<partner>/<name>`, its description, and its connections. */
export interface PackageSystem {
  key: string;
  description?: string;
  connections: { key: string; adapter: string; description?: string }[];
}

/** Whether `text` says, on a line of its own, that it is a system file. */
const saysSystem = (text: string) => /^kind:\s*["']?system["']?\s*(#.*)?$/m.test(text);

/**
 * The system `text` defines, as {@link PackageSystem}: null when it is no system file, undefined when it says it is one
 * but cannot be read, or names no name, or a connection without an adapter.
 */
function readSystem(text: string): PackageSystem | null | undefined {
  if (!saysSystem(text)) return null;
  let value: unknown;
  try {
    value = parse(text, { prettyErrors: false, logLevel: 'error' });
  } catch {
    return undefined;
  }
  if (!isRecord(value) || value.kind !== 'system') return null;
  if (typeof value.name !== 'string' || (value.partner !== undefined && typeof value.partner !== 'string')) return undefined;
  const key = value.partner === undefined ? value.name : `${value.partner}/${value.name}`;
  const own = value.connections ?? {};
  if (!isRecord(own)) return undefined;
  const connections: PackageSystem['connections'] = [];
  for (const [name, connection] of Object.entries(own)) {
    if (!isRecord(connection) || typeof connection.adapter !== 'string') return undefined;
    connections.push({ key: `${key}/${name}`, adapter: connection.adapter, ...(typeof connection.description === 'string' ? { description: connection.description } : {}) });
  }
  return { key, ...(typeof value.description === 'string' ? { description: value.description } : {}), connections };
}

const MODES = new Set(['sync', 'at-least-once', 'at-most-once']);

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** The folder of `path`, with `/`; '' for a file at the top of the working folder. */
const folderOf = (path: string) => path.slice(0, Math.max(0, path.lastIndexOf('/')));

/** The flows and endpoints of a set of YAML files, the package folder of each path, and the packages a file could not be read in. */
export interface Survey {
  /** Each flow: the endpoint it takes from, or the direct address a sender of schemaVersion 2 serves. */
  flows: { item: FlowItem; title?: string; from?: string; serves?: string; mode?: string; pkg: string }[];
  endpoints: { entry: FlowContext['endpoints'][number]; pkg: string }[];
  systems: { system: PackageSystem; pkg: string }[];
  unreadable: Set<string>;
  /** The package folder of `path`: the nearest folder above it that holds `package.yaml`, else ''. */
  packageOf(path: string): string;
}

/** Reads `files`, YAML files by their path relative to the working folder with `/`, as {@link Survey} describes. */
export function surveyOf(files: readonly { path: string; text: string }[]): Survey {
  const packages = new Set(files.filter((f) => f.path === 'package.yaml' || f.path.endsWith('/package.yaml')).map((f) => folderOf(f.path)));
  const packageOf = (path: string) => {
    for (let folder = folderOf(path); ; folder = folderOf(folder)) {
      if (packages.has(folder) || folder === '') return folder;
    }
  };
  const flows: Survey['flows'] = [];
  const endpoints: Survey['endpoints'] = [];
  const systems: Survey['systems'] = [];
  const unreadable = new Set<string>();
  for (const { path, text } of files) {
    const pkg = packageOf(path);
    const read = readFlow(text);
    if (read.kind === 'flow') {
      const sender = isRecord(read.value.from) ? read.value.from : {};
      const from = typeof sender.endpoint === 'string' ? sender.endpoint : undefined;
      const serves = read.value.schemaVersion === 2 && sender.adapter === 'direct' && isRecord(sender.settings) && typeof sender.settings.address === 'string' ? sender.settings.address : undefined;
      const mode = isRecord(read.value.delivery) && typeof read.value.delivery.mode === 'string' ? read.value.delivery.mode : undefined;
      const title = typeof read.value.title === 'string' ? read.value.title : undefined;
      flows.push({ item: { path, id: read.id }, ...(title === undefined ? {} : { title }), from, ...(serves === undefined ? {} : { serves }), mode, pkg });
      continue;
    }
    if (read.kind === 'problem') {
      unreadable.add(pkg);
      if (saysFlow(text)) flows.push({ item: { path, problem: read.message }, pkg });
      continue;
    }
    const system = readSystem(text);
    if (system === undefined) unreadable.add(pkg);
    if (system !== null) {
      if (system !== undefined) systems.push({ system, pkg });
      continue;
    }
    try {
      const doc = readEndpoint(text);
      if (doc === null) continue;
      const address = typeof doc.config.address === 'string' ? doc.config.address : undefined;
      const changing = doc.environments.filter((env) => env.options.includes('address'));
      const overlay = changing.length === 0 ? {} : { overlaid: true as const, addressIn: Object.fromEntries(changing.map((env) => [env.name, env.config.address])) };
      endpoints.push({ pkg, entry: { id: doc.id, path, scheme: doc.scheme, direction: doc.direction, ...(address === undefined ? {} : { address }), ...overlay } });
    } catch (error) {
      if (!(error instanceof EndpointFileError)) throw error;
      unreadable.add(pkg);
    }
  }
  return { flows, endpoints, systems, unreadable, packageOf };
}

/**
 * The context of the flow at `path` in `survey`: the endpoints and systems of its package, and every flow of the survey
 * with the address its inbound `direct` endpoint serves. `truncated` says the files were not all read.
 */
export function contextOf(survey: Survey, path: string, truncated: boolean): FlowContext {
  const { flows, endpoints, systems, unreadable, packageOf } = survey;
  const pkg = packageOf(path);
  const served = (f: Survey['flows'][number]) =>
    endpoints.find((e) => e.pkg === f.pkg && e.entry.id === f.from && e.entry.scheme === 'direct' && e.entry.direction === 'in')?.entry;
  return {
    endpoints: endpoints.filter((e) => e.pkg === pkg).map((e) => e.entry),
    flows: flows.flatMap((f) => {
      if (!('id' in f.item)) return [];
      const door = served(f);
      const address = f.serves ?? (door !== undefined && door.overlaid === undefined ? door.address : undefined);
      return [
        {
          path: f.item.path,
          id: f.item.id,
          ...(f.title === undefined ? {} : { title: f.title }),
          ...(f.mode !== undefined && MODES.has(f.mode) ? { mode: f.mode as 'sync' } : {}),
          ...(address === undefined ? {} : { address }),
        },
      ];
    }),
    packageSystems: systems.filter((s) => s.pkg === pkg).map((s) => s.system),
    partial: truncated || unreadable.has(pkg),
  };
}
