import { CaretRightOutlined, CheckCircleOutlined, DeleteOutlined, EditOutlined, PlusOutlined, ReloadOutlined, SaveOutlined, SearchOutlined, UndoOutlined } from '@ant-design/icons';
import { ReactFlowProvider } from '@xyflow/react';
import { Alert, App, Button, Collapse, Flex, Form, Input, Menu, Modal, Select, Spin, Tag, Tooltip, Typography } from 'antd';
import { useCallback, useEffect, useId, useMemo, useState, type KeyboardEvent, type ReactNode } from 'react';
import { DiscardDialog } from '../../DiscardDialog';
import type { ComponentTexts, TextBundle } from '../componentTexts';
import { useText } from '../../language';
import { ReadSpinner } from '../../ReadSpinner';
import type { UnsavedChanges } from '../../screens';
import { useWorkingFile } from '../../workingFiles';
import { FlowCanvas, lineSelectionOf } from './FlowCanvas';
import { FlowInspector, type InspectorView } from './FlowInspector';
import { FlowPanel, type PanelEdit } from './FlowPanel';
import { SimulationDialog } from './SimulationDialog';
import { FlowsError, type FlowsApi, type StoredFlow } from './api';
import { branchesOffer } from './branches';
import { canvasGraph } from './canvasGraph';
import { edit, EditRefused, follow, type Op } from './edit';
import { readFlow } from './flowYaml';
import { addProcess, addStep, callable, insertPlace, callOf, callsOf, copyStep, deleteProcess, deleteStep, listName, moveStep, moveToList, namedCall, renameProcess, repairIds, stepListsOf } from './ops';
import type { SimulationRange } from './simulationRange';
import { BUILT_IN, NAMED_TO } from './steps';
import type { FlowIngress, FlowNode, FlowProblem, Path, ServedSteps, ServedSystems } from './types';
import { onLine, pointer, problemPlace, view } from './view';
import { adapterTextsOf } from './adapterForm';
import { TabBreadcrumb } from '../../Page';
import './flow-editor.css';

/** The most texts undo goes back through. */
const MAX_UNDO = 100;

export interface FlowPictureProps {
  api: FlowsApi;
  /** The flow file's path in the working folder. */
  path: string;
  /** The step chosen once the flow is first drawn, by a path its runs have, `from` for the sender; none when absent. */
  step?: string;
  /** Given what chooses a step by a path as `step` gives one, kept in what is being edited, while the picture is shown, and null after. */
  chooser?: (choose: ((step: string) => void) | null) => void;
  /** Shows the endpoint file at this path in the component's form, read-only. */
  endpointForm: (path: string) => ReactNode;
  openEndpoint: (path: string) => void;
  openFlow: (path: string) => void;
  /** Creates the endpoint file at this path with this text, and fails when it exists. */
  createEndpoint: (path: string, text: string) => Promise<unknown>;
  /** The translations of the texts of the component of `scheme` into `language`: null when the node has none. */
  componentTexts: (scheme: string, language: string) => Promise<TextBundle | null>;
  /** Given what saves the flow while it has unsaved changes, so that its tab can save them before it closes, and null when it has none. */
  guardClose?: (changes: UnsavedChanges | null) => void;
}

type Result = { kind: 'reading' } | { kind: 'failed'; message: string } | { kind: 'read'; stored: StoredFlow };

/**
 * The working copy while the flow is edited: its text, the texts before its changes (the last at the end), and the key
 * of the field the last change changed.
 */
interface Work {
  text: string;
  undo: { text: string; movedStep: boolean }[];
  key: string | null;
}

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

/**
 * A flow file as a picture, with properties of the flow or the selected node below the canvas.
 * A file that cannot be drawn shows the problems that prevented the diagram from loading.
 *
 * It opens read-only, with `step` chosen and its properties shown when one is given, and chooses the step `chooser`'s
 * function is given later; Edit, when the file may be edited
 * and the flow is drawn, then Undo, Cancel, Check and Save. While it is edited, the button on an edge adds a step there,
 * or a call of another flow. The properties panel moves the step chosen within its list or to another, deletes it and changes its fields, renames and deletes the process of the lane chosen,
 * adds a process and changes the flow's own settings; and the canvas, while it has the focus, takes Delete, the up and
 * down arrows and Ctrl+Z (Cmd+Z). A call of a flow whose address no `direct` out endpoint of the package names creates
 * that endpoint file first, as a save of its own that Cancel leaves in place.
 * Each change is a new text from `edit`; undo goes back through the last 100. The selection follows its step through
 * every change, and is kept through an undo while its path is in the view. The problems are found again after each
 * change and never block Save, which a field holding text that cannot become a value does. Save sends the text with the
 * version it read; a file changed on disk since opens a dialog. Cancel with unsaved changes asks first; while there
 * are some, `guardClose` is given the flow's save, and the page asks before it unloads.
 */
export function FlowPicture({ api, path, step: first, chooser, endpointForm, openEndpoint, openFlow, createEndpoint, componentTexts, guardClose }: FlowPictureProps) {
  const texts = useText();
  const { t, rich, language } = texts;
  const [result, setResult] = useState<Result>({ kind: 'reading' });
  const [steps, setSteps] = useState<ServedSteps>();
  const [ingress, setIngress] = useState<FlowIngress>();
  const [systems, setSystems] = useState<ServedSystems>();
  const [adapterTexts, setAdapterTexts] = useState<ComponentTexts>();
  const [asked, setAsked] = useState(0);
  // the read that ended last: while a later one is under way, Edit waits, so a working copy always starts from the text it saves over
  const [readFor, setReadFor] = useState(-1);
  const [selected, setSelected] = useState<Path | null>(null);
  // whether the adapter line of the selected sender or send is chosen, rather than the node itself
  const [lineOpen, setLineOpen] = useState(false);
  const [searchTarget, setSearchTarget] = useState<{ id: string; sequence: number }>();
  const [inspector, setInspector] = useState<InspectorView>('minimized');
  // the step still to be chosen once the flow is drawn
  const [opening, setOpening] = useState(first);
  useEffect(() => {
    chooser?.(setOpening);
    return () => chooser?.(null);
  }, [chooser]);
  const [work, setWork] = useState<Work | null>(null);
  const [layoutRevision, setLayoutRevision] = useState(0);
  const [range, setRange] = useState<SimulationRange | null>(null);
  const [simulationOpen, setSimulationOpen] = useState(false);
  // a new generation remounts the controls that hold text of their own, so that text goes with the text it belonged to
  const [generation, setGeneration] = useState(0);
  const [invalid, setInvalid] = useState<ReadonlySet<string>>(new Set());
  // The invalid controls belong to the selected node's form.
  const [formShown, setFormShown] = useState<string | null>(null);
  const [refused, setRefused] = useState<string | null>(null);
  const [check, setCheck] = useState<FlowProblem[] | null>(null);
  const [adding, setAdding] = useState<Path | null>(null);
  // the name of the endpoint a call of a flow is creating, and why that failed
  const [calling, setCalling] = useState<string | null>(null);
  const [callFailure, setCallFailure] = useState<string | null>(null);
  // the new process asked for, and why it was refused
  const [newProcess, setNewProcess] = useState<{ name: string; type: string; refused?: string } | null>(null);
  const [saving, setSaving] = useState(false);
  const [saveFailure, setSaveFailure] = useState<string | null>(null);
  const [conflict, setConflict] = useState(false);
  const { notification } = App.useApp();
  const [showProblems, setShowProblems] = useState(false);
  const [discarding, setDiscarding] = useState(false);
  const ids = useId();
  const refresh = useCallback(() => setAsked((n) => n + 1), []);

  useEffect(() => {
    const controller = new AbortController();
    const { signal } = controller;
    api.read(path, signal).then(
      (stored) => {
        if (signal.aborted) return;
        setResult({ kind: 'read', stored });
        setReadFor(asked);
      },
      (error: unknown) => {
        if (signal.aborted) return;
        setResult({ kind: 'failed', message: messageOf(error) });
        setReadFor(asked);
      },
    );
    api.steps(signal).then(
      (types) => !signal.aborted && setSteps(types),
      (error: unknown) => !signal.aborted && setSteps({ missing: messageOf(error) }),
    );
    api.ingress(signal).then(
      (address) => !signal.aborted && setIngress(address),
      () => !signal.aborted && setIngress(undefined),
    );
    api.systems(signal).then((served) => !signal.aborted && setSystems(served));
    return () => controller.abort();
  }, [api, path, asked]);

  // the translations of the texts of each adapter that has a title or describes a flow form, in a language other than English
  useEffect(() => {
    let current = true;
    void adapterTextsOf(ingress, language, componentTexts).then((found) => current && found.language !== 'en' && setAdapterTexts(found));
    return () => {
      current = false;
    };
  }, [componentTexts, ingress, language]);

  const stored = result.kind === 'read' ? result.stored : null;
  const text = work?.text ?? stored?.file.text ?? '';
  const drawn = useMemo(() => {
    if (result.kind !== 'read') return null;
    const read = readFlow(text);
    const context = { ...result.stored.file.context, steps, ingress, systems, ...(adapterTexts === undefined ? {} : { adapterTexts }) };
    return { view: view(text, context, texts), value: read.kind === 'flow' ? read.value : {} };
  }, [result, text, steps, ingress, systems, adapterTexts, texts]);
  const searchable = useMemo(() => {
    if (!drawn?.view.readable) return [];
    return canvasGraph(drawn.view, false, false).nodes.flatMap((item) =>
      item.original && item.original.kind !== 'end' && item.original.kind !== 'pass' && item.original.kind !== 'join' && item.original.kind !== 'group' ? [{ value: item.id, label: item.label, path: item.original.path }] : [],
    );
  }, [drawn]);

  if (opening !== undefined && drawn !== null) {
    setOpening(undefined);
    const at = drawn.view.nodes.find((n) => (opening === 'from' ? n.kind === 'from' : n.kind === 'step' && n.runsAs.includes(opening)));
    const chosen = at === undefined ? undefined : searchable.find((option) => pointer(option.path) === pointer(at.path));
    if (chosen !== undefined) {
      setSelected(chosen.path);
      setLineOpen(false);
      setInspector((mode) => (mode === 'minimized' ? 'split' : mode));
      setSearchTarget((previous) => ({ id: chosen.value, sequence: (previous?.sequence ?? 0) + 1 }));
    }
  }

  const unsaved = work !== null && stored !== null && work.text !== stored.file.text;

  useEffect(() => {
    if (!unsaved) return undefined;
    const ask = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', ask);
    return () => window.removeEventListener('beforeunload', ask);
  }, [unsaved]);

  /** Saves the working copy: true once it is saved; false when it is not, and the picture says why. */
  const save = async (): Promise<boolean> => {
    if (work === null || stored === null) return false;
    setSaveFailure(null);
    if (invalid.size > 0) {
      setSaveFailure(t('flows.invalid'));
      return false;
    }
    setSaving(true);
    try {
      const next = await api.save(path, work.text, stored.etag);
      // editing goes on from the text saved, and undo still goes back through it
      setResult({ kind: 'read', stored: next });
      const named = drawn?.value.title;
      notification.success({
        key: path,
        title: t('flows.saved', { title: typeof named === 'string' && named.trim() !== '' ? named : t('flows.untitled') }),
        duration: 8,
        role: 'status',
        closable: { 'aria-label': t('endpoints.form.saved.dismiss') },
      });
      return true;
    } catch (error) {
      if (error instanceof FlowsError && error.status === 412) setConflict(true);
      else setSaveFailure(messageOf(error));
      return false;
    } finally {
      setSaving(false);
    }
  };

  // the save handed over is the one of the latest render, which knows the working copy as it is now
  useEffect(() => {
    if (!unsaved) return undefined;
    guardClose?.({ save });
    return () => guardClose?.(null);
  });

  const startAgain = () => {
    setGeneration((g) => g + 1);
    setInvalid(new Set());
    setRefused(null);
    setCheck(null);
  };

  const leaveEditing = () => {
    setDiscarding(false);
    setSaveFailure(null);
    if (unsaved && work?.undo.some(previous => previous.movedStep)) setLayoutRevision(r => r + 1);
    setWork(null);
    startAgain();
  };

  const reload = () => {
    setConflict(false);
    leaveEditing();
    refresh();
  };

  useWorkingFile(path, () => unsaved, reload);

  if (result.kind === 'reading') {
    return <ReadSpinner label={t('flows.reading')} />;
  }
  if (result.kind === 'failed' || drawn === null) {
    return <Alert type="error" showIcon title={t('flows.unread')} description={result.kind === 'failed' ? result.message : ''} />;
  }

  const { view: picture, value } = drawn;
  const file = result.stored.file;
  const errors = picture.problems.filter((p) => p.warning !== true).length;
  const warnings = picture.problems.length - errors;
  // the selection is kept while its path is in the view
  const node: FlowNode | null = selected === null ? null : (picture.nodes.find((n) => n.id === pointer(selected)) ?? null);
  if (selected !== null && node === null) setSelected(null);
  // the form of another node, or of the selected step at its new place, starts from the text: what the controls before
  // it held that could not become a value is gone with them
  if ((node?.id ?? null) !== formShown) {
    setFormShown(node?.id ?? null);
    if (invalid.size > 0) setInvalid(new Set());
  }
  const calls = node === null ? undefined : picture.nodes.find((n) => n.id === `${node.id}#calls`);
  const canEdit = file.editable && picture.readable && picture.readOnly === undefined;
  const title = typeof value.title === 'string' && value.title.trim() !== '' ? value.title : t('flows.untitled');
  const inspect = (at: Path | null, line = false) => {
    setSelected(at);
    setLineOpen(line);
    setInspector((mode) => mode === 'minimized' ? 'split' : mode);
  };
  // a sender of schemaVersion 2 is its adapter: the flow's own settings hold the rest
  const lineChosen = node?.line !== undefined && (lineOpen || node.kind === 'from');

  /**
   * Applies `ops`, or the operations `ops` builds, to the working copy; a change of the field `key` right after another
   * of it is undone with it.
   */
  const change = (build: Op[] | (() => Op[]), key: string | null = null): boolean => {
    if (work === null) return false;
    let next: string;
    let ops: Op[];
    try {
      ops = typeof build === 'function' ? build() : build;
      if (ops.length === 0) return false;
      next = edit(work.text, ...ops);
    } catch (failed) {
      if (!(failed instanceof EditRefused)) throw failed;
      setRefused(failed.message);
      return false;
    }
    setRefused(null);
    setCheck(null);
    if (selected !== null) setSelected(follow(selected, ops));
    if (next !== work.text) {
      const movedStep = ops.some(op => op.op === 'move' && picture.nodes.some(n => n.kind === 'step' && n.id === pointer(op.from)));
      const undo = key !== null && work.key === key ? work.undo : [...work.undo, { text: work.text, movedStep }].slice(-MAX_UNDO);
      if (movedStep) setLayoutRevision(r => r + 1);
      setWork({ text: next, undo, key });
    }
    return true;
  };

  /**
   * Starts editing the file: a step that has no id of its own, or has the id of a step before it in the file, gets a new
   * one first, as a change the person saves or undoes.
   */
  const startEditing = () => {
    let text = file.text;
    try {
      const ops = repairIds(value);
      if (ops.length > 0) text = edit(file.text, ...ops);
    } catch (failed) {
      if (!(failed instanceof EditRefused)) throw failed;
    }
    setWork({ text, undo: text === file.text ? [] : [{ text: file.text, movedStep: false }], key: null });
  };

  const undo = () => {
    const last = work?.undo.at(-1);
    if (work === null || last === undefined) return;
    if (last.movedStep) setLayoutRevision(r => r + 1);
    setWork({ text: last.text, undo: work.undo.slice(0, -1), key: null });
    startAgain();
  };

  // the step chosen, where it stands in its list, and how long that list is
  const step = node !== null && !lineChosen && node.kind === 'step' && typeof node.path.at(-1) === 'number' ? node : null;
  const index = step === null ? -1 : (step.path.at(-1) as number);
  const length =
    step === null ? 0 : picture.nodes.filter((n) => n.kind === 'step' && n.path.length === step.path.length && n.path.slice(0, -1).every((s, i) => step.path[i] === s)).length;
  const move = (by: -1 | 1) => {
    if (step !== null) change(moveStep(step.path, [...step.path.slice(0, -1), index + by]));
  };
  const removeStep = (target: FlowNode | null) => {
    if (target?.kind === 'step' && target.locked === undefined) change(deleteStep(target.path));
  };
  // the receiver of a send by prop chosen in the picture: its entry goes, and with the last entry the send; neither when
  // the editor does not change the send
  const sendOf = (n: FlowNode) => picture.nodes.find((s) => s.kind === 'step' && s.id === pointer(n.path.slice(0, -2)));
  const destination = node !== null && node.kind === 'destination' && node.locked === undefined && sendOf(node)?.locked === undefined ? node : null;
  // the line of a send chosen, by its receiver: the send goes; never the sender's line
  const lineSend = lineChosen && node.kind === 'step' && node.locked === undefined ? node : null;
  const remove = () => {
    if (lineSend !== null) return removeStep(lineSend);
    if (destination === null) return removeStep(step);
    const send = destination.path.slice(0, -2);
    const entries = picture.nodes.filter((n) => n.kind === 'destination' && n.path.length === destination.path.length && send.every((s, i) => n.path[i] === s));
    change(deleteStep(entries.length > 1 ? destination.path : send));
  };
  const removable = lineSend !== null || destination !== null || (step !== null && step.locked === undefined);
  const add = (type: string) => {
    const at = adding;
    setAdding(null);
    // a send opens its line: its adapter is chosen first
    if (at !== null && change(addStep(picture, at, type))) inspect(at, type === 'to');
  };
  // a call of the flow `called` at `adding`: in a flow of schemaVersion 2, a send to the address it serves; else through
  // an endpoint, whose file is created first when the package has none, and the context read again so that the picture
  // knows it
  const addCall = async (called: { id: string; address?: string }) => {
    const at = adding;
    if (at === null) return;
    if (value.schemaVersion === 2) {
      setAdding(null);
      if (change(addStep(picture, at, 'to', namedCall(called), NAMED_TO.fields.map((f) => f.name)))) inspect(at);
      return;
    }
    const call = callOf(file.context, path, called);
    if (call.create !== undefined) {
      const created = call.create.path;
      setCalling(call.endpoint);
      setCallFailure(null);
      try {
        await createEndpoint(created, call.create.text);
      } catch (error) {
        setCallFailure(t('flows.add.notCreated', { name: call.endpoint, reason: messageOf(error) }));
        setCalling(null);
        return;
      }
      try {
        const fresh = await api.read(path);
        setResult({ ...result, stored: { ...result.stored, file: { ...result.stored.file, context: fresh.file.context } } });
      } catch (error) {
        setCallFailure(t('flows.add.contextUnread', { name: call.endpoint, reason: messageOf(error) }));
        setCalling(null);
        return;
      }
      setCalling(null);
    }
    setAdding(null);
    if (change(addStep(picture, at, 'to', { endpoint: call.endpoint }))) inspect(at);
  };
  const flowsCalled = callable(file.context, path);
  const lane = node !== null && node.kind === 'lane' ? node : null;
  // the lists the chosen step can move to: neither its own nor one inside it, the steps of its own ways
  const lists = step === null ? [] : stepListsOf(picture).filter((l) => pointer(l) !== pointer(step.path.slice(0, -1)) && !step.path.every((part, i) => l[i] === part));
  const duplicate = () => {
    if (step === null || step.locked !== undefined) return;
    const ops = copyStep(picture.ids ?? new Set(), step.path, step.form?.values ?? {});
    if (change(ops)) inspect([...step.path.slice(0, -1), index + 1]);
  };
  // the route with a prop chosen turns into branches, or says why not; it stays chosen as the router it becomes
  const branches = step === null || step.locked !== undefined ? null : branchesOffer(picture, value, step.path, texts);
  const turn = () => {
    if (branches !== null && 'turn' in branches) change(() => branches.turn());
  };
  const createProcess = () => {
    if (newProcess === null) return;
    const name = newProcess.name;
    let ops: Op[];
    try {
      ops = addProcess(picture, value, name, newProcess.type);
    } catch (failed) {
      if (!(failed instanceof EditRefused)) throw failed;
      setNewProcess({ ...newProcess, refused: failed.message });
      return;
    }
    if (change(ops)) {
      setNewProcess(null);
      inspect(['processes', name, 'steps']);
    }
  };

  // the types a step can be added of: the built-in ones, then those the node serves
  const served = Array.isArray(steps) ? steps.map((s) => s.type).filter((type) => !Object.hasOwn(BUILT_IN, type)) : [];
  const addable = [...Object.keys(BUILT_IN).map((type) => ({ type, from: t('flows.add.builtIn') })), ...[...served].sort().map((type) => ({ type, from: t('flows.add.served') }))];

  const markInvalid = (key: string, bad: boolean) =>
    setInvalid((set) => {
      if (set.has(key) === bad) return set;
      const next = new Set(set);
      if (bad) next.add(key);
      else next.delete(key);
      return next;
    });

  const panelEdit: PanelEdit | undefined =
    work === null
      ? undefined
      : {
          change,
          invalid: markInvalid,
          move,
          remove,
          up: index > 0,
          down: index >= 0 && index < length - 1,
          duplicate,
          branches,
          turn,
          ids: picture.ids ?? new Set(),
          lists: lists.map((l) => ({ path: l, label: listName(picture, l, texts) })),
          moveTo: (list) => {
            if (step !== null) change(moveToList(picture, step.path, list));
          },
          renameProcess: (from, to) => {
            if (change(() => renameProcess(picture, value, from, to))) inspect(['processes', to, 'steps']);
          },
          deleteProcess: (name) => change(deleteProcess(value, name)),
          addProcess: () => setNewProcess({ name: '', type: addable[0]?.type ?? 'to' }),
          generation,
        };

  /** The canvas's keys, while it has the focus and the flow is edited: never those typed into a field. */
  const onKey = (event: KeyboardEvent<HTMLDivElement>) => {
    const target = event.target as HTMLElement;
    if (work === null || event.defaultPrevented || !event.currentTarget.contains(target)) return;
    const control = target.closest('button, input, textarea, select, [contenteditable="true"], [role="menu"], [role="menuitem"]');
    if (control && !control.matches('.react-flow__node button[aria-pressed="true"]')) return;
    if ((event.ctrlKey || event.metaKey) && !event.shiftKey && event.key.toLowerCase() === 'z') {
      event.preventDefault();
      undo();
    } else if (removable && (event.key === 'Delete' || event.key === 'Backspace')) {
      event.preventDefault();
      event.currentTarget.focus({ preventScroll: true });
      remove();
    } else if (step !== null && (event.key === 'ArrowUp' || event.key === 'ArrowDown')) {
      event.preventDefault();
      if (event.key === 'ArrowUp' ? index > 0 : index < length - 1) {
        // The old button remains at its file path when the selected step moves to another one.
        event.currentTarget.focus({ preventScroll: true });
        move(event.key === 'ArrowUp' ? -1 : 1);
      }
    }
  };

  const header = (
    <div className="rail8-flow-header">
      <div className="rail8-flow-document">
        <div className="rail8-flow-name">
          <TabBreadcrumb last={title} />
          <Typography.Title level={1}>{title}</Typography.Title>
        </div>
        {!canEdit && <Tag>{t('endpoints.readOnly')}</Tag>}
        {errors > 0 && <Tag color="error">{t('flows.problems', { count: errors })}</Tag>}
        {warnings > 0 && <Tag color="warning">{t('flows.warnings', { count: warnings })}</Tag>}
        <Flex className="rail8-flow-actions" wrap gap={4} align="center">
          {work !== null ? (
            <>
              <Button size="small" type="text" onClick={() => (unsaved ? setDiscarding(true) : leaveEditing())}>
                {t('frame.cancel')}
              </Button>
              <Button size="small" icon={<CheckCircleOutlined aria-hidden />} onClick={() => setCheck(picture.problems)}>
                {t('endpoints.form.check')}
              </Button>
              <Button size="small" type="primary" icon={<SaveOutlined aria-hidden />} disabled={!unsaved || saving || invalid.size > 0} loading={saving} onClick={() => void save()}>
                {t('endpoints.form.save')}
              </Button>
            </>
          ) : (
            <>
              <Button size="small" type="text" icon={<ReloadOutlined aria-hidden />} onClick={refresh}>
                {t('endpoints.refresh')}
              </Button>
              {canEdit && (
                <Button size="small" type="primary" icon={<EditOutlined aria-hidden />} disabled={steps === undefined || readFor !== asked} onClick={startEditing}>
                  {t('endpoints.form.edit')}
                </Button>
              )}
            </>
          )}
        </Flex>
      </div>
      {file.editable && picture.readable && picture.readOnly !== undefined && <Alert type="info" showIcon title={t('flows.readOnly', { reason: picture.readOnly })} />}
      {refused !== null && (
        <Alert type="error" showIcon title={t('flows.refused')} description={refused} closable={{ 'aria-label': t('flows.refused.dismiss'), onClose: () => setRefused(null) }} />
      )}
      {check !== null && (
        <Alert
          showIcon
          type={check.length > 0 ? 'warning' : 'success'}
          role="status"
          title={t(check.length > 0 ? 'endpoints.form.check.issues' : 'endpoints.form.check.passed')}
          closable={{ 'aria-label': t('endpoints.form.check.dismiss'), onClose: () => setCheck(null) }}
          description={
            <>
              {check.length > 0 && (
                <ul aria-label={t('endpoints.form.check.list')}>
                  {check.map((p, i) => (
                    <li key={i}>
                      {problemPlace(picture, p.path, texts)}: {p.message}
                    </li>
                  ))}
                </ul>
              )}
              <p>{t('flows.check.again')}</p>
            </>
          }
        />
      )}
      {saveFailure !== null && <Alert type="error" showIcon title={t('endpoints.form.notSaved')} description={saveFailure} />}
      {picture.problems.length > 0 && (
        <Collapse
          size="small"
          activeKey={!picture.readable || showProblems ? ['problems'] : []}
          onChange={(keys) => setShowProblems(keys.includes('problems'))}
          items={[
            {
              key: 'problems',
              label: t(!picture.readable || showProblems ? 'flows.problems.hide' : 'flows.problems.show'),
              children: (
                <Flex vertical>
                  {picture.problems.map((p, i) => (
                    <Typography.Text key={i} type={p.warning === true ? 'warning' : 'danger'}>
                      {problemPlace(picture, p.path, texts)}: {p.message}
                    </Typography.Text>
                  ))}
                </Flex>
              ),
            },
          ]}
        />
      )}
    </div>
  );

  if (!picture.readable) {
    return (
      <div className="rail8-flow-editor rail8-flow-unavailable">
        {header}
        <Alert type="warning" showIcon title={t('flows.undrawn')} description={t('flows.undrawn.hint')} />
      </div>
    );
  }

  const insertionPoint = (): Path => {
    if (step !== null) return [...step.path.slice(0, -1), index + 1];
    if (node?.kind === 'from') return ['steps', 0];
    const next = node && picture.edges.find((edge) => edge.source === node.id && edge.insertAt);
    if (next?.insertAt) return next.insertAt;
    const list = lane?.path ?? ['steps'];
    return [...list, picture.nodes.filter((n) => n.kind === 'step' && pointer(n.path.slice(0, -1)) === pointer(list)).length];
  };

  return (
    <div className="rail8-flow-editor">
      {header}
      <div className="rail8-flow-tools" role="toolbar" aria-label={t('flows.tools')}>
        <Select
          size="small"
          className="rail8-flow-find"
          aria-label={t('flows.find')}
          placeholder={t('flows.find')}
          value={null}
          showSearch={{ optionFilterProp: 'label' }}
          suffix={<SearchOutlined aria-hidden />}
          options={searchable}
          onChange={(id: string) => {
            const chosen = searchable.find((option) => option.value === id);
            if (chosen) {
              inspect(chosen.path);
              setSearchTarget((previous) => ({ id, sequence: (previous?.sequence ?? 0) + 1 }));
            }
          }}
        />
        <Tooltip title={t(range ? 'flows.simulation.open.hint' : 'flows.simulation.open.unset')}>
          <Button size="small" aria-label={t('flows.simulation.open')} icon={<CaretRightOutlined aria-hidden />} disabled={!range} onClick={() => setSimulationOpen(true)} />
        </Tooltip>
        {work !== null && (
          <>
            <span className="rail8-flow-rule" />
            <Button size="small" type="primary" icon={<PlusOutlined aria-hidden />} onClick={() => setAdding(insertionPoint())}>
              {t('flows.add')}
            </Button>
            <Tooltip title={t('flows.deleteSelected')}>
              <Button size="small" type="text" aria-label={t('flows.deleteSelected')} icon={<DeleteOutlined aria-hidden />} disabled={!removable} onClick={remove} />
            </Tooltip>
            <Tooltip title={t('flows.undo.hint')}>
              <Button size="small" type="text" aria-label={t('flows.undo')} icon={<UndoOutlined aria-hidden />} disabled={!work.undo.length} onClick={undo} />
            </Tooltip>
          </>
        )}
      </div>
      <FlowInspector
        mode={inspector}
        setMode={setInspector}
        selection={lineChosen ? (node!.line!.adapter ?? t('flows.canvas.line.none')) : (node?.label ?? title)}
        onFlowSelect={node === null ? undefined : () => inspect(null)}
        canvas={
          <div className="rail8-flow-graph" data-testid="flow-canvas" inert={inspector === 'maximized'} tabIndex={-1} onKeyDown={onKey}>
            <ReactFlowProvider>
              <FlowCanvas
                view={picture}
                selected={selected === null ? null : lineChosen ? lineSelectionOf(node!) : pointer(selected)}
                inspectTarget={searchTarget?.id}
                inspectSequence={searchTarget?.sequence}
                layoutRevision={layoutRevision}
                onRangeChange={setRange}
                title={title}
                {...(typeof value.description === 'string' ? { description: value.description } : {})}
                onFlowSelect={() => inspect(null)}
                onSelect={(n) => inspect(n.path)}
                onSelectLine={(n) => inspect(n.path, true)}
                {...(work === null ? {} : { onInsert: setAdding, onRemove: removeStep })}
              />
            </ReactFlowProvider>
          </div>
        }
      >
        <FlowPanel
          title={title}
          place={(at) => problemPlace(picture, at, texts)}
          {...(picture.settings === undefined ? {} : { settings: picture.settings })}
          node={node}
          line={lineChosen}
          {...(calls === undefined ? {} : { calls })}
          {...(lane === null ? {} : { laneCalls: callsOf(picture, lane.label) })}
          problems={lineChosen ? picture.problems.filter((p) => onLine(node!, p)) : picture.problems.filter((p) => !picture.nodes.some((n) => onLine(n, p)))}
          endpointForm={endpointForm}
          openEndpoint={openEndpoint}
          openFlow={openFlow}
          {...(panelEdit === undefined ? {} : { edit: panelEdit })}
        />
      </FlowInspector>
      <SimulationDialog open={simulationOpen && range !== null} onClose={() => setSimulationOpen(false)}
        startLabel={range?.steps[0]?.label ?? ''} endLabel={range?.steps.at(-1)?.label ?? ''} stepCount={range?.steps.length ?? 0} />
      <Modal
        open={adding !== null}
        title={t('flows.add.title')}
        footer={null}
        onCancel={() => {
          if (calling === null) {
            setAdding(null);
            setCallFailure(null);
          }
        }}
      >
        {adding !== null && <p>{insertPlace(picture, adding, texts)}</p>}
        <Flex vertical gap="middle">
          <Menu
            aria-label={t('flows.add.types')}
            selectable={false}
            onClick={({ key }) => add(key)}
            items={addable.map(({ type, from }) => ({
              key: type,
              disabled: calling !== null,
              label: (
                <>
                  {type} <Typography.Text type="secondary">{from}</Typography.Text>
                </>
              ),
            }))}
          />
          {flowsCalled.length > 0 && (
            <>
              <Typography.Title level={5}>{t('flows.add.call')}</Typography.Title>
              <Menu
                aria-label={t('flows.add.flows')}
                selectable={false}
                onClick={({ key }) => {
                  const called = flowsCalled.find((f) => f.path === key);
                  if (called !== undefined) void addCall(called);
                }}
                items={flowsCalled.map((f) => ({
                  key: f.path,
                  disabled: calling !== null,
                  label: (
                    <>
                      {f.title ?? t('flows.untitled')} <Typography.Text type="secondary">{t('flows.add.serves', { address: f.address ?? '' })}</Typography.Text>
                    </>
                  ),
                }))}
              />
            </>
          )}
          {calling !== null && (
            <Flex gap="small">
              <Spin aria-label={t('flows.add.creatingEndpoint', { name: calling })} /> {t('flows.add.creatingEndpoint', { name: calling })}
            </Flex>
          )}
          {callFailure !== null && <Alert type="error" showIcon title={t('flows.add.callFailed')} description={callFailure} />}
        </Flex>
      </Modal>
      <Modal
        open={newProcess !== null}
        title={t('flows.panel.addProcess')}
        okText={t('flows.process.add')}
        okButtonProps={{ htmlType: 'submit', form: `${ids}-process-form`, disabled: !newProcess?.name }}
        onCancel={() => setNewProcess(null)}
      >
        <p>{t('flows.process.hint')}</p>
        <Form layout="vertical" id={`${ids}-process-form`} onFinish={createProcess}>
          <Form.Item label={t('flows.panel.name')} required htmlFor={`${ids}-process-name`} validateStatus={newProcess?.refused === undefined ? undefined : 'error'} help={newProcess?.refused}>
            <Input
              id={`${ids}-process-name`}
              aria-label={t('flows.panel.name')}
              required
              value={newProcess?.name ?? ''}
              onChange={({ target: { value: name } }) => setNewProcess((p) => (p === null ? p : { name, type: p.type }))}
            />
          </Form.Item>
          <Form.Item label={t('flows.process.first')} htmlFor={`${ids}-process-type`}>
            <Select
              virtual={false}
              id={`${ids}-process-type`}
              aria-label={t('flows.process.first')}
              value={newProcess?.type ?? ''}
              options={addable.map(({ type }) => ({ value: type, label: type }))}
              onChange={(type) => setNewProcess((p) => (p === null ? p : { ...p, type }))}
            />
          </Form.Item>
        </Form>
      </Modal>
      <DiscardDialog
        isOpen={discarding}
        name={title}
        onDiscard={leaveEditing}
        onKeepEditing={() => setDiscarding(false)}
      />
      <Modal open={conflict} title={t('endpoints.conflict')} okText={t('endpoints.conflict.reload')} cancelText={t('frame.discard.keep')} onOk={reload} onCancel={() => setConflict(false)}>
        <p>{rich('endpoints.conflict.hint', { name: title, strong: (chunks) => <strong>{chunks}</strong> })}</p>
      </Modal>
    </div>
  );
}
