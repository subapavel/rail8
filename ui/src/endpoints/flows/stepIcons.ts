import destination from './icons/destination.svg?raw';
import end from './icons/end.svg?raw';
import extractKey from './icons/extract-key.svg?raw';
import filter from './icons/filter.svg?raw';
import jq from './icons/jq.svg?raw';
import mapping from './icons/mapping.svg?raw';
import otherStep from './icons/other-step.svg?raw';
import process from './icons/process.svg?raw';
import route from './icons/route.svg?raw';
import sendAsync from './icons/send-async.svg?raw';
import sendSync from './icons/send-sync.svg?raw';
import setProp from './icons/set-prop.svg?raw';
import split from './icons/split.svg?raw';
import validate from './icons/validate.svg?raw';
import xsd from './icons/xsd.svg?raw';
import xslt from './icons/xslt.svg?raw';

/**
 * The drawing of each kind of step the editor has one for, as SVG text, by the step's type or, for a node that is no
 * step, its kind. A send waits for its receiver's answer, so it shows the synchronous send.
 */
const icons: ReadonlyMap<string, string> = new Map(Object.entries({
  route, setProp, split, process, filter, extractKey, validate, mapping, xslt, jq, xsd, to: sendSync, destination, end,
}));

/**
 * The icon of a step of `type` as SVG text, drawn on a 24-unit grid in the colour of the text around it: its kind's
 * own, or the other step's for a type with none, such as a plugin's. A send that `handsOver` the message and goes on
 * at once shows the asynchronous send.
 */
export const stepIcon = (type: string, handsOver = false): string => (type === 'to' && handsOver ? sendAsync : icons.get(type) ?? otherStep);
