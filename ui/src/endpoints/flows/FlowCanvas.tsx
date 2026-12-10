import {
  AimOutlined, ApiOutlined, ApartmentOutlined, DeleteOutlined, DownOutlined, EditOutlined, EllipsisOutlined,
  ExclamationCircleOutlined, FlagOutlined, ImportOutlined,
  LockOutlined, PlusCircleOutlined, PlusOutlined, RightOutlined, StopOutlined, WarningOutlined, ZoomInOutlined, ZoomOutOutlined,
} from '@ant-design/icons';
import {
  Background, BaseEdge, EdgeLabelRenderer, getBezierPath, getViewportForBounds, Handle, MarkerType, NodeResizeControl, Panel,
  Position, ReactFlow, useReactFlow, useViewport, type Edge, type EdgeProps, type Node, type NodeChange, type NodeProps,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { Button, Dropdown, Space, type MenuProps } from 'antd';
import { memo, useCallback, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useText } from '../../language';
import { canvasGraph, canvasStructure, FLOW_FRAME, JOIN_CLEAR, JOIN_STRAIGHT, REPLY_GAP, TILE, type CanvasEdge, type CanvasItem, type Point, type Size } from './canvasGraph';
import { simulationRange, type SimulationRange } from './simulationRange';
import type { FlowEdge, FlowNode, FlowProblem, FlowView, Path } from './types';
import { insertPlace } from './ops';
import { stepIcon } from './stepIcons';
import { onLine, pointer } from './view';
import './FlowCanvas.css';

export interface FlowCanvasProps {
  view: FlowView;
  selected: string | null;
  onSelect: (node: FlowNode) => void;
  /** Told the sender or the send whose adapter line, or the system at its end, is chosen. */
  onSelectLine?: (node: FlowNode) => void;
  onInsert?: (at: Path) => void;
  onRemove?: (node: FlowNode) => void;
  onFlowSelect?: () => void;
  onRangeChange?: (range: SimulationRange | null) => void;
  title?: string;
  description?: string;
  direction?: 'horizontal' | 'vertical';
  /** Advances when the inspector asks to reveal a location, including a repeated search result. */
  inspectSequence?: number;
  inspectTarget?: string;
  layoutRevision?: number;
  /** Marks steps by the pointer of their path: added ones with the success token, changed or moved ones with the warning token. */
  marks?: ReadonlyMap<string, 'added' | 'changed'>;
}

const flowTitle = (value: unknown) => (typeof value === 'string' && value.trim() !== '' ? value : undefined);

export const selectionOf = (node: FlowNode) => node.kind === 'lane' ? node.id : pointer(node.path);

/** What `selected` holds while the adapter line of the sender or the send `node` is chosen. */
export const lineSelectionOf = (node: FlowNode) => `${pointer(node.path)}#line`;

type Station = Node<{
  item: CanvasItem; vertical: boolean; active: boolean; problems: FlowProblem[]; select: () => void; selectLine?: () => void; change?: 'added' | 'changed';
}, 'station'>;
type Frame = Node<{
  title: string; description: string; count: number; folded: boolean; vertical: boolean; size: Size; minimum: Size;
  /** How far from the frame's left edge its title and description may reach. */
  heading?: number;
  toggle: () => void; inspect?: () => void; resize: (size: Size) => void;
  /** Reports the height a folded frame needs for its title and description. */
  fit: (height: number) => void;
}, 'frame'>;
type CanvasNode = Station | Frame;

/**
 * The handles of a node; a step's side line, to a process or where it ends a message, runs clear of its name (`named`):
 * from below the name, or level with the step's lower edge when the name stands beside it.
 */
function Handles({ vertical, entry, named }: { vertical: boolean; entry?: Point; named?: boolean }) {
  return <>
    <Handle type="target" position={vertical ? Position.Top : Position.Left} isConnectable={false} />
    <Handle type="source" position={vertical ? Position.Bottom : Position.Right} isConnectable={false}
      style={entry && { left: entry.x, top: entry.y, transform: 'translate(-50%, -50%)' }} />
    <Handle id="side" type="target" position={vertical ? Position.Left : Position.Top} isConnectable={false}
      style={named && vertical ? { top: '100%' } : undefined} />
    <Handle id="side" type="source" position={vertical ? Position.Right : Position.Bottom} isConnectable={false}
      style={named ? vertical ? { top: '100%' } : { bottom: -CAPTION } : undefined} />
  </>;
}

const FrameNode = memo(function FrameNode({ data }: NodeProps<Frame>) {
  const { t } = useText();
  const { title, description, count, folded, size, minimum, resize, fit } = data;
  const header = useRef<HTMLElement>(null);
  useLayoutEffect(() => {
    if (!folded) return;
    const el = header.current!;
    const frame = el.parentElement!;
    const measure = () => fit(el.offsetHeight + frame.offsetHeight - frame.clientHeight);
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, [folded, fit]);
  return <section className={`flow-boundary${folded ? ' folded' : ''}`} aria-label={t('flows.canvas.frame', { title })}>
    <Handles vertical={data.vertical} />
    <header ref={header} className={['flow-boundary-header', 'nodrag', 'nopan'].join(' ')}
      style={data.heading === undefined ? undefined : { paddingRight: size.width - data.heading }}>
      <Button size="small" type="text" aria-label={t(folded ? 'flows.canvas.expand' : 'flows.canvas.collapse')} aria-expanded={!folded}
        icon={folded ? <RightOutlined /> : <DownOutlined />} onClick={data.toggle} />
      <div>
        <div className="flow-boundary-title">
          <Button type="text" size="small" aria-label={t('flows.inspector.label')} title={t('flows.inspector.label')} icon={<ApartmentOutlined />} onClick={data.inspect}><span className="flow-boundary-name" title={title}>{title}</span></Button>
          <span>{t('flows.canvas.steps', { count })}</span>
        </div>
        {description && <p title={description}>{description}</p>}
      </div>
    </header>
    {!folded && <NodeResizeControl position="bottom-right" className="flow-size-grip" minWidth={minimum.width} minHeight={minimum.height}
      maxWidth={Math.max(12000, minimum.width)} maxHeight={Math.max(12000, minimum.height)} onResize={(_, next) => resize(next)}>
      <button type="button" aria-label={t('flows.canvas.resize')} title={t('flows.canvas.resize.hint')} onKeyDown={event => {
        const delta: Record<string, Point> = { ArrowRight: { x: 24, y: 0 }, ArrowLeft: { x: -24, y: 0 }, ArrowDown: { x: 0, y: 24 }, ArrowUp: { x: 0, y: -24 } };
        const change = delta[event.key];
        if (!change) return;
        event.preventDefault();
        event.stopPropagation();
        resize({
          width: Math.max(minimum.width, Math.min(12000, size.width + change.x)),
          height: Math.max(minimum.height, Math.min(12000, size.height + change.y)),
        });
      }}>◢</button>
    </NodeResizeControl>}
  </section>;
});

const StationNode = memo(function StationNode({ data }: NodeProps<Station>) {
  const { t } = useText();
  const { item, active, vertical, problems, select, change } = data;
  const original = item.original!;
  const system = item.role === 'sender' || item.role === 'receiver';
  const error = problems.some(p => !p.warning);
  const type = original.type ?? original.kind;
  const marks = <span className="flow-station-marks">
    {problems.length > 0 && (error ? <ExclamationCircleOutlined className="error" title={problems.map(p => p.message).join('\n')} />
      : <WarningOutlined className="warning" title={problems.map(p => p.message).join('\n')} />)}
    {original.locked && <LockOutlined title={original.locked} />}
    {change === 'added' && <PlusCircleOutlined className="added" title={t('flows.change.status', { status: 'added' })} />}
    {change === 'changed' && <EditOutlined className="changed" title={t('flows.change.status', { status: 'changed' })} />}
  </span>;
  // the line of an empty way: the wire drawn on between its two handles, no tile; and the point the ways join at
  if (original.kind === 'pass') return <div className={`flow-pass${vertical ? ' vertical' : ''}`}><Handles vertical={vertical} /></div>;
  if (original.kind === 'join') return <div className="flow-join"><Handles vertical={vertical} /></div>;
  if (item.role === 'group') return <div className="flow-inner-frame"><Handles vertical={vertical} entry={item.entry} />
    {original.kind === 'lane' ? <Button type="text" size="small" onClick={select}>{item.label}</Button> : <span>{item.label}</span>}
  </div>;
  // a send's line to its receiver leaves straight across the line of the flow: after it clear of the step's name, from
  // below the name, or from the step's lower corner when the name stands beside it; before it from the step's other
  // side; a receiver before the frame takes the line on its far side
  const sends = !system && (original.type === 'to' || original.kind === 'destination');
  return <div className={`flow-station ${vertical ? 'vertical' : ''}`}>
    <Handles vertical={vertical} named={!system} />
    {sends && <Handle id="delivery" type="source" position={vertical ? Position.Right : Position.Bottom}
      style={vertical ? { top: '100%' } : { bottom: -CAPTION }} isConnectable={false} />}
    {sends && <Handle id="delivery-before" type="source" position={vertical ? Position.Left : Position.Top} isConnectable={false} />}
    {item.role === 'receiver' && <Handle id="delivered" type="target" position={vertical ? Position.Right : Position.Bottom} isConnectable={false} />}
    {system ? <Button className={`flow-participant ${item.role}`} onClick={data.selectLine ?? select} aria-label={t('flows.canvas.inspect', { label: item.label })} aria-pressed={active}>
      <span>{item.role === 'sender' ? <ImportOutlined /> : <ApiOutlined />}{t(item.role === 'sender' ? 'flows.canvas.sender' : 'flows.canvas.receiver')}</span>
      <strong title={item.label}>{item.label}</strong>
      {item.detail && <small title={item.detail}>{item.detail}</small>}
      {marks}
    </Button> : <Button className="flow-tile" data-type={type} data-change={change} aria-pressed={active} aria-label={t('flows.canvas.inspect', { label: item.label })}
      title={[item.label, original.detail, original.form?.retry?.summary].filter(Boolean).join('\n')} onClick={select}>
      <span aria-hidden className="flow-step-icon" dangerouslySetInnerHTML={{ __html: stepIcon(type, original.handsOver) }} /><span className="flow-caption">{item.label}</span>{marks}
    </Button>}
    {!system && original.above !== undefined && <small className="flow-above" title={original.above}>{original.above}</small>}
  </div>;
});

type Boundary = 'start' | 'end';
type Action = Edge<{
  edge: CanvasEdge; target: CanvasItem; starts: boolean; ends: boolean; vertical: boolean; mark?: (boundary: Boundary) => void;
  insert?: () => void; place?: string; remove?: () => void;
  line?: { node: FlowNode; active: boolean; problems: FlowProblem[]; select: () => void };
}, 'action'>;

/**
 * The adapter on a line between the flow and a system: its name as a button that chooses the line, in the error or warning
 * colour with the problems of its settings, saying whether the send waits for the reply.
 */
function LineLabel({ line, edge, place }: { line: NonNullable<Action['data']>['line'] & object; edge: CanvasEdge; place: string }) {
  const { t } = useText();
  const { node, active, problems, select } = line;
  const adapter = node.line?.adapter ?? t('flows.canvas.line.none');
  const error = problems.some(p => !p.warning);
  const waits = edge.waits === undefined ? undefined : t(edge.waits ? 'flows.view.waits' : 'flows.view.handsOver');
  const marked = problems.length === 0 ? [] : [error ? 'error' : 'warning'];
  return <Button size="small" className={['flow-line-label', 'nodrag', 'nopan', ...marked].join(' ')} data-edge={edge.id}
    style={{ transform: place }} aria-pressed={active}
    aria-label={t(node.kind === 'from' ? 'flows.canvas.line.sender' : 'flows.canvas.line.receiver', { adapter })}
    title={[adapter, waits].filter(Boolean).join('\n')} onClick={select}>
    {adapter}
    {problems.length > 0 && (error ? <ExclamationCircleOutlined title={problems.map(p => p.message).join('\n')} />
      : <WarningOutlined title={problems.map(p => p.message).join('\n')} />)}
  </Button>;
}

/**
 * A line of straight segments at right angles, moved `shift` to the same side of each segment: the corners of the line
 * without the repeated ones and those that turn nowhere, each moved off both its segments.
 */
function beside(corners: Point[], shift: number): Point[] {
  const kept = corners.filter((p, i) => i === 0 || p.x !== corners[i - 1]!.x || p.y !== corners[i - 1]!.y)
    .filter((p, i, all) => i === 0 || i === all.length - 1 || (all[i - 1]!.x === p.x) !== (p.x === all[i + 1]!.x));
  const side = (a: Point, b: Point) => ({ x: Math.sign(b.y - a.y), y: -Math.sign(b.x - a.x) });
  return kept.map((p, i) => {
    const into = i > 0 ? side(kept[i - 1]!, p) : { x: 0, y: 0 };
    const out = i < kept.length - 1 ? side(p, kept[i + 1]!) : { x: 0, y: 0 };
    return { x: p.x + shift * (into.x + out.x), y: p.y + shift * (into.y + out.y) };
  });
}

const ActionEdge = memo(function ActionEdge(props: EdgeProps<Action>) {
  const { t } = useText();
  const { edge, target, starts, ends, mark, insert, place, remove, vertical, line } = props.data!;
  const { sourceX, sourceY, targetX, targetY } = props;
  // A line to a receiver beyond the frame leaves the step clear of its name and of its marks, turns once in the step's own
  // row to where it crosses the other rows (`deliveryAt`), and runs straight out to the receiver standing there. The reply
  // of a send that waits for one runs back beside it, on the same side of every segment, so the two never meet.
  const outside = edge.deliverySide === undefined ? 0 : edge.deliverySide + (edge.deliveryBefore ? -36 : 36);
  const delivery = (shift: number) => {
    const away = edge.deliveryBefore ? -16 : 0;
    const at = edge.deliveryAt ?? (vertical ? sourceY : sourceX);
    const corners = vertical
      ? [{ x: sourceX, y: sourceY }, { x: sourceX + away, y: sourceY }, { x: sourceX + away, y: at }, { x: outside, y: at }, { x: outside, y: targetY }, { x: targetX, y: targetY }]
      : [{ x: sourceX, y: sourceY }, { x: sourceX, y: sourceY + away }, { x: at, y: sourceY + away }, { x: at, y: outside }, { x: targetX, y: outside }, { x: targetX, y: targetY }];
    return beside(corners, shift).map((p, i) => `${i === 0 ? 'M' : 'L'}${p.x},${p.y}`).join(' ');
  };
  let [path, x, y] = getBezierPath(props);
  // a way's line from the router turns into the way's row first and runs straight in it to the way; its line to where the
  // ways join runs straight in its row first, then turns to meet the others: the turns lie apart from the buttons
  const atStart = edge.kind === 'join';
  if (atStart) {
    const turn = vertical ? { x: sourceX, y: sourceY + JOIN_STRAIGHT } : { x: sourceX + JOIN_STRAIGHT, y: sourceY };
    path = `M${sourceX},${sourceY} L${turn.x},${turn.y} ${getBezierPath({ ...props, sourceX: turn.x, sourceY: turn.y })[0].replace(/^M/, 'L')}`;
  } else if (edge.kind === 'choice') {
    const turn = vertical ? { x: targetX, y: targetY - JOIN_STRAIGHT } : { x: targetX - JOIN_STRAIGHT, y: targetY };
    path = `${getBezierPath({ ...props, targetX: turn.x, targetY: turn.y })[0]} L${targetX},${targetY}`;
  }
  const across = vertical ? { x: REPLY_GAP, y: 0 } : { x: 0, y: REPLY_GAP };
  let reply = edge.waits ? getBezierPath({ ...props, sourceX: sourceX + across.x, sourceY: sourceY + across.y, targetX: targetX + across.x, targetY: targetY + across.y })[0] : undefined;
  // The adapter's name sits at the system's end of its line, clear of the buttons on the line and of its reply.
  const sender = edge.line?.kind === 'from';
  let labelAt = vertical
    ? sender ? `translate(-100%, 0) translate(${sourceX - 14}px, ${sourceY + 6}px)` : `translate(-100%, -100%) translate(${targetX - 14}px, ${targetY - 14}px)`
    : sender ? `translate(0, -100%) translate(${sourceX + 6}px, ${sourceY - 14}px)` : `translate(-100%, 0) translate(${targetX - 14}px, ${targetY + 14}px)`;
  if (edge.deliverySide !== undefined) {
    path = delivery(0);
    if (edge.waits) reply = delivery(REPLY_GAP);
    x = vertical ? (outside + targetX) / 2 : targetX;
    y = vertical ? targetY : (outside + targetY) / 2;
    labelAt = vertical
      ? `translate(${edge.deliveryBefore ? '-100%' : '0'}, -100%) translate(${targetX + (edge.deliveryBefore ? -14 : 14)}px, ${targetY - 6}px)`
      : `translate(0, ${edge.deliveryBefore ? '0' : '-100%'}) translate(${targetX + 6}px, ${targetY + (edge.deliveryBefore ? 14 : -14)}px)`;
  }
  // a way's label and buttons stand at the end of its line, in the way's own row, clear of the other ways leaving the router;
  // the buttons of a way's line to where the ways join stand on its straight start, past the room a line to a receiver
  // crosses it in, clear of the other ways meeting there
  const atEnd = edge.kind === 'choice';
  const actionsAt = atEnd
    ? vertical ? `translate(-50%, -100%) translate(${targetX}px, ${targetY - 8}px)` : `translate(-100%, -50%) translate(${targetX - 8}px, ${targetY}px)`
    : atStart
      ? vertical ? `translate(-50%, 0) translate(${sourceX}px, ${sourceY + JOIN_CLEAR}px)` : `translate(0, -50%) translate(${sourceX + JOIN_CLEAR}px, ${sourceY}px)`
      : `translate(-50%, -50%) translate(${x}px, ${y}px)`;
  const actionLabel = t('flows.canvas.actions', { label: target.label });
  const markerTitle = t(starts && ends ? 'flows.canvas.marked.both' : starts ? 'flows.canvas.marked.start' : 'flows.canvas.marked.end', { label: target.label });
  const items: MenuProps['items'] = [
    ...(insert ? [{ key: 'insert', label: t('flows.canvas.insert'), icon: <PlusOutlined aria-hidden />, onClick: insert }] : []),
    ...(mark ? [
      { key: 'start', label: t(starts ? 'flows.canvas.start.clear' : 'flows.canvas.start.set'), icon: <FlagOutlined aria-hidden />, onClick: () => mark('start') },
      { key: 'end', label: t(ends ? 'flows.canvas.end.clear' : 'flows.canvas.end.set'), icon: <StopOutlined aria-hidden />, onClick: () => mark('end') },
    ] : []),
    ...(remove ? [{ key: 'remove', label: t('flows.canvas.delete', { label: target.label }), danger: true, icon: <DeleteOutlined aria-hidden />, onClick: remove }] : []),
  ];
  return <>
    <BaseEdge id={props.id} path={path} markerEnd={props.markerEnd} style={props.style} />
    {reply !== undefined && <BaseEdge className="flow-reply" path={reply} markerStart={props.markerStart} />}
    <EdgeLabelRenderer>
      {line && <LineLabel line={line} edge={edge} place={labelAt} />}
      <div className={['flow-connection-actions', 'nodrag', 'nopan', ...(vertical ? ['vertical'] : []), ...(atEnd ? ['at-end'] : [])].join(' ')} data-edge={props.id}
        style={{ transform: actionsAt }}>
        {edge.label && <span className="flow-branch-label" title={edge.label}>{edge.label}</span>}
        {insert && edge.insertAt && <Button size="small" shape="circle" aria-label={t('flows.canvas.addAt', { place })}
          title={t('flows.canvas.insert')} icon={<PlusOutlined />} onClick={insert} />}
        {items.length > 0 && <Dropdown menu={{ items, 'aria-label': actionLabel }} trigger={['click']}>
          <Button size="small" shape="circle" className={starts || ends ? 'marked' : ''} aria-label={actionLabel}
            title={starts || ends ? markerTitle : actionLabel}
            icon={starts ? <FlagOutlined /> : ends ? <StopOutlined /> : <EllipsisOutlined />} />
        </Dropdown>}
      </div>
    </EdgeLabelRenderer>
  </>;
});

const nodeTypes = { station: StationNode, frame: FrameNode };
const edgeTypes = { action: ActionEdge };
const arrow = { type: MarkerType.ArrowClosed, width: 13, height: 13, color: 'var(--flow-wire)' };
/** How far below a step its name ends, drawn across. */
const CAPTION = 40;
const dashes: Partial<Record<FlowEdge['kind'], string>> = { process: '6 4', ends: '2 4' };

function Camera({ fit, manual }: { fit: () => void; manual: () => void }) {
  const { t } = useText();
  const { zoom } = useViewport();
  const { zoomIn, zoomOut } = useReactFlow();
  return <Panel position="bottom-right" className="flow-camera nodrag nopan">
    <Space.Compact>
      <Button size="small" type="text" aria-label={t('flows.canvas.zoomOut')} title={t('flows.canvas.zoomOut')} icon={<ZoomOutOutlined />} onClick={() => { manual(); void zoomOut(); }} />
      <span>{Math.round(zoom * 100)}%</span>
      <Button size="small" type="text" aria-label={t('flows.canvas.zoomIn')} title={t('flows.canvas.zoomIn')} icon={<ZoomInOutlined />} onClick={() => { manual(); void zoomIn(); }} />
      <Button size="small" type="text" aria-label={t('flows.canvas.fit')} title={t('flows.canvas.fit')} icon={<AimOutlined />} onClick={fit} />
    </Space.Compact>
  </Panel>;
}

/**
 * Displays the semantic graph. Fold, size, camera, station positions and simulation markers are local to the canvas;
 * the markers are offered only with `onRangeChange`.
 */
export function FlowCanvas({ view, selected, onSelect, onSelectLine, onInsert, onRemove, onFlowSelect, onRangeChange, title, description, direction, inspectSequence = 0, inspectTarget, layoutRevision = 0, marks }: FlowCanvasProps) {
  const texts = useText();
  const { t } = texts;
  const host = useRef<HTMLDivElement>(null);
  const [box, setBox] = useState({ width: 0, height: 0, visible: false });
  const [ready, setReady] = useState(false);
  const [foldedAt, setFoldedAt] = useState<number | null>(null);
  const folded = foldedAt === inspectSequence;
  const [clicked, setClicked] = useState<{ id: string; path: string; sequence: number } | null>(null);
  const [sizes, setSizes] = useState<Partial<Record<'horizontal' | 'vertical', Size>>>({});
  const [foldedHeight, setFoldedHeight] = useState<number>();
  const structure = useMemo(() => canvasStructure(view, layoutRevision), [view, layoutRevision]);
  const [markers, setMarkers] = useState<{ structure: string; start?: string; end?: string } | null>(null);
  type Positions = Partial<Record<'horizontal' | 'vertical', Record<string, Point>>>;
  const [moved, setMoved] = useState<{ structure: string; positions: Positions } | null>(null);
  const manual = useRef(false);
  const { setViewport, getViewport, setCenter } = useReactFlow();
  useLayoutEffect(() => {
    const el = host.current!;
    const measure = () => setBox(old => {
      if (!el.clientWidth || !el.clientHeight) return old.visible ? { ...old, visible: false } : old;
      return old.visible && old.width === el.clientWidth && old.height === el.clientHeight ? old : { width: el.clientWidth, height: el.clientHeight, visible: true };
    });
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(el);
    return () => observer.disconnect();
  }, []);
  const vertical = (box.width > 0 && box.width < 520) || direction === 'vertical';
  const axis = vertical ? 'vertical' : 'horizontal';
  const expanded = useMemo(() => canvasGraph(view, vertical, false, sizes[axis]), [view, vertical, sizes, axis]);
  const graph = useMemo(() => folded ? canvasGraph(view, vertical, true, foldedHeight === undefined ? undefined : { width: 0, height: foldedHeight }) : expanded,
    [view, vertical, folded, expanded, foldedHeight]);
  const start = expanded.edges.find(edge => edge.id === markers?.start && edge.insertAt);
  const end = expanded.edges.find(edge => edge.id === markers?.end && edge.insertAt);
  if (markers && (markers.structure !== structure || (markers.start && !start) || (markers.end && !end))) setMarkers(null);
  const range = useMemo(() => simulationRange(view, start?.insertAt, end?.insertAt), [view, start, end]);
  useLayoutEffect(() => { onRangeChange?.(range); }, [range, onRangeChange]);
  const byId = useMemo(() => new Map(graph.nodes.map(n => [n.id, n])), [graph]);
  const searched = inspectTarget ? byId.get(inspectTarget) : undefined;
  const activeId = clicked?.path === selected && clicked?.sequence === inspectSequence ? clicked.id
    : searched?.original && selectionOf(searched.original) === selected ? searched.id : selected;
  // a node's problems, but those of its adapter, which mark its line, and those of a step drawn inside it, such as a
  // step in a way of a router, which mark that step
  const problemsById = useMemo(() => {
    const holds = (n: FlowNode, p: FlowProblem) => n.path.every((s, i) => p.path[i] === s);
    const steps = view.nodes.filter(n => n.kind === 'step');
    const owner = new Map(view.problems.map(p => [p, steps.reduce<FlowNode | undefined>((inner, n) =>
      holds(n, p) && (inner === undefined || n.path.length > inner.path.length) ? n : inner, undefined)]));
    return new Map(view.nodes.map(n => [n.id, n.kind === 'lane' || n.kind === 'group' || n.kind === 'end' || n.kind === 'pass' || n.kind === 'join' ? [] :
      view.problems.filter(p => holds(n, p) && (n.kind !== 'step' || owner.get(p) === n) && !onLine(n, p)
        && !(n.kind === 'step' && p.path.length > n.path.length + 1 && p.path[n.path.length] === 'endpoints'))]));
  }, [view]);
  const positions = moved?.structure === structure ? moved.positions[axis] : undefined;
  const automaticNodes = useMemo<CanvasNode[]>(() => graph.nodes.map(item => {
    if (item.role === 'frame') return {
      id: item.id, type: 'frame', position: { x: 0, y: 0 }, width: item.width, height: item.height, draggable: false, zIndex: 0,
      data: { title: title ?? flowTitle(view.settings?.values.title) ?? t('flows.untitled'), description: description ?? String(view.settings?.values.description ?? ''),
        count: view.nodes.filter(n => n.kind === 'step').length, size: item, minimum: graph.minimum, vertical, folded,
        ...(item.heading === undefined ? {} : { heading: item.heading }),
        toggle: () => { manual.current = false; setFoldedAt(folded ? null : inspectSequence); }, inspect: onFlowSelect,
        resize: ({ width, height }) => { manual.current = true; setSizes(old => ({ ...old, [axis]: { width, height } })); },
        fit: setFoldedHeight,
      },
    };
    const original = item.original!;
    const parent = item.parentId && byId.get(item.parentId);
    const left = vertical ? 12 : 35;
    const top = parent && parent.id === FLOW_FRAME ? 65 : 34;
    const extent: [[number, number], [number, number]] | undefined = parent && item.role === 'station' ? [
      [left, top], [Math.max(left + TILE, parent.width - (vertical ? 113 : 35)), Math.max(top + TILE, parent.height - (vertical ? 12 : 38))],
    ] : undefined;
    const at = { x: item.x - (parent ? parent.x : 0), y: item.y - (parent ? parent.y : 0) };
    const problems = problemsById.get(original.id)!;
    const change = item.role === 'station' && original.kind === 'step' ? marks?.get(pointer(original.path)) : undefined;
    return { id: item.id, type: 'station', width: item.width, height: item.height, position: at, parentId: item.parentId, extent,
      draggable: item.role === 'station' && original.kind === 'step', zIndex: item.role === 'group' ? 0 : 2,
      data: { item, vertical, active: item.id === activeId, problems, ...(change === undefined ? {} : { change }), select: () => {
        setClicked({ id: item.id, path: selectionOf(original), sequence: inspectSequence });
        onSelect(original);
      }, ...(original.line !== undefined && onSelectLine !== undefined ? { selectLine: () => onSelectLine(original) } : {}) },
    };
  }), [graph, title, description, view, folded, inspectSequence, onFlowSelect, axis, byId, vertical, problemsById, activeId, onSelect, onSelectLine, marks, t]);
  const nodes = useMemo(() => positions ? automaticNodes.map(node => {
    const p = positions[node.id];
    if (!p || !Array.isArray(node.extent)) return node;
    const [min, max] = node.extent;
    return { ...node, position: {
      x: Math.max(min[0], Math.min(p.x, max[0] - TILE)), y: Math.max(min[1], Math.min(p.y, max[1] - TILE)),
    } };
  }) : automaticNodes, [automaticNodes, positions]);

  const edges = useMemo<Action[]>(() => {
    const places = new Set<string>();
    return graph.edges.map(edge => {
      const target = byId.get(edge.target)!;
      const side = edge.kind === 'process' || edge.kind === 'ends';
      const at = edge.insertAt;
      const insert = at && onInsert && !places.has(pointer(at)) ? () => onInsert(at) : undefined;
      if (at) places.add(pointer(at));
      const original = target.original;
      const remove = onRemove && target.role === 'station' && original?.kind === 'step' && !original.locked ? () => onRemove(original) : undefined;
      const lineOf = edge.line;
      const mark = at && onRangeChange ? (boundary: Boundary) => setMarkers(previous => ({
        ...previous, structure, [boundary]: previous?.[boundary] === edge.id ? undefined : edge.id,
      })) : undefined;
      return {
        id: edge.id, source: edge.source, target: edge.target, type: 'action',
        ...(original?.kind === 'pass' || original?.kind === 'join' ? {} : { markerEnd: arrow }), ...(edge.waits ? { markerStart: arrow } : {}), zIndex: 1,
        sourceHandle: edge.deliverySide !== undefined ? edge.deliveryBefore ? 'delivery-before' : 'delivery' : side ? 'side' : undefined,
        targetHandle: edge.deliveryBefore ? 'delivered' : side || edge.deliverySide !== undefined ? 'side' : undefined,
        style: { strokeDasharray: dashes[edge.kind] },
        data: { edge, target, vertical, insert, ...(insert && at ? { place: insertPlace(view, at, texts) } : {}), remove,
          starts: start?.id === edge.id, ends: end?.id === edge.id, mark,
          ...(lineOf === undefined || onSelectLine === undefined ? {} : { line: {
            node: lineOf, active: selected === lineSelectionOf(lineOf), problems: view.problems.filter(p => onLine(lineOf, p)), select: () => onSelectLine(lineOf),
          } }) },
      };
    });
  }, [graph, byId, onInsert, onRemove, onRangeChange, onSelectLine, selected, start, end, structure, vertical, view, texts]);
  const moveNodes = (changes: NodeChange<CanvasNode>[]) => {
    const changesAt: Record<string, Point> = {};
    for (const c of changes) if (c.type === 'position' && c.position) changesAt[c.id] = c.position;
    if (Object.keys(changesAt).length) setMoved(old => {
      const previous = old?.structure === structure ? old.positions : {};
      return { structure, positions: { ...previous, [axis]: { ...previous[axis], ...changesAt } } };
    });
  };
  const fit = useCallback(() => {
    if (!box.visible) return;
    const outer = graph.nodes.filter(n => !n.parentId);
    const x = Math.min(...outer.map(n => n.x));
    const y = Math.min(...outer.map(n => n.y));
    const width = Math.max(...outer.map(n => n.x + n.width)) - x;
    const height = Math.max(...outer.map(n => n.y + n.height)) - y;
    void setViewport(getViewportForBounds({ x, y, width, height }, box.width, box.height, 0.12, 1, 0.09));
  }, [box, graph, setViewport]);
  useLayoutEffect(() => { if (ready && !manual.current) fit(); }, [ready, fit]);
  const lastFocus = useRef({ selected, inspectSequence, structure });
  useLayoutEffect(() => {
    if (!ready || !box.visible) return;
    const previous = lastFocus.current;
    const requested = previous.inspectSequence !== inspectSequence;
    if (!requested && previous.selected === selected && previous.structure === structure) return;
    lastFocus.current = { selected, inspectSequence, structure };
    if (!manual.current && !requested) return;
    const n = byId.get((requested && inspectTarget) || selected || '');
    if (!n) return;
    const { x, y, zoom } = getViewport();
    const position = positions?.[n.id];
    const parent = n.parentId && byId.get(n.parentId);
    const cx = (position && parent ? parent.x + position.x : n.x) + n.width / 2;
    const cy = (position && parent ? parent.y + position.y : n.y) + n.height / 2;
    if (x + cx * zoom < 40 || x + cx * zoom > box.width - 40 || y + cy * zoom < 32 || y + cy * zoom > box.height - 32) {
      if (requested) manual.current = true;
      void setCenter(cx, cy, { zoom });
    }
  }, [ready, selected, structure, inspectSequence, inspectTarget, byId, box, getViewport, setCenter, positions]);
  return <div className="flow-map" ref={host}>
    {box.width > 0 && <ReactFlow<CanvasNode, Action> nodes={nodes} edges={edges} nodeTypes={nodeTypes} edgeTypes={edgeTypes}
      aria-label={t('flows.canvas.diagram')} nodesConnectable={false} elementsSelectable={false} nodesFocusable={false} edgesFocusable={false}
      onPaneClick={onFlowSelect} onNodesChange={moveNodes} onInit={() => setReady(true)} onMoveStart={event => { if (event) manual.current = true; }}
      minZoom={0.12} maxZoom={2} nodeDragThreshold={0} zoomOnDoubleClick={false} deleteKeyCode={null} zIndexMode="manual" attributionPosition="bottom-left">
      <Background gap={18} size={1} color="var(--ant-color-border)" />
      <Camera fit={() => { manual.current = false; fit(); }} manual={() => { manual.current = true; }} />
    </ReactFlow>}
  </div>;
}
