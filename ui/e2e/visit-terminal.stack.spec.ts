import { execFile } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { delimiter } from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { expect, test } from '@playwright/test';

test('the message inspector shows the outcome at the pipeline boundary', async ({ page }) => {
  const ids = ['returned', 'threw', 'unknown'].map(outcome => `ui-${outcome}-${randomUUID()}`);
  const root = new URL('../../', import.meta.url);
  const classpath = ['platform/node/target/lib/*', 'platform/runtime/target/test-classes', 'platform/testkit/target/classes']
    .map(path => fileURLToPath(new URL(path, root))).join(delimiter);
  await promisify(execFile)('java', ['-cp', classpath, 'dev.rail8.runtime.admin.VisitRunsFixture', ...ids]);
  for (const [index, label] of ['Returned', 'Threw', 'Unknown'].entries()) {
    await page.goto('/');
    await page.getByRole('menuitem', { name: 'Messages', exact: true }).click();
    await page.getByRole('textbox', { name: 'Message id' }).fill(ids[index]!);
    await page.getByRole('button', { name: 'Open', exact: true }).click();
    const execution = page.getByRole('region', { name: 'Execution 1' });
    await expect(execution.getByText(label, { exact: true })).toBeVisible();
    if (label === 'Returned') {
      await execution.getByRole('button', { name: /Step 1 · Failed/ }).click();
      await expect(execution.getByText(/discarded/i)).toBeVisible();
    } else if (label === 'Threw') {
      await expect(execution.getByText('caller failed after continuation', { exact: false })).toBeVisible();
      await expect(execution.getByRole('button', { name: /Step 2 · Forwarded/ })).toBeVisible();
    }
  }
});
