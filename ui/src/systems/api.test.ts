import { afterEach, describe, expect, it, vi } from 'vitest';
import { chooseLanguage } from '../language';
import { httpSystemsApi, SystemsError } from './api';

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

describe('the adapters of the admin API', () => {
  it('reads how each adapter names itself from GET /admin/components, and its texts once a language', async () => {
    const calls: string[] = [];
    const send = (async (input: RequestInfo | URL) => {
      const url = String(input);
      calls.push(url);
      if (url === '/admin/components')
        return json(200, { environment: 'dev', items: [{ scheme: 'sftp', title: 'SFTP', titleKey: 'sftp.title' }, { scheme: 'drop', title: null, titleKey: null }] });
      if (url === '/admin/components/sftp/texts/cs') return json(200, { 'sftp.title': 'Soubory přes SFTP', other: 1 });
      return json(404, { error: 'no texts', code: 'no-texts' });
    }) as typeof fetch;
    const api = httpSystemsApi(send);
    expect(await api.adapters()).toEqual(
      new Map([
        ['sftp', { title: 'SFTP', titleKey: 'sftp.title' }],
        ['drop', { title: null, titleKey: null }],
      ]),
    );
    expect(await api.texts('sftp', 'cs')).toEqual({ 'sftp.title': 'Soubory přes SFTP' });
    expect(await api.texts('sftp', 'cs')).toEqual({ 'sftp.title': 'Soubory přes SFTP' });
    expect(await api.texts('sftp', 'de')).toBeNull();
    expect(calls).toEqual(['/admin/components', '/admin/components/sftp/texts/cs', '/admin/components/sftp/texts/de']);
  });

  it('rejects when the node does not list its adapters', async () => {
    const refused = (async () => json(403, { error: 'not allowed', code: 'not-allowed' })) as typeof fetch;
    await expect(httpSystemsApi(refused).adapters()).rejects.toThrow();
  });
});

describe('the writes of the systems, partners and connections', () => {
  /** A node that records each call and answers `answer`. */
  function node(answer: Response) {
    const calls: { url: string; method: string; body: unknown }[] = [];
    const send = (async (input: RequestInfo | URL, init?: RequestInit) => {
      calls.push({ url: String(input), method: init?.method ?? 'GET', body: init?.body === undefined ? undefined : JSON.parse(String(init.body)) });
      return answer.clone();
    }) as typeof fetch;
    return { calls, api: httpSystemsApi(send) };
  }

  it('reads an object for its etag, name and description, and one the environment lacks from its refusal', async () => {
    const held = node(json(200, { kind: 'system', key: 'acme/erp', etag: 'e1', name: 'ERP', description: 'Ours', partner: { key: 'acme', name: 'ACME' } }));
    expect(await held.api.read('system', 'acme/erp')).toEqual({ etag: 'e1', name: 'ERP', description: 'Ours' });
    expect(held.calls).toEqual([{ url: '/admin/config/systems/acme/erp', method: 'GET', body: undefined }]);
    const lacked = node(json(404, { error: 'no connection crm/api', code: 'not-found', values: { kind: 'connection', key: 'crm/api' }, object: { etag: 'none' } }));
    expect(await lacked.api.read('connection', 'crm/api')).toEqual({ etag: 'none', name: null, description: null });
  });

  it('creates a partner, names an object, and saves one the environment lacks with its name', async () => {
    const written = node(json(200, { key: 'x', etag: 'e2' }));
    await written.api.createPartner({ name: 'ACME', description: null });
    await written.api.name('system', 'acme/erp', { expect: 'e1', name: 'ERP', description: null, partner: null });
    await written.api.name('connection', 'acme/erp/rest', { expect: 'e1', name: 'REST', description: 'Its API' });
    await written.api.saveSystem('crm', { expect: 'none', name: 'CRM', instanceName: 'CRM-DEV', partner: 'acme' });
    await written.api.saveConnection('crm/api', { expect: 'none', name: 'CRM API', adapter: 'http' });
    expect(written.calls).toEqual([
      { url: '/admin/config/partners/-/create', method: 'POST', body: { name: 'ACME', description: null } },
      { url: '/admin/config/systems/acme/erp/-/name', method: 'POST', body: { expect: 'e1', name: 'ERP', description: null, partner: null } },
      { url: '/admin/config/connections/acme/erp/rest/-/name', method: 'POST', body: { expect: 'e1', name: 'REST', description: 'Its API' } },
      { url: '/admin/config/systems/crm/-/save', method: 'POST', body: { expect: 'none', name: 'CRM', instanceName: 'CRM-DEV', partner: 'acme' } },
      { url: '/admin/config/connections/crm/api/-/save', method: 'POST', body: { expect: 'none', name: 'CRM API', adapter: 'http', values: {} } },
    ]);
  });

  it('rejects a refusal with its status, code and body, in the UI’s own words that name no key', async () => {
    const refused = node(json(412, { error: 'system acme/erp changed since it was read', code: 'changed', values: { kind: 'system', key: 'acme/erp' } }));
    const error = await refused.api.name('system', 'acme/erp', { expect: 'e1', name: 'ERP', description: null }).catch((e: unknown) => e);
    expect(error).toBeInstanceOf(SystemsError);
    expect(error).toMatchObject({ status: 412, code: 'changed' });
    expect((error as SystemsError).message).not.toContain('acme/erp');
    const unknown = node(json(409, { error: 'the store of acme/erp is busy', code: 'busy-now', values: { key: 'acme/erp' } }));
    const other = await unknown.api.createPartner({ name: 'ACME', description: null }).catch((e: unknown) => e);
    expect((other as SystemsError).message).not.toContain('acme/erp');
  });
});
