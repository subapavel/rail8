import { edit, EditRefused, follow, type Op } from './edit';
import { STEP_KEYS, PROCESS_NAME } from './steps';
import { freshId, idsOf, randomDraw, type Draw } from './stepIds';
import { currentLanguage, textsIn, type Texts } from '../../language';
import type { FlowContext, FlowNode, FlowView, Path } from './types';
import { holdsWays, MAX_WAYS, waysOf } from './ways';

/** A process's name, and the id of an endpoint a call creates, is at most this long. */
const MAX_NAME = 64;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

const samePath = (a: Path, b: Path) => a.length === b.length && a.every((s, i) => b[i] === s);

const valueAt = (value: unknown, keys: readonly string[]) => keys.reduce<unknown>((v, k) => (isRecord(v) ? v[k] : undefined), value);

const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

/** The edge of `view` that enters the way of a route whose list of steps is at `list`, when it is one. */
const wayAt = (view: FlowView, list: Path) => view.edges.find((e) => e.kind === 'choice' && e.insertAt !== undefined && samePath(e.insertAt.slice(0, -1), list));

/**
 * The operations that add a step of `type` at `at`, an edge's `insertAt`, with `settings`. Its keys come in this order:
 * `type`, `id`, `name` when `settings` gives one, its own settings in the order of `fields` (the fields of its form), any
 * other settings, `retryable`, `recording`. A step of the flow's list, of a process's or of a way of a route gets a new
 * id from `draw`, one no step of the file has; a step inside another step gets none.
 */
export function addStep(view: FlowView, at: Path, type: string, settings: Record<string, unknown> = {}, fields: readonly string[] = [], draw: Draw = randomDraw): Op[] {
  const list = at.slice(0, -1);
  const ofFlow = list.length === 1 || (list.length === 3 && list[0] === 'processes') || wayAt(view, list) !== undefined;
  const taken = new Set(view.ids ?? []);
  const id = ofFlow ? freshId(taken, draw) : undefined;
  if (id !== undefined) taken.add(id);
  // a router from the palette holds ways: one whose condition is still to be written, and an otherwise
  const own = type === 'route' && Object.keys(settings).length === 0 ? waysOfNewRouter(taken, draw) : settings;
  return [{ op: 'add', path: at, value: stepValue(id, type, own, fields) }];
}

/** The ways of a router the palette adds: one way with an empty `when` and an `otherwise`, each with no steps and a new id from `draw`. */
function waysOfNewRouter(taken: Set<string>, draw: Draw): Record<string, unknown> {
  const way = freshId(taken, draw);
  taken.add(way);
  return { routes: [{ id: way, when: '', steps: [] }], otherwise: { id: freshId(taken, draw), steps: [] } };
}

/** The steps of the list at `list`, in its order. */
const stepsIn = (view: FlowView, list: Path): FlowNode[] =>
  view.nodes
    .filter((n) => n.kind === 'step' && typeof n.path.at(-1) === 'number' && samePath(n.path.slice(0, -1), list))
    .sort((a, b) => (a.path.at(-1) as number) - (b.path.at(-1) as number));

/** A new step of `type` with the id `id`, when it has one, and `settings`, as {@link addStep} writes it. */
function stepValue(id: string | undefined, type: string, settings: Record<string, unknown>, fields: readonly string[]): Record<string, unknown> {
  const value: Record<string, unknown> = { type };
  if (id !== undefined) value.id = id;
  if (settings.name !== undefined) value.name = settings.name;
  const own = [...fields, ...Object.keys(settings)].filter((k) => !STEP_KEYS.has(k));
  for (const k of own) if (settings[k] !== undefined && !Object.hasOwn(value, k)) value[k] = settings[k];
  for (const k of ['retryable', 'recording']) if (settings[k] !== undefined) value[k] = settings[k];
  return value;
}

/**
 * The operations that give each step of the lists of `flow`, its own and its processes', that needs one a new id from
 * `draw`: a step without an id, one whose id is of another form, and, of two steps with one id, the later in the file.
 * Every other id stays. None when every step has its own id.
 */
export function repairIds(flow: Record<string, unknown>, draw: Draw = randomDraw): Op[] {
  const { taken, needing } = idsOf(flow);
  return needing.map((path) => {
    const id = freshId(taken, draw);
    taken.add(id);
    return { op: 'add', path, value: id };
  });
}

/** The operations that move the step at `from` to `to`, counted after it is taken out of its list. */
export const moveStep = (from: Path, to: Path): Op[] => [{ op: 'move', from, path: to }];

/**
 * The operations that make the setProp at `step`, whose keys are `values`, set its prop to a constant (`set`) or to the
 * value of an expression (`value`): the keys of the other kind are removed (an expression's `language` and `default`
 * with it), and the key of the kind chosen is added with empty text when the step has none. A step of that kind with no
 * key of the other is left as it is.
 */
export function setPropKind(step: Path, values: Record<string, unknown>, kind: 'set' | 'value'): Op[] {
  const other = kind === 'set' ? ['value', 'language', 'default'] : ['set'];
  const removed = other.filter((k) => Object.hasOwn(values, k)).map((k): Op => ({ op: 'remove', path: [...step, k] }));
  return Object.hasOwn(values, kind) ? removed : [...removed, { op: 'add', path: [...step, kind], value: '' }];
}

/** The operations that delete the step at `path`. */
export const deleteStep = (path: Path): Op[] => [{ op: 'remove', path }];

/**
 * The operations that set the field `name` (dotted for a key inside a key: `recording.level`) of the step at `step`,
 * whose keys are `values`, to `value`. Emptying an optional field (undefined) removes its key, and the mapping that held
 * it when nothing else is left in it; a required field keeps its key, with empty text as its value. Nothing changes when
 * the value is the one the file holds.
 */
export function setField(step: Path, values: Record<string, unknown>, name: string, value: unknown, required: boolean): Op[] {
  const keys = name.split('.');
  const path = [...step, ...keys];
  const current = valueAt(values, keys);
  if (value === undefined && required) value = '';
  if (value === undefined) {
    if (current === undefined) return [];
    for (let i = 1; i < keys.length; i++) {
      const holder = valueAt(values, keys.slice(0, i));
      if (isRecord(holder) && Object.keys(holder).length === 1) return [{ op: 'remove', path: [...step, ...keys.slice(0, i)] }];
    }
    return [{ op: 'remove', path }];
  }
  if (current !== undefined) return same(current, value) ? [] : [{ op: 'replace', path, value }];
  for (let i = 1; i < keys.length; i++) {
    if (!isRecord(valueAt(values, keys.slice(0, i)))) {
      const nested = keys.slice(i).reduceRight<unknown>((v, k) => ({ [k]: v }), value);
      return [{ op: 'add', path: [...step, ...keys.slice(0, i)], value: nested }];
    }
  }
  return [{ op: 'add', path, value }];
}

/**
 * The operations that turn the keys `before` of the step at `step` into `after`, as a raw editor gives them: each key
 * left out is removed, each changed one replaced, each new one added after the others.
 */
export function setKeys(step: Path, before: Record<string, unknown>, after: Record<string, unknown>): Op[] {
  const ops: Op[] = [];
  for (const k of Object.keys(before)) if (!Object.hasOwn(after, k)) ops.push({ op: 'remove', path: [...step, k] });
  for (const [k, v] of Object.entries(after)) {
    if (!Object.hasOwn(before, k)) ops.push({ op: 'add', path: [...step, k], value: v });
    else if (!same(before[k], v)) ops.push({ op: 'replace', path: [...step, k], value: v });
  }
  return ops;
}

/**
 * The lists of steps of the view: the flow's own, then each process's lane, then the steps of each way of a router, in
 * the order of the file, by path.
 */
export const stepListsOf = (view: FlowView): Path[] => [
  ['steps'],
  ...view.nodes.filter((n) => n.kind === 'lane').map((n) => n.path),
  ...view.edges.filter((e) => e.kind === 'choice' && e.insertAt !== undefined).map((e) => e.insertAt!.slice(0, -1)),
];

/** The router whose way's steps are the list at `list`, when it is one. */
const routerOf = (view: FlowView, list: Path): FlowNode | undefined => {
  const at = list.at(-2) === 'otherwise' ? list.slice(0, -2) : list.slice(0, -3);
  return view.nodes.find((n) => n.kind === 'step' && samePath(n.path, at));
};

/** The name of the list of steps at `list` in `view`, in the words of `texts`: the flow's, a process's, or a way's with its router's. */
export function listName(view: FlowView, list: Path, { t }: Texts): string {
  if (list.length === 1) return t('flows.list.ownSteps');
  if (list.length === 3 && list[0] === 'processes') return t('flows.list.process', { name: String(list[1]) });
  return t('flows.list.way', { way: wayAt(view, list)?.label ?? '', router: routerOf(view, list)?.label ?? '' });
}

/** The operations that move the step at `from` to the end of the list of steps at `list`, another list than its own. */
export const moveToList = (view: FlowView, from: Path, list: Path): Op[] => [{ op: 'move', from, path: [...list, stepsIn(view, list).length] }];

/**
 * Where a step added at `at` in `view` goes, in the words of `texts`: after the step before it, by that step's name, or
 * as the first step of the flow's main line, of its process, by the process's name, or of a way of a route, by the
 * words its edge names it by, or by its number when it has neither a name nor a condition.
 */
export function insertPlace(view: FlowView, at: Path, { t }: Texts): string {
  const list = at.slice(0, -1);
  const index = at.at(-1);
  const before = typeof index === 'number' && index > 0 ? stepsIn(view, list).find((n) => n.path.at(-1) === index - 1) : undefined;
  if (before !== undefined) return t('flows.add.after', { name: before.label });
  const lane = view.nodes.find((n) => n.kind === 'lane' && samePath(n.path, list));
  if (lane !== undefined) return t('flows.add.firstOf', { name: lane.label });
  const way = wayAt(view, list);
  if (way === undefined) return t('flows.add.first');
  // a way with neither a name nor a condition yet is told by its number
  const number = list.at(-3) === 'routes' ? (list.at(-2) as number) : -1;
  const routes = routerOf(view, list)?.form?.values.routes;
  const value = number >= 0 && Array.isArray(routes) ? routes[number] : undefined;
  if (isRecord(value) && !written(value.name) && !written(value.when)) return t('flows.add.firstOfUnconditioned', { number: number + 1 });
  return t('flows.add.firstOfWay', { name: way.label ?? '' });
}

const written = (value: unknown) => typeof value === 'string' && value.trim() !== '';

const processesOf = (flow: Record<string, unknown>) => (isRecord(flow.processes) ? Object.keys(flow.processes) : []);

/** Why `name` cannot name a new process of `flow`, in the language the UI shows now, or null. */
function badProcessName(flow: Record<string, unknown>, name: string): string | null {
  const { t } = textsIn(currentLanguage());
  if (!new RegExp(`^${PROCESS_NAME}$`).test(name)) return t('flows.ops.processPattern', { pattern: PROCESS_NAME });
  if (name.length > MAX_NAME) return t('flows.ops.processLength', { max: MAX_NAME });
  if (processesOf(flow).includes(name)) return t('flows.ops.processTaken', { name });
  return null;
}

/**
 * The operations that add the process `name` to `flow`, whose view is `view`, holding one step of `type` with a new id
 * from `draw`: a process holds at least one step. `processes` is added after the flow's last key when the flow has none.
 * Refused with {@link EditRefused} when the name is no process name or is taken.
 */
export function addProcess(view: FlowView, flow: Record<string, unknown>, name: string, type: string, draw: Draw = randomDraw): Op[] {
  const bad = badProcessName(flow, name);
  if (bad !== null) throw new EditRefused(bad);
  const process = { steps: [stepValue(freshId(view.ids ?? new Set(), draw), type, {}, [])] };
  return isRecord(flow.processes) ? [{ op: 'add', path: ['processes', name], value: process }] : [{ op: 'add', path: ['processes'], value: { [name]: process } }];
}

/** The calls of the process `name` in the view: its steps of the type process that name it. */
export const callsOf = (view: FlowView, name: string): FlowNode[] =>
  view.nodes.filter((n) => n.kind === 'step' && n.type === 'process' && n.form?.values.process === name);

/**
 * The operations that rename the process `from` of `flow` to `to`: a move of its key within `processes`, which keeps
 * its place and its comments, and a replace of `process` in every call of it. Refused with {@link EditRefused} when the
 * new name is no process name or is taken.
 */
export function renameProcess(view: FlowView, flow: Record<string, unknown>, from: string, to: string): Op[] {
  if (to === from) return [];
  const bad = badProcessName(flow, to);
  if (bad !== null) throw new EditRefused(bad);
  const calls = callsOf(view, from);
  const move: Op = { op: 'move', from: ['processes', from], path: ['processes', to] };
  return [move, ...calls.map((c): Op => ({ op: 'replace', path: [...(follow(c.path, [move]) ?? c.path), 'process'], value: to }))];
}

/** The operations that delete the process `name` of `flow`, and `processes` with its last process. */
export const deleteProcess = (flow: Record<string, unknown>, name: string): Op[] =>
  processesOf(flow).length === 1 ? [{ op: 'remove', path: ['processes'] }] : [{ op: 'remove', path: ['processes', name] }];

/** The operations that move row `from` of the list field at `at` to `to`. */
export const moveRow = (at: Path, from: number, to: number): Op[] => [{ op: 'move', from: [...at, from], path: [...at, to] }];

/** The operations that remove row `index` of the list field at `at`, or the entry `index` of the map field there. */
export const removeRow = (at: Path, index: number | string): Op[] => [{ op: 'remove', path: [...at, index] }];

/**
 * The operations that add an entry to the map field `name` of the step at `step`, whose keys are `values`: its key the
 * first of `offers` not taken, else the first of `value`, `value-2`, … not taken, and `value` as its value. The field is
 * added with the entry when it is not set.
 */
export function addEntry(step: Path, values: Record<string, unknown>, name: string, value: unknown, offers: readonly string[] = []): Op[] {
  const entries = values[name];
  const taken = isRecord(entries) ? entries : {};
  let key = offers.find((offer) => !Object.hasOwn(taken, offer)) ?? 'value';
  for (let n = 2; Object.hasOwn(taken, key); n++) key = `value-${n}`;
  return isRecord(entries) ? [{ op: 'add', path: [...step, name, key], value }] : [{ op: 'add', path: [...step, name], value: { [key]: value } }];
}

/** The operations that rename the key `from` of the map field at `at` to `to`, in place. */
export const renameEntry = (at: Path, from: string, to: string): Op[] => (from === to ? [] : [{ op: 'move', from: [...at, from], path: [...at, to] }]);

/** The flows a flow at `path` can call: those of the working folder whose inbound `direct` endpoint serves an address. */
export const callable = (context: Pick<FlowContext, 'flows'>, path: string) => context.flows.filter((f) => f.address !== undefined && f.path !== path);

/**
 * The settings of a step `to` of schemaVersion 2 that calls the flow `called`: a send with the adapter `direct` to the
 * address it serves. No endpoint file is needed.
 */
export const namedCall = (called: { address?: string }) => ({ adapter: 'direct', settings: { address: called.address ?? '' } });

/**
 * How the flow at `path` calls the flow `called`: through the `direct` out endpoint of its package whose address
 * `called` serves, or, when there is none, through a new one, to be created as the file `create.path` with the text
 * `create.text` before the call is added. The new endpoint is named `call-<flow id>`, with the smallest free n from 2
 * when that is taken, and goes beside the package's out endpoints, else beside its endpoints, else beside the flow.
 */
export function callOf(context: Pick<FlowContext, 'endpoints'>, path: string, called: { id: string; address?: string }): { endpoint: string; create?: { path: string; text: string } } {
  const address = called.address ?? '';
  const existing = context.endpoints.find((e) => e.scheme === 'direct' && e.direction === 'out' && e.address === address && e.overlaid !== true);
  if (existing !== undefined) return { endpoint: existing.id };
  const folderOf = (file: string) => file.slice(0, file.lastIndexOf('/') + 1);
  const near = context.endpoints.find((e) => e.direction === 'out') ?? context.endpoints[0];
  const folder = folderOf(near?.path ?? path);
  const taken = (id: string) => context.endpoints.some((e) => e.id === id || e.path === `${folder}${id}.yaml`);
  const base = `call-${called.id}`.slice(0, MAX_NAME);
  let id = base;
  for (let n = 2; taken(id); n++) id = `${base.slice(0, MAX_NAME - `-${n}`.length)}-${n}`;
  const text = edit('', { op: 'add', path: [], value: { schemaVersion: 1, kind: 'endpoint', id, scheme: 'direct', direction: 'out', config: { address } } });
  return { endpoint: id, create: { path: `${folder}${id}.yaml`, text } };
}

/**
 * The operations that add a way to the router at `route`, whose keys are `values`, at the end of its routes: a new id
 * from `draw` that `ids`, the ids of the file, does not hold, an empty condition, which is a problem until it is
 * written, and no steps. Refused with {@link EditRefused} when the router holds the most ways.
 */
export function addWay(ids: ReadonlySet<string>, route: Path, values: Record<string, unknown>, draw: Draw = randomDraw): Op[] {
  const routes = Array.isArray(values.routes) ? values.routes : undefined;
  if ((routes?.length ?? 0) >= MAX_WAYS) throw new EditRefused(textsIn(currentLanguage()).t('flows.ways.most', { max: MAX_WAYS }));
  const way = { id: freshId(ids, draw), when: '', steps: [] };
  return routes === undefined ? [{ op: 'add', path: [...route, 'routes'], value: [way] }] : [{ op: 'add', path: [...route, 'routes', routes.length], value: way }];
}

/**
 * The operations that add an otherwise to the router at `route`, whose keys are `values`: a new id from `draw` and no
 * steps. Refused with {@link EditRefused} when it has one.
 */
export function addOtherwise(ids: ReadonlySet<string>, route: Path, values: Record<string, unknown>, draw: Draw = randomDraw): Op[] {
  if (isRecord(values.otherwise)) throw new EditRefused(textsIn(currentLanguage()).t('flows.ways.hasOtherwise'));
  return [{ op: 'add', path: [...route, 'otherwise'], value: { id: freshId(ids, draw), steps: [] } }];
}

/**
 * The operations that remove the way at `way`, with its steps, from the router whose keys are `values`: one of its
 * routes, or its otherwise. Refused with {@link EditRefused} for its last route: a router holds at least one.
 */
export function removeWay(values: Record<string, unknown>, way: Path): Op[] {
  if (way.at(-2) === 'routes' && (!Array.isArray(values.routes) || values.routes.length <= 1)) throw new EditRefused(textsIn(currentLanguage()).t('flows.ways.last'));
  return [{ op: 'remove', path: way }];
}

/** How many steps the way `value` takes with it, or the router `value` with its ways, those in the ways of its routers too. */
export function stepsHeld(value: unknown): number {
  if (!isRecord(value)) return 0;
  const inList = (list: unknown): number => (Array.isArray(list) ? list.reduce<number>((n, step) => n + 1 + stepsHeld(step), 0) : 0);
  if (holdsWays(value)) return waysOf(value, []).reduce((n, way) => n + (isRecord(way.value) ? inList(way.value.steps) : 0), 0);
  return value.type === undefined ? inList(value.steps) : 0;
}

/** The places of the ids the step `step` at `at` holds, in the order of the file: its own, and those of its ways. */
const stepIds = (step: unknown, at: Path): Path[] =>
  isRecord(step) ? [...(Object.hasOwn(step, 'id') ? [[...at, 'id']] : []), ...waysOf(step, at).flatMap((way) => wayIds(way.value, way.path))] : [];

/** The places of the ids the way `way` at `at` holds, in the order of the file: its own, and those of its steps. */
const wayIds = (way: unknown, at: Path): Path[] =>
  isRecord(way)
    ? [...(Object.hasOwn(way, 'id') ? [[...at, 'id']] : []), ...(Array.isArray(way.steps) ? way.steps.flatMap((step, i) => stepIds(step, [...at, 'steps', i])) : [])]
    : [];

/** The operations that copy the item at `from` right after it, giving each id `places` finds in the copy a new one from `draw`. */
function copied(ids: ReadonlySet<string>, from: Path, value: unknown, draw: Draw, places: (value: unknown, at: Path) => Path[]): Op[] {
  const to = [...from.slice(0, -1), (from.at(-1) as number) + 1];
  const taken = new Set(ids);
  return [
    { op: 'copy', from, path: to },
    ...places(value, to).map((path): Op => {
      const id = freshId(taken, draw);
      taken.add(id);
      return { op: 'add', path, value: id };
    }),
  ];
}

/**
 * The operations that copy the step at `path`, whose keys are `value`, right after it in its list: the copy, its ways
 * and every step in them get new ids from `draw`, ones `ids`, the ids of the file, does not hold.
 */
export const copyStep = (ids: ReadonlySet<string>, path: Path, value: unknown, draw: Draw = randomDraw): Op[] => copied(ids, path, value, draw, stepIds);

/**
 * The operations that copy the way at `path` of the routes of a router, whose keys are `router`, right after it, as
 * {@link copyStep} copies a step. Refused with {@link EditRefused} when the router holds the most ways.
 */
export function copyWay(ids: ReadonlySet<string>, router: Record<string, unknown>, path: Path, value: unknown, draw: Draw = randomDraw): Op[] {
  if (Array.isArray(router.routes) && router.routes.length >= MAX_WAYS) throw new EditRefused(textsIn(currentLanguage()).t('flows.ways.most', { max: MAX_WAYS }));
  return copied(ids, path, value, draw, wayIds);
}
