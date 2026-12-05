import { Button, theme } from 'antd';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { BRAND_BLUE, BRAND_BLUE_DARK, BRAND_INK } from './brand';
import { Rail8Theme } from './theme';

let root: Root | null = null;

afterEach(() => {
  root?.unmount();
  root = null;
  document.body.innerHTML = '';
  localStorage.removeItem('rail8.theme');
});

/** Writes the primary colour and the colour of links of the theme it is drawn in, and draws a primary and a danger button. */
function Sample() {
  const { token } = theme.useToken();
  return (
    <>
      <output aria-label="primary">{token.colorPrimary}</output>
      <output aria-label="link">{token.colorLink}</output>
      <Button type="primary">Save</Button>
      <Button type="primary" danger>
        Delete
      </Button>
    </>
  );
}

/** Draws the sample in the mode `mode`; returns its primary colour, its colour of links, and the text colours of its buttons. */
async function sampleIn(mode: 'light' | 'dark') {
  localStorage.setItem('rail8.theme', mode);
  const host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  root.render(<Rail8Theme>{() => <Sample />}</Rail8Theme>);
  await expect.element(page.getByRole('status', { name: 'primary' })).toBeInTheDocument();
  const text = (name: string) => getComputedStyle(page.getByRole('button', { name }).element()).color;
  return {
    primary: page.getByRole('status', { name: 'primary' }).element().textContent,
    link: page.getByRole('status', { name: 'link' }).element().textContent,
    onPrimary: text('Save'),
    onDanger: text('Delete'),
  };
}

/** The colours the dark mode derives from the seed `seed`. */
const darkFrom = (seed: string) => theme.getDesignToken({ algorithm: [theme.darkAlgorithm, theme.compactAlgorithm], token: { colorPrimary: seed, colorInfo: seed } });

/** `hex` as the browser writes a computed colour. */
const rgb = (hex: string) => `rgb(${[1, 3, 5].map((i) => parseInt(hex.slice(i, i + 2), 16)).join(', ')})`;

describe('the theme', () => {
  test('takes the blue of the mark as its primary colour and the colour of its links in the light mode, white on a primary button', async () => {
    const light = await sampleIn('light');
    expect(light.primary).toBe(BRAND_BLUE);
    expect(light.link).toBe(BRAND_BLUE);
    expect(light.onPrimary).toBe(rgb('#ffffff'));
  });

  test("derives both in the dark mode from the mark's dark blue, writes the mark's ink on a primary button, and white on a danger one", async () => {
    const derived = darkFrom(BRAND_BLUE_DARK);
    expect(derived.colorPrimary).not.toBe(darkFrom(BRAND_BLUE).colorPrimary);
    const dark = await sampleIn('dark');
    expect(dark.primary).toBe(derived.colorPrimary);
    expect(dark.link).toBe(derived.colorLink);
    expect(dark.onPrimary).toBe(rgb(BRAND_INK));
    expect(dark.onDanger).toBe(rgb('#ffffff'));
  });
});
