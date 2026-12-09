import type { Texts } from '../../language';
import { titleRule } from '../../titles';
import type { Op } from './edit';
import { freshId, randomDraw, type Draw } from './stepIds';
import type { FlowView, Path } from './types';
import { holdsWays, MAX_WAYS } from './ways';

/**
 * "Turn into branches": a route with a prop whose decision the send right after it acts on, by that prop, becomes a router
 * with branches. Each rule becomes a branch with its condition and, as its only step, a send to the receiver its value chose;
 * the otherwise likewise; the route's prop and the send go. Each branch and each new send gets a new id, so none of them takes
 * the id of the send, which chose its receiver for each message. Each branch is named after the value its rule set, and its
 * send after it too, unless another step of the file already has that name.
 */

/** The turn of a route into branches when it is offered: the operations, with new ids from a draw; else why it is not. */
export type BranchesOffer = { turn: (draw?: Draw) => Op[] } | { why: string };

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

const startsWith = (path: Path, prefix: Path) => prefix.length <= path.length && prefix.every((s, i) => path[i] === s);

const samePath = (a: Path, b: Path) => a.length === b.length && startsWith(a, b);

const valueAt = (value: unknown, path: Path) =>
  path.reduce<unknown>((v, k) => (typeof k === 'number' ? (Array.isArray(v) ? v[k] : undefined) : isRecord(v) ? v[k] : undefined), value);

/** The option by which a step of each type names a prop: a route sets it, a send by prop reads it, a key's step sets it. */
const NAMES_A_PROP: Readonly<Record<string, string>> = { route: 'prop', to: 'byProp', extractKey: 'key' };

/** `value` when it is a name a step can have, else undefined. */
const nameOf = (value: unknown) => (typeof value === 'string' && titleRule(value) === null ? value : undefined);

/** A send to `endpoint` with the id `id` and the name `name`, which keeps the other keys of the send by prop `send` but its name. */
function sendTo(send: Record<string, unknown>, id: string, name: string | undefined, endpoint: string): Record<string, unknown> {
  const value: Record<string, unknown> = { type: 'to', id, ...(name === undefined ? {} : { name }), endpoint };
  for (const [k, v] of Object.entries(send)) if (!Object.hasOwn(value, k) && !['name', 'byProp', 'endpoints'].includes(k)) value[k] = v;
  return value;
}

/**
 * Whether the step at `at` of `flow`, drawn as `view`, turns into branches, in the words of `texts`; null when it is no
 * route with a prop. It does when the step right after it in its list is a send by that prop, neither has a problem (such as
 * a value the route sets that the send has no receiver for), it has at most as many rules as a router holds branches, and no
 * other step of the file names the prop.
 */
export function branchesOffer(view: FlowView, flow: Record<string, unknown>, at: Path, { t }: Texts): BranchesOffer | null {
  const route = valueAt(flow, at);
  if (!isRecord(route) || route.type !== 'route' || holdsWays(route)) return null;
  const prop = String(route.prop);
  const index = at.at(-1);
  if (typeof index !== 'number') return null;
  const sendAt = [...at.slice(0, -1), index + 1];
  const send = valueAt(flow, sendAt);
  if (!isRecord(send) || send.type !== 'to' || send.byProp !== route.prop) return { why: t('flows.turn.noSend') };
  if (view.problems.some((p) => p.warning !== true && (startsWith(p.path, at) || startsWith(p.path, sendAt)))) return { why: t('flows.turn.problems') };
  const rules = route.routes as Record<string, unknown>[];
  if (rules.length > MAX_WAYS) return { why: t('flows.turn.most', { max: MAX_WAYS, count: rules.length }) };
  // the view finds a problem in a value the send has no receiver for
  const receivers = send.endpoints as Record<string, string>;
  const other = view.nodes.find(
    (n) => n.kind === 'step' && !samePath(n.path, at) && !samePath(n.path, sendAt) && n.type !== undefined && n.form?.values[NAMES_A_PROP[n.type] ?? ''] === route.prop,
  );
  if (other !== undefined) return { why: t('flows.turn.named', { step: other.label, prop }) };
  return {
    turn: (draw: Draw = randomDraw) => {
      const taken = new Set(view.ids ?? []);
      const fresh = () => {
        const id = freshId(taken, draw);
        taken.add(id);
        return id;
      };
      // the names of the steps that stay, which no new send takes
      const names = new Set(view.nodes.filter((n) => n.kind === 'step' && !n.defaultName && !samePath(n.path, sendAt)).map((n) => n.label));
      const sendName = (name: string | undefined) => {
        if (name === undefined || names.has(name)) return undefined;
        names.add(name);
        return name;
      };
      const ops: Op[] = [{ op: 'remove', path: [...at, 'prop'] }];
      if (Object.hasOwn(route, 'retryable')) ops.push({ op: 'remove', path: [...at, 'retryable'] });
      rules.forEach((rule, i) => {
        // the rule's own keys keep their place, the value it set goes, and the branch's id and steps follow them
        const way: Record<string, unknown> = Object.fromEntries(Object.entries(rule).filter(([k]) => k !== 'set'));
        const name = nameOf(rule.set);
        if (name !== undefined) way.name = name;
        way.id = fresh();
        way.steps = [sendTo(send, fresh(), sendName(name), receivers[rule.set as string]!)];
        ops.push({ op: 'replace', path: [...at, 'routes', i], value: way });
      });
      if (route.otherwise !== undefined) {
        const name = nameOf(route.otherwise);
        const id = fresh();
        const steps = [sendTo(send, fresh(), sendName(name), receivers[route.otherwise as string]!)];
        ops.push({ op: 'replace', path: [...at, 'otherwise'], value: { ...(name === undefined ? {} : { name }), id, steps } });
      }
      ops.push({ op: 'remove', path: sendAt });
      return ops;
    },
  };
}
