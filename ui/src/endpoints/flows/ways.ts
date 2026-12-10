import type { Path } from './types';

/**
 * The ways of a route, as the node reads them: a `route` holds ways, each a list of steps that a message takes when the
 * way's `when` holds, in `routes`, and the way it takes when none holds, in `otherwise`. A route with a `prop` is of a
 * form that no longer exists: it holds no ways, and the node refuses it.
 */

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** Calls and ways lie inside each other at most this deep. */
export const MAX_NESTING = 8;

/** The most ways a route holds in its `routes`. */
export const MAX_WAYS = 64;

/** Whether `step` is a route that holds ways: one without a `prop`, which every route but one of the gone form is. */
export const holdsWays = (step: Record<string, unknown>): boolean => step.type === 'route' && (step.prop === undefined || step.prop === null);

/** One way of a route: where it stands in the file, what the file holds there, and whether it is one with a `when`. */
export interface Way {
  path: Path;
  value: unknown;
  conditioned: boolean;
}

/**
 * The ways of the route `step` at `at`, in the order of the file: each entry of its `routes` when that is a list, then its
 * `otherwise` when that is a mapping. A route that holds no ways has none.
 */
export function waysOf(step: Record<string, unknown>, at: Path): Way[] {
  if (!holdsWays(step)) return [];
  const ways: Way[] = Array.isArray(step.routes) ? step.routes.map((value, i) => ({ path: [...at, 'routes', i], value, conditioned: true })) : [];
  if (isRecord(step.otherwise)) ways.push({ path: [...at, 'otherwise'], value: step.otherwise, conditioned: false });
  return ways;
}

/** The most code points of a cut condition, its `…` counted. */
const MAX_CUT = 100;

/**
 * `condition` as it names a way without a name: each run of spaces, tabs, carriage returns and line feeds becomes one space
 * and the ends are trimmed; a result longer than 100 code points becomes its first 99 code points followed by `…`, which never
 * splits a surrogate pair.
 */
export function cutCondition(condition: string): string {
  const points = Array.from(condition.replace(/[ \t\r\n]+/g, ' ').replace(/^ | $/g, ''));
  return points.length <= MAX_CUT ? points.join('') : `${points.slice(0, MAX_CUT - 1).join('')}…`;
}
