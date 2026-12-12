import type { AdminApi, Listed, Status, StepRecord } from '../../src/messages/admin';
import { NOW } from './world';

// The first flow and its failing delivery come from the application's existing message pictures.
export const flows = [
  { id: 'demo/orders', name: 'Orders to the partner', pkg: 'Demo', sender: 'E-shop', receiver: 'ACME ERP' },
  { id: 'demo/returns', name: 'Returns from the shop', pkg: 'Demo', sender: 'E-shop', receiver: 'ACME ERP' },
  { id: 'billing/invoices', name: 'Invoice delivery', pkg: 'Billing', sender: 'Billing', receiver: 'Finance ERP' },
  { id: 'billing/payments', name: 'Payment confirmation', pkg: 'Billing', sender: 'Finance ERP', receiver: 'Billing' },
  { id: 'catalog/products', name: 'Product catalogue sync', pkg: 'Catalogue', sender: 'Product hub', receiver: 'E-shop' },
];
export type Flow = (typeof flows)[number];
export type Sample = Listed & { attempts: number; steps: StepRecord[]; captured: boolean; traceSession?: number };
export const initialTraceStart = +NOW - 615_000;
export const initialTraceEnd = initialTraceStart + 15 * 60_000;
export const statuses: Status[] = ['completed', 'failed', 'running', 'cancelled'];
const sinceMinutes = (minutes: number) => new Date(+NOW - minutes * 60_000).toISOString();

function history(flow: Flow, startedAt: string, status: Status, retry: boolean): StepRecord[] {
  const steps: StepRecord[] = [];
  for (let attempt = 1; attempt <= (retry ? 2 : 1); attempt++) {
    const start = Date.parse(startedAt) + (attempt - 1) * 31_000;
    const names = [null, 'Validate', 'Map document', 'Send to ' + flow.receiver];
    const times = [0, 3, 10, 25];
    const last = status === 'running' || status === 'cancelled' ? 1 : 3;
    for (let n = attempt === 1 ? 0 : 1; n <= last; n++) {
      const failed = n === 3 && (status === 'failed' || (retry && attempt === 1));
      steps.push({
        attempt,
        step: n,
        path: String(n),
        labels: n ? [{ name: names[n]!, type: ['', 'validate', 'xslt', 'to'][n]! }] : null,
        startedAt: new Date(start + times[n]!).toISOString(),
        wallNanos: [0, 4_000_000, 7_000_000, 32_000_000][n]!,
        outcome: failed ? 'FAILED' : 'OK',
        error: failed ? 'Connection refused' : null,
        cpuNanos: null,
        body: { hash: '', size: 0, kept: false },
      });
    }
  }
  return steps;
}

export async function samples(api: AdminApi): Promise<Sample[]> {
  const existing = await api.list({ from: sinceMinutes(1440), to: NOW.toISOString() });
  const first = flows[0]!;
  const listed = await Promise.all(
    existing.items.map(async (row): Promise<Sample> => {
      const timeline = await api.timeline(row.id);
      const steps = timeline?.steps ?? history(first, row.startedAt, row.status, false);
      const end = steps.at(-1)!;
      return {
        ...row,
        steps,
        attempts: end.attempt,
        captured: row.id === 'm-7f3a',
        durationNanos: (Date.parse(end.startedAt) - Date.parse(row.startedAt)) * 1_000_000 + end.wallNanos,
      };
    }),
  );
  const volume = [78, 20, 112, 52, 18];
  for (const [f, flow] of flows.entries()) {
    for (let i = 1; i <= volume[f]!; i++) {
      // Include older traffic so the three time ranges are genuinely different.
      const age = i % 9 === 0 ? 70 + i : 1 + ((i * 13 + f * 7) % 59);
      const status: Status = i % 29 === 0 && f !== 3 ? 'failed' : i % 43 === 0 ? 'cancelled' : age < 4 ? 'running' : 'completed';
      const startedAt = sinceMinutes(age + i / 1000);
      const retry = status === 'failed' && i % 2 === 0;
      const steps = history(flow, startedAt, status, retry);
      const last = steps.at(-1)!;
      listed.push({
        id: 'm-' + (0x8100 + f * 256 + i).toString(16),
        flow: flow.id,
        startedAt,
        status,
        steps,
        attempts: last.attempt,
        captured: false,
        keys: { document: 'D-' + (1000 + f * 256 + i) },
        durationNanos: (Date.parse(last.startedAt) - Date.parse(startedAt)) * 1_000_000 + last.wallNanos,
      });
    }
  }
  // The trace session in the example covered this flow, including both attempts of m-7f3a.
  for (const row of listed)
    row.captured = row.flow === first.id && Date.parse(row.startedAt) >= initialTraceStart && Date.parse(row.startedAt) < initialTraceEnd;
  return listed.sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt));
}

/** A new synthetic delivery, separate from the historical failure the operator was inspecting. */
export function nextDelivery(flow: Flow, at: number, sequence: number): Sample {
  const startedAt = new Date(at).toISOString();
  const steps = history(flow, startedAt, 'failed', false);
  const last = steps.at(-1)!;
  return {
    id: 'm-' + (0xa000 + sequence).toString(16),
    flow: flow.id,
    startedAt,
    status: 'failed',
    keys: { document: 'D-' + (9000 + sequence) },
    durationNanos: (Date.parse(last.startedAt) - at) * 1e6 + last.wallNanos,
    attempts: 1,
    steps,
    captured: true,
  };
}

export type Snapshot = { body: string; headers: Record<string, string>; properties: Record<string, string> };

/** The picture fixtures have four stages. Adjacent steps share the same exchange at their boundary. */
export function stepExchange(sample: Sample, flow: Flow, step: StepRecord): { before: Snapshot; after?: Snapshot } {
  const document = Object.values(sample.keys)[0]!;
  const kind =
    (
      {
        'demo/orders': 'Order',
        'demo/returns': 'Return',
        'billing/invoices': 'Invoice',
        'billing/payments': 'Payment',
        'catalog/products': 'Product',
      } as Record<string, string>
    )[flow.id] ?? 'Document';
  const input: Snapshot = {
    body: '<' + kind.toLowerCase() + ' id="' + document + '" />',
    headers: { 'Content-Type': 'application/xml', 'X-Message-ID': sample.id, 'X-Source-Format': 'shop-v1' },
    properties: { sourceSystem: flow.sender, attempt: String(step.attempt) },
  };
  const valid: Snapshot = { ...input, properties: { ...input.properties, validated: 'true' } };
  const mapped: Snapshot = {
    body: '<' + kind + '>\n  <' + kind + 'ID>' + document + '</' + kind + 'ID>\n</' + kind + '>',
    headers: { 'Content-Type': 'application/xml; charset=utf-8', 'X-Message-ID': sample.id, 'X-Document-Type': kind },
    properties: { ...valid.properties, targetSystem: flow.receiver, mappingVersion: '2' },
  };
  const stages = [input, input, valid, mapped, mapped];
  return { before: stages[step.step]!, after: step.outcome === 'FAILED' ? undefined : stages[step.step + 1] };
}

export function time(at: string | number, precise = false) {
  return new Intl.DateTimeFormat('cs-CZ', {
    timeZone: 'Europe/Prague',
    hour: '2-digit',
    minute: '2-digit',
    second: precise ? '2-digit' : undefined,
    fractionalSecondDigits: precise ? 3 : undefined,
  }).format(new Date(at));
}
