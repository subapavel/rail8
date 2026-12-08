/** The blue of Rail8's mark: the seed the light mode derives its primary colour, its links and the colours made from them from. */
export const BRAND_BLUE = '#0066cc';

/** The mark's blue on a dark ground: the seed the dark mode derives the same colours from. */
export const BRAND_BLUE_DARK = '#92c5f9';

/** The mark's ink: the text on a primary button in the dark mode, whose blue is too light for white text. */
export const BRAND_INK = '#151515';

/** The light mode's surfaces, lines, text and states: the page, the panels on it and what sits in a panel. */
export const FRAME_LIGHT = {
  bg: '#f7f8fa', surface: '#ffffff', raised: '#ffffff', sunken: '#f1f3f6', border: '#e3e6ec', soft: '#eef0f4',
  text: '#1c2230', secondary: '#545c6b', tertiary: '#687080', muted: '#8a92a1', selected: '#e9f2ff',
  success: '#2a735a', successBg: '#e7f2ee', warning: '#8c6118', warningBg: '#f8f0de', error: '#c63a28', errorBg: '#fbedea',
  shadow: '0 1px 2px rgb(28 34 48 / 5%), 0 6px 16px -8px rgb(28 34 48 / 14%)',
  /** A line drawn around a card that has no border of its own, where the page is as light as the card; none here. */
  ring: '0 0 0 0 transparent',
};

/** The same colours for the dark mode. */
export const FRAME_DARK: typeof FRAME_LIGHT = {
  bg: '#14161b', surface: '#1b1e25', raised: '#21252d', sunken: '#101216', border: '#2c313b', soft: '#23272f',
  text: '#e9ecf2', secondary: '#a8b0be', tertiary: '#868e9c', muted: '#78808e', selected: '#14243c',
  success: '#62b593', successBg: '#14261f', warning: '#cfa45c', warningBg: '#2b2313', error: '#e9705c', errorBg: '#2e1a16',
  shadow: '0 1px 2px rgb(0 0 0 / 40%), 0 6px 16px -8px rgb(0 0 0 / 60%)',
  ring: '0 0 0 0 transparent',
};

/** The typeface of the text, bundled with the UI, and the faces that stand in while it loads. */
export const FONT_TEXT = '"Inter Variable", Inter, -apple-system, "Segoe UI", Roboto, sans-serif'; // untranslated: the names of fonts

/** The typeface of values shown as code. */
export const FONT_CODE = '"JetBrains Mono Variable", "JetBrains Mono", ui-monospace, Consolas, monospace'; // untranslated: the names of fonts
