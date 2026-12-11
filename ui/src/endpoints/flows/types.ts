import type { FlowContext as ServedContext } from '../files/flowFiles';
import type { ReceiveMode, RetryCondition } from '../api';
import type { NodeIngress } from '../inbound';
import type { ComponentTexts } from '../componentTexts';
import type { AdapterNames } from '../../adapterTitles';
import type { ComponentForms, SettingsDescription, SettingsField } from '../settings';
import type { Label } from '../../language';
import type { Op } from './edit';

/** Where a value stands in the file: `['steps', 2, 'xpath']`. */
export type Path = readonly (string | number)[];

/** The step types the node serves from its modules and plugins, or why they could not be read. */
export type ServedSteps = { type: string; configSchema: unknown }[] | { missing: string };

/**
 * A system of the node's environment as `GET /admin/systems` lists it, as far as a flow names it: its key, its name and
 * its party's, and its connections, each with its key, its name, the adapter it is of and, when the node tells it, its
 * state in the environment (`set`, `mocked`, `stopped` or `missing`). A name is null for an object the environment does
 * not hold.
 */
export interface ServedSystem {
  key: string;
  name: string | null;
  party: { key: string; name: string } | null;
  connections: { key: string; name: string | null; adapter: string; state?: string }[];
}

/** The systems of the node's environment with their connections, or why they could not be read. */
export type ServedSystems = ServedSystem[] | { missing: string };

/** The names of the expression languages the node's modules and plugins bring, sorted, or why they could not be read. */
export type ServedLanguages = string[] | { missing: string };

/**
 * What a flow refers to, from the development server (`endpoints`, `flows`, `partial`) and the node (`steps`, `ingress`,
 * `systems`). The endpoints are those of the flow's package; `address` is an endpoint's own, `overlaid` says an environment
 * changes it, and `addressIn` what each such environment sets it to. The flows are those of the working folder, `address`
 * the one their inbound `direct` endpoint serves. `partial` says the working folder was not read whole, so that what is
 * not found may still exist. `ingress`, when the node could be asked, is where the node takes requests; `systems`, once
 * asked for, the systems whose connections a flow of schemaVersion 2 names; `adapterTexts`, once asked for, the
 * translations of the adapters' texts into the UI's language; `languages`, once asked for, the expression languages the
 * node has.
 */
export type FlowContext = Omit<ServedContext, 'partial'> & {
  partial?: boolean;
  steps: ServedSteps | undefined;
  ingress?: FlowIngress;
  systems?: ServedSystems;
  languages?: ServedLanguages;
  adapterTexts?: ComponentTexts;
};

/**
 * Where the node takes requests: its environment, its advertised origin, and the HTTP prefix of each scheme that has one;
 * how each component the node names takes messages, null for one that does not tell (it does not receive in rounds); and
 * the components that receive (`in`) and that send (`out`), each sorted by scheme, how each component names itself, the
 * settings each describes and the retry conditions a send with each may list, by scheme, when the node was asked for
 * them; a component the node does not tell the conditions of has none listed.
 */
export interface FlowIngress extends NodeIngress {
  prefixes: Record<string, string>;
  modes: Record<string, ReceiveMode | null>;
  adapters?: { in: string[]; out: string[] };
  names?: AdapterNames;
  forms?: Record<string, ComponentForms>;
  retryOn?: Record<string, RetryCondition[]>;
}

/**
 * A field of a step's form: an endpoint's kinds of field, and lists and maps, shown as tables. `emptyAllowed` takes empty
 * text as a value; `reference` marks a field that names an endpoint of the package, a process of the flow, an
 * expression language of the node or a key that a step of the flow extracts. The `offers` of a map's key are values
 * offered as a key is typed, and its `none` says why none is offered.
 */
export type StepField =
  | ValueField
  | (Omit<SettingsField, 'type'> & { type: 'list'; item: StepField[] })
  | (Omit<SettingsField, 'type'> & { type: 'map'; key: { pattern?: string; offers?: string[]; none?: string }; value: StepField });

/**
 * A field that holds one value: an endpoint's kinds of field, or `raw` for a value of any shape. `hidden` marks a field
 * that is checked but never shown or changed in the form. `pick` marks a choice of an object by its name, searchable:
 * `none` says why there is none to choose, and `loading` that the objects are still being read. `choiceNotes` holds, by
 * value, a line shown under a choice's label in the list. `patternText` says in words what a text must look like, said
 * in place of its pattern when it does not match. `offer` marks a text whose values come from the flow but are not all
 * known to it: `values` are offered as it is typed, and `none` says why none is offered. `refusedChoices` holds, by value,
 * why a choice is listed but cannot be chosen.
 */
export type ValueField = Omit<SettingsField, 'type'> & {
  type: 'text' | 'secret' | 'integer' | 'boolean' | 'choice' | 'raw';
  emptyAllowed?: boolean;
  patternText?: Label;
  reference?: 'endpoint' | 'process' | 'language' | 'key';
  hidden?: true;
  pick?: { none?: string; loading?: true };
  offer?: { values: string[]; none?: string };
  choiceNotes?: Record<string, string>;
  refusedChoices?: Record<string, string>;
  /** The operations that go with choosing a value, beyond setting the field, by that value, such as a send's list of faults retried. */
  alsoChanges?: Readonly<Record<string, Op[]>>;
};

/** A step's settings description: an endpoint's, whose fields may also be lists and maps. */
export interface StepSettings extends Omit<SettingsDescription, 'fields'> {
  fields: StepField[];
}

/** The form of one step: where it stands, its description, and its keys as the file holds them. */
export interface StepForm {
  path: Path;
  settings: StepSettings;
  values: Record<string, unknown>;
  /** Why the step has no description of its own, and is shown in a raw editor. */
  missing?: string;
  /** The keys of the adapter's settings at `path` that no field of its form describes, shown in a raw editor of their own. */
  strays?: { path: Path; values: Record<string, unknown> };
  /**
   * A send's `retryOn`, shown as chips: the conditions every adapter it may send with offers, labelled in the UI's
   * language, and the list in a few words. Absent while those are not known, and when the list cannot be shown as chips.
   */
  retry?: { offered: RetryCondition[]; summary: string };
}

/** One finding in the flow: where it is and what is wrong; a warning is something that may still be right. */
export interface FlowProblem {
  path: Path;
  message: string;
  warning?: true;
  /** The problem is with the key of the map entry at `path`, not with its value. */
  entryKey?: true;
}

/** A node of the picture. Its id is its path as a JSON Pointer, with a suffix for a node drawn beside that path. */
export interface FlowNode {
  id: string;
  /**
   * `pass` is the point the straight edge of an empty way of a route passes through, in that way's column, as long as the
   * fork; `join` is the point the columns of a route's ways meet at, before the step after the route.
   */
  kind: 'from' | 'step' | 'destination' | 'flow' | 'end' | 'pass' | 'join' | 'lane' | 'group';
  path: Path;
  /** At most 8 of the paths its runs have in a message's history, the ids of its calls and its own: 'k3f9x2'; 'm8q1ab/q81mzc'. */
  runsAs: string[];
  /** How many paths it runs under. */
  runs: number;
  type?: string;
  /** What people read: the step's name, else the process a call calls, else its kind. */
  label: string;
  /** True when the step has no name of its own. */
  defaultName: boolean;
  detail?: string;
  /** What the picture shows above the step: the prop a send by prop goes by and the expression that sets it. */
  above?: string;
  /**
   * The connection a receiver of schemaVersion 2 names, as people read it: its system and its name, else that the
   * environment lacks it, or, while the connections are not read, that it is not read.
   */
  connection?: string;
  /** The adapter a receiver of schemaVersion 2 sends with, by the name people call it. */
  adapter?: string;
  /** The adapter of the sender, or of a send, of schemaVersion 2, drawn as the line between the flow and that system. */
  line?: AdapterLine;
  /**
   * True for a send that hands the message over and goes on at once: a call of a flow whose delivery mode is not `sync`.
   * Every other send waits for its partner, and goes on with the reply where the adapter gives one.
   */
  handsOver?: true;
  /** A file of the working folder the node links to. */
  opens?: { flow: string } | { endpoint: string };
  x: number;
  y: number;
  width: number;
  height: number;
  /** The lane or frame the node is drawn in. */
  parent?: string;
  form?: StepForm;
  /** Why an edit would be refused on this node. */
  locked?: string;
}

/**
 * The adapter of a sender or a send, as the line between the flow and its system shows it: the adapter by the name people
 * call it, while the file names one; the places in the file the line holds (the sender's `from`; a send's adapter,
 * connection, settings and largest reply); and the form of those keys, whose fields the form of the step or of the flow
 * keeps hidden.
 */
export interface AdapterLine {
  adapter?: string;
  /** The name of the system at a send's end of the line when no connection or address names it. */
  system?: string;
  at: Path[];
  form: StepForm;
}

/** An edge of the picture; its kind tells what a message does there. */
export interface FlowEdge {
  id: string;
  source: string;
  target: string;
  kind: 'next' | 'choice' | 'join' | 'ends' | 'each' | 'process' | 'calls';
  label?: string;
  /** Where a step dropped on this edge is added. */
  insertAt?: Path;
}

/** What the diagram draws. When the file cannot be drawn, problems describe what prevented it from opening. */
export interface FlowView {
  readable: boolean;
  nodes: FlowNode[];
  edges: FlowEdge[];
  problems: FlowProblem[];
  /** The form of the flow's own settings, at the path [], when the flow is drawn. */
  settings?: StepForm;
  /** Why the editor shows the flow read-only, when it does: a schemaVersion other than 1, or a list of steps on one line. */
  readOnly?: string;
  /** The ids the steps of the file have, of the form of one, when the flow is drawn. */
  ids?: ReadonlySet<string>;
}
