import { isSeq } from 'yaml';
import { listsInside } from './edit';
import { readFlow, yamlFindings } from './flowYaml';
import { layout, type Block } from './layout';
import { BUILT_IN, checkFields, checkStep, checkStepTab, describeSchema, FLOW_FIELDS, GROUPS, NAMED_FLOW_FIELDS, NAMED_TO, settingsOf, stepTabFields, UNDESCRIBED, type StepType } from './steps';
import { stepKind } from '../../stepLabels';
import { idsOf, isStepId } from './stepIds';
import { cutCondition, holdsWays, MAX_NESTING, MAX_WAYS, waysOf, type Way } from './ways';
import { adapterForm, checkSettings, settingsFields } from './adapterForm';
import { adapterTitle, byTitle } from '../../adapterTitles';
import { componentText, ENGLISH } from '../componentTexts';
import { checkRetryOn, commonOf, retryOnFor, retrySummary, type RetryEntry } from './retryOn';
import { inboundAddress } from '../inbound';
import { say, type Texts } from '../../language';
import { MAX_TITLE, titleRule } from '../../titles';
import { connectionName, systemTitle } from '../../systemNames';
import type { AdapterLine, FlowContext, FlowEdge, FlowNode, FlowProblem, FlowView, Path, ServedSystems, StepField, StepForm, ValueField } from './types';
import type { SettingsTab } from '../settings';

/** The most nodes drawn, paths listed in `runsAs`, processes inside each other, and the deepest path. */
export const MAX_NODES = 2048;
const MAX_RUNS_AS = 8;
/** The most steps a flow runs once its processes are expanded; the node refuses a flow that runs more. */
const MAX_STEPS = 1024;
const MAX_PATH = 32;

/** The sizes of the nodes, by kind. */
const SIZE = {
  from: { width: 240, height: 56 },
  step: { width: 240, height: 56 },
  destination: { width: 200, height: 48 },
  flow: { width: 200, height: 48 },
  end: { width: 120, height: 32 },
  pass: { width: 120, height: 32 },
  join: { width: 16, height: 16 },
  // the room between a router and the columns of its ways, and between the columns and the point they join at: each way's
  // line runs straight in its row for its label and buttons, and turns apart from them
  room: 128,
} as const;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** `path` as a JSON Pointer: `['steps', 2]` is `/steps/2`. */
export const pointer = (path: Path) => path.map((s) => `/${String(s).replaceAll('~', '~0').replaceAll('/', '~1')}`).join('');

const within = (path: Path, prefix: Path) => prefix.length <= path.length && prefix.every((s, i) => path[i] === s);
const samePath = (a: Path, b: Path) => a.length === b.length && within(a, b);

/** The keys of a send of schemaVersion 2 that are its adapter's, drawn on the line to its receiver. */
const LINE_KEYS = ['adapter', 'connection', 'settings', 'maxReplyBytes'];

/** Whether `problem` is in a place the adapter line of `node` holds. */
export const onLine = (node: FlowNode, problem: FlowProblem) => node.line?.at.some((at) => within(problem.path, at)) ?? false;

/** `field` kept in its form, checked, but not shown there: another form, such as an adapter's line, shows it. */
const hide = (field: StepField): StepField => (field.type === 'list' || field.type === 'map' ? field : { ...field, hidden: true });

/** Text for a node or a label, cut to `max` characters. */
const cut = (text: string, max = 48) => (text.length > max ? `${text.slice(0, max - 1)}…` : text);

/**
 * One list of steps: where it stands, its items, the process it belongs to (null for the flow's own and the lists inside
 * them), and whether it is the steps of a way of a route.
 */
interface StepList {
  path: Path;
  items: unknown[];
  owner: string | null;
  way: boolean;
}

/** The keys a way of a route takes, and those its `otherwise` takes. */
const WAY_KEYS = new Set(['id', 'name', 'when', 'steps']);
const OTHERWISE_KEYS = new Set(['id', 'name', 'steps']);

/**
 * A step entry as the rules of names and calls see it: `label` is what people read, its own name, else the process it
 * calls, else its kind.
 */
interface Entry {
  path: Path;
  value: Record<string, unknown> | null;
  type?: string;
  /** The step's id, when it has one of the form the node takes. */
  id?: string;
  label: string;
  defaultName: boolean;
  /** The process a call calls, when it names one of the flow. */
  calls?: string;
  owner: string | null;
}

/**
 * A connection of the node's environment as a flow names it: its key, which the file holds and the screen never shows;
 * its adapter; the name people read, its system's and its own; and its state in the environment in words, when the node
 * tells it.
 */
export interface KnownConnection {
  key: string;
  adapter: string;
  label: string;
  state?: string;
}

/** The states of a connection in the node's environment that the editor words. */
const STATES = new Set(['set', 'mocked', 'stopped', 'missing']);

/** The connections of the node's environment, `systems`, by key; none while it is not read. */
export function connectionsOf(texts: Texts, systems: ServedSystems | undefined): Map<string, KnownConnection> {
  const { t } = texts;
  return new Map(
    (Array.isArray(systems) ? systems : []).flatMap((s) =>
      s.connections.map((c) => {
        const label = t('systems.connection.in', { system: systemTitle(texts, s), connection: connectionName(texts, c) });
        const state = c.state !== undefined && STATES.has(c.state) ? { state: t(`flows.pick.connection.state.${c.state}`) } : {};
        return [c.key, { key: c.key, adapter: c.adapter, label, ...state }] as const;
      }),
    ),
  );
}

/**
 * The name people read for the connection `key` among `connections`, the environment's as {@link connectionsOf} gives
 * them, `systems` as the node answered: its system and its name; else, once the environment is read, that it lacks the
 * connection, and while it is not, that the connection is not read. Never the key.
 */
export function connectionLabel(texts: Texts, connections: Map<string, KnownConnection>, systems: ServedSystems | undefined, key: string): string {
  return connections.get(key)?.label ?? texts.t(Array.isArray(systems) ? 'flows.connection.lacking' : 'flows.connection.unread');
}

/**
 * Draws `text`, a flow file, in `context`: its nodes with their positions, its edges and its problems, as the flow screen
 * shows them, with the words of `texts`' language. The same text, context and language always give the same view.
 * `given` are the built-in step types; a test may give more. A flow of schemaVersion 2 takes its `to` by adapter and connection. A file that is no flow, or that would be drawn with more
 * than {@link MAX_NODES} nodes, is not readable.
 */
export function view(text: string, context: FlowContext, texts: Texts, given: Readonly<Record<string, StepType>> = BUILT_IN): FlowView {
  const { t } = texts;
  const read = readFlow(text);
  // a flow of schemaVersion 2 names its sender and receivers by adapter and connection
  const named = read.kind === 'flow' && read.value.schemaVersion === 2;
  const types = named ? { ...given, to: NAMED_TO } : given;
  if (read.kind !== 'flow') {
    return { readable: false, nodes: [], edges: [], problems: [{ path: [], message: read.kind === 'problem' ? read.message : t('flows.change.notFlow') }] };
  }
  const flow = read.value;
  const problems: FlowProblem[] = [];
  const adapterTexts = context.adapterTexts?.language === texts.language ? context.adapterTexts : ENGLISH;
  const title = (scheme: string) => adapterTitle(texts, context.ingress?.names, adapterTexts, scheme);
  const locks = yamlFindings(read.doc, text, problems, texts);
  const lockOf = (path: Path) => locks.find((l) => within(l.path, path) || (l.covers === true && within(path, l.path)));
  const partial = context.partial === true;
  /** A reference not found: `whole` as a problem, or `inPart` as a warning when the working folder is read in part. */
  const notFound = (whole: string, inPart: string): Pick<FlowProblem, 'message' | 'warning'> => (partial ? { message: inPart, warning: true } : { message: whole });

  if (read.documents > 1) problems.push({ path: [], message: t('flows.view.secondDocument'), warning: true });
  // why the editor shows the flow read-only, when it does
  let readOnly: string | undefined;
  if (!named && flow.schemaVersion !== 1) {
    const version = JSON.stringify(flow.schemaVersion ?? null);
    readOnly = t('flows.view.schemaVersion', { version });
    problems.push({ path: ['schemaVersion'], message: t('flows.view.schemaVersion.readOnly', { version }) });
  }

  // the lists of steps: the flow's, each process's, and those inside a step whose type holds lists of steps; those of a
  // route are the steps of its ways, followed at most one deeper than the node allows, and a way's list may be empty
  const processes = isRecord(flow.processes) ? flow.processes : {};
  if (flow.processes !== undefined && !isRecord(flow.processes)) problems.push({ path: ['processes'], message: t('flows.view.processes') });
  const processNames = Object.keys(processes);
  const lists: StepList[] = [];
  const nested = new Map<string, StepList[]>(); // a step's pointer to the lists inside it
  const collect = (path: Path, items: unknown, owner: string | null, ways = 0, way = false) => {
    if (!Array.isArray(items) || (items.length === 0 && !way)) {
      if (!way) problems.push({ path, message: t('flows.view.stepList') });
      return;
    }
    const list: StepList = { path, items, owner, way };
    lists.push(list);
    items.forEach((item, i) => {
      if (!isRecord(item)) return;
      const route = holdsWays(item);
      if (route && ways > MAX_NESTING) return;
      for (const at of listsInside(item, types)) {
        const inner = [...path, i, ...at];
        if (!route && inner.length > MAX_PATH) {
          problems.push({ path: inner, message: t('flows.edit.deepPath', { max: MAX_PATH }) });
          continue;
        }
        const before = lists.length;
        collect(inner, at.reduce<unknown>((v, s) => (v as Record<string | number, unknown>)[s], item), owner, route ? ways + 1 : ways, route);
        const made = lists[before];
        if (made !== undefined) nested.set(pointer([...path, i]), [...(nested.get(pointer([...path, i])) ?? []), made]);
      }
    });
  };
  for (const name of processNames) {
    const process = processes[name];
    if (!isRecord(process)) problems.push({ path: ['processes', name], message: t('flows.view.processSteps') });
    else collect(['processes', name, 'steps'], process.steps, name);
  }
  collect(['steps'], flow.steps, null);
  // the first list written on one line, which makes the flow read-only
  let oneLine: StepList | undefined;
  for (const list of lists) {
    const node = read.doc.getIn(list.path, true);
    // an empty list, which only a way holds, is written on one line
    if (isSeq(node) && node.flow === true && list.items.length > 0) {
      problems.push({ path: list.path, message: t('flows.view.oneLine'), warning: true });
      oneLine ??= list;
    }
  }

  // the rules of ids, names and calls, as the node applies them: the steps of these lists and of the ways of their routes
  // have ids, as the ways do, unique in the file, and the steps inside a step none
  const entries = new Map<string, Entry>();
  // of two steps with one id, the later in the file: the one the repair on Edit gives a new id
  const { taken: ids, needing } = idsOf(flow);
  const repeated = new Set(needing.map((at) => pointer(at.slice(0, -1))));
  const byName = new Map<string, Path[]>();

  // the routes with a prop, which no longer exist: each is one problem, at its prop, and nothing inside it is judged
  const gone: Path[] = [];
  /** The rules of the route `route` at `path`: of its ways, or, for one with a prop, that a router no longer sets one. */
  const routeRules = (route: Record<string, unknown>, path: Path) => {
    if (!holdsWays(route)) {
      problems.push({ path: [...path, 'prop'], message: t('flows.view.route.propGone') });
      gone.push(path);
      return;
    }
    if (Object.hasOwn(route, 'retryable')) problems.push({ path: [...path, 'retryable'], message: t('flows.view.ways.retryable') });
    if (!Array.isArray(route.routes) || route.routes.length === 0 || route.routes.length > MAX_WAYS) {
      problems.push({ path: [...path, 'routes'], message: t('flows.view.ways.count', { max: MAX_WAYS }) });
    }
    const otherwise = route.otherwise;
    if (otherwise !== undefined && otherwise !== null && !isRecord(otherwise)) problems.push({ path: [...path, 'otherwise'], message: t('flows.view.ways.otherwise') });
    for (const way of waysOf(route, path)) wayRules(way);
  };

  /** The rules of the way `way`: its keys, its id, its name, its `when` and its list of steps. */
  const wayRules = ({ path, value, conditioned }: Way) => {
    if (!isRecord(value)) {
      problems.push({ path, message: t('flows.view.way.mapping') });
      return;
    }
    for (const key of Object.keys(value)) {
      if (key === 'set') problems.push({ path: [...path, key], message: t('flows.view.way.set') });
      else if (key === 'when' && !conditioned) problems.push({ path: [...path, key], message: t('flows.view.way.otherwiseWhen') });
      else if (!(conditioned ? WAY_KEYS : OTHERWISE_KEYS).has(key)) problems.push({ path: [...path, key], message: t(conditioned ? 'flows.view.way.key' : 'flows.view.way.otherwiseKey', { key }) });
    }
    if (value.id === undefined || value.id === null) problems.push({ path, message: t('flows.view.way.id.missing') });
    else if (!isStepId(value.id)) problems.push({ path: [...path, 'id'], message: t('flows.view.id.form', { id: String(value.id) }) });
    else if (repeated.has(pointer(path))) problems.push({ path: [...path, 'id'], message: t('flows.view.id.twice', { id: value.id }) });
    if (typeof value.name === 'string' && value.name !== '') {
      const broken = titleRule(value.name);
      if (broken !== null) problems.push({ path: [...path, 'name'], message: t(`flows.view.name.${broken}`, { max: MAX_TITLE }) });
    }
    if (conditioned && (typeof value.when !== 'string' || value.when === '')) problems.push({ path: [...path, 'when'], message: t('flows.view.way.when') });
    if (!Array.isArray(value.steps)) problems.push({ path: [...path, 'steps'], message: t('flows.view.way.steps') });
  };
  for (const list of lists) {
    const ofFlow = list.way || list.path.length === 1 || (list.path.length === 3 && list.path[0] === 'processes');
    list.items.forEach((item, i) => {
      const path = [...list.path, i];
      if (!isRecord(item) || typeof item.type !== 'string' || item.type === '') {
        problems.push({ path, message: t('flows.view.stepMapping') });
        locks.push({ path, holds: 'step', kind: 'step' });
        const number = t('flows.view.stepNumber', { number: i + 1 });
        entries.set(pointer(path), { path, value: null, label: number, defaultName: true, owner: list.owner });
        return;
      }
      if (ofFlow) {
        if (item.id === undefined || item.id === null) problems.push({ path, message: t('flows.view.id.missing') });
        else if (!isStepId(item.id)) problems.push({ path: [...path, 'id'], message: t('flows.view.id.form', { id: String(item.id) }) });
        else if (repeated.has(pointer(path))) problems.push({ path: [...path, 'id'], message: t('flows.view.id.twice', { id: item.id }) });
      }
      const type = item.type;
      let calls: string | undefined;
      if (type === 'process') {
        for (const key of Object.keys(item)) {
          if (key !== 'type' && key !== 'id' && key !== 'name' && key !== 'process') {
            problems.push({ path, message: t('flows.view.callKeys', { key }) });
            break;
          }
        }
        if (typeof item.process === 'string' && Object.hasOwn(processes, item.process)) calls = item.process;
        else if (typeof item.process === 'string') problems.push({ path: [...path, 'process'], message: t('flows.view.noProcess', { process: item.process }) });
      }
      const written = typeof item.name === 'string' && item.name !== '';
      const process = type === 'process' && typeof item.process === 'string' ? item.process : undefined;
      const name = written ? (item.name as string) : (process ?? type);
      if (written) {
        const broken = titleRule(name);
        if (broken !== null) problems.push({ path: [...path, 'name'], message: t(`flows.view.name.${broken}`, { max: MAX_TITLE }) });
        else if (ofFlow) byName.set(name, [...(byName.get(name) ?? []), [...path, 'name']]);
      }
      // an unnamed send by an adapter that has a title reads as a send with it
      const titled = typeof item.adapter === 'string' && typeof context.ingress?.names?.get(item.adapter)?.title === 'string';
      const label = written ? name : (process ?? stepKind(texts, type, titled ? title(item.adapter as string) : undefined));
      const id = ofFlow && isStepId(item.id) ? { id: item.id as string } : {};
      entries.set(pointer(path), { path, value: item, type, ...id, label, defaultName: !written, ...(calls === undefined ? {} : { calls }), owner: list.owner });
      if (type === 'route') routeRules(item, path);
    });
  }
  for (const places of byName.values()) {
    if (places.length > 1) for (const path of places) problems.push({ path, message: t('flows.view.name.twice'), warning: true });
  }
  if (oneLine !== undefined) {
    // named by what holds it: the flow, its process, or the step it is inside
    const at = oneLine.path;
    const holder = [...entries.values()].filter((e) => e.path.length < at.length && within(at, e.path)).sort((a, b) => b.path.length - a.path.length)[0];
    readOnly ??=
      at.length === 1
        ? t('flows.view.oneLine.flow')
        : holder === undefined
          ? t('flows.view.oneLine.process', { name: oneLine.owner ?? '' })
          : t('flows.view.oneLine.step', { name: holder.label });
  }
  const callsOf = (owner: string | null) => lists.filter((l) => l.owner === owner).flatMap((l) => l.items.map((_, i) => entries.get(pointer([...l.path, i]))!)).filter((e) => e.calls !== undefined);

  // processes and ways inside each other, as the node follows them: from the flow's steps, then from each process not
  // reached. `depth` is the number of calls and ways around `items`; the most such a call or way adds around a step is
  // returned. A list inside a step adds none
  const loops = new Set<string>();
  const heights = new Map<string, number>();
  const stepsOf = (owner: string | null) => lists.find((l) => l.owner === owner && l.path.length === (owner === null ? 1 : 3))?.items ?? [];
  const nesting = (items: unknown[], at: Path, calling: string[], depth: number): number => {
    let most = 0;
    items.forEach((item, i) => {
      if (!isRecord(item)) return;
      const path = [...at, i];
      if (holdsWays(item)) {
        for (const way of waysOf(item, path)) {
          if (!isRecord(way.value)) continue;
          if (depth === MAX_NESTING) {
            problems.push({ path: way.path, message: t('flows.view.way.tooDeep', { max: MAX_NESTING }) });
            continue;
          }
          most = Math.max(most, 1 + nesting(Array.isArray(way.value.steps) ? way.value.steps : [], [...way.path, 'steps'], calling, depth + 1));
        }
        return;
      }
      for (const inner of nested.get(pointer(path)) ?? []) most = Math.max(most, nesting(inner.items, inner.path, calling, depth));
      const call = entries.get(pointer(path));
      if (call?.calls === undefined) return;
      const process = call.calls;
      let height = heights.get(process);
      if (height === undefined) {
        const at = calling.indexOf(process);
        if (at >= 0) {
          problems.push({ path: [...call.path, 'process'], message: t('flows.view.callsItself', { process, chain: [...calling.slice(at), process].join(' -> ') }) });
          loops.add(pointer(call.path));
          return;
        }
        if (depth === MAX_NESTING) {
          problems.push({ path: [...call.path, 'process'], message: t('flows.view.tooDeep', { max: MAX_NESTING, chain: [...calling, process].join(' -> ') }) });
          return;
        }
        calling.push(process);
        height = 1 + nesting(stepsOf(process), ['processes', process, 'steps'], calling, depth + 1);
        calling.pop();
        heights.set(process, height);
      }
      if (depth + height > MAX_NESTING) {
        problems.push({ path: [...call.path, 'process'], message: t('flows.view.tooDeep', { max: MAX_NESTING, chain: [...calling, process].join(' -> ') }) });
        return;
      }
      most = Math.max(most, height);
    });
    return most;
  };
  nesting(stepsOf(null), ['steps'], [], 0);
  for (const name of processNames) if (!heights.has(name)) heights.set(name, 1 + nesting(stepsOf(name), ['processes', name, 'steps'], [name], 1));

  // the paths each process runs under, as the node records them: the ids of the call chains that reach it, at most 8 deep,
  // no loop followed; a call without an id adds none
  const runs = new Map<string | null, { count: number; paths: string[] }>([[null, { count: 1, paths: [''] }]]);
  let layer = new Map<string | null, { count: number; paths: string[] }>([[null, { count: 1, paths: [''] }]]);
  for (let depth = 0; depth < MAX_NESTING; depth++) {
    const next = new Map<string | null, { count: number; paths: string[] }>();
    for (const [owner, reach] of layer) {
      for (const call of callsOf(owner)) {
        if (loops.has(pointer(call.path))) continue;
        const to = next.get(call.calls!) ?? { count: 0, paths: [] };
        to.count += reach.count;
        if (call.id !== undefined) for (const prefix of reach.paths) if (to.paths.length < MAX_RUNS_AS) to.paths.push(`${prefix}${call.id}/`);
        next.set(call.calls!, to);
      }
    }
    for (const [process, reach] of next) {
      const all = runs.get(process) ?? { count: 0, paths: [] };
      all.count += reach.count;
      for (const path of reach.paths) if (all.paths.length < MAX_RUNS_AS) all.paths.push(path);
      runs.set(process, all);
    }
    layer = next;
  }
  const runsOf = (entry: Entry) => {
    const reach = runs.get(entry.owner) ?? { count: 0, paths: [] };
    return { runs: reach.count, runsAs: entry.id === undefined ? [] : reach.paths.slice(0, MAX_RUNS_AS).map((prefix) => `${prefix}${entry.id}`) };
  };

  // a process splits the rest of each list that calls it when its own list holds a split, or a call of one that does
  const splitsIn = new Map<string, string | null>();
  const splitOf = (process: string, seen: Set<string>): string | null => {
    if (splitsIn.has(process)) return splitsIn.get(process)!;
    if (seen.has(process)) return null;
    seen.add(process);
    let found: string | null = null;
    const own = processes[process];
    for (const item of isRecord(own) && Array.isArray(own.steps) ? own.steps : []) {
      if (!isRecord(item)) continue;
      if (item.type === 'split' && typeof item.xpath === 'string') found = item.xpath;
      else if (item.type === 'process' && typeof item.process === 'string' && Object.hasOwn(processes, item.process)) found = splitOf(item.process, seen);
      if (found !== null) break;
    }
    splitsIn.set(process, found);
    return found;
  };

  const served = Array.isArray(context.steps) ? new Map(context.steps.map((s) => [s.type, s.configSchema])) : null;
  const outEndpoints = context.endpoints.filter((e) => e.direction === 'out').map((e) => e.id);
  const languages = context.languages;

  // what the steps of the file set, wherever they stand: the keys of its extractKey steps, and by prop the constants its
  // setProp steps set, and whether one sets that prop to what an expression reads
  const keysSet = new Set<string>();
  const propsSet = new Map<string, { constants: Set<string>; read: boolean }>();
  for (const e of entries.values()) {
    if (e.type === 'extractKey' && typeof e.value?.key === 'string' && e.value.key !== '') keysSet.add(e.value.key);
    if (e.type !== 'setProp' || typeof e.value?.prop !== 'string') continue;
    const setter = propsSet.get(e.value.prop) ?? { constants: new Set<string>(), read: false };
    if (typeof e.value.set !== 'string') setter.read = true;
    else if (e.value.set !== '') setter.constants.add(e.value.set);
    propsSet.set(e.value.prop, setter);
  }

  // the extractKey steps as the node runs them, each call followed into its process and a router followed by the steps of
  // its ways: by key, how many run, and for the first whether it stands inside a way or after a split or a send. The node
  // orders the flow by a key only when exactly one runs, in no way and after no split or send. The walk stops once it has
  // taken as many steps and calls as a flow the node runs can hold
  const keyRuns = new Map<string, { count: number; inWay: boolean; late: boolean }>();
  let taken = 0;
  let sent = false;
  const run = (items: unknown[], inWay: boolean, calling: string[]) => {
    for (const item of items) {
      if (!isRecord(item) || taken >= MAX_STEPS * MAX_NESTING) continue;
      taken++;
      if (item.type === 'process' && typeof item.process === 'string' && Object.hasOwn(processes, item.process)) {
        if (!calling.includes(item.process)) run(stepsOf(item.process), inWay, [...calling, item.process]);
        continue;
      }
      if (item.type === 'extractKey' && typeof item.key === 'string' && item.key !== '') {
        const seen = keyRuns.get(item.key);
        keyRuns.set(item.key, seen === undefined ? { count: 1, inWay, late: sent } : { ...seen, count: seen.count + 1 });
      }
      if (item.type === 'split' || item.type === 'to') sent = true;
      for (const way of waysOf(item, [])) if (isRecord(way.value) && Array.isArray(way.value.steps)) run(way.value.steps, true, calling);
    }
  };
  run(stepsOf(null), false, []);
  /** Why the node refuses the key `key`, which a step of the file extracts, as the ordering key: none when it takes it. */
  const keyRefusal = (key: string): 'unrun' | 'twice' | 'inWay' | 'late' | undefined => {
    const runs = keyRuns.get(key);
    if (runs === undefined) return 'unrun';
    if (runs.count > 1) return 'twice';
    return runs.inWay ? 'inWay' : runs.late ? 'late' : undefined;
  };
  // a step's expression language, chosen from those the node has, the default marked; while they are asked for it is read,
  // and with none to choose it says why
  const pickLanguage = (field: ValueField): StepField => {
    if (languages === undefined) return { ...field, pick: { loading: true } };
    if (!Array.isArray(languages)) return { ...field, pick: { none: t('flows.pick.language.unread', { reason: languages.missing }) } };
    const marked = typeof field.default === 'string' && languages.includes(field.default) ? { [field.default]: t('flows.pick.language.default') } : {};
    return { ...field, choices: languages, choiceNotes: marked, pick: languages.length === 0 ? { none: t('flows.pick.language.none') } : {} };
  };

  const systems = context.systems;
  const connections = connectionsOf(texts, systems);
  const connectionOf = (key: string) => connectionLabel(texts, connections, systems, key);

  /**
   * The problems of the sender (`in`) or a receiver (`out`) of schemaVersion 2 whose keys are `values`, at `at`: an adapter
   * the node does not have or that does not connect that way, and a connection of another adapter. Each is found only
   * once the node, or the environment's connections, could be read; an adapter that already has a problem, such as a
   * name that is no adapter's, has no other.
   */
  const checkNamed = (values: Record<string, unknown>, at: Path, direction: 'in' | 'out') => {
    const adapter = values.adapter;
    if (typeof adapter !== 'string') return;
    const served = context.ingress?.adapters;
    const wrong = problems.some((p) => pointer(p.path) === pointer([...at, 'adapter']));
    if (served !== undefined && !wrong && !served[direction].includes(adapter)) {
      const known = served.in.includes(adapter) || served.out.includes(adapter);
      problems.push({ path: [...at, 'adapter'], message: known ? t(`flows.view.adapter.not.${direction}`, { adapter: title(adapter) }) : t('flows.view.adapter.unknown') });
    }
    const of = typeof values.connection === 'string' ? connections.get(values.connection)?.adapter : undefined;
    if (of !== undefined && of !== adapter) {
      problems.push({ path: [...at, 'connection'], message: t('flows.view.connection.adapter', { connection: connectionOf(values.connection as string), of: title(of), adapter: title(adapter) }) });
    }
  };

  /**
   * The fields of the settings of the sender (`in`) or a receiver (`out`) of schemaVersion 2 whose keys are `values`, at
   * `at`, in place of their raw field `raw`: the fields of its adapter's flow form, below the raw one, which is kept
   * hidden, with their problems, the keys no field describes and the tabs of the form. The raw field alone while the
   * node's description of that form is not known, or the settings are no mapping.
   */
  const adapterSettings = (
    values: Record<string, unknown>,
    at: Path,
    direction: 'in' | 'out',
    raw: StepField,
  ): { fields: StepField[]; strays?: StepForm['strays']; tabs?: SettingsTab[] } => {
    const scheme = values.adapter;
    const own = values.settings ?? {};
    if (typeof scheme !== 'string' || !isRecord(own)) return { fields: [raw] };
    const form = adapterForm(context.ingress?.forms?.[scheme], scheme, direction, adapterTexts);
    if (form === undefined) return { fields: [raw] };
    const path = [...at, 'settings'];
    const checked = checkSettings(texts, form, own, path, title(scheme), direction);
    problems.push(...checked.problems);
    const fields = [{ ...raw, hidden: true } as StepField, ...settingsFields(form, raw.name, own)];
    return Object.keys(checked.strays).length === 0 ? { fields, tabs: form.tabs } : { fields, tabs: form.tabs, strays: { path, values: checked.strays } };
  };

  /**
   * `field` of a sender (`in`) or a receiver (`out`) of schemaVersion 2 as a choice by name, when it names an adapter or a
   * connection: of the adapters the node serves that way, or of the connections of `adapter` in the node's environment.
   */
  const picked = (field: StepField, direction: 'in' | 'out', adapter: unknown, value: unknown): StepField => {
    const key = field.name.split('.').at(-1);
    if (field.type === 'list' || field.type === 'map' || (key !== 'adapter' && key !== 'connection')) return field;
    if (key === 'adapter') {
      const served = context.ingress?.adapters?.[direction]?.toSorted(byTitle(texts, context.ingress?.names, adapterTexts));
      const none = served === undefined ? t('flows.pick.adapter.unread') : served.length === 0 ? t(`flows.pick.adapter.${direction}.none`) : undefined;
      return { ...field, type: 'choice', choices: served ?? [], choiceLabels: Object.fromEntries((served ?? []).map((s) => [s, title(s)])), pick: none === undefined ? {} : { none } };
    }
    // the connection the file names is read by its name too, or as one the environment lacks, never by its key
    const named = typeof value === 'string' ? { [value]: connectionOf(value) } : {};
    if (systems === undefined) return { ...field, type: 'choice', choices: [], choiceLabels: named, pick: { loading: true } };
    if (!Array.isArray(systems)) return { ...field, type: 'choice', choices: [], choiceLabels: named, pick: { none: t('flows.pick.connection.unread', { reason: systems.missing }) } };
    const choices = [...connections.values()].filter((c) => typeof adapter !== 'string' || c.adapter === adapter).sort((a, b) => a.label.localeCompare(b.label));
    const none = choices.length > 0 ? undefined : typeof adapter === 'string' ? t('flows.pick.connection.noneOf', { adapter: title(adapter) }) : t('flows.pick.connection.none');
    return {
      ...field,
      type: 'choice',
      choices: choices.map((c) => c.key),
      choiceLabels: { ...named, ...Object.fromEntries([...connections.values()].map((c) => [c.key, c.label])) },
      choiceNotes: Object.fromEntries(choices.flatMap((c) => (c.state === undefined ? [] : [[c.key, c.state]]))),
      pick: none === undefined ? {} : { none },
    };
  };

  // the flow's own settings, checked as a form checks them, but a value whose YAML is a problem already
  const flowFields = (named ? NAMED_FLOW_FIELDS : FLOW_FIELDS).map((f) => {
    if (f.name === 'from.endpoint') return { ...f, choices: context.endpoints.filter((e) => e.direction === 'in').map((e) => e.id) };
    // the ordering key is one that a step of the flow extracts: none other is read
    if (f.name === 'partitionBy') {
      const refused = Object.fromEntries([...keysSet].flatMap((key) => {
        const why = keyRefusal(key);
        return why === undefined ? [] : [[key, t('flows.pick.key.refused', { why, count: keyRuns.get(key)?.count ?? 0 })]];
      }));
      return { ...f, choices: [...keysSet].sort(), refusedChoices: refused, pick: keysSet.size === 0 ? { none: t('flows.pick.key.none') } : {} };
    }
    return f;
  });
  const sender = isRecord(flow.from) ? flow.from : {};
  const adapter = typeof sender.adapter === 'string' ? sender.adapter : undefined;
  // how the node says the sender's adapter receives: a schedule is given exactly when it receives in rounds. Its period's
  // field is hidden while the node says it does not and the flow sets none, and when the schedule is written by its times
  // (`at`, `zone`), which a period beside them would make one the node refuses
  const mode = named && adapter !== undefined ? context.ingress?.modes[adapter] : undefined;
  const scheduled = sender.schedule !== undefined;
  const byTimes = isRecord(sender.schedule) && sender.schedule.every === undefined;
  const hideEvery = (mode !== undefined && mode !== 'rounds' && !scheduled) || byTimes;
  const found = new Set(problems.map((p) => pointer(p.path)));
  problems.push(...checkFields(texts, flowFields, flow, []).filter((p) => !found.has(pointer(p.path))));
  const titleProblem = typeof flow.title === 'string' && flow.title !== '' ? titleRule(flow.title) : null;
  if (titleProblem !== null && !found.has(pointer(['title']))) problems.push({ path: ['title'], message: t(`flows.view.title.${titleProblem}`, { max: MAX_TITLE }) });
  if (typeof flow.partitionBy === 'string' && flow.partitionBy !== '') {
    const key = flow.partitionBy;
    const why = keysSet.has(key) ? keyRefusal(key) : undefined;
    if (!keysSet.has(key)) problems.push({ path: ['partitionBy'], message: t('flows.view.unknownKey', { key }), warning: true });
    else if (why !== undefined) problems.push({ path: ['partitionBy'], message: t('flows.view.refusedKey', { key, why, count: keyRuns.get(key)?.count ?? 0 }), warning: true });
  }
  if (mode === 'rounds' && !scheduled) problems.push({ path: ['from', 'schedule', 'every'], message: t('flows.view.schedule.required', { adapter: title(adapter!) }) });
  if (mode !== undefined && mode !== 'rounds' && scheduled) problems.push({ path: ['from', 'schedule'], message: t('flows.view.schedule.refused', { adapter: title(adapter!) }) });
  const senderSettings = named ? adapterSettings(sender, ['from'], 'in', flowFields.find((f) => f.name === 'from.settings')!) : undefined;
  const ownFields = named
    ? flowFields.flatMap((f) => (f.name === 'from.settings' ? senderSettings!.fields : [f.name === 'from.schedule.every' && hideEvery ? { ...f, hidden: true as const } : picked(f, 'in', adapter, sender.connection)]))
    : flowFields;
  // the sender's keys are its line's; the flow's own form keeps them hidden, so that their problems are named by their fields
  const ofSender = (f: StepField) => named && f.name.startsWith('from.');
  const senderLine: AdapterLine | undefined = named
    ? {
        ...(adapter === undefined ? {} : { adapter: title(adapter) }),
        at: [['from']],
        form: {
          path: [],
          settings: { ...settingsOf(ownFields.filter(ofSender)), ...(senderSettings?.tabs === undefined ? {} : { tabs: senderSettings.tabs }) },
          values: flow,
          ...(senderSettings?.strays === undefined ? {} : { strays: senderSettings.strays }),
        },
      }
    : undefined;
  const settings: StepForm = { path: [], settings: settingsOf(ownFields.map((f) => (ofSender(f) ? hide(f) : f))), values: flow };
  if (named) checkNamed(sender, ['from'], 'in');
  const endpointOf = (id: unknown) => (typeof id === 'string' ? context.endpoints.find((e) => e.id === id) : undefined);

  /** The flow a `to` of the endpoint `id` calls, through a direct endpoint, with a problem when the call cannot be followed. */
  const calledFlow = (id: string, at: Path) => {
    const endpoint = endpointOf(id);
    if (endpoint === undefined || endpoint.scheme !== 'direct' || endpoint.direction !== 'out') return { detail: undefined, flow: undefined };
    if (endpoint.overlaid === true) return { detail: t('flows.view.overlaid'), flow: undefined };
    if (endpoint.address === undefined) return { detail: undefined, flow: undefined };
    return servedFlow(endpoint.address, at);
  };

  /** The flow that serves the direct `address`, with a problem at `at` when none or more than one does. */
  const servedFlow = (address: string, at: Path) => {
    const serving = context.flows.filter((f) => f.address === address);
    if (serving.length === 1) return { detail: undefined, flow: serving[0] };
    if (serving.length === 0) problems.push({ path: at, ...notFound(t('flows.view.unserved', { address }), t('flows.view.unserved.inPart', { address })) });
    else problems.push({ path: at, message: t('flows.view.servedTwice', { address, flows: texts.intl.formatList(serving.map((f) => f.id), { type: 'conjunction' }) }), warning: true });
    return { detail: undefined, flow: undefined };
  };

  /** A reference of a `to` or `from` to an endpoint of the package, with its problem. */
  const referTo = (id: unknown, at: Path, direction: 'in' | 'out') => {
    if (typeof id !== 'string') return undefined;
    const endpoint = endpointOf(id);
    if (endpoint === undefined) problems.push({ path: at, ...notFound(t('flows.view.noEndpoint', { id }), t('flows.view.noEndpoint.inPart', { id })) });
    else if (endpoint.direction !== direction) problems.push({ path: at, message: t(direction === 'in' ? 'flows.view.notIn' : 'flows.view.notOut', { id }) });
    return endpoint;
  };

  // the retry conditions a send with each adapter may list, by its scheme, labelled in the UI's language, as far as the node tells them
  const told = context.ingress?.retryOn;
  const conditionsOf = (scheme: string) =>
    told?.[scheme]?.map((c) => ({ ...c, label: componentText(adapterTexts, scheme, c.labelKey, c.label) }));

  /**
   * The schemes of the adapters the send whose keys are `values` may send with: its adapter in a flow of schemaVersion 2,
   * else the scheme of each endpoint it names. Undefined while an endpoint it names is not known.
   */
  const receiversOf = (values: Record<string, unknown>): string[] | undefined => {
    if (named) return typeof values.adapter === 'string' ? [values.adapter] : [];
    const ids = typeof values.endpoint === 'string' ? [values.endpoint] : isRecord(values.endpoints) ? Object.values(values.endpoints) : [];
    const schemes = ids.map((id) => endpointOf(id)?.scheme);
    return schemes.every((s) => s !== undefined) ? [...new Set(schemes)] : undefined;
  };

  /**
   * The `retryOn` of the send whose keys are `values`, at `at`, as chips, with its problems: none while the node does not
   * tell the conditions of each adapter it may send with.
   */
  const retryOf = (values: Record<string, unknown>, at: Path): StepForm['retry'] => {
    const schemes = receiversOf(values);
    if (schemes === undefined || schemes.length === 0 || schemes.some((s) => told?.[s] === undefined)) return undefined;
    const adapters = schemes.map((s) => ({ name: title(s), offered: conditionsOf(s)! }));
    const checked = checkRetryOn(texts, values.retryOn, [...at, 'retryOn'], adapters);
    problems.push(...checked.problems);
    const offered = commonOf(adapters.map((a) => a.offered));
    if (!checked.chips || offered.length === 0) return undefined;
    return { offered, summary: retrySummary(texts, offered, values.retryOn as RetryEntry[] | undefined) };
  };

  /**
   * The operations that go with giving the send whose keys are `values`, at `at`, each receiver of `key` it may choose (`choices`,
   * adapters or endpoints) that changes its `retryOn`, by that receiver.
   */
  const newReceivers = (values: Record<string, unknown>, at: Path, key: 'adapter' | 'endpoint', choices: readonly string[]) => {
    const hadReceiver = values.adapter !== undefined || values.endpoint !== undefined || values.endpoints !== undefined;
    return Object.fromEntries(
      choices.flatMap((next) => {
        const scheme = key === 'adapter' ? next : endpointOf(next)?.scheme;
        const offered = scheme === undefined ? undefined : conditionsOf(scheme);
        const ops = next === values[key] || offered === undefined ? [] : retryOnFor(texts, at, values, hadReceiver, { name: title(scheme!), offered });
        return ops.length === 0 ? [] : [[next, ops]];
      }),
    );
  };

  /** The form of a step, and its problems. */
  const formOf = (entry: Entry): StepForm | undefined => {
    if (entry.value === null || entry.type === undefined) return undefined;
    const values = entry.value;
    // a route with a prop has no form: it is deleted, never edited
    if (entry.type === 'route' && !holdsWays(values)) return undefined;
    problems.push(...checkStepTab(texts, values, entry.path));
    const builtIn = types[entry.type];
    if (builtIn !== undefined) {
      const fields = builtIn.fields.map((f) => withChoices(f, outEndpoints, processNames, pickLanguage));
      if (typeof values.language === 'string' && Array.isArray(languages) && !languages.includes(values.language)) {
        problems.push({ path: [...entry.path, 'language'], message: t('flows.view.unknownLanguage', { language: values.language }), warning: true });
      }
      const settings = settingsOf(fields, builtIn.rules);
      // a process call's keys are judged by the rules of calls above; a route's ways by the rules of ways, and its own keys
      // besides its ways here
      if (entry.type !== 'route') problems.push(...checkStep(texts, settings, values, entry.path, false, builtIn.check));
      else problems.push(...checkFields(texts, settings.fields.filter((f) => f.name !== 'routes'), values, entry.path));
      const retry = entry.type === 'to' ? retryOf(values, entry.path) : undefined;
      const retrying = retry === undefined ? {} : { retry };
      if (builtIn === NAMED_TO) {
        checkNamed(values, entry.path, 'out');
        const own = adapterSettings(values, entry.path, 'out', settings.fields.find((f) => f.name === 'settings')!);
        const fields = settings.fields.flatMap((f) =>
          f.name === 'settings' ? own.fields : f.name === 'adapter' ? [{ ...picked(f, 'out', values.adapter, values.connection), alsoChanges: newReceivers(values, entry.path, 'adapter', context.ingress?.adapters?.out ?? []) } as StepField] : [picked(f, 'out', values.adapter, values.connection)],
        );
        return { path: entry.path, settings: { ...settings, fields, tabs: own.tabs ?? settings.tabs }, values, ...(own.strays === undefined ? {} : { strays: own.strays }), ...retrying };
      }
      if (entry.type === 'to') {
        // a prop may also arrive with the message or be set by a module's step, so the props and values the flow's setProp
        // steps set are offered, never the only ones taken
        const props = [...propsSet.keys()].sort();
        const constants = typeof values.byProp === 'string' ? [...(propsSet.get(values.byProp)?.constants ?? [])].sort() : [];
        const fields = settings.fields.map((f): StepField => {
          if (f.name === 'endpoint') return { ...f, alsoChanges: newReceivers(values, entry.path, 'endpoint', outEndpoints) } as StepField;
          if (f.name === 'byProp' && f.type === 'text') return { ...f, offer: props.length === 0 ? { values: [], none: t('flows.pick.prop.none') } : { values: props } };
          // with every step that sets the prop reading it from the message, the values it takes are not known to the flow
          const setter = typeof values.byProp === 'string' ? propsSet.get(values.byProp) : undefined;
          if (f.type === 'map') return { ...f, key: { ...f.key, offers: constants, ...(setter?.read === true && constants.length === 0 ? { none: t('flows.pick.value.none', { prop: values.byProp as string }) } : {}) } };
          return f;
        });
        return { path: entry.path, settings: { ...settings, fields }, values, ...retrying };
      }
      return { path: entry.path, settings, values };
    }
    if (served === null) {
      if (context.steps === undefined) return { path: entry.path, settings: UNDESCRIBED, values, missing: t('flows.view.typesLoading') };
      return { path: entry.path, settings: UNDESCRIBED, values, missing: t('flows.view.typesUnread', { reason: (context.steps as { missing: string }).missing }) };
    }
    if (!served.has(entry.type)) {
      problems.push({ path: [...entry.path, 'type'], message: t('flows.view.unknownType', { type: entry.type }), warning: true });
      return { path: entry.path, settings: UNDESCRIBED, values, missing: t('flows.view.unknownType.form', { type: entry.type }) };
    }
    const described = describeSchema(served.get(entry.type), entry.type);
    if (described === null) return { path: entry.path, settings: UNDESCRIBED, values, missing: t('flows.view.noSettings', { type: entry.type }) };
    problems.push(...checkStep(texts, described.settings, values, entry.path, described.closed));
    return { path: entry.path, settings: described.settings, values };
  };

  // the nodes, the edges and the blocks of the layout
  const nodes: FlowNode[] = [];
  const edges: FlowEdge[] = [];
  const node = (n: Omit<FlowNode, 'x' | 'y' | 'runsAs' | 'runs' | 'defaultName'> & Partial<Pick<FlowNode, 'runsAs' | 'runs' | 'defaultName'>>): FlowNode => {
    const made: FlowNode = { runsAs: [], runs: 0, defaultName: false, ...n, x: 0, y: 0 };
    const locked = n.kind === 'step' || n.kind === 'from' || n.kind === 'destination' ? lockOf(n.path) : undefined;
    if (locked !== undefined) made.locked = t('flows.view.locked', { holds: locked.holds, name: locked.name ?? '' });
    nodes.push(made);
    return made;
  };
  const edge = (source: string, target: string, kind: FlowEdge['kind'], extra: Pick<FlowEdge, 'label' | 'insertAt'> = {}) => {
    edges.push({ id: `${source}->${target}`, source, target, kind, ...extra });
  };
  /**
   * Where an edge leaves from, and of which kind it is; with `insertAt`, where a step dropped on it is added, in place of
   * the place of the node it leads into, null for none.
   */
  type Exit = { from: string; kind: FlowEdge['kind']; label?: string; insertAt?: Path | null };
  const join = (exits: Exit[], target: string, insertAt?: Path) => {
    for (const exit of exits) {
      const at = exit.insertAt !== undefined ? exit.insertAt : exit.kind === 'choice' ? undefined : insertAt;
      edge(exit.from, target, exit.kind, {
        ...(exit.label === undefined ? {} : { label: exit.label }),
        ...(at === undefined || at === null ? {} : { insertAt: at }),
      });
    }
  };

  /**
   * What the file makes certain of the choice of the send by prop `to` at `index` of `list`, walking back in its list. A
   * router with ways right before it, with an otherwise, each of whose ways is exactly one setProp of its prop with a
   * constant: each receiver is taken when the conditions of the ways that set its value hold, and by the otherwise when
   * that sets it, else never. Else the nearest setProp of its prop before it, with no process call, router, or step of a
   * module or plugin between them, whose steps or code may set the prop too: with a constant, the receiver of that value
   * is taken, set by that step, and every other never; with an expression, that expression is shown, and no receiver is
   * labelled. Each value set that no receiver covers is given back, with the label of the router or step that sets it.
   */
  const forkOf = (list: StepList, index: number, to: Record<string, unknown>): Fork => {
    const fork: Fork = { choices: new Map(), uncovered: [] };
    const keys = isRecord(to.endpoints) ? Object.keys(to.endpoints) : [];
    const constant = (step: unknown) => (isRecord(step) && step.type === 'setProp' && step.prop === to.byProp && typeof step.set === 'string' ? step.set : undefined);
    const before = list.items[index - 1];
    if (isRecord(before) && holdsWays(before)) {
      const at = [...list.path, index - 1];
      const ways = waysOf(before, at).filter((w) => isRecord(w.value));
      const sets = ways.map((w) => {
        const steps = (w.value as Record<string, unknown>).steps;
        return Array.isArray(steps) && steps.length === 1 ? constant(steps[0]) : undefined;
      });
      if (!isRecord(before.otherwise) || sets.some((s) => s === undefined)) return fork;
      for (const key of keys) {
        const when = ways.filter((w, i) => w.conditioned && sets[i] === key).map((w) => cut(String((w.value as Record<string, unknown>).when), 40));
        const otherwise = ways.some((w, i) => !w.conditioned && sets[i] === key);
        fork.choices.set(key, when.length === 0 && !otherwise ? 'never' : { when, otherwise });
      }
      const by = entries.get(pointer(at))?.label ?? '';
      for (const value of new Set(sets as string[])) if (!keys.includes(value)) fork.uncovered.push({ value, by, router: true });
      return fork;
    }
    for (let i = index - 1; i >= 0; i--) {
      const step = list.items[i];
      if (!isRecord(step) || typeof step.type !== 'string' || step.type === 'process' || step.type === 'route' || !Object.hasOwn(BUILT_IN, step.type)) return fork;
      if (step.type !== 'setProp' || step.prop !== to.byProp) continue;
      const set = constant(step);
      if (set !== undefined) {
        const by = entries.get(pointer([...list.path, i]))?.label ?? '';
        for (const key of keys) fork.choices.set(key, key === set ? { set: by } : 'never');
        if (!keys.includes(set)) fork.uncovered.push({ value: set, by, router: false });
      } else if (typeof step.value === 'string') fork.shown = cutCondition(step.value);
      return fork;
    }
    return fork;
  };

  /**
   * What names the way `value` at `at` of a route on its edge: its name, else its condition cut, else, for a way with
   * no condition yet, its number, else the words for an otherwise.
   */
  const wayLabel = (value: Record<string, unknown>, at: Path, conditioned: boolean) => {
    if (typeof value.name === 'string' && value.name !== '') return value.name;
    if (!conditioned) return t('flows.field.route.otherwise');
    const when = typeof value.when === 'string' ? value.when.trim() : '';
    return when === '' ? t('flows.view.way.number', { number: (at.at(-1) as number) + 1 }) : cutCondition(when);
  };

  /**
   * The blocks of the list at `path` from its item `from` on, drawn in `parent`; `exits` lead into its first node. With
   * `end`, the list ends in its end node, unless nothing leads there; else the exits of its last node are given back, for
   * the way of a route they are, to join what follows the route.
   */
  const drawList = (list: StepList, from: number, exits: Exit[], parent: string | undefined, end = true): { blocks: Block[]; exits: Exit[] } => {
    const blocks: Block[] = [];
    let into = exits;
    for (let i = from; i < list.items.length; i++) {
      const path = [...list.path, i];
      const id = pointer(path);
      const entry = entries.get(id)!;
      const value = entry.value ?? {};
      const type = entry.type;
      const form = formOf(entry);
      const builtIn = type === undefined ? undefined : types[type];
      const detailKey = builtIn?.detail ?? (type === undefined ? undefined : ['stylesheet', 'schema', 'filter', 'mapping'].find((k) => typeof value[k] === 'string'));
      const base = {
        id,
        kind: 'step' as const,
        path,
        label: entry.label,
        defaultName: entry.defaultName,
        ...runsOf(entry),
        ...(type === undefined ? {} : { type }),
        ...(parent === undefined ? {} : { parent }),
        ...(form === undefined ? {} : { form }),
        ...SIZE.step,
      };
      const detail = detailKey !== undefined && typeof value[detailKey] === 'string' ? cut(String(value[detailKey])) : undefined;
      join(into, id, path);

      // a route with ways: a fork below it, a column for each way in its order, then the otherwise, each entered by an
      // edge that names the way; the columns, but those that end, meet at one point before the step after the route, or
      // go on where its list goes on when it is the last; an empty way is a straight edge through a point as long as
      // the fork, in its column
      if (type === 'route' && holdsWays(value)) {
        const n = node(base);
        blocks.push({ kind: 'node', node: n });
        const columns: Block[] = [];
        const open: Exit[] = [];
        for (const way of waysOf(value, path)) {
          if (!isRecord(way.value)) continue;
          const label = wayLabel(way.value, way.path, way.conditioned);
          const at = [...way.path, 'steps'];
          const steps = lists.find((l) => samePath(l.path, at));
          if (steps === undefined || steps.items.length === 0) {
            const pass = node({ id: `${pointer(at)}#pass`, kind: 'pass', path: at, label, ...(parent === undefined ? {} : { parent }), ...SIZE.pass });
            edge(n.id, pass.id, 'choice', { label, ...(steps === undefined ? {} : { insertAt: [...at, 0] }) });
            columns.push({ kind: 'node', node: pass, stretch: true });
            open.push({ from: pass.id, kind: 'join', insertAt: null });
            continue;
          }
          const drawn = drawList(steps, 0, [{ from: n.id, kind: 'choice', label, insertAt: [...at, 0] }], parent, false);
          columns.push({ kind: 'column', blocks: drawn.blocks });
          open.push(...drawn.exits.map((e) => ({ ...e, kind: 'join' as const, insertAt: e.insertAt !== undefined ? e.insertAt : [...at, steps.items.length] })));
        }
        blocks.push({ kind: 'fork', columns, room: SIZE.room });
        into = open;
        if (open.length > 0 && i + 1 < list.items.length) {
          const point = node({ id: `${id}#join`, kind: 'join', path, label: '', ...(parent === undefined ? {} : { parent }), ...SIZE.join });
          join(open, point.id, path);
          blocks.push({ kind: 'node', node: point });
          into = [{ from: point.id, kind: 'next' }];
        }
        continue;
      }

      if (type === 'to' && value.endpoint === undefined && isRecord(value.endpoints)) {
        const fork = forkOf(list, i, value);
        const prop = String(value.byProp ?? '?');
        const shown = fork.shown === undefined ? undefined : t('flows.view.shown', { prop, value: fork.shown });
        const n = node({ ...base, detail: shown ?? t('flows.view.by', { prop }), ...(shown === undefined ? {} : { above: shown }) });
        blocks.push({ kind: 'node', node: n });
        for (const { value: set, by, router } of fork.uncovered) {
          problems.push({ path: [...path, 'endpoints'], message: t(router ? 'flows.view.uncovered' : 'flows.view.uncoveredBy', { route: by, step: by, prop, value: set }) });
        }
        if (typeof value.byProp === 'string' && !propsSet.has(value.byProp)) problems.push({ path: [...path, 'byProp'], message: t('flows.view.unset', { prop }), warning: true });
        // while every step that sets the prop sets a constant, a value none of them sets is one no step of the flow chooses
        const setter = typeof value.byProp === 'string' ? propsSet.get(value.byProp) : undefined;
        for (const key of setter === undefined || setter.read ? [] : Object.keys(value.endpoints)) {
          if (!setter!.constants.has(key)) problems.push({ path: [...path, 'endpoints', key], message: t('flows.view.unsetValue', { prop, value: key }), warning: true, entryKey: true });
        }
        const labels = new Map([...fork.choices].map(([key, choice]) => [key, choiceLabel(texts, key, choice)]));
        const columns: Block[] = [];
        const exitsHere: Exit[] = [];
        for (const [key, target] of Object.entries(value.endpoints)) {
          const at = [...path, 'endpoints', key];
          const endpoint = referTo(target, at, 'out');
          const call = typeof target === 'string' ? calledFlow(target, at) : { detail: undefined, flow: undefined };
          const d = node({
            id: pointer(at),
            kind: 'destination',
            path: at,
            label: String(target),
            ...(endpoint === undefined ? {} : { detail: call.detail ?? title(endpoint.scheme), opens: { endpoint: endpoint.path } }),
            ...(parent === undefined ? {} : { parent }),
            ...SIZE.destination,
          });
          edge(n.id, d.id, 'choice', { label: labels.get(key) ?? key });
          columns.push(call.flow === undefined ? { kind: 'node', node: d } : { kind: 'beside', main: d, side: calls(d, call.flow, at, parent) });
          exitsHere.push({ from: d.id, kind: 'join' });
        }
        blocks.push({ kind: 'fork', columns });
        into = exitsHere;
        continue;
      }

      if (type === 'to' && named) {
        const settings = isRecord(value.settings) ? value.settings : {};
        const address = value.adapter === 'direct' && typeof settings.address === 'string' ? settings.address : undefined;
        const call = address === undefined ? { flow: undefined } : servedFlow(address, [...path, 'settings', 'address']);
        const connection = typeof value.connection === 'string' ? connectionOf(value.connection) : undefined;
        const adapterName = typeof value.adapter === 'string' ? title(value.adapter) : undefined;
        const detail = connection !== undefined ? `${connection} · ${adapterName ?? '?'}` : address === undefined ? adapterName : `${title('direct')} · ${address}`;
        // the adapter's keys are the line's to the receiver; the step's form keeps them hidden
        const line: AdapterLine | undefined =
          form === undefined
            ? undefined
            : {
                ...(adapterName === undefined ? {} : { adapter: adapterName }),
                ...(connection === undefined && address === undefined ? { system: adapterName ?? t('flows.view.noReceiver') } : {}),
                at: LINE_KEYS.map((key) => [...path, key]),
                form,
              };
        const n = node({
          ...base,
          ...(form === undefined
            ? {}
            : { form: { path: form.path, settings: { ...form.settings, fields: form.settings.fields.map(hide) }, values: form.values, ...(form.retry === undefined ? {} : { retry: form.retry }) } }),
          ...(line === undefined ? {} : { line }),
          ...(typeof detail === 'string' ? { detail: cut(detail) } : {}),
          ...(connection === undefined ? {} : { connection }),
          ...(adapterName === undefined ? {} : { adapter: adapterName }),
        });
        blocks.push(call.flow === undefined ? { kind: 'node', node: n } : { kind: 'beside', main: n, side: calls(n, call.flow, path, parent) });
        into = [{ from: n.id, kind: 'next' }];
        continue;
      }

      if (type === 'to') {
        const endpoint = referTo(value.endpoint, [...path, 'endpoint'], 'out');
        const call = typeof value.endpoint === 'string' ? calledFlow(value.endpoint, path) : { detail: undefined, flow: undefined };
        const n = node({
          ...base,
          ...(typeof value.endpoint === 'string' ? { detail: cut(`${value.endpoint}${endpoint === undefined ? '' : ` · ${call.detail ?? title(endpoint.scheme)}`}`) } : {}),
          ...(endpoint === undefined ? {} : { opens: { endpoint: endpoint.path } }),
        });
        blocks.push(call.flow === undefined ? { kind: 'node', node: n } : { kind: 'beside', main: n, side: calls(n, call.flow, path, parent) });
        into = [{ from: n.id, kind: 'next' }];
        continue;
      }

      if (type === 'filter') {
        const n = node({ ...base, ...(detail === undefined ? {} : { detail }) });
        const end = node({ id: `${id}#ends`, kind: 'end', path, label: t('flows.view.endsHere'), ...(parent === undefined ? {} : { parent }), ...SIZE.end });
        edge(n.id, end.id, 'ends', { label: t('flows.view.otherwise') });
        blocks.push({ kind: 'beside', main: n, side: end });
        into = [{ from: n.id, kind: 'next' }];
        continue;
      }

      const splitXpath = type === 'split' ? (typeof value.xpath === 'string' ? value.xpath : '?') : entry.calls === undefined ? null : splitOf(entry.calls, new Set());
      const n = node({
        ...base,
        ...(type === 'process' ? { detail: t('flows.view.runsProcess', { process: String(value.process ?? '?') }) } : detail === undefined ? {} : { detail }),
      });
      const lane = pointer(['processes', entry.calls ?? '', 'steps']);
      if (entry.calls !== undefined && lists.some((l) => pointer(l.path) === lane)) edge(n.id, lane, 'process');
      const inner = nested.get(id) ?? [];
      if (inner.length > 0) {
        blocks.push({ kind: 'node', node: n });
        const columns: Block[] = [];
        const exitsHere: Exit[] = [];
        for (const branch of inner) {
          const label = branch.path.slice(path.length, -1).join(' ');
          const column = drawList(branch, 0, [{ from: n.id, kind: 'choice', label }], parent).blocks;
          columns.push({ kind: 'column', blocks: column });
          // a branch that ends has no end of its own to join from
          const last = `${pointer(branch.path)}#end`;
          if (nodes.some((made) => made.id === last)) exitsHere.push({ from: last, kind: 'join' });
        }
        blocks.push({ kind: 'fork', columns });
        into = exitsHere;
        continue;
      }
      blocks.push({ kind: 'node', node: n });
      if (splitXpath !== null && splitXpath !== undefined) {
        const frameId = `${id}#each`;
        const frame = node({ id: frameId, kind: 'group', path, label: t('flows.view.eachPart', { xpath: cut(splitXpath) }), ...(parent === undefined ? {} : { parent }), width: 0, height: 0 });
        const rest = drawList(list, i + 1, [{ from: n.id, kind: 'each' }], frameId, end);
        blocks.push({ kind: 'frame', node: frame, inner: { kind: 'column', blocks: rest.blocks } });
        return { blocks, exits: rest.exits };
      }
      // an end ends the message where it stands: nothing follows it
      into = type === 'end' ? [] : [{ from: n.id, kind: 'next' }];
    }
    if (!end || (into.length === 0 && list.items.length > from)) return { blocks, exits: into };
    const last = node({
      id: `${pointer(list.path)}#end`,
      kind: 'end',
      path: list.path,
      label: t(list.path.length === 1 ? 'flows.view.end' : list.path.length === 3 && list.path[0] === 'processes' ? 'flows.view.backToCall' : 'flows.view.joins'),
      ...(parent === undefined ? {} : { parent }),
      ...SIZE.end,
    });
    join(into, last.id, [...list.path, list.items.length]);
    blocks.push({ kind: 'node', node: last });
    return { blocks, exits: [] };
  };

  /** The node of the flow `flow` that the node `caller` calls, beside it. */
  const calls = (caller: FlowNode, called: FlowContext['flows'][number], at: Path, parent: string | undefined): FlowNode => {
    const n = node({
      id: `${pointer(at)}#calls`,
      kind: 'flow',
      path: at,
      label: called.title ?? t('flows.untitled'),
      detail: t(called.mode === 'sync' ? 'flows.view.waits' : 'flows.view.handsOver'),
      opens: { flow: called.path },
      ...(parent === undefined ? {} : { parent }),
      ...SIZE.flow,
    });
    edge(caller.id, n.id, 'calls', { label: t('flows.view.callsFlow', { title: called.title ?? t('flows.untitled') }) });
    if (called.mode !== 'sync') caller.handsOver = true;
    return n;
  };

  const from = isRecord(flow.from) ? flow.from : {};
  const inbound = named ? undefined : referTo(from.endpoint, ['from', 'endpoint'], 'in');
  /**
   * Where messages arrive: the endpoint's adapter by its title, with a `direct` address, or a preview of the URL senders
   * call, built from the working folder.
   */
  const arrival = (endpoint: FlowContext['endpoints'][number]): string => {
    const adapter = title(endpoint.scheme);
    if (endpoint.scheme === 'direct') return endpoint.address === undefined ? adapter : `${adapter} · ${endpoint.address}`;
    const ingress = context.ingress;
    const prefix = ingress?.prefixes[endpoint.scheme];
    if (ingress === undefined || prefix === undefined) return adapter;
    const overlay = endpoint.addressIn ?? {};
    const address = Object.hasOwn(overlay, ingress.environment) ? overlay[ingress.environment] : endpoint.address;
    const url = inboundAddress(prefix, address, ingress.httpOrigin);
    return url === null ? adapter : t('flows.view.preview', { adapter, url });
  };
  const fromNode = node({
    id: pointer(['from']),
    kind: 'from',
    path: ['from'],
    label: named ? fromLabel(from, connectionOf, title) ?? t('flows.view.noSender') : typeof from.endpoint === 'string' ? from.endpoint : t('flows.view.noFrom'),
    ...(named ? fromDetail(from, title) : inbound === undefined ? {} : { detail: arrival(inbound), opens: { endpoint: inbound.path } }),
    ...(senderLine === undefined ? {} : { line: senderLine }),
    ...SIZE.from,
  });
  const main = lists.find((l) => l.owner === null && l.path.length === 1);
  const lanes: Block[] = [];
  lanes.push({ kind: 'column', blocks: [{ kind: 'node', node: fromNode }, ...(main === undefined ? [] : drawList(main, 0, [{ from: fromNode.id, kind: 'next' }], undefined).blocks)] });
  for (const name of processNames) {
    const list = lists.find((l) => l.owner === name && l.path.length === 3);
    if (list === undefined) continue;
    const laneId = pointer(list.path);
    const lane = node({ id: laneId, kind: 'lane', path: list.path, label: name, width: 0, height: 0 });
    lanes.push({ kind: 'frame', node: lane, inner: { kind: 'column', blocks: drawList(list, 0, [], laneId).blocks } });
  }

  if (nodes.length > MAX_NODES) {
    problems.push({ path: [], message: t('flows.view.tooManyNodes', { count: nodes.length, max: MAX_NODES }) });
    return { readable: false, nodes: [], edges: [], problems };
  }
  layout(lanes);
  // a frame is listed before the nodes drawn in it, so that it is drawn below them
  const order = (n: FlowNode) => (n.kind === 'lane' ? 0 : n.kind === 'group' ? 1 : 2);
  const sorted = nodes.map((n, i) => ({ n, i })).sort((a, b) => order(a.n) - order(b.n) || a.i - b.i).map(({ n }) => n);
  // inside a route with a prop, only its prop is a problem
  const judged = problems.filter((p) => !gone.some((at) => within(p.path, at) && p.path.length > at.length && !samePath(p.path, [...at, 'prop'])));
  return { readable: true, nodes: sorted, edges, problems: judged, settings, ids, ...(readOnly === undefined ? {} : { readOnly }) };
}

/**
 * Where the problem at `path` is in `picture`, in the words of `texts`: in the step it is in, by its name, else in the
 * process it is in, else in the flow; with the field of the form it is in, as the form names it, when it is in one.
 */
export function problemPlace(picture: Pick<FlowView, 'nodes' | 'settings'>, path: Path, texts: Texts): string {
  const { t } = texts;
  const step = picture.nodes.filter((n) => n.kind === 'step' && within(path, n.path)).sort((a, b) => b.path.length - a.path.length)[0];
  if (step !== undefined) {
    const field = fieldAt([...(step.form?.settings.fields ?? []), ...stepTabFields(texts, step.type)], path.slice(step.path.length), texts);
    return field === undefined ? t('flows.problem.step', { name: step.label }) : t('flows.problem.stepField', { name: step.label, field });
  }
  if (path[0] === 'processes' && typeof path[1] === 'string') {
    const field = fieldAt([], path.slice(path[2] === 'steps' ? 3 : 2), texts);
    return field === undefined ? t('flows.problem.process', { name: path[1] }) : t('flows.problem.processField', { name: path[1], field });
  }
  const field = fieldAt(picture.settings?.settings.fields ?? [], path, texts);
  return field === undefined ? t('flows.problem.flow') : t('flows.problem.flowField', { field });
}

/**
 * How the form names the field of `fields` that the place `rest` is in, the longest whose keys start it: its label, else
 * its name; else the group its first key names; else the keys of `rest` up to its first index, dotted.
 */
function fieldAt(fields: StepField[], rest: Path, texts: Texts): string | undefined {
  const field = fields.filter((f) => within(rest, f.name.split('.'))).sort((a, b) => b.name.length - a.name.length)[0];
  if (field !== undefined) return field.label === undefined ? field.name : say(texts, field.label);
  const group = typeof rest[0] === 'string' ? GROUPS.get(rest[0]) : undefined;
  if (group !== undefined) return say(texts, group);
  const index = rest.findIndex((s) => typeof s === 'number');
  const keys = index < 0 ? rest : rest.slice(0, index);
  return keys.length === 0 ? undefined : keys.join('.');
}

/**
 * The label of a sender of schemaVersion 2: the connection it polls, by the name `connectionOf` gives it, else its
 * adapter, by the name `title` gives it.
 */
function fromLabel(from: Record<string, unknown>, connectionOf: (key: string) => string, title: (scheme: string) => string): string | undefined {
  if (typeof from.connection === 'string') return connectionOf(from.connection);
  return typeof from.adapter === 'string' ? title(from.adapter) : undefined;
}

/**
 * The detail of a sender of schemaVersion 2: its adapter, by the name `title` gives it, beside its connection, or the
 * address a sender without one serves.
 */
function fromDetail(from: Record<string, unknown>, title: (scheme: string) => string): { detail?: string } {
  const address = isRecord(from.settings) && typeof from.settings.address === 'string' ? from.settings.address : undefined;
  if (typeof from.connection === 'string') return typeof from.adapter === 'string' ? { detail: title(from.adapter) } : {};
  if (typeof from.adapter === 'string' && address !== undefined) return { detail: cut(`${title(from.adapter)} · ${address}`) };
  return {};
}

/**
 * `field` with the choices of the references it makes: the out endpoints of the package, the processes of the flow, or
 * the expression languages of the node, as `language` picks them.
 */
function withChoices(field: StepField, endpoints: string[], processes: string[], language: (field: ValueField) => StepField): StepField {
  if (field.type === 'map') return { ...field, value: withChoices(field.value, endpoints, processes, language) };
  if (field.type === 'list') return { ...field, item: field.item.map((f) => withChoices(f, endpoints, processes, language)) };
  if (field.reference === 'endpoint') return { ...field, choices: endpoints };
  if (field.reference === 'process') return { ...field, choices: processes };
  if (field.reference === 'language') return language(field);
  return field;
}

/**
 * What the file makes certain of one receiver of a send by prop: that it is never taken; that it is taken, set by the
 * named setProp; or the cut conditions of the ways of a router that set its value, and whether its otherwise does.
 */
type Choice = 'never' | { set: string } | { when: string[]; otherwise: boolean };

/**
 * What the file makes certain of a send by prop: each receiver it can say something of, by its key; the values set that
 * no receiver covers, each with what sets it, a router or a setProp; and the expression that sets the prop, cut.
 */
interface Fork {
  choices: Map<string, Choice>;
  uncovered: { value: string; by: string; router: boolean }[];
  shown?: string;
}

/** The label of the receiver `key` of a send by prop on its edge, in the words of `texts`: its key, and what makes it taken. */
function choiceLabel({ t }: Texts, key: string, choice: Choice): string {
  if (choice === 'never') return t('flows.view.choice.never', { key });
  if ('set' in choice) return t('flows.view.choice.set', { key, step: choice.set });
  const { when, otherwise } = choice;
  const id = when.length > 0 ? (otherwise ? 'flows.view.choice.whenOtherwise' : 'flows.view.choice.when') : 'flows.view.choice.otherwise';
  return t(id, { key, when });
}
