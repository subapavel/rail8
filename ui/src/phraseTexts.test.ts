import { describe, expect, test, vi } from 'vitest';
import { textsLoader } from './phraseTexts';

const answer = (status: number, body?: unknown) => new Response(body === undefined ? null : JSON.stringify(body), { status });

describe('textsLoader', () => {
  test('reads an adapter’s texts once, keeping its texts only', async () => {
    const send = vi.fn(async () => answer(200, { 'http.phrase.status': 'HTTP {status}', 'http.other': 7 }));
    const load = textsLoader(send);
    expect(await load('http', 'cs')).toEqual({ 'http.phrase.status': 'HTTP {status}' });
    expect(await load('http', 'cs')).toEqual({ 'http.phrase.status': 'HTTP {status}' });
    expect(send).toHaveBeenCalledTimes(1);
    expect(send).toHaveBeenCalledWith('/admin/components/http/texts/cs', expect.anything());
  });

  test('an adapter without texts is null and not asked again; one that did not come is asked again', async () => {
    const send = vi.fn(async (url: RequestInfo | URL) => (String(url).includes('/sftp/') ? answer(404) : answer(503, { error: 'the node is busy' })));
    const load = textsLoader(send);
    expect(await load('sftp', 'de')).toBeNull();
    expect(await load('sftp', 'de')).toBeNull();
    expect(await load('http', 'de')).toBeNull();
    expect(await load('http', 'de')).toBeNull();
    expect(send.mock.calls.map(([url]) => String(url))).toEqual(['/admin/components/sftp/texts/de', '/admin/components/http/texts/de', '/admin/components/http/texts/de']);
  });

  test('no answer at all, or one that is no object, is null', async () => {
    expect(await textsLoader(vi.fn(async () => Promise.reject(new TypeError('offline'))))('http', 'ru')).toBeNull();
    expect(await textsLoader(vi.fn(async () => answer(200, ['x'])))('http', 'ru')).toBeNull();
  });
});
