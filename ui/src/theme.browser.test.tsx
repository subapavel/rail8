import { Button, theme, type GlobalToken } from 'antd';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, describe, expect, test } from 'vitest';
import { page } from 'vitest/browser';
import { BRAND_BLUE, BRAND_BLUE_DARK, BRAND_INK } from './brand';
import { frameTokens, Rail8Theme } from './theme';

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
const darkFrom = (seed: string) => theme.getDesignToken({ algorithm: theme.darkAlgorithm, token: { colorPrimary: seed, colorInfo: seed } });

/** The tokens of the theme in the mode `mode`, as a component drawn in it reads them. */
async function tokensIn(mode: 'light' | 'dark'): Promise<GlobalToken> {
  localStorage.setItem('rail8.theme', mode);
  const host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  function Read() {
    return <output aria-label="tokens">{JSON.stringify(theme.useToken().token)}</output>;
  }
  root.render(<Rail8Theme>{() => <Read />}</Rail8Theme>);
  await expect.element(page.getByRole('status', { name: 'tokens' })).toBeInTheDocument();
  return JSON.parse(page.getByRole('status', { name: 'tokens' }).element().textContent) as GlobalToken;
}

/** The WCAG contrast ratio of two opaque CSS colours. */
function contrast(a: string, b: string) {
  const luminance = (colour: string) => {
    // A canvas writes an opaque colour back as #rrggbb.
    const pen = document.createElement('canvas').getContext('2d')!;
    pen.fillStyle = colour;
    const hex = String(pen.fillStyle);
    expect(hex).toMatch(/^#[0-9a-f]{6}$/i);
    const linear = (i: number) => {
      const c = parseInt(hex.slice(i, i + 2), 16) / 255;
      return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
    };
    return 0.2126 * linear(1) + 0.7152 * linear(3) + 0.0722 * linear(5);
  };
  const [x, y] = [luminance(a), luminance(b)];
  return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
}

/** The pairs of text and background of the mode `mode` below WCAG AA (4.5 : 1), each written as "text on background". */
async function belowAA(mode: 'light' | 'dark') {
  const token = await tokensIn(mode);
  const frame = frameTokens(mode);
  const texts = ['colorText', 'colorTextHeading', 'colorTextSecondary', 'colorTextLabel', 'colorTextTertiary', 'colorTextDescription', 'colorTextPlaceholder',
    'colorLink', 'colorPrimary', 'colorSuccess', 'colorSuccessText', 'colorWarning', 'colorWarningText', 'colorError', 'colorErrorText'] as const;
  const grounds = ['colorBgLayout', 'colorBgContainer', 'colorBgElevated', 'colorFillAlter'] as const;
  const pairs: [string, string, string, string][] = [
    ...texts.flatMap((text) => grounds.map((ground) => [text, token[text], ground, token[ground]] as [string, string, string, string])),
    ...(['Success', 'Warning', 'Error'] as const).map((state) => [`color${state}`, token[`color${state}`], `color${state}Bg`, token[`color${state}Bg`]] as [string, string, string, string]),
    ['a primary button', mode === 'dark' ? BRAND_INK : token.colorTextLightSolid, 'colorPrimary', token.colorPrimary],
    ['menu', frame.sider.colorTextMenu, 'menu background', frame.sider.colorMenuBackground],
    ['menu title', frame.sider.colorTextMenuTitle, 'menu background', frame.sider.colorMenuBackground],
    ['selected menu item', frame.sider.colorTextMenuSelected, 'its background', frame.sider.colorBgMenuItemSelected],
    ['menu', frame.sider.colorTextMenu, 'hovered item', frame.sider.colorBgMenuItemHover],
  ];
  return pairs.filter(([, text, , ground]) => contrast(text, ground) < 4.5).map(([text, , ground]) => `${text} on ${ground}`);
}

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

  test.each(['light', 'dark'] as const)('writes every text on every background of the %s mode with at least WCAG AA contrast', async (mode) => {
    expect(await belowAA(mode)).toEqual([]);
  });
});
