import { page } from 'vitest/browser';

/**
 * The tooltip that shows `shown` once the pointer rests on the help icon named `about`, such as "About Host": a field's
 * or a heading's help text lives there and not on the screen.
 */
export async function helpOf(about: string, shown: string | RegExp) {
  await page.getByRole('img', { name: about, exact: true }).hover();
  return page.getByRole('tooltip').filter({ hasText: shown });
}
