import { bundleLoader, type TextsLoader } from './componentTexts';
import { uiFetch } from './session';

/**
 * A {@link TextsLoader} over the texts of the server that serves the UI, through `send` (the page's `uiFetch` by
 * default). It answers null when the node has no texts there (404), when it answers otherwise or not at all, and when
 * the answer is no object; it never rejects. A bundle that did not come for another reason than a 404 is asked for again
 * the next time, and the English shows meanwhile.
 */
export function textsLoader(send: typeof fetch = uiFetch): TextsLoader {
  const load = bundleLoader(async (url) => {
    const res = await send(url, { headers: { accept: 'application/json' } });
    if (res.status === 404) return null;
    if (!res.ok) throw new Error(`${url} answered ${res.status}`);
    return res.json();
  });
  return (scheme, language) => load(scheme, language).catch(() => null);
}
