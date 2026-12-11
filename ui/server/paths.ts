// The one rule of the paths the UI's servers take, which the redirect from plain HTTP, the UI's server outside
// development and the `/admin` proxy each apply to a request's target before anything else.

/** A segment of a path under `/admin`: unreserved characters and percent-encoded bytes, at least one. */
const SEGMENT = /^(?:[A-Za-z0-9\-._~]|%[0-9A-Fa-f]{2})+$/;

/** What a segment under `/admin` may not hold once decoded: `/`, `\`, `%` or a control character. */
const UNTAKEN = /[/\\%\p{Cc}]/u;

/**
 * Whether `path`, a path without its query, is of the grammar of paths under `/admin`: `/admin` alone, or `/admin`
 * followed by segments, each of {@link SEGMENT}, decoding as UTF-8 to something other than `.` or `..` that holds none
 * of {@link UNTAKEN}. So a percent-encoding of `/`, `\`, `%`, a control character or a dot segment, and an empty
 * segment, a trailing `/` among them, are outside it.
 */
function adminPath(path: string): boolean {
  return path
    .split('/')
    .slice(2)
    .every((segment) => {
      if (!SEGMENT.test(segment)) return false;
      let decoded: string;
      try {
        decoded = decodeURIComponent(segment);
      } catch {
        return false;
      }
      return decoded !== '.' && decoded !== '..' && !UNTAKEN.test(decoded);
    });
}

/**
 * The request's `target` parsed against `origin`, or undefined when the server refuses it (400 `bad-path`): it must
 * begin with a single `/`, hold no `\`, keep `origin`, and be the URL parser's own writing of itself, so it has no dot
 * segment and the query is as the parser writes it; its path has no empty segment but the root's; and a path that is
 * `/admin` or under `/admin/` must be of the grammar of {@link adminPath}. The grammar reads the path apart from its query,
 * of which only its writing is checked.
 */
export function canonical(target: string, origin: string): URL | undefined {
  if (!target.startsWith('/') || target.startsWith('//') || target.includes('\\')) return undefined;
  let url: URL;
  try {
    url = new URL(target, origin);
  } catch {
    return undefined;
  }
  if (url.origin !== origin || `${url.pathname}${url.search}` !== target || url.pathname.includes('//')) return undefined;
  if ((url.pathname === '/admin' || url.pathname.startsWith('/admin/')) && !adminPath(url.pathname)) return undefined;
  return url;
}
