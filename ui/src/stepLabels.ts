import type { Texts } from './language';

/**
 * One element of a step's labels, as the node's admin API gives them from the outermost call of a local process to the
 * step: a step's or a call's, with its name, null when it has none, and its type, a call also naming the process it calls;
 * or a way of a router, with its name, which kind of way it is, and, for a way with a condition and no name, the condition
 * cut as the node cuts it.
 */
export type StepLabel = { name: string | null; type: string; process?: string } | { name: string | null; way: 'when' | 'otherwise'; when?: string };

/** The kinds of step whose name the UI's texts hold, by type. */
const KINDS = new Set(['route', 'setProp', 'filter', 'extractKey', 'validate', 'split', 'process', 'jq', 'mapping', 'xsd', 'xslt']);

/**
 * What kind of step a step of `type` is, in `texts`' language: a send names the adapter it sends with, by the name
 * people call it, when it sends with one; a type the UI has no words for, such as a plugin's, is its type.
 */
export function stepKind(texts: Texts, type: string, adapter?: string): string {
  if (type === 'to') return adapter === undefined ? texts.t('flows.kind.to') : texts.t('flows.kind.send', { adapter });
  return KINDS.has(type) ? texts.t(`flows.kind.${type}`) : type;
}

/**
 * One label as a screen shows it: its name, else the process an unnamed call calls, else the title of its type; a way's,
 * its name, else its condition, else the words for an otherwise; null for an unnamed step of a type the UI has no title
 * for, such as a plugin's, so a screen never shows a type's key.
 */
export function labelWords(texts: Texts, label: StepLabel): string | null {
  if (label.name !== null) return label.name;
  if ('way' in label) return label.when ?? texts.t('flows.field.route.otherwise');
  if (label.process !== undefined) return label.process;
  return label.type === 'to' || KINDS.has(label.type) ? stepKind(texts, label.type) : null;
}
