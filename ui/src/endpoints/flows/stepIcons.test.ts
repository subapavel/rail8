import { expect, it } from 'vitest';
import { stepIcon } from './stepIcons';

const files = import.meta.glob<string>('./icons/*.svg', { query: '?raw', import: 'default', eager: true });
const drawing = (name: string) => files[`./icons/${name}.svg`];

/** How every icon of the set opens: the grid, no fill, and one stroke in the colour of the text around it. */
const OPENING = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">';

/** The types of the built-in steps and the kinds of the nodes that are no step. */
const KINDS = ['route', 'setProp', 'split', 'process', 'filter', 'extractKey', 'validate', 'mapping', 'xslt', 'jq', 'xsd', 'to', 'destination', 'end'];

it('draws every icon of the set on one grid, with one stroke, in the colour around it', () => {
  expect(Object.keys(files)).toContain('./icons/route.svg');
  for (const [path, svg] of Object.entries(files)) {
    expect(svg.startsWith(OPENING), path).toBe(true);
    // No shape paints itself: a colour, a fill or a stroke of its own would break the set.
    expect(svg.slice(OPENING.length), path).not.toMatch(/fill|stroke|style|class|colou?r|#/);
  }
});

it('gives every kind of step an icon of its own', () => {
  const drawn = KINDS.map((kind) => stepIcon(kind));
  expect(new Set(drawn).size).toBe(KINDS.length);
  expect(drawn).not.toContain(drawing('other-step'));
  for (const svg of drawn) expect(Object.values(files)).toContain(svg);
});

it('shows a send as the synchronous send, and one that hands the message over as the asynchronous send', () => {
  expect(stepIcon('to')).toBe(drawing('send-sync'));
  expect(stepIcon('to', true)).toBe(drawing('send-async'));
  expect(stepIcon('filter', true)).toBe(drawing('filter'));
});

it('gives a type with no icon of its own the other step’s', () => {
  for (const type of ['sample-plugin-step', 'constructor', 'toString', '']) expect(stepIcon(type), type).toBe(drawing('other-step'));
});
