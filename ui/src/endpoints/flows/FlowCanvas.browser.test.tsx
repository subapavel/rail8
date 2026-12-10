import { ReactFlowProvider } from '@xyflow/react';
import { createRoot } from 'react-dom/client';
import { describe, expect, it, vi } from 'vitest';
import { page, userEvent } from 'vitest/browser';
import { Rail8Theme } from '../../theme';
import { FlowCanvas } from './FlowCanvas';
import { stepIcon } from './stepIcons';
import { view } from './view';
import { branchesOffer } from './branches';
import { edit } from './edit';
import { addStep, addWay, copyWay, moveRow, moveToList, removeWay } from './ops';
import { parse } from 'yaml';
import { canvasGraph, JOIN_STRAIGHT } from './canvasGraph';
import { chooseLanguage, textsIn } from '../../language';
import { opened } from '../../motion-test';
import { HTTP_RETRY_ON } from '../fake/forms';
import { BY_CURRENCY, BY_PARTNER, BY_REGION } from '../../../scripts/pictures/flows';

const en = textsIn('en');

it('marks and previews a single-step process from the connection inside its lane', async () => {
  const host = document.createElement('div');
  Object.assign(host.style, { width: '1000px', height: '600px' });
  document.body.append(host);
  const root = createRoot(host);
  const flow = view(`schemaVersion: 1
kind: flow
title: Orders
id: orders
from: { endpoint: orders-in }
steps:
  - type: process
    id: a00001
    process: prepare
processes:
  prepare:
    steps:
      - type: jq
        id: a00002
        name: Normalize
`, { endpoints: [], steps: [], flows: [] }, en);
  const rangeChanged = vi.fn();
  const insert = vi.fn();
  const button = (name: string) => page.getByRole('button', { name, exact: true });
  async function mark(label: string, boundary: string) {
    const name = `Actions before ${label}`;
    await button(name).click();
    await opened(page.getByRole('menu', { name }));
    await page.getByRole('menu', { name }).getByRole('menuitem', { name: `Set simulation ${boundary} here` }).click();
  }
  try {
    root.render(<ReactFlowProvider><FlowCanvas view={flow} selected={null} onSelect={vi.fn()} onInsert={insert} onRangeChange={rangeChanged} /></ReactFlowProvider>);
    await mark('Normalize', 'start');
    await mark('back to the call', 'end');
    expect(rangeChanged).toHaveBeenLastCalledWith(expect.objectContaining({ list: ['processes', 'prepare', 'steps'], startIndex: 0, endIndex: 1 }));
    await button('Add a step: First step of the process prepare').click();
    expect(insert).toHaveBeenCalledWith(['processes', 'prepare', 'steps', 0]);
  } finally {
    root.unmount();
    host.remove();
  }
});

it('draws a step\u2019s own icon in its tile, at the tile\u2019s size and in its colour', async () => {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const flow = view(`schemaVersion: 1
kind: flow
title: Orders
id: orders
from: { endpoint: orders-in }
steps:
  - type: filter
    id: a00001
    when: /order
  - type: sample-plugin-step
    id: a00002
`, { endpoints: [], steps: [], flows: [] }, en);
  const tile = (type: string) => host.querySelector<HTMLElement>(`.flow-tile[data-type="${type}"]`)!;
  const icon = (type: string) => tile(type).querySelector<SVGElement>('.flow-step-icon svg')!;
  // The icon of a step of `type` as the browser writes it back, to compare with what a tile holds.
  const drawn = (type: string) => {
    const holder = document.createElement('span');
    holder.innerHTML = stepIcon(type);
    return holder.firstElementChild!.outerHTML;
  };
  try {
    root.render(<Rail8Theme>{() => <ReactFlowProvider>
      <div style={{ width: '1000px', height: '600px' }}><FlowCanvas view={flow} selected={null} onSelect={vi.fn()} /></div>
    </ReactFlowProvider>}</Rail8Theme>);
    await expect.element(page.getByRole('button', { name: /^Inspect/ }).first()).toBeVisible();
    expect(icon('filter').outerHTML).toBe(drawn('filter'));
    expect(icon('sample-plugin-step').outerHTML).toBe(drawn('sample-plugin-step'));
    expect(drawn('filter')).not.toBe(drawn('sample-plugin-step'));
    for (const type of ['filter', 'sample-plugin-step']) {
      const style = getComputedStyle(icon(type));
      expect([style.width, style.height], type).toEqual(['26px', '26px']);
      expect(style.stroke, type).toBe(getComputedStyle(tile(type)).color);
      expect(icon(type).parentElement!.getAttribute('aria-hidden'), type).toBe('true');
    }
    expect(getComputedStyle(tile('filter')).color).not.toBe(getComputedStyle(tile('sample-plugin-step')).color);
  } finally {
    root.unmount();
    host.remove();
  }
});

it('holds a long title and the step count of a folded flow on one line each, inside its frame, in both layouts', async () => {
  const flow = view(`schemaVersion: 1
kind: flow
title: Invoice to the partner, accepted first
id: invoice
from: { endpoint: invoices-in }
steps:
  - { type: filter, id: a00001, when: /invoice }
  - { type: filter, id: a00002, when: /invoice }
  - { type: filter, id: a00003, when: /invoice }
  - { type: filter, id: a00004, when: /invoice }
  - { type: to, id: a00005, endpoint: partner }
`, { endpoints: [], flows: [], steps: [] }, en);
  const title = 'Invoice to the partner, accepted first';
  for (const direction of ['horizontal', 'vertical'] as const) {
    const host = document.createElement('div');
    document.body.append(host);
    const root = createRoot(host);
    try {
      root.render(<Rail8Theme>{() => <ReactFlowProvider>
        <div style={{ width: '1000px', height: '600px' }}>
          <FlowCanvas view={flow} selected={null} onSelect={vi.fn()} title={title} description="" direction={direction} onFlowSelect={vi.fn()} />
        </div>
      </ReactFlowProvider>}</Rail8Theme>);
      await page.getByRole('button', { name: 'Collapse flow', exact: true }).click();
      await expect.element(page.getByRole('button', { name: 'Expand flow', exact: true })).toBeVisible();
      const frame = host.querySelector<HTMLElement>('.flow-boundary')!.getBoundingClientRect();
      const name = host.querySelector<HTMLElement>('.flow-boundary-name')!;
      const count = [...host.querySelectorAll<HTMLElement>('.flow-boundary-title > span')].find((e) => e.textContent === '5 steps')!;
      const fold = page.getByRole('button', { name: 'Expand flow', exact: true }).element().getBoundingClientRect();
      const line = (e: HTMLElement) => parseFloat(getComputedStyle(e).lineHeight) * 1.5;
      for (const [what, e] of [['title', name], ['count', count]] as const) {
        const box = e.getBoundingClientRect();
        expect(box.right, `${direction}: the ${what} ends inside the frame`).toBeLessThanOrEqual(frame.right);
        expect(box.height, `${direction}: the ${what} is one line`).toBeLessThan(line(e));
      }
      // a title too long for the frame is cut, and shown whole when pointed at
      expect(name.scrollWidth, direction).toBeGreaterThan(name.clientWidth);
      expect(getComputedStyle(name).textOverflow, direction).toBe('ellipsis');
      expect(name.title, direction).toBe(title);
      // the title stands beside the fold control, not below it
      const box = name.getBoundingClientRect();
      expect(Math.abs((box.top + box.bottom) / 2 - (fold.top + fold.bottom) / 2), direction).toBeLessThan(4);
    } finally {
      root.unmount();
      host.remove();
    }
  }
});

it('draws a send that waits for its receiver as the synchronous send, and one that hands the message over as the asynchronous one', async () => {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const flow = view(`schemaVersion: 2
kind: flow
title: Invoices
id: invoices
from: { adapter: http, settings: { address: /in } }
steps:
  - { type: to, id: a00031, name: partner, adapter: http, connection: acme/erp/rest }
  - { type: to, id: a00032, name: archive, adapter: direct, settings: { address: /archive } }
`, { endpoints: [], steps: [], flows: [{ path: 'demo/flows/archive.yaml', id: 'archive', mode: 'at-least-once', address: '/archive' }] }, en);
  const icon = (label: string) => host.querySelector<HTMLElement>(`.flow-tile[aria-label="Inspect ${label}"] .flow-step-icon`)!.innerHTML;
  const drawn = (type: string, handsOver?: boolean) => {
    const holder = document.createElement('span');
    holder.innerHTML = stepIcon(type, handsOver);
    return holder.innerHTML;
  };
  try {
    root.render(<Rail8Theme>{() => <ReactFlowProvider>
      <div style={{ width: '1000px', height: '600px' }}><FlowCanvas view={flow} selected={null} onSelect={vi.fn()} /></div>
    </ReactFlowProvider>}</Rail8Theme>);
    await expect.element(page.getByRole('button', { name: 'Inspect partner', exact: true })).toBeVisible();
    expect(icon('partner')).toBe(drawn('to'));
    expect(icon('archive')).toBe(drawn('to', true));
    expect(drawn('to', true)).not.toBe(drawn('to'));
  } finally {
    root.unmount();
    host.remove();
  }
});

it('folds, inspects and resizes the real flow, and marks an insertion edge for simulation', async () => {
  const host = document.createElement('div');
  Object.assign(host.style, { width: '1080px', height: '480px' });
  document.body.append(host);
  const root = createRoot(host);
  const inspect = vi.fn();
  const remove = vi.fn();
  const rangeChanged = vi.fn();
  const source = `schemaVersion: 1
kind: flow
title: Requests
id: requests
from: { endpoint: inbox }
steps:
  - type: xsd
    id: a00003
    name: Validate
  - type: to
    id: a00004
    endpoint: depot
`;
  const parse = (yaml: string) => view(yaml, { endpoints: [], flows: [], steps: [] }, en);
  const flow = parse(source);
  const button = (name: string) => page.getByRole('button', { name, exact: true });
  /** Opens the menu of the button `name` and, once it has finished opening, chooses its item `item`. */
  const choose = async (name: string, item: string) => {
    await button(name).click();
    const menu = page.getByRole('menu', { name });
    await opened(menu);
    await menu.getByRole('menuitem', { name: item }).click();
  };
  const render = (sequence: number, picture = flow) => root.render(<Rail8Theme>{() => <ReactFlowProvider>
    <div style={{ width: '1080px', height: '480px' }}>
      <FlowCanvas view={picture} selected="/steps/0" onSelect={vi.fn()} onRemove={remove} inspectSequence={sequence}
        title="Requests" description="Check each order." onFlowSelect={inspect} onInsert={vi.fn()} onRangeChange={rangeChanged} />
    </div>
  </ReactFlowProvider>}</Rail8Theme>);
  try {
    render(0);
    await button('Flow properties').click();
    expect(inspect).toHaveBeenCalledOnce();
    await button('Collapse flow').click();
    await expect.element(page.getByText('Check each order.')).toBeVisible();
    await expect.element(page.getByText('depot', { exact: true })).toBeVisible();
    await expect.element(page.getByText('Validate', { exact: true })).not.toBeInTheDocument();
    await button('Expand flow').click();
    const frame = () => host.querySelector('[data-id="flow-frame"]')!;
    const width = frame().getBoundingClientRect().width;
    await button('Resize flow frame').click();
    await userEvent.keyboard('{ArrowRight}');
    await expect.poll(() => frame().getBoundingClientRect().width).toBeGreaterThan(width);
    await choose('Actions before Validate', 'Set simulation start here');
    await expect.element(button('Actions before Validate')).toHaveAttribute('title', 'Simulation starts before Validate');
    await choose('Actions before depot', 'Set simulation end here');
    await expect.element(button('Actions before depot')).toHaveAttribute('title', 'Simulation ends before depot');
    expect(rangeChanged).toHaveBeenLastCalledWith(expect.objectContaining({ startIndex: 0, endIndex: 2 }));
    const tile = button('Inspect Validate');
    const station = tile.element().closest('.react-flow__node') as HTMLElement;
    const initialPosition = station.style.transform;
    await userEvent.dragAndDrop(tile, tile, { sourcePosition: { x: 4, y: 8 }, targetPosition: { x: 40, y: 20 } });
    await expect.poll(() => station.style.transform).not.toBe(initialPosition);
    const moved = station.style.transform;
    render(0, parse(source.replace('name: Validate', 'name: Validate\n    schema: schemas/new.xsd')));
    await expect.element(button('Actions before Validate')).toHaveAttribute('title', 'Simulation starts before Validate');
    expect(station.style.transform).toBe(moved);
    render(0, parse(source.replace('name: Validate', 'name: Check request').replace('endpoint: depot', 'endpoint: depot-v2')));
    await expect.element(button('Actions before Check request')).toHaveAttribute('title', 'Simulation starts before Check request');
    await expect.element(button('Actions before depot-v2')).toHaveAttribute('title', 'Simulation ends before depot-v2');
    expect(station.style.transform).toBe(moved);
    render(0);
    await choose('Actions before Validate', 'Delete Validate');
    expect(remove.mock.calls[0]?.[0].path).toEqual(['steps', 0]);
    await button('Collapse flow').click();
    render(1);
    await expect.element(button('Inspect Validate')).toBeVisible();
    await button('Zoom out').click();
    const camera = host.querySelector('.react-flow__viewport') as HTMLElement;
    const before = camera.style.transform;
    host.hidden = true;
    await expect.poll(() => host.clientWidth).toBe(0);
    await new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
    expect(camera.isConnected).toBe(true);
    host.hidden = false;
    await expect.element(button('Inspect Validate')).toBeVisible();
    expect(host.querySelector('.react-flow__viewport')).toBe(camera);
    expect(camera.style.transform).toBe(before);
    render(1, parse(source.replace('  - type: xsd', '  - type: jq\n    name: Prepare\n  - type: xsd\n    id: a00005')));
    await expect.element(button('Actions before depot')).toHaveAttribute('title', 'Actions before depot');
    expect(rangeChanged).toHaveBeenLastCalledWith(null);
    render(1);
    await expect.element(button('Actions before Validate')).toHaveAttribute('title', 'Actions before Validate');
  } finally {
    root.unmount();
    host.remove();
  }
});

it('reveals the exact external receiver found outside a long diagram at its minimum zoom', async () => {
  const host = document.createElement('div');
  Object.assign(host.style, { width: '580px', height: '320px' });
  document.body.append(host);
  const root = createRoot(host);
  const steps = Array.from({ length: 48 }, (_, i) => `  - type: jq\n    name: map-${i}`).join('\n');
  const picture = view(`schemaVersion: 1\nkind: flow\nid: long\nfrom: { endpoint: orders }\nsteps:\n${steps}\n  - type: to\n    id: a00006\n    endpoint: partner`,
    { endpoints: [], flows: [], steps: [] }, en);
  const draw = (request: number) => root.render(<ReactFlowProvider><FlowCanvas view={picture} onSelect={vi.fn()}
    selected="/steps/48" inspectSequence={request} inspectTarget="receiver:/steps/48" /></ReactFlowProvider>);
  const receiver = page.getByRole('button', { name: 'Inspect partner' });
  const right = () => receiver.element().getBoundingClientRect().right;
  try {
    draw(0);
    await expect.element(page.getByText('12%', { exact: true })).toBeVisible();
    expect(right()).toBeGreaterThan(host.getBoundingClientRect().right);
    draw(1);
    await expect.poll(right).toBeLessThan(host.getBoundingClientRect().right);
    host.style.height = '220px';
    await new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())));
    const bounds = receiver.element().getBoundingClientRect();
    expect(bounds.right).toBeLessThan(host.getBoundingClientRect().right);
    expect(bounds.bottom).toBeLessThan(host.getBoundingClientRect().bottom);
  } finally {
    root.unmount();
    host.remove();
  }
});

it('selects only the clicked card when a send step and its receiver share the same settings path', async () => {
  const host = document.createElement('div');
  Object.assign(host.style, { width: '800px', height: '320px' });
  document.body.append(host);
  const root = createRoot(host);
  const picture = view('schemaVersion: 1\nkind: flow\nid: ship\nfrom: { endpoint: in }\nsteps:\n  - type: to\n    id: a00007\n    name: Deliver\n    endpoint: depot',
    { endpoints: [], flows: [], steps: [] }, en);
  const station = page.getByRole('button', { name: 'Inspect Deliver' });
  const receiver = page.getByRole('button', { name: 'Inspect depot' });
  try {
    root.render(<ReactFlowProvider><FlowCanvas view={picture} selected="/steps/0" onSelect={vi.fn()} /></ReactFlowProvider>);
    await station.click();
    await expect.element(station).toHaveAttribute('aria-pressed', 'true');
    await expect.element(receiver).toHaveAttribute('aria-pressed', 'false');
    await receiver.click();
    await expect.element(receiver).toHaveAttribute('aria-pressed', 'true');
    await expect.element(station).toHaveAttribute('aria-pressed', 'false');
  } finally {
    root.unmount();
    host.remove();
  }
});

it('names the sender and the receiver in the language the user chose', async () => {
  const host = document.createElement('div');
  Object.assign(host.style, { width: '1000px', height: '480px' });
  document.body.append(host);
  const root = createRoot(host);
  const picture = view('schemaVersion: 1\nkind: flow\nid: ship\nfrom: { endpoint: in }\nsteps:\n  - type: to\n    id: a00008\n    name: Deliver\n    endpoint: depot',
    { endpoints: [], flows: [], steps: [] }, en);
  chooseLanguage('cs');
  try {
    root.render(<ReactFlowProvider><FlowCanvas view={picture} selected={null} onSelect={vi.fn()} /></ReactFlowProvider>);
    await expect.element(page.getByRole('button', { name: 'Prohlédnout in' })).toHaveTextContent('Odesílatelin');
    await expect.element(page.getByRole('button', { name: 'Prohlédnout depot' })).toHaveTextContent('Příjemcedepot');
  } finally {
    chooseLanguage('en');
    root.unmount();
    host.remove();
  }
});

it('makes a folded flow as high as its title and description, and centres its sender and receiver on it, in both layouts', async () => {
  const host = document.createElement('div');
  document.body.append(host);
  const root = createRoot(host);
  const flow = view(`schemaVersion: 1
kind: flow
title: Requests
id: requests
from: { endpoint: inbox }
steps:
  - type: to
    id: a00004
    endpoint: depot
`, { endpoints: [], flows: [], steps: [] }, en);
  const descriptions = ['', 'Check each order.', 'Check each order against the price list, the stock and the customer before it is sent on.'];
  const centre = (box: DOMRect, vertical: boolean) => vertical ? box.left + box.width / 2 : box.top + box.height / 2;
  try {
    for (const direction of ['horizontal', 'vertical'] as const) for (const description of descriptions) {
      root.render(<Rail8Theme>{() => <ReactFlowProvider>
        <div style={{ width: '1080px', height: '480px' }}>
          <FlowCanvas key={`${direction}:${description}`} view={flow} selected={null} onSelect={vi.fn()} title="Requests" description={description}
            direction={direction} onFlowSelect={vi.fn()} onInsert={vi.fn()} onRangeChange={vi.fn()} />
        </div>
      </ReactFlowProvider>}</Rail8Theme>);
      await page.getByRole('button', { name: 'Collapse flow', exact: true }).click();
      await expect.element(page.getByRole('button', { name: 'Expand flow', exact: true })).toBeVisible();
      const frame = () => host.querySelector('.flow-boundary')!;
      const last = () => host.querySelector(description ? '.flow-boundary-header p' : '.flow-boundary-title')!;
      // Below its last line the frame keeps only the header's padding and its own border.
      await expect.poll(() => frame().getBoundingClientRect().bottom - last().getBoundingClientRect().bottom, { message: `${direction}: ${description}` })
        .toBeLessThanOrEqual(11);
      const vertical = direction === 'vertical';
      const across = centre(frame().getBoundingClientRect(), vertical);
      for (const end of ['inbox', 'depot']) {
        const box = host.querySelector(`.react-flow__node:has([aria-label*="${end}"])`)!.getBoundingClientRect();
        expect(Math.abs(centre(box, vertical) - across), `${direction}: ${description}: ${end}`).toBeLessThanOrEqual(1);
      }
    }
  } finally {
    root.unmount();
    host.remove();
  }
});

it('says on a send\u2019s tile which faults it retries', async () => {
  const host = document.createElement('div');
  Object.assign(host.style, { width: '1000px', height: '600px' });
  document.body.append(host);
  const root = createRoot(host);
  const flow = view(`schemaVersion: 1
kind: flow
title: Orders
id: orders
from: { endpoint: orders-in }
steps:
  - type: to
    id: a00001
    name: Partner
    endpoint: partner
    retryOn:
      - on: timeout
`, {
    endpoints: [{ id: 'partner', path: 'demo/endpoints/partner.yaml', scheme: 'http', direction: 'out' }], steps: [], flows: [],
    ingress: { environment: 'dev', httpOrigin: null, prefixes: {}, modes: {}, retryOn: { http: HTTP_RETRY_ON } },
  }, en);
  try {
    root.render(<ReactFlowProvider><FlowCanvas view={flow} selected={null} onSelect={vi.fn()} /></ReactFlowProvider>);
    await expect.element(page.getByRole('button', { name: 'Inspect Partner' })).toHaveAttribute('title', expect.stringContaining('Retries on: Timed out'));
  } finally {
    root.unmount();
    host.remove();
  }
});

it('draws the fork of a router with ways: each way named on its edge, an empty way a line with an insert point and no tile', async () => {
  const host = document.createElement('div');
  Object.assign(host.style, { width: '1000px', height: '700px' });
  document.body.append(host);
  const root = createRoot(host);
  const flow = view(`schemaVersion: 1
kind: flow
title: Invoices
id: invoices
from: { endpoint: invoices-in }
steps:
  - type: route
    id: r00001
    name: By currency
    routes:
      - id: w00001
        name: Domestic
        when: /a
        steps:
          - { type: to, id: a00001, name: Local partner, endpoint: domestic }
    otherwise: { id: w00002, steps: [] }
  - { type: to, id: a00002, name: Archive, endpoint: archive }
`, { endpoints: [], steps: [], flows: [] }, en);
  const insert = vi.fn();
  try {
    root.render(<ReactFlowProvider><FlowCanvas view={flow} selected={null} onSelect={vi.fn()} onInsert={insert} /></ReactFlowProvider>);
    await expect.element(page.getByRole('button', { name: 'Inspect Local partner' })).toBeVisible();
    for (const label of ['Domestic', 'Otherwise']) await expect.element(page.getByText(label, { exact: true })).toBeVisible();
    expect(host.querySelectorAll('.flow-tile').length).toBe(3);
    expect(host.querySelector('.flow-pass')).not.toBeNull();
    // the unknown endpoint of the step in a way marks that step, not the router
    const station = (name: string) => [...host.querySelectorAll('.flow-station')].find(s => s.textContent?.includes(name))!;
    expect(station('Local partner').querySelector('.flow-station-marks .error, .flow-station-marks .warning')).not.toBeNull();
    expect(station('By currency').querySelector('.flow-station-marks .error, .flow-station-marks .warning')).toBeNull();
    // the ways meet at one point, and only the line from it to the next step has an arrow
    expect(host.querySelectorAll('.flow-join').length).toBe(1);
    const into = (end: string) => [...host.querySelectorAll('.react-flow__edge')].filter(e => e.getAttribute('data-id')?.endsWith(end));
    expect(into('#pass').length).toBe(1);
    expect(into('#join').length).toBe(2);
    for (const line of [...into('#pass'), ...into('#join')]) expect(line.querySelector('[marker-end]')).toBeNull();
    expect(into('->/steps/1')[0]!.querySelector('[marker-end]')).not.toBeNull();
    await page.getByRole('button', { name: 'Add a step: First step of the branch Otherwise', exact: true }).click();
    expect(insert).toHaveBeenCalledWith(['steps', 0, 'otherwise', 'steps', 0]);
  } finally {
    root.unmount();
    host.remove();
  }
});

describe('the picture of a router with ways', () => {
  const context = { endpoints: [], flows: [], steps: [{ type: 'mapping', configSchema: {} }] };
  // what a reader reads on the canvas: the tiles, their names, the systems, the ways' labels, the buttons on the lines and
  // the flow's title and description
  const read = '.flow-tile, .flow-caption, .flow-participant, .flow-branch-label, .flow-connection-actions .ant-btn, .flow-line-label, '
    + '.flow-boundary-title > *, .flow-boundary-header p';
  // the box of what an element shows: the description's text, not the whole line it may take
  const shown = (el: Element) => {
    const box = el.getBoundingClientRect();
    if (el.tagName !== 'P') return box;
    const range = document.createRange();
    range.selectNodeContents(el);
    const text = range.getBoundingClientRect();
    return new DOMRect(box.left, box.top, Math.min(box.right, text.right) - box.left, box.height);
  };
  const name = (el: Element) => `${el.className.toString().split(' ')[0]} "${el.getAttribute('aria-label') ?? el.textContent ?? ''}"`;

  const flow = (steps: string) => `schemaVersion: 1\nkind: flow\ntitle: Orders\nid: orders\nfrom: { endpoint: orders-in }\ndelivery: { mode: sync }\nsteps:\n${steps}`;
  // a send in every way, the middle one on the router's line
  const everyWay = flow(`  - type: route
    id: r00001
    name: By kind
    routes:
      - { id: w00001, name: A, when: /a, steps: [{ type: to, id: a00001, name: to a, endpoint: pa }] }
      - { id: w00002, name: B, when: /b, steps: [{ type: to, id: a00002, name: to b, endpoint: pb }] }
    otherwise: { id: w00003, steps: [{ type: to, id: a00003, name: to c, endpoint: pc }] }
  - { type: log, id: a00004, name: after }
`);
  // two sends one after the other, closer than their receivers are wide
  const twoSends = flow(`  - { type: log, id: a00004, name: first }
  - { type: to, id: a00001, name: to a, endpoint: pa }
  - { type: to, id: a00002, name: to b, endpoint: pb }
  - { type: log, id: a00005, name: after }
`);
  const straight = flow(`  - { type: log, id: a00001, name: first }
  - { type: log, id: a00002, name: second }
  - { type: log, id: a00003, name: third }
  - { type: log, id: a00004, name: fourth }
`);
  // the flows the editor's changes of ways leave: a router from the palette last in its list, and one in the middle with a
  // step in its first branch; branches added, copied, moved and removed; a step moved into a branch
  const routerOf = (text: string) => (parse(text) as { steps: Record<string, unknown>[] }).steps[0]!;
  const lastRouter = edit(straight, ...addStep(view(straight, context, en), ['steps', 4], 'route'));
  const midRouter = edit(straight, ...addStep(view(straight, context, en), ['steps', 1], 'route'));
  const stepInBranch = edit(midRouter, ...addStep(view(midRouter, context, en), ['steps', 1, 'routes', 0, 'steps', 0], 'log'));
  // a send in every way, written over lines, as the editor changes them
  const blockWays = flow(`  - type: route
    id: r00001
    name: By kind
    routes:
${['a', 'b'].map((w, i) => `      - id: w0000${i + 1}\n        name: ${w.toUpperCase()}\n        when: /${w}\n        steps:\n          - type: to\n            id: a0000${i + 1}\n            name: to ${w}\n            endpoint: p${w}\n`).join('')}    otherwise:
      id: w00003
      steps:
        - type: to
          id: a00003
          name: to c
          endpoint: pc
  - type: log
    id: a00004
    name: after
`);
  const added = edit(blockWays, ...addWay(view(blockWays, context, en).ids!, ['steps', 0], routerOf(blockWays)));
  const copied = edit(added, ...copyWay(view(added, context, en).ids!, routerOf(added), ['steps', 0, 'routes', 0], (routerOf(added).routes as unknown[])[0]));
  const moved = edit(copied, ...moveRow(['steps', 0, 'routes'], 3, 0));
  const removed = edit(moved, ...removeWay(routerOf(moved), ['steps', 0, 'routes', 2]), ...removeWay(routerOf(moved), ['steps', 0, 'otherwise']));
  const intoBranch = edit(blockWays, ...moveToList(view(blockWays, context, en), ['steps', 1], ['steps', 0, 'routes', 1, 'steps']));
  // the flows Turn into branches leaves: a route with two rules and an otherwise, its send by prop after it, and a step
  // after that or none
  const byProp = (after: string) => flow(`  - type: route
    id: r00001
    name: By kind
    prop: kind
    routes:
      - { when: /a, set: a }
      - { when: /b, set: b }
    otherwise: c
  - type: to
    id: a00001
    name: send
    byProp: kind
    endpoints: { a: pa, b: pb, c: pc }
${after}`);
  const receivers = { ...context, endpoints: ['pa', 'pb', 'pc'].map(id => ({ id, path: `p/endpoints/${id}.yaml`, scheme: 'http', direction: 'out' as const })) };
  const turned = (text: string) => {
    const offer = branchesOffer(view(text, receivers, en), parse(text) as Record<string, unknown>, ['steps', 0], en);
    if (offer === null || 'why' in offer) throw new Error('not offered');
    return edit(text, ...offer.turn());
  };
  const turnedMiddle = turned(byProp('  - { type: log, id: a00004, name: after }\n'));
  const turnedLast = turned(byProp(''));
  // each picture by its name, and a step whose tile shows once it is drawn
  for (const [title, text, step] of [['By currency', BY_CURRENCY, 'By currency'], ['By region', BY_REGION, 'By region'],
    ['By size', BY_PARTNER, 'By size'], ['a send in every way', everyWay, 'By kind'], ['two sends', twoSends, 'first'],
    ['a straight line', straight, 'first'], ['a router added last', lastRouter, 'Router'], ['a router added in the middle', midRouter, 'Router'],
    ['a step added to an empty branch', stepInBranch, 'log'], ['a branch added', added, 'By kind'], ['a branch copied', copied, 'By kind'],
    ['a branch moved', moved, 'By kind'], ['branches removed', removed, 'By kind'], ['a step moved into a branch', intoBranch, 'after'],
    ['a route turned into branches', turnedMiddle, 'after'], ['a route last in its list turned into branches', turnedLast, 'By kind']] as const) {
    for (const direction of ['horizontal', 'vertical'] as const) {
      it(`lays nothing a reader reads over anything else: ${title}, ${direction}`, async () => {
        const host = document.createElement('div');
        Object.assign(host.style, { width: '1400px', height: '900px' });
        document.body.append(host);
        const root = createRoot(host);
        try {
          const drawn = view(text, context, en);
          root.render(<ReactFlowProvider><FlowCanvas view={drawn} selected={null} onSelect={vi.fn()} onInsert={vi.fn()} direction={direction} /></ReactFlowProvider>);
          await expect.element(page.getByRole('button', { name: `Inspect ${step}` })).toBeVisible();
          // the lines come once the nodes are measured: wait for all of them
          const edges = canvasGraph(drawn, direction === 'vertical', false).edges.length;
          await expect.poll(() => host.querySelectorAll('.react-flow__edge').length).toBe(edges);
          const boxes = [...host.querySelectorAll(read)].map(el => ({ el, box: shown(el) })).filter(({ box }) => box.width > 0 && box.height > 0);
          const over: string[] = [];
          boxes.forEach((a, i) => boxes.slice(i + 1).forEach(b => {
            const wide = Math.min(a.box.right, b.box.right) - Math.max(a.box.left, b.box.left);
            const high = Math.min(a.box.bottom, b.box.bottom) - Math.max(a.box.top, b.box.top);
            if (wide > 0.5 && high > 0.5) over.push(`${name(a.el)} over ${name(b.el)}`);
          }));
          // the flow's title shows in full
          const named = host.querySelector('.flow-boundary-name')!;
          expect(named.scrollWidth, 'the title is cut').toBeLessThanOrEqual(named.clientWidth);
          // the lines, as points every 3 px on the screen; a line may touch only its own label and buttons
          const lines = [...host.querySelectorAll('.react-flow__edge')].flatMap(g => [...g.querySelectorAll<SVGPathElement>('path.react-flow__edge-path')].map(path => {
            const screen = path.getScreenCTM()!;
            const length = path.getTotalLength();
            const points = Array.from({ length: Math.floor(length / 3) + 1 }, (_, i) => new DOMPoint(path.getPointAtLength(i * 3).x, path.getPointAtLength(i * 3).y).matrixTransform(screen));
            return { id: g.getAttribute('data-id') ?? '', points };
          }));
          const inside = (p: DOMPoint, box: DOMRect, margin: number) => p.x > box.left + margin && p.x < box.right - margin && p.y > box.top + margin && p.y < box.bottom - margin;
          for (const line of lines) {
            for (const { el, box } of boxes) {
              if (el.closest('[data-edge]')?.getAttribute('data-edge') === line.id) continue;
              if (line.points.some(p => inside(p, box, 2))) over.push(`the line ${line.id} through ${name(el)}`);
            }
          }
          // two lines cross, but never run together: away from where they start and end, no stretch of one lies on the other
          const near = (p: DOMPoint, q: DOMPoint, d: number) => Math.abs(p.x - q.x) < d && Math.abs(p.y - q.y) < d;
          lines.forEach((a, i) => lines.slice(i + 1).forEach(b => {
            const ends = [a.points[0]!, a.points.at(-1)!, b.points[0]!, b.points.at(-1)!];
            const shared = a.points.filter(p => !ends.some(e => near(p, e, 40)) && b.points.some(q => near(p, q, 1.5)));
            if (shared.length >= 3) over.push(`the line ${a.id} along ${b.id}`);
          }));
          // a way's line from its router runs level into the way's row, and its line to where the ways join runs level out of
          // it, the stretch its buttons stand on
          const kinds = new Map(canvasGraph(drawn, direction === 'vertical', false).edges.map(e => [e.id, e.kind]));
          const across = (p: DOMPoint) => (direction === 'vertical' ? p.x : p.y);
          for (const g of host.querySelectorAll('.react-flow__edge')) {
            const kind = kinds.get(g.getAttribute('data-id') ?? '');
            if (kind !== 'choice' && kind !== 'join') continue;
            const path = g.querySelector<SVGPathElement>('path.react-flow__edge-path')!;
            const length = path.getTotalLength();
            const run = Array.from({ length: 9 }, (_, i) => path.getPointAtLength(kind === 'join' ? (i * JOIN_STRAIGHT) / 8 : length - (i * JOIN_STRAIGHT) / 8));
            if (run.some(p => Math.abs(across(p) - across(run[0]!)) > 0.5)) over.push(`the line ${g.getAttribute('data-id')} turns in its way's row`);
          }
          expect(over).toEqual([]);
        } finally {
          root.unmount();
          host.remove();
        }
      });
    }
  }
});
