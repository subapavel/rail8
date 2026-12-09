import type { Path } from './types';

/**
 * The ways of a route, as the node reads them: a `route` without a `prop` holds ways, each a list of steps that a message
 * takes when the way's `when` holds, in `routes`, and the way it takes when none holds, in `otherwise`.
 */

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** Calls and ways lie inside each other at most this deep. */
export const MAX_NESTING = 8;

/** The most ways a route holds in its `routes`. */
export const MAX_WAYS = 64;

/** Whether `step` is a route that holds ways: a route without a `prop`. */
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
