import type { Texts } from '../../language';
import { adapterTitle } from '../../adapterTitles';
import { ENGLISH } from '../componentTexts';
import { readFlow } from './flowYaml';
import type { FlowContext } from './types';
import { connectionLabel, connectionsOf, view } from './view';

/** The route of a flow by names: where its messages come from, its steps in the main line, and where they go. */
export interface Route {
  from: string[];
  steps: string[];
  to: string[];
}

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/**
 * The route of the flow file `text` in `context`, with the words of `texts`' language: the name of its sender; the
 * names of the steps of its main line, as the flow's picture names them; and the names of the receivers of every
 * `to` in the file, in the order they are written, each once. A connection is named by the systems of `context`. Null
 * when the file is no flow that can be drawn.
 */
export function routeOf(text: string, context: FlowContext, texts: Texts): Route | null {
  const drawn = view(text, context, texts);
  const read = readFlow(text);
  if (!drawn.readable || read.kind !== 'flow') return null;
  const named = read.value.schemaVersion === 2;
  const connections = connectionsOf(texts, context.systems);
  const adapterTexts = context.adapterTexts?.language === texts.language ? context.adapterTexts : ENGLISH;
  /**
   * The name of an end: its endpoint in schemaVersion 1; in schemaVersion 2 its connection by its system and its name
   * (else that the environment lacks it, or that it is not read), else, for a receiver, the title of the flow
   * its direct address calls, else its adapter's title.
   */
  const nameOf = (end: Record<string, unknown>, receives: boolean): string | undefined => {
    if (!named) return typeof end.endpoint === 'string' ? end.endpoint : undefined;
    if (typeof end.connection === 'string') return connectionLabel(texts, connections, context.systems, end.connection);
    const address = receives && end.adapter === 'direct' && isRecord(end.settings) ? end.settings.address : undefined;
    const called = address === undefined ? undefined : context.flows.find((f) => f.address === address);
    if (called !== undefined) return called.title ?? texts.t('flows.untitled');
    return typeof end.adapter === 'string' ? adapterTitle(texts, context.ingress?.names, adapterTexts, end.adapter) || undefined : undefined;
  };
  const sender = isRecord(read.value.from) ? nameOf(read.value.from, false) : undefined;
  // the main line's steps stand at ['steps', i]; a process's at ['processes', name, 'steps', i]
  const steps = drawn.nodes.filter((n) => n.kind === 'step' && n.path.length === 2).map((n) => n.label);
  const to = new Set<string>();
  const walk = (value: unknown) => {
    if (Array.isArray(value)) value.forEach(walk);
    if (!isRecord(value)) return;
    if (value.type === 'to') {
      const one = nameOf(value, true);
      if (one !== undefined) to.add(one);
      if (!named && isRecord(value.endpoints)) for (const e of Object.values(value.endpoints)) if (typeof e === 'string') to.add(e);
    }
    Object.values(value).forEach(walk);
  };
  walk(read.value.steps);
  walk(read.value.processes);
  return { from: sender === undefined ? [] : [sender], steps, to: [...to] };
}
