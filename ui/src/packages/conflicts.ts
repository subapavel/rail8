import { flowChanges, type StepChange } from '../endpoints/flows/changes';
import type { Kind } from './api';

/** What one side of a pull did to a file since the two sides parted: changed it, added it or deleted it. */
export type SideChange = 'modified' | 'added' | 'deleted';

/**
 * A file both sides of a pull changed, each in its own way: its path, which is never shown, its kind and the name it is
 * shown by, the folder it lies in within its package, what each side did, and its three texts: as the two sides last
 * shared it (`base`), as mine has it and as theirs has it, each null where that side has no file. A binary file has
 * its sizes in place of texts. `differences`, when given, are the differences its kind found, one choice each.
 */
export interface ConflictFile {
  path: string;
  kind: Kind;
  name: string;
  folder: string;
  mine: SideChange;
  theirs: SideChange;
  base: string | null;
  mineText: string | null;
  theirsText: string | null;
  binary?: { mine: number | null; theirs: number | null };
  differences?: Difference[];
}

/** A file only one side changed, which the pull takes as that side has it without asking. */
export interface TakenFile {
  path: string;
  kind: Kind;
  name: string;
  folder: string;
  from: 'mine' | 'theirs';
}

/**
 * What a pull that git cannot merge by itself found, while it changed nothing in the working copy: the commits of each
 * side since they parted, the remote's branch, the files both changed and the files only one changed.
 */
export interface PullConflicts {
  mine: { commits: number };
  theirs: { branch: string; commits: number; authors: string[] };
  conflicts: ConflictFile[];
  taken: TakenFile[];
}

/**
 * One difference of an artifact between the two sides, in the artifact's own terms: where it is (a step, a target
 * field, a setting of the package), which of its settings, what each side has there, and whether both changed it
 * (`conflict`) or only one did, which the merge takes from that side without asking.
 */
export interface Difference {
  key: string;
  place: string;
  setting: string;
  mine: string | null;
  theirs: string | null;
  conflict: boolean;
}

/** The settings a side's change of one step leaves, as `setting: value` lines; null when the side removed the step. */
const changeText = (change: StepChange): string | null =>
  change.status === 'removed' ? null : change.settings.length === 0 ? change.status : change.settings.map((s) => `${s.key}: ${s.after === '' ? '-' : s.after}`).join('\n');

/**
 * The differences of a flow between mine and theirs, step by step: each step one side added, removed or moved and the
 * other did not touch is taken from that side; each setting of a step both changed is a difference of its own, a
 * conflict when the two sides left it different.
 */
export function flowDifferences(base: string | null, mine: string | null, theirs: string | null): Difference[] {
  const ours = flowChanges(base, mine).steps;
  const others = flowChanges(base, theirs).steps;
  const key = (c: StepChange) => `${c.list}/${c.name}`;
  const theirsBy = new Map(others.map((c) => [key(c), c]));
  const out: Difference[] = [];
  for (const m of ours) {
    const t = theirsBy.get(key(m));
    theirsBy.delete(key(m));
    if (t === undefined) {
      out.push({ key: key(m), place: m.name, setting: m.status, mine: changeText(m), theirs: null, conflict: false });
      continue;
    }
    const settings = [...new Set([...m.settings.map((s) => s.key), ...t.settings.map((s) => s.key)])];
    for (const setting of settings) {
      const a = m.settings.find((s) => s.key === setting);
      const b = t.settings.find((s) => s.key === setting);
      out.push({ key: `${key(m)}#${setting}`, place: m.name, setting, mine: a?.after ?? null, theirs: b?.after ?? null, conflict: a !== undefined && b !== undefined && a.after !== b.after });
    }
  }
  for (const t of theirsBy.values()) out.push({ key: key(t), place: t.name, setting: t.status, mine: null, theirs: changeText(t), conflict: false });
  return out;
}

/** The differences of `file`: those its kind gives, else a flow's step by step; none for a kind compared whole. */
export function differencesOf(file: ConflictFile): Difference[] {
  if (file.differences !== undefined) return file.differences;
  if (file.kind === 'flow' && file.mine === 'modified' && file.theirs === 'modified') return flowDifferences(file.base, file.mineText, file.theirsText);
  return [];
}

/** How a person settles one file: whole as mine has it, whole as theirs has it, or one side per difference. */
export type Choice = { take: 'mine' | 'theirs' } | { take: 'each'; picks: Record<string, 'mine' | 'theirs'> };

/** Whether `choice` settles `file`: a whole side does; one side per difference does once every conflict has its side. */
export function settled(file: ConflictFile, choice: Choice | undefined): boolean {
  if (choice === undefined) return false;
  if (choice.take !== 'each') return true;
  return differencesOf(file).every((d) => !d.conflict || choice.picks[d.key] !== undefined);
}
