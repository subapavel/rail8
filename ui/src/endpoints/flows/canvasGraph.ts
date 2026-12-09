import type { FlowEdge, FlowNode, FlowView } from './types';

export const FLOW_FRAME = 'flow-frame';
export const TILE = 54;
const SYSTEM = { width: 154, height: 76 };
const GAP = 80;
/** The thickness of an empty way's line and the size of the point the ways of a router join at. */
const POINT = 16;
/** The room a frame's title and its count of steps take from the frame's left edge. */
const TITLE = 280;
/** The width of a step's name under its tile, drawn across. */
const CAPTION = 116;
/**
 * A way's line to where the ways join runs straight in the way's row this far before it turns to meet the others: first
 * room for a line to a receiver to cross it, `JOIN_CLEAR`, then its buttons. A way's line from its router runs straight
 * as far into the way's row.
 */
export const JOIN_STRAIGHT = 88;
export const JOIN_CLEAR = 24;
/** How far beside the line to a receiver its reply runs back. */
export const REPLY_GAP = 7;

export interface Size { width: number; height: number }
export interface Point { x: number; y: number }
export interface CanvasItem extends Point, Size {
  id: string;
  role: 'frame' | 'station' | 'group' | 'sender' | 'receiver';
  label: string;
  detail?: string;
  parentId?: string;
  original?: FlowNode;
  /** Source handle inside a process lane, relative to its top-left corner. */
  entry?: Point;
  /** On the frame: how far from its left edge its title and description may reach, clear of the lines to receivers above it. */
  heading?: number;
}

export interface CanvasGraph {
  nodes: CanvasItem[];
  edges: CanvasEdge[];
  minimum: Size;
}

export interface CanvasEdge extends FlowEdge {
  /** The perpendicular boundary an intermediate delivery crosses to reach its receiver. */
  deliverySide?: number;
  /** On such a delivery: true when its receiver lies before the frame, above it or, when vertical, left of it. */
  deliveryBefore?: true;
  /** On such a delivery: where along the flow it crosses the rows between its send and the frame's edge. */
  deliveryAt?: number;
  /** The sender or the send whose adapter this line between the flow and a system is. */
  line?: FlowNode;
  /** On the line to a receiver: true when the send waits for its partner and goes on with the reply, false when it hands the message over. */
  waits?: boolean;
}

/**
 * A key for the structure of the flow `view` draws: the ids and types of its sender, steps and receivers, with
 * `revision`. It changes when a step is added, removed or retyped; a move of steps of one type changes neither ids nor
 * types, so the editor raises `revision` for it.
 */
export function canvasStructure(view: FlowView, revision: number): string {
  return JSON.stringify([revision, view.nodes.filter(n => n.kind === 'step' || n.kind === 'from' || n.kind === 'destination')
    .map(n => [n.id, n.type])]);
}

/**
 * What the node `n` sends to, when it sends: an endpoint by its id, a connection by its name with its adapter's title, or the
 * address a `direct` send of a flow of schemaVersion 2 calls, or what names the far end of the line of a send with neither.
 */
function receiverOf(n: FlowNode): { name: string; detail: string } | undefined {
  if (n.kind === 'destination') return { name: n.label, detail: n.detail ?? '' };
  const values = n.type === 'to' ? n.form?.values : undefined;
  if (values === undefined) return undefined;
  if (typeof values.endpoint === 'string') return { name: values.endpoint, detail: '' };
  const adapter = n.adapter ?? '';
  if (typeof values.connection === 'string') return { name: n.connection ?? values.connection, detail: adapter };
  const settings = values.settings;
  const address = typeof settings === 'object' && settings !== null && !Array.isArray(settings) ? (settings as Record<string, unknown>).address : undefined;
  if (values.adapter === 'direct' && typeof address === 'string') return { name: address, detail: adapter };
  return n.line?.system === undefined ? undefined : { name: n.line.system, detail: '' };
}

/**
 * Canvas coordinates are absolute. Only the final React Flow nodes use parent-relative coordinates.
 * `size` is the frame's size the user chose; for a folded flow only its height counts, the height its title and description need.
 */
export function canvasGraph(view: FlowView, vertical: boolean, folded: boolean, size?: Size): CanvasGraph {
  const byId = new Map(view.nodes.map(n => [n.id, n]));
  const calls = new Map(view.edges.filter(e => e.kind === 'calls').map(e => [e.source, byId.get(e.target)]));
  const inside: CanvasItem[] = [];
  const receivers: { item: CanvasItem; source: string }[] = [];
  const sender = view.nodes.find(n => n.kind === 'from');

  for (const n of view.nodes) {
    if (n.kind === 'from' || n.kind === 'flow') continue;
    const group = n.kind === 'lane' || n.kind === 'group';
    const label = n.kind === 'destination' ? String(n.path.at(-1)) : n.kind === 'lane' ? `process ${n.label}` : n.label;
    // The semantic layout has distinct columns for forks and separate lanes for processes.
    // Keep those centres when turning the line sideways and tightening the tiles.
    const along = (n.y + n.height / 2) * 1.4;
    const across = (n.x + n.width / 2) * (vertical ? 0.79 : 0.67);
    // an empty way's line runs the whole length of its node, the fork's; the point the ways join at is small
    const length = n.kind === 'pass' ? n.height * 1.4 : n.kind === 'join' ? POINT : TILE;
    const thickness = n.kind === 'pass' || n.kind === 'join' ? POINT : TILE;
    inside.push({
      id: n.id, role: group ? 'group' : 'station', label, original: n,
      parentId: n.parent ?? FLOW_FRAME, x: vertical ? across - thickness / 2 : along - length / 2,
      y: vertical ? along - length / 2 : across - thickness / 2, width: vertical ? thickness : length, height: vertical ? length : thickness,
    });
    const target = receiverOf(n);
    if (target === undefined) continue;
    const called = calls.get(n.id);
    receivers.push({
      source: n.id,
      item: {
        id: `receiver:${n.id}`, role: 'receiver', original: called ?? n,
        label: called?.label ?? target.name, detail: called ? target.name : target.detail,
        x: 0, y: 0, ...SYSTEM,
      },
    });
  }

  const endings = view.edges.filter(e => e.target === '/steps#end');
  const outputs = new Set(receivers.map(r => r.source));
  const terminal = new Map(endings.length && endings.every(e => outputs.has(e.source)) ? endings.map(e => [e.source, e]) : []);
  if (terminal.size) inside.splice(inside.findIndex(n => n.id === '/steps#end'), 1);
  const endLabel = view.nodes.find(n => n.id === '/steps#end')?.label ?? '';

  // A group's geometry includes all child captions and its heading, including nested groups.
  const children = new Map<string, CanvasItem[]>();
  for (const item of inside) {
    const list = children.get(item.parentId!) ?? [];
    list.push(item);
    children.set(item.parentId!, list);
  }
  function bounds(items: CanvasItem[]) {
    const left = Math.min(...items.map(n => n.x - (n.role === 'station' && !vertical ? 31 : 0)));
    const top = Math.min(...items.map(n => n.y));
    const right = Math.max(...items.map(n => n.x + n.width + (n.role === 'station' ? vertical ? 118 : 31 : 0)));
    const bottom = Math.max(...items.map(n => n.y + n.height + (n.role === 'station' && !vertical ? 42 : 0)));
    return { left, top, right, bottom };
  }
  const processEntries: CanvasEdge[] = [];
  for (const group of inside.filter(n => n.role === 'group').reverse()) {
    const members = children.get(group.id);
    if (!members?.length) continue;
    const box = bounds(members);
    const first = group.original?.kind === 'lane' ? members.find(n => n.id === `${group.id}/0`) : undefined;
    if (first?.original) {
      const x = first.x + (vertical ? TILE / 2 : -GAP);
      const y = first.y + (vertical ? -GAP : TILE / 2);
      box.left = Math.min(box.left, x);
      box.top = Math.min(box.top, y);
      group.entry = { x: x - box.left + 14, y: y - box.top + 32 };
      processEntries.push({ id: `${group.id}->${first.id}`, source: group.id, target: first.id, kind: 'next', insertAt: first.original.path });
    }
    Object.assign(group, { x: box.left - 14, y: box.top - 32, width: box.right - box.left + 28, height: box.bottom - box.top + 46 });
  }
  const roots = children.get(FLOW_FRAME) ?? [];
  const { left, top, right, bottom } = roots.length ? bounds(roots) : { left: 0, top: 0, right: 0, bottom: 0 };
  const firstEdge = sender && view.edges.find(e => e.source === sender.id);
  const first = firstEdge && inside.find(n => n.id === firstEdge.target);
  // drawn downwards, the sender's line enters the frame through its top: the frame is wide enough for its title beside it
  const titled = vertical && first ? 2 * (TITLE + 16 - (first.x + TILE / 2 - left)) + right - left : 0;
  const minimum = { width: Math.max(292, right - left + 54, titled), height: Math.max(206, bottom - top + 103) };
  const width = folded ? 304 : Math.max(size?.width ?? 0, minimum.width);
  const height = folded ? size?.height ?? 82 : Math.max(size?.height ?? 0, minimum.height);
  for (const item of inside) {
    item.x += (width - (right - left)) / 2 - left;
    item.y += (height - (bottom - top) + 54) / 2 - top;
  }
  const frame: CanvasItem = { id: FLOW_FRAME, role: 'frame', label: 'Flow', x: 0, y: 0, width, height }; // untranslated: the frame shows the flow's own title, never this label
  const nodes = [frame];
  if (!folded) nodes.push(...inside);
  const senderLine = sender?.line === undefined ? {} : { line: sender };
  const edges: CanvasEdge[] = folded ? [] : view.edges.filter(e => e.kind !== 'calls' && !(terminal.size && e.target === '/steps#end'))
    .map(e => (e.source === sender?.id ? { ...e, ...senderLine } : e));
  if (!folded) edges.push(...processEntries);
  const centre = !folded && first ? vertical ? first.x + TILE / 2 : first.y + TILE / 2 : (vertical ? width : height) / 2;
  if (sender) {
    nodes.push({
      id: sender.id, role: 'sender', original: sender, label: sender.label,
      ...(sender.detail ? { detail: sender.detail } : {}), ...SYSTEM,
      x: vertical ? centre - SYSTEM.width / 2 : -GAP - SYSTEM.width,
      y: vertical ? -GAP - SYSTEM.height : centre - SYSTEM.height / 2,
    });
    if (folded || !firstEdge) edges.push({ id: 'sender-to-frame', source: sender.id, target: FLOW_FRAME, kind: 'next', ...senderLine });
    // drawn downwards, the sender's line enters the frame through its top, and the frame's title stops short of it
    if (vertical && !folded) frame.heading = centre - 16;
  }
  // A send in the middle of the flow has its receiver beyond the frame straight across from it, before the frame when
  // it stands before the line of the first step (above it, or left of it when vertical), else after it. Its line crosses
  // the rows between where nothing stands there: no step or its name, no button on a line, no way's label and, above a
  // frame drawn across, not its title; the receiver stands there, clear of the receivers before it.
  // The frame's title stops short of a line that crosses it. The final sends' receivers stand after the end of the frame,
  // each across from its send, in the order of their rows; a folded flow centres them on its line.
  const stations = new Map(inside.map(n => [n.id, n]));
  const middle = (n: CanvasItem) => vertical ? { along: n.y + n.height / 2, across: n.x + n.width / 2 } : { along: n.x + n.width / 2, across: n.y + n.height / 2 };
  const box = vertical ? { along: SYSTEM.height, across: SYSTEM.width } : { along: SYSTEM.width, across: SYSTEM.height };
  receivers.sort((a, b) => {
    const first = middle(stations.get(a.source)!);
    const next = middle(stations.get(b.source)!);
    return terminal.has(a.source) && terminal.has(b.source) ? first.across - next.across : first.along - next.along;
  });
  const lengthOf = (n: CanvasItem) => vertical ? n.height : n.width;
  type Taken = { lo: number; hi: number; across: number };
  const taken: Taken[] = [];
  for (const n of inside) {
    if (n.role !== 'station' || n.original?.kind === 'pass') continue;
    const at = middle(n);
    const half = n.original?.kind === 'join' ? POINT / 2 : vertical ? TILE / 2 : CAPTION / 2;
    taken.push({ lo: at.along - half - 4, hi: at.along + half + 4, across: at.across });
  }
  for (const e of edges) {
    const from = stations.get(e.source);
    const to = stations.get(e.target);
    if (!from || !to) continue;
    const start = middle(to).along - lengthOf(to) / 2;
    if (e.kind === 'choice') taken.push({ lo: start - 128 - 4, hi: start + 4, across: middle(to).across });
    else if (e.kind === 'join') {
      // a way's line to where the ways join has its buttons on its straight start, in the way's row, then turns to the point
      const end = middle(from).along + lengthOf(from) / 2;
      taken.push({ lo: end + JOIN_CLEAR, hi: middle(to).along, across: middle(from).across });
    } else {
      const half = (middle(from).along + lengthOf(from) / 2 + start) / 2;
      taken.push({ lo: half - 16, hi: half + 16, across: (middle(from).across + middle(to).across) / 2 });
    }
  }
  const crossing = (at: { along: number; across: number }, before: boolean, from: number): number => {
    const between = taken.filter(t => before ? t.across < at.across - 1 : t.across > at.across + 1)
      .concat(before && !vertical ? [{ lo: -Infinity, hi: TITLE + 16, across: 0 }] : [])
      .sort((a, b) => a.lo - b.lo);
    // drawn downwards, a line after the flow leaves from the step's lower corner, below the name beside it
    let along = Math.max(at.along + (vertical && !before ? TILE / 2 : 0), from);
    // the reply runs beside the line: further along the flow where the line runs down, or runs left when drawn downwards
    const further = vertical === before;
    for (const t of between) if (along > t.lo - (further ? REPLY_GAP : 0) && along < t.hi + (further ? 0 : REPLY_GAP)) along = t.hi + (further ? 0 : REPLY_GAP);
    return along;
  };
  const reached = { before: -Infinity, after: -Infinity, end: -Infinity };
  let straightIndex = 0;
  const set = (item: CanvasItem, along: number, across: number) => {
    item.x = vertical ? across : along;
    item.y = vertical ? along : across;
  };
  receivers.forEach(({ item, source }) => {
    const end = terminal.get(source);
    const intermediate = !folded && !end;
    const at = middle(stations.get(source)!);
    const before = intermediate && at.across < centre - 1;
    let through: number | undefined;
    if (intermediate) {
      const side = before ? 'before' : 'after';
      through = crossing(at, before, reached[side] + 24 + box.along / 2);
      set(item, through - box.along / 2, before ? -GAP - box.across : (vertical ? width : height) + GAP);
      reached[side] = through + box.along / 2;
      if (before && !vertical) frame.heading = Math.min(frame.heading ?? Infinity, through - 16);
    } else if (folded) {
      const offset = (straightIndex++ - (receivers.length - 1) / 2) * (box.across + 24);
      set(item, (vertical ? height : width) + GAP, centre + offset - box.across / 2);
    } else {
      const across = Math.max(reached.end + 24, at.across - box.across / 2);
      set(item, (vertical ? height : width) + GAP, across);
      reached.end = across + box.across;
    }
    nodes.push(item);
    const sending = byId.get(source)!;
    edges.push({ id: `${source}->${item.id}#external`, source: folded ? FLOW_FRAME : source, target: item.id, kind: 'calls',
      ...(sending.line === undefined ? {} : { line: sending }), waits: sending.handsOver !== true,
      ...(through === undefined ? {} : { deliverySide: before ? 0 : vertical ? width : height, deliveryAt: through, ...(before ? { deliveryBefore: true as const } : {}) }),
      ...(!folded && end ? { label: endLabel, insertAt: end.insertAt } : {}),
    });
  });
  return { nodes, edges, minimum };
}
