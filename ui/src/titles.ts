/**
 * The titles a flow file and a package.yaml give people to read, and the id a title gives: the rules the node holds a
 * title to, and the slug it makes from a name.
 */

/** The most characters a title holds. */
export const MAX_TITLE = 100;
/** The most characters of an id made from a title. */
export const MAX_SLUG = 40;

/** What breaks the title rule: none, more than {@link MAX_TITLE} characters, a space at either end, a control or format character. */
export type TitleProblem = 'empty' | 'long' | 'spaces' | 'hidden';

const EDGE_SPACE = /^[\s\p{Z}]|[\s\p{Z}]$/u;
const HIDDEN = /[\p{Cc}\p{Cf}\p{Cs}]/u;
const MARKS = /\p{M}+/gu;
const NOT_SLUG = /[^a-z0-9]+/g;

/** What is wrong with `title` as a title, or null when it is one. */
export function titleRule(title: string): TitleProblem | null {
  const length = [...title].length;
  if (length === 0) return 'empty';
  if (length > MAX_TITLE) return 'long';
  if (EDGE_SPACE.test(title)) return 'spaces';
  if (HIDDEN.test(title)) return 'hidden';
  return null;
}

const trimDashes = (text: string) => text.replace(/^-+|-+$/g, '');

/**
 * The id `title` gives: without the marks of its letters, lower case, each run of characters outside `a-z` and `0-9` one
 * `-`, without a `-` at either end, cut to {@link MAX_SLUG} characters; one that would not start with a letter starts with `x-`.
 */
export function slug(title: string): string {
  const plain = title.normalize('NFKD').replace(MARKS, '').toLowerCase();
  let made = trimDashes(plain.replace(NOT_SLUG, '-'));
  if (!/^[a-z]/.test(made)) made = `x-${made}`;
  return trimDashes(made.slice(0, MAX_SLUG));
}

/** The {@link slug} of `title`, or, when `taken` holds it, the first of it with `-2`, `-3` and on that `taken` does not. */
export function freeSlug(title: string, taken: ReadonlySet<string>): string {
  const base = slug(title);
  if (!taken.has(base)) return base;
  for (let n = 2; ; n++) {
    const suffix = `-${n}`;
    const made = `${trimDashes(base.slice(0, MAX_SLUG - suffix.length))}${suffix}`;
    if (!taken.has(made)) return made;
  }
}
