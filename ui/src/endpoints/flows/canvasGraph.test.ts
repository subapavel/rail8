import { describe, expect, it } from 'vitest';
import { canvasGraph, FLOW_FRAME } from './canvasGraph';
import { view } from './view';
import { textsIn } from '../../language';
import { NAMES } from '../fake/forms';

const en = textsIn('en');

const flow = view(`schemaVersion: 1
kind: flow
title: Invoices
id: invoices
from: { endpoint: incoming }
steps:
  - type: split
    id: a00001
    xpath: /items
  - type: process
    id: a00002
    process: dispatch
processes:
  dispatch:
    steps:
      - type: to
        id: a00003
        endpoint: warehouse
`, { endpoints: [], flows: [], steps: [] }, en);

describe('the flow canvas graph', () => {
  it('keeps step paths, nested frames and insertion places while drawing the two systems outside', () => {
    const graph = canvasGraph(flow, false, false);
    const byId = new Map(graph.nodes.map(n => [n.id, n]));
    expect(byId.get('/from')?.parentId).toBeUndefined();
    expect(byId.get('/steps/0')?.parentId).toBe(FLOW_FRAME);
    expect(byId.get('/steps/1')?.parentId).toBe('/steps/0#each');
    expect(byId.get('/processes/dispatch/steps/0')?.parentId).toBe('/processes/dispatch/steps');
    const receiver = graph.nodes.find(n => n.role === 'receiver');
    expect(receiver?.label).toBe('warehouse');
    expect(receiver?.parentId).toBeUndefined();
    expect(graph.edges.some(e => e.source === '/processes/dispatch/steps/0' && e.target === receiver?.id)).toBe(true);
    expect(graph.edges.flatMap(e => e.insertAt ? [e.insertAt] : [])).toEqual([
      ...flow.edges.flatMap(e => e.insertAt ? [e.insertAt] : []), ['processes', 'dispatch', 'steps', 0],
    ]);
  });

  it('reroutes the same participants to the folded frame and restores the expanded connections', () => {
    const expanded = canvasGraph(flow, false, false);
    const folded = canvasGraph(flow, false, true);
    expect(folded.nodes.map(n => n.role)).toEqual(['frame', 'sender', 'receiver']);
    const sender = folded.nodes[1]!;
    const receiver = folded.nodes[2]!;
    expect(folded.edges.map(e => [e.source, e.target])).toEqual([[sender.id, FLOW_FRAME], [FLOW_FRAME, receiver.id]]);
    expect(sender.x + sender.width).toBeLessThan(0);
    expect(receiver.x).toBeGreaterThan(folded.nodes[0]!.width);
    expect(canvasGraph(flow, false, false)).toEqual(expanded);
  });

  it('resizes the frame and keeps the external systems outside on either axis', () => {
    for (const vertical of [true, false]) {
      const graph = canvasGraph(flow, vertical, false, { width: 1400, height: 1400 });
      const [frame] = graph.nodes;
      expect(frame!.width).toBeGreaterThanOrEqual(1400);
      expect(frame!.height).toBeGreaterThanOrEqual(1400);
      const receiver = graph.nodes.find(n => n.role === 'receiver')!;
      expect(vertical ? receiver.x > frame!.width : receiver.y > frame!.height).toBe(true);
      expect(graph.edges.find(e => e.target === receiver.id)?.deliverySide).toBe(vertical ? frame!.width : frame!.height);
    }
  });

  it('draws the final send directly to the receiver with the append action, and keeps fan-out receiver IDs distinct', () => {
    const picture = view(`schemaVersion: 1
kind: flow
title: Dispatch
id: dispatch
from: { endpoint: in }
steps:
  - type: to
    id: a00004
    byProp: destination
    endpoints: { retail: sales, 'retail#receiver': wholesale }
`, { endpoints: [], flows: [], steps: [] }, en);
    for (const vertical of [false, true]) {
      const graph = canvasGraph(picture, vertical, false);
      expect(new Set(graph.nodes.map(n => n.id)).size).toBe(graph.nodes.length);
      expect(graph.nodes.some(n => n.id === '/steps#end')).toBe(false);
      const receivers = graph.nodes.filter(n => n.role === 'receiver');
      expect(receivers.map(n => n.label)).toEqual(['sales', 'wholesale']);
      for (const receiver of receivers) {
        const edge = graph.edges.find(e => e.target === receiver.id)!;
        expect(edge.insertAt).toEqual(['steps', 1]);
        expect(edge.source).toBe(receiver.original!.id);
        expect(edge.deliverySide).toBeUndefined();
      }
    }
  });
});

describe('the flow canvas graph of a flow of schemaVersion 2', () => {
  const ingress = { environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, names: NAMES };
  it('draws each receiver by its connection and adapter, and a direct call by the flow it calls', () => {
    const picture = view(`schemaVersion: 2
kind: flow
title: Invoices
id: invoices
from: { adapter: sftp, connection: billing/sftp }
steps:
  - { type: to, id: a00006, name: partner, adapter: http, connection: acme/erp/rest }
  - { type: to, id: a00008, name: order, adapter: direct, settings: { address: /orders } }
`, { endpoints: [], flows: [{ path: 'demo/flows/orders.yaml', id: 'orders', title: 'Order intake', mode: 'sync', address: '/orders' }], steps: [], ingress }, en);
    const graph = canvasGraph(picture, false, false);
    const receivers = graph.nodes.filter(n => n.role === 'receiver').map(n => ({ label: n.label, detail: n.detail }));
    expect(receivers).toEqual([{ label: 'A connection not read', detail: 'HTTP' }, { label: 'Order intake', detail: '/orders' }]);
    expect(graph.nodes.find(n => n.role === 'sender')).toMatchObject({ label: 'A connection not read', detail: 'SFTP' });
  });

  it('draws each adapter as the line between the flow and its system, and the reply of a send that waits for one', () => {
    const picture = view(`schemaVersion: 2
kind: flow
title: Invoices
id: invoices
from: { adapter: sftp, connection: billing/sftp }
steps:
  - { type: to, id: a00009, name: partner, adapter: http, connection: acme/erp/rest }
  - { type: to, id: a00010, name: archive, adapter: direct, settings: { address: /archive } }
`, { endpoints: [], flows: [{ path: 'demo/flows/archive.yaml', id: 'archive', mode: 'at-least-once', address: '/archive' }], steps: [], ingress }, en);
    const lines = (folded: boolean) => canvasGraph(picture, false, folded).edges.filter(e => e.line !== undefined)
      .map(e => ({ source: e.source, target: e.target, line: e.line!.id, ...(e.waits === undefined ? {} : { waits: e.waits }) }));
    expect(lines(false)).toEqual([
      { source: '/from', target: '/steps/0', line: '/from' },
      { source: '/steps/0', target: 'receiver:/steps/0', line: '/steps/0', waits: true },
      { source: '/steps/1', target: 'receiver:/steps/1', line: '/steps/1', waits: false },
    ]);
    expect(lines(true)).toEqual([
      { source: '/from', target: 'flow-frame', line: '/from' },
      { source: 'flow-frame', target: 'receiver:/steps/0', line: '/steps/0', waits: true },
      { source: 'flow-frame', target: 'receiver:/steps/1', line: '/steps/1', waits: false },
    ]);
    // a flow of schemaVersion 1 has no adapter on its lines, and still tells a send that waits for the reply
    const old = canvasGraph(view(`schemaVersion: 1
kind: flow
title: Orders
id: orders
from: { endpoint: incoming }
steps:
  - { type: to, id: a00011, endpoint: erp }
`, { endpoints: [], flows: [], steps: [] }, en), false, false).edges;
    expect(old.filter(e => e.line !== undefined)).toEqual([]);
    expect(old.filter(e => e.waits !== undefined).map(e => [e.source, e.waits])).toEqual([['/steps/0', true]]);
  });

  it('draws a receiver by the name of its connection once the connections are read', () => {
    const systems = [{ key: 'acme/erp', name: 'erp', party: { key: 'acme', name: 'acme' }, connections: [{ key: 'acme/erp/rest', name: 'rest', adapter: 'http' }] }];
    const picture = view(`schemaVersion: 2
kind: flow
title: Invoices
id: invoices
from: { adapter: http, settings: { address: /in } }
steps:
  - { type: to, id: a00007, name: partner, adapter: http, connection: acme/erp/rest }
`, { endpoints: [], flows: [], steps: [], systems, ingress }, en);
    const receivers = canvasGraph(picture, false, false).nodes.filter(n => n.role === 'receiver').map(n => ({ label: n.label, detail: n.detail }));
    expect(receivers).toEqual([{ label: 'erp (acme) › rest', detail: 'HTTP' }]);
  });

  it('draws a receiver for a send of schemaVersion 2 with neither a connection nor an address, so that its line can be chosen', () => {
    const picture = view(`schemaVersion: 2
kind: flow
title: Invoices
id: invoices
from: { adapter: http, settings: { address: /in } }
steps:
  - { type: to, id: a00012, name: partner, adapter: http }
  - { type: to, id: a00013, name: unfinished }
`, { endpoints: [], flows: [], steps: [], ingress }, en);
    const graph = canvasGraph(picture, false, false);
    expect(graph.nodes.filter(n => n.role === 'receiver').map(n => ({ label: n.label, detail: n.detail }))).toEqual([
      { label: 'HTTP', detail: '' },
      { label: 'no receiver', detail: '' },
    ]);
    expect(graph.edges.filter(e => e.target.startsWith('receiver:')).map(e => e.line?.id)).toEqual(['/steps/0', '/steps/1']);
  });
});

describe('the flow canvas graph in another language', () => {
  it('names the edge to a receiver that ends the flow in the language of the view', () => {
    const ending = (language: 'en' | 'cs') => canvasGraph(view(`schemaVersion: 1
kind: flow
title: Orders
id: orders
from: { endpoint: incoming }
steps:
  - type: to
    id: a00005
    endpoint: erp
`, { endpoints: [], flows: [], steps: [] }, textsIn(language)), false, false).edges.flatMap(e => e.label ? [e.label] : []);
    expect(ending('en')).toEqual(['end']);
    expect(ending('cs')).toEqual(['konec']);
  });
});

describe('the flow canvas graph of a router with ways', () => {
  const routed = (ways: string, after: string) => view(`schemaVersion: 1
kind: flow
title: Invoices
id: invoices
from: { endpoint: incoming }
steps:
  - type: route
    id: r00001
    routes:
${ways}${after}`, { endpoints: [], flows: [], steps: [] }, en);
  const domestic = '      - { id: w00001, name: Domestic, when: /a, steps: [{ type: to, id: a00001, endpoint: domestic }] }\n';

  it("keeps an empty way's point as a station of its own column, between the router and the step it joins", () => {
    const graph = canvasGraph(routed(`${domestic}      - { id: w00002, name: Foreign, when: /b, steps: [{ type: to, id: a00002, endpoint: foreign }] }\n    otherwise: { id: w00003, steps: [] }\n`, '  - { type: to, id: a00003, endpoint: archive }\n'), true, false);
    const byId = new Map(graph.nodes.map(n => [n.id, n]));
    const pass = byId.get('/steps/0/otherwise/steps#pass')!;
    expect(pass).toMatchObject({ role: 'station', parentId: FLOW_FRAME });
    expect(pass.x).toBeGreaterThan(byId.get('/steps/0/routes/1/steps/0')!.x);
    expect(pass.y).toBeGreaterThan(byId.get('/steps/0')!.y);
    expect(pass.y).toBeLessThan(byId.get('/steps/1')!.y);
    expect(graph.edges.filter(e => e.source === pass.id || e.target === pass.id).map(e => [e.source, e.target, e.label, e.insertAt])).toEqual([
      ['/steps/0', pass.id, 'Otherwise', ['steps', 0, 'otherwise', 'steps', 0]],
      [pass.id, '/steps/1', undefined, undefined],
    ]);
  });

  it('connects the final send of each way of a router last in the flow to its receiver, as a final send of the line', () => {
    const graph = canvasGraph(routed(`${domestic}    otherwise: { id: w00002, steps: [{ type: to, id: a00002, endpoint: foreign }] }\n`, ''), false, false);
    expect(graph.nodes.some(n => n.id === '/steps#end')).toBe(false);
    expect(graph.edges.filter(e => e.target.startsWith('receiver:')).map(e => [e.source, e.label, e.insertAt, e.deliverySide])).toEqual([
      ['/steps/0/routes/0/steps/0', 'end', ['steps', 0, 'routes', 0, 'steps', 1], undefined],
      ['/steps/0/otherwise/steps/0', 'end', ['steps', 0, 'otherwise', 'steps', 1], undefined],
    ]);
  });
});
