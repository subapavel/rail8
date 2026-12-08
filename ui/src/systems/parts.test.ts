import { describe, expect, it } from 'vitest';
import { textsIn } from '../language';
import type { StepLabel } from '../stepLabels';
import type { ConnectionUse } from './api';
import { usedAs } from './parts';

describe('usedAs', () => {
  const en = textsIn('en');
  const use = (path: string, labels: StepLabel[] | null): ConnectionUse => ({
    flow: { id: 'sales/orders', title: 'Orders' },
    package: { name: 'sales', title: 'Sales', repository: null },
    path,
    labels,
  });

  it('names the sender, and a step by its labels, the calls first', () => {
    expect(usedAs(en, use('from', null))).toBe("As the flow's sender");
    expect(usedAs(en, use('k3f9x2', [{ name: 'send', type: 'to' }]))).toBe('At step send');
    expect(usedAs(en, use('m8q1ab/q81mzc', [{ name: null, type: 'process', process: 'deliver' }, { name: null, type: 'to' }]))).toBe(
      'At step deliver › Send to an endpoint',
    );
  });

  it("names an unnamed step of a type the UI has no title for, such as a plugin's, as a step, never by its type", () => {
    expect(usedAs(en, use('k3f9x2', [{ name: null, type: 'acme.sign' }]))).toBe('At a step');
    expect(usedAs(en, use('k3f9x2', null))).toBe('At a step');
  });
});
