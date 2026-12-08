import { describe, expect, it } from 'vitest';
import { newFlowText } from './NewFlow';

describe('the text of a new flow', () => {
  it('gives its one step an id of the form every step has', () => {
    const draws = [13, 0, 0, 0, 0, 1];
    const text = newFlowText('Orders', 'orders', 'orders-in', 'erp-out', undefined, () => draws.shift()!);
    expect(text).toContain('steps:\n  - type: to\n    id: naaaab\n    endpoint: erp-out\n');
  });

  it('gives its step the faults it retries when they are known, and none of its own when not', () => {
    const text = newFlowText('Orders', 'orders', 'orders-in', 'erp-out', [{ on: 'timeout' }, { on: 'status', codes: '429,500-599' }], () => 0);
    expect(text).toContain('    endpoint: erp-out\n    retryOn:\n      - "on": timeout\n      - "on": status\n        codes: 429,500-599\n');
    expect(newFlowText('Orders', 'orders', 'orders-in', 'erp-out', undefined, () => 0)).not.toContain('retryOn');
  });
});
