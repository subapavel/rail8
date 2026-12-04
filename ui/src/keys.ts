import type { Texts } from './language';

/**
 * The parts of the keys the node names flows and connections by, so that a screen can show each by its names and their
 * relations instead of the key that joins them.
 */

/** A flow key, `<package>/<flow>`, as the flow's name and its package's; null for a key of another shape. */
export function flowParts(key: string): { name: string; package: string } | null {
  const segments = key.split('/');
  return segments.length === 2 ? { name: segments[1]!, package: segments[0]! } : null;
}

/**
 * A connection key, `<system>/<connection>` or `<partner>/<system>/<connection>`, as the connection's name, its
 * system's and the system's partner's when it has one; null for a key of another shape.
 */
export function connectionParts(key: string): { name: string; system: string; partner?: string } | null {
  const segments = key.split('/');
  if (segments.length === 2) return { name: segments[1]!, system: segments[0]! };
  if (segments.length === 3) return { name: segments[2]!, system: segments[1]!, partner: segments[0]! };
  return null;
}

/** A flow by its name and its package, such as "orders in demo"; a key of another shape as it is. */
export function flowWords({ t }: Texts, key: string): string {
  const flow = flowParts(key);
  return flow === null ? key : t('messages.flowIn', flow);
}
