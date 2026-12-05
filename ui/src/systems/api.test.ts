import { afterEach, describe, expect, it, vi } from 'vitest';
import { chooseLanguage } from '../language';
import { httpSystemsApi } from './api';

const json = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } });

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('the systems of the admin API', () => {
  it('reads GET /admin/systems as JSON', async () => {
    const calls: { url: string; init?: RequestInit }[] = [];
    const listed = {
      environment: 'dev',
      partners: [],
      systems: [{ key: 'billing', name: 'Billing', description: null, partner: null, instanceName: 'BILLING-DEV', connections: [] }],
    };
    const send = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), init });
      return json(200, listed);
    }) as typeof fetch;
    expect(await httpSystemsApi(send).list()).toEqual(listed);
    expect(calls).toEqual([{ url: '/admin/systems', init: { headers: { accept: 'application/json' } } }]);
  });

  it('rejects a refusal with the node’s reason, or with its status in the UI language when it gives none', async () => {
    const refused = (async () => json(500, { error: 'the pool’s systems could not be read: timeout', code: 'internal' })) as typeof fetch;
    await expect(httpSystemsApi(refused).list()).rejects.toThrow('the pool’s systems could not be read: timeout');
    vi.stubGlobal('document', { documentElement: {} });
    chooseLanguage('de');
    const bare = (async () => new Response('busy', { status: 503 })) as typeof fetch;
    await expect(httpSystemsApi(bare).list()).rejects.toThrow('503');
    chooseLanguage('en');
  });
});
