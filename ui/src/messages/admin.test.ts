import { describe, expect, it, vi } from 'vitest';
import { chooseLanguage, type Language } from '../language';
import { AdminError, httpAdminApi, PAYLOAD_SHOWN } from './admin';

/** Runs `check` with the UI shown in `language`, and shows it in English again after. */
async function inLanguage(language: Language, check: () => Promise<void>) {
  vi.stubGlobal('document', { documentElement: {} });
  chooseLanguage(language);
  try {
    await check();
  } finally {
    chooseLanguage('en');
    vi.unstubAllGlobals();
  }
}

/** A fetch that records every call and answers each with the next of `answers`. */
function fakeFetch(...answers: Response[]) {
  const calls: { url: string; init?: RequestInit }[] = [];
  const send = (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init });
    const next = answers.shift();
    return next === undefined ? Promise.reject(new Error('no answer left')) : Promise.resolve(next);
  };
  return { send: send as typeof fetch, calls };
}

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });

describe('httpAdminApi', () => {
  it('lists messages over a time range, narrowed by each filter given, with the cursor of the next page', async () => {
    const listed = { id: 'm-1', flow: 'demo/orders', status: 'failed', startedAt: '2026-11-19T07:00:00Z', durationNanos: 5, keys: { order: 'A:1' } };
    const { send, calls } = fakeFetch(json(200, { items: [listed], next: 'c1' }), json(200, { items: [], next: null }));
    const api = httpAdminApi(send);
    const range = { from: '2026-11-19T07:00:00.000Z', to: '2026-11-19T08:00:00.000Z' };
    expect(await api.list(range)).toEqual({ items: [listed], next: 'c1' });
    expect(await api.list({ ...range, flow: 'demo/order-jq', status: 'running', key: { name: 'order', value: 'A:1 & 2' }, step: 'call/pick' }, 'c1')).toEqual({
      items: [],
      next: null,
    });
    expect(calls.map((c) => c.url)).toEqual([
      '/admin/messages?from=2026-11-19T07%3A00%3A00.000Z&to=2026-11-19T08%3A00%3A00.000Z',
      '/admin/messages?from=2026-11-19T07%3A00%3A00.000Z&to=2026-11-19T08%3A00%3A00.000Z&flow=demo%2Forder-jq&status=running&key=order%3AA%3A1+%26+2&step=call%2Fpick&after=c1',
    ]);
  });

  it("counts the list's rows by status at the counts' address, with the list's whole filter written as the list writes it", async () => {
    const exact = { completed: 3, failed: 1, running: 0, cancelled: 2, since: null };
    const bound = { completed: 2_000_000, failed: 1, running: 0, cancelled: 0, since: '2026-11-19T07:29:59Z' };
    const { send, calls } = fakeFetch(json(200, exact), json(200, bound), json(200, exact), json(200, exact));
    const api = httpAdminApi(send);
    const range = { from: '2026-11-19T07:00:00.000Z', to: '2026-11-19T08:00:00.000Z' };
    const filtered = { ...range, flow: 'demo/order-jq', status: 'running', key: { name: 'order', value: 'A:1 & 2' }, step: 'call/pick' } as const;
    expect(await api.counts(range)).toEqual(exact);
    expect(await api.counts(filtered)).toEqual(bound);
    await api.list(filtered);
    expect(calls.map((c) => c.url)).toEqual([
      '/admin/message-status-counts?from=2026-11-19T07%3A00%3A00.000Z&to=2026-11-19T08%3A00%3A00.000Z',
      '/admin/message-status-counts?from=2026-11-19T07%3A00%3A00.000Z&to=2026-11-19T08%3A00%3A00.000Z&flow=demo%2Forder-jq&status=running&key=order%3AA%3A1+%26+2&step=call%2Fpick',
      '/admin/messages?from=2026-11-19T07%3A00%3A00.000Z&to=2026-11-19T08%3A00%3A00.000Z&flow=demo%2Forder-jq&status=running&key=order%3AA%3A1+%26+2&step=call%2Fpick',
    ]);
  });

  it("reads the list, the counts and every other JSON answer past the browser's cache, and a payload as before", async () => {
    const page = { items: [], next: null };
    const { send, calls } = fakeFetch(
      json(200, page),
      json(200, { completed: 0, failed: 0, running: 0, cancelled: 0, since: null }),
      json(200, { items: [] }),
      new Response('{}'),
    );
    const api = httpAdminApi(send);
    const range = { from: '2026-11-19T07:00:00.000Z', to: '2026-11-19T08:00:00.000Z' };
    await api.list(range);
    await api.counts(range);
    await api.flows();
    await api.payload('m-1', 1, 1);
    expect(calls.map((c) => c.init?.cache)).toEqual(['no-store', 'no-store', 'no-store', undefined]);
  });

  it("carries a refusal's code and values, and its text: the UI's own for its code, else the node's", async () => {
    const { send } = fakeFetch(
      json(503, { error: 'the database ended the count', code: 'counts-ended', values: { seconds: 5 } }),
      json(404, { error: 'no such route', code: 'no-route', values: {} }),
      json(400, { error: 'bad request: from must be before to' }),
    );
    const api = httpAdminApi(send);
    const range = { from: '2026-11-19T07:00:00.000Z', to: '2026-11-19T08:00:00.000Z' };
    await expect(api.counts(range)).rejects.toMatchObject({
      status: 503,
      code: 'counts-ended',
      values: { seconds: 5 },
      message: "No counts: the database ended the count. The count's statement timeout is 5 s.",
    });
    await expect(api.counts(range)).rejects.toMatchObject({ status: 404, code: 'no-route', values: {} });
    await expect(api.counts(range)).rejects.toMatchObject({ status: 400, code: undefined, values: {}, message: 'bad request: from must be before to' });
  });

  it('lists the deployed flows by id, each with its title and its package title', async () => {
    const { send, calls } = fakeFetch(
      json(200, {
        items: [
          { id: 'demo/invoice', title: 'Invoice', package: 'demo', packageTitle: 'Demo', state: 'RUNNING' },
          { id: 'demo/order-jq', title: 'Order', package: 'demo', packageTitle: null, state: 'FAILED' },
        ],
      }),
    );
    expect(await httpAdminApi(send).flows()).toEqual([
      { id: 'demo/invoice', title: 'Invoice', packageTitle: 'Demo' },
      { id: 'demo/order-jq', title: 'Order', packageTitle: null },
    ]);
    expect(calls[0]?.url).toBe('/admin/flows');
  });

  it("reads a message's timeline, and null for a message the node did not record", async () => {
    const timeline = { id: 'a/b', flow: 'demo/orders', steps: [] };
    const { send, calls } = fakeFetch(json(200, timeline), json(404, { error: 'no message x recorded' }));
    const api = httpAdminApi(send);
    expect(await api.timeline('a/b')).toEqual(timeline);
    expect(await api.timeline('x')).toBeNull();
    expect(calls[0]?.url).toBe('/admin/messages/a%2Fb');
  });

  it("shows a refusal in the UI's language by its code, and one of an unknown code in the node's English", async () => {
    const { send } = fakeFetch(
      json(409, { error: 'message m-1 is not queued, running or parked', code: 'not-cancellable', values: { id: 'm-1' } }),
      json(409, { error: 'the node says no', code: 'not-a-code-of-the-ui', values: {} }),
    );
    const api = httpAdminApi(send);
    await inLanguage('cs', async () => {
      await expect(api.timeline('m-1')).rejects.toEqual(new AdminError(409, 'Zpráva m-1 není ve frontě, neběží ani není odstavená, takže ji nelze zrušit.', 'not-cancellable', { id: 'm-1' }));
      await expect(api.timeline('m-1')).rejects.toEqual(new AdminError(409, 'the node says no', 'not-a-code-of-the-ui', {}));
    });
  });

  it("rejects with the node's error text and status", async () => {
    const { send } = fakeFetch(json(400, { error: 'bad request: from must be before to' }), new Response('down', { status: 503, statusText: 'Service Unavailable' }));
    const api = httpAdminApi(send);
    await expect(api.list({ from: 'b', to: 'a' })).rejects.toEqual(new AdminError(400, 'bad request: from must be before to'));
    const refused = await api.timeline('m-1').catch((e: unknown) => e);
    expect(refused).toBeInstanceOf(AdminError);
    expect(refused).toMatchObject({ status: 503, message: '503 Service Unavailable' });
  });

  it('reads the payload after a step of an attempt as text', async () => {
    const { send, calls } = fakeFetch(new Response('{"total":3}', { headers: { 'content-type': 'application/json' } }));
    expect(await httpAdminApi(send).payload('m-1', 2, 3)).toEqual({ contentType: 'application/json', text: '{"total":3}', complete: true });
    expect(calls[0]?.url).toBe('/admin/messages/m-1/steps/2/body?attempt=3');
  });

  it('reads no more of a payload than it shows', async () => {
    const big = new Uint8Array(PAYLOAD_SHOWN + 10).fill(0x61);
    const { send } = fakeFetch(new Response(big));
    const payload = await httpAdminApi(send).payload('m-1', 1, 1);
    expect(payload.complete).toBe(false);
    expect(payload.text).toHaveLength(PAYLOAD_SHOWN);
    expect(payload.contentType).toBe('application/octet-stream');
  });

  it('restarts a failed message with a POST and returns its new attempt', async () => {
    const { send, calls } = fakeFetch(json(202, { id: 'm 1', attempt: 2 }));
    expect(await httpAdminApi(send).restart('m 1')).toEqual({ id: 'm 1', attempt: 2 });
    expect(calls[0]?.url).toBe('/admin/dlq/m%201/retry');
    expect(calls[0]?.init?.method).toBe('POST');
  });

  it("reads a message's audit a page at a time", async () => {
    const row = { id: 7, at: '2026-11-19T07:00:00Z', action: 'message.retry', actor: 'anna', via: 'session', credential: '0123456789abcdef', detail: {} };
    const { send, calls } = fakeFetch(json(200, { items: [row], next: 'c1' }), json(200, { items: [], next: null }));
    const api = httpAdminApi(send);
    expect(await api.audit('a/b')).toEqual({ items: [row], next: 'c1' });
    expect(await api.audit('a/b', 'c+1')).toEqual({ items: [], next: null });
    expect(calls.map((c) => c.url)).toEqual(['/admin/messages/a%2Fb/audit', '/admin/messages/a%2Fb/audit?after=c%2B1']);
  });
});
