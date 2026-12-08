import { describe, expect, it } from 'vitest';
import { newFlowText } from './NewFlow';

describe('the text of a new flow', () => {
  it('gives its one step an id of the form every step has', () => {
    const draws = [13, 0, 0, 0, 0, 1];
    const text = newFlowText('Orders', 'orders', 'orders-in', 'erp-out', () => draws.shift()!);
    expect(text).toContain('steps:\n  - type: to\n    id: naaaab\n    endpoint: erp-out\n');
  });
});
