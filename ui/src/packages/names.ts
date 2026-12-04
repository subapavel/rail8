import { msg, say, type Label, type Texts } from '../language';
import type { Artifact, Change, Kind } from './api';
import { artifactName, KIND, nameOf } from './data';

/** The names of the settings of a package, of its dependency versions and of a folder, which their files hold. */
const SETTINGS: Partial<Record<Kind, Label>> = {
  package: msg('packages.named.package'),
  lock: msg('packages.named.lock'),
  folder: msg('packages.named.folder'),
};

/** The kinds whose word a sentence puts before an artifact's name, as "Flow orders". */
const SPOKEN: ReadonlySet<Kind> = new Set(['flow', 'endpoint', 'mapping', 'test']);

/**
 * The name a person knows `artifact` by, in `texts`' language: for the settings of a package, its dependency versions
 * and a folder, what they are; else its name as {@link artifactName} gives it.
 */
export function nameIn(texts: Texts, artifact: Pick<Artifact, 'path' | 'kind' | 'id'>): string {
  const settings = SETTINGS[artifact.kind];
  return settings === undefined ? artifactName(artifact) : say(texts, settings);
}

/** An artifact as a list shows it: its name, the word of its kind, the folder that holds it (null at its package's top), and all of it as one phrase. */
export interface Shown {
  name: string;
  kind: string;
  folder: string | null;
  /** The name with its folder, as "orders in flows". */
  place: string;
  /** The kind's word, the name and its folder, as "Flow orders in flows"; the kind is left out where its word names no artifact, as for a plain file. */
  phrase: string;
}

/** The folders within its package that hold the file at `path`, from the outermost. */
const foldersOf = (path: string) => path.split('/').slice(1, -1);

/** A file relative to the working folder with its kind, and the id of the artifact it holds when it has one. */
export type Named = Pick<Artifact, 'path' | 'kind' | 'id'>;

/**
 * How a list shows each of `items`, files relative to the working folder with their kinds and ids, in `texts`' language,
 * by path; an item with an id is named by it. A file not at its package's top shows the folder that holds it, and as many of the folders around that one as
 * tell it apart from another file of the same name and kind; two files that still read the same, as `orders.yaml` and
 * `orders.yml` in one folder, show their files' whole names. A path listed twice takes its first kind.
 */
export function shownOf(texts: Texts, items: readonly Named[]): Map<string, Shown> {
  const unique = new Map<string, Named>();
  for (const item of items) if (!unique.has(item.path)) unique.set(item.path, item);
  const rows = [...unique.values()].map(({ path, kind, id }) => ({ path, kind, name: nameIn(texts, { path, kind, id }), word: say(texts, KIND[kind]), folders: foldersOf(path), depth: 1 }));
  const folderOf = (row: (typeof rows)[number]) => (row.folders.length === 0 ? null : row.folders.slice(-row.depth).join('/'));
  const keyOf = (row: (typeof rows)[number]) => JSON.stringify([row.name, row.word, folderOf(row)]);
  const counted = () => {
    const counts = new Map<string, number>();
    for (const row of rows) counts.set(keyOf(row), (counts.get(keyOf(row)) ?? 0) + 1);
    return counts;
  };
  for (let deeper = true; deeper; ) {
    deeper = false;
    const counts = counted();
    for (const row of rows.filter((r) => counts.get(keyOf(r))! > 1 && r.depth < r.folders.length)) {
      row.depth++;
      deeper = true;
    }
  }
  const same = counted();
  const { t } = texts;
  return new Map(
    rows.map((row) => {
      const name = same.get(keyOf(row))! > 1 ? nameOf(row.path) : row.name;
      const folder = folderOf(row);
      const place = folder === null ? name : t('packages.named.in', { name, folder });
      return [row.path, { name, kind: row.word, folder, place, phrase: SPOKEN.has(row.kind) ? t('packages.named.phrase', { kind: row.word, name: place }) : place }];
    }),
  );
}

/**
 * The files `changes` lists with their kinds, and the path each renamed one came from, with the kind of the file it
 * became; each with the id of the artifact `artifacts`, the package's artifacts on disk, hold at its path, so a deleted
 * file and the path a file was renamed from have none.
 */
export const filesOf = (changes: readonly Change[], artifacts: readonly Named[]): Named[] => {
  const ids = new Map(artifacts.map(({ path, id }) => [path, id]));
  return [
    ...changes.map(({ path, kind }) => ({ path, kind, id: ids.get(path) })),
    ...changes.flatMap(({ renamedFrom, kind }) => (renamedFrom === undefined ? [] : [{ path: renamedFrom, kind }])),
  ];
};

/**
 * The phrases of `paths`, files relative to the working folder, joined by commas, in `texts`' language: each named as
 * a list of `known` shows it, a file `known` lacks as a file of no kind of its own.
 */
export function phrasesOf(texts: Texts, paths: readonly string[], known: readonly Named[]): string {
  const items = new Map(known.map((item) => [item.path, item]));
  for (const path of paths) if (!items.has(path)) items.set(path, { path, kind: 'file' });
  const shown = shownOf(texts, [...items.values()]);
  return paths.map((path) => shown.get(path)!.phrase).join(', ');
}
