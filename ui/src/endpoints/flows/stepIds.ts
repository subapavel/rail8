/**
 * A step's id: 6 characters, a to z and 0 to 9, the first a letter; unique in its flow file and never changed. The editor
 * gives one to every step it adds, as the node's `StepIds` would.
 */

/** The form of a step id. */
export const STEP_ID = /^[a-z][a-z0-9]{5}$/;

const ALPHABET = 'abcdefghijklmnopqrstuvwxyz0123456789';
const LETTERS = 26;
const LENGTH = 6;

/** A source of draws: given a bound, a whole number from 0 below it. */
export type Draw = (bound: number) => number;

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** Whether `value` is a text of the form of a step id. */
export const isStepId = (value: unknown): value is string => typeof value === 'string' && STEP_ID.test(value);

/**
 * A new id that `taken`, the ids of the flow file, does not hold: 6 draws from `draw`, which is given the bound of each
 * draw and answers a whole number from 0 below it (26 for the first character, 36 for each other), drawn again while the
 * id made is taken.
 */
export function freshId(taken: ReadonlySet<string>, draw: Draw): string {
  for (;;) {
    let id = '';
    for (let i = 0; i < LENGTH; i++) {
      const bound = i === 0 ? LETTERS : ALPHABET.length;
      const n = draw(bound);
      if (!Number.isInteger(n) || n < 0 || n >= bound) throw new RangeError(`draw(${bound}) = ${n}`);
      id += ALPHABET[n];
    }
    if (!taken.has(id)) return id;
  }
}

/** A random whole number from 0 below `bound`, at most 256, from the browser's cryptographic source, every number as likely. */
export function randomDraw(bound: number): number {
  const byte = new Uint8Array(1);
  const below = 256 - (256 % bound);
  for (;;) {
    crypto.getRandomValues(byte);
    if (byte[0]! < below) return byte[0]! % bound;
  }
}

/**
 * The ids of the steps of the lists of `flow`, its own `steps` and each process's, walked in the order of the file: `taken`,
 * each id of the step id's form; `needing`, the places of the ids those steps need, in that order: the id of a step without
 * one, of one whose id is of another form, and, of two steps with one id, of the later. `needing` is empty when every step
 * has its own id.
 */
export function idsOf(flow: Record<string, unknown>): { taken: Set<string>; needing: (string | number)[][] } {
  const lists: string[][] = [];
  for (const key of Object.keys(flow)) {
    if (key === 'steps') lists.push(['steps']);
    if (key === 'processes' && isRecord(flow.processes)) for (const name of Object.keys(flow.processes)) lists.push(['processes', name, 'steps']);
  }
  const taken = new Set<string>();
  const needing: (string | number)[][] = [];
  for (const list of lists) {
    const items = list.reduce<unknown>((v, k) => (isRecord(v) ? v[k] : undefined), flow);
    if (!Array.isArray(items)) continue;
    items.forEach((item, i) => {
      if (!isRecord(item)) return;
      if (isStepId(item.id) && !taken.has(item.id)) taken.add(item.id);
      else needing.push([...list, i, 'id']);
    });
  }
  return { taken, needing };
}
