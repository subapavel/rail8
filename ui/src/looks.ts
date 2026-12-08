import type { ThemeConfig } from 'antd';
import '@fontsource-variable/inter';
import '@fontsource-variable/open-sans';
import '@fontsource-variable/geist';
import '@fontsource-variable/source-sans-3';
import '@fontsource-variable/onest';
import '@fontsource-variable/jetbrains-mono';
import '@fontsource-variable/nunito-sans';
import '@fontsource-variable/literata';
import '@fontsource-variable/source-code-pro';
import '@fontsource-variable/ibm-plex-sans';
import '@fontsource/ibm-plex-mono/400.css';
import '@fontsource/ibm-plex-mono/500.css';
import { BRAND_BLUE, BRAND_BLUE_DARK, FONT_CODE, FONT_TEXT, FRAME_DARK, FRAME_LIGHT } from './brand';

/** The looks the exploration compares: today's, and three new ones made of tokens and fonts alone. */
export type Look = 'today' | 'colony' | 'crisp' | 'warm' | 'dense';

/** The look this build shows, chosen by `VITE_RAIL8_LOOK` when the UI is built; today's when it is not set. */
export const LOOK: Look = (import.meta.env.VITE_RAIL8_LOOK as Look | undefined) ?? 'today';

/**
 * Other neutral families for look D's light mode, picked with VITE_RAIL8_BG: the page, the sunken fills (table header,
 * hover, disabled fields), the lines and the tertiary text, each set tuned together so every text keeps WCAG AA.
 * 1 a white page, cards told apart by their line and shadow; 2 a cool page toward the brand blue; 3 a warm paper;
 * 4 a faint sage, a green grey that reads as a colour.
 */
const BACKGROUNDS: Record<string, Partial<typeof FRAME_LIGHT>> = {
  '1': {
    bg: '#ffffff', sunken: '#f5f6f8', border: '#dcdfe6', soft: '#eceef2', tertiary: '#687080',
    ring: '0 0 0 1px #dcdfe6',
  },
  '2': { bg: '#f2f6fc', sunken: '#e9f0f9', border: '#d3deec', soft: '#e3ebf5', tertiary: '#5c6878' },
  '3': { bg: '#f8f5ef', sunken: '#f0ebe1', border: '#e2dacb', soft: '#ece6da', tertiary: '#655d50' },
  '4': { bg: '#edf3ee', sunken: '#e2ebe4', border: '#cddbd0', soft: '#dde7df', tertiary: '#56685b' },
};
const BACKGROUND = BACKGROUNDS[String(import.meta.env.VITE_RAIL8_BG ?? '')] ?? {};

/**
 * Other typefaces for look D, picked with VITE_RAIL8_FONT, each with the size and the tracking of body text and
 * headings that suit it: 1 Open Sans, the open stand-in nearest to Segoe UI; 2 IBM Plex Sans; 3 Geist; 4 Source Sans 3.
 */
const TYPEFACES: Record<string, { family: string; size: number; tracking: string; headingTracking: string }> = {
  '1': { family: '"Open Sans Variable", "Segoe UI", sans-serif', size: 14, tracking: '0', headingTracking: '-0.01em' }, // untranslated: the names of fonts
  '2': { family: '"IBM Plex Sans Variable", "Segoe UI", sans-serif', size: 14, tracking: '0', headingTracking: '-0.005em' }, // untranslated: the names of fonts
  '3': { family: '"Geist Variable", "Segoe UI", sans-serif', size: 14, tracking: '-0.005em', headingTracking: '-0.02em' }, // untranslated: the names of fonts
  '4': { family: '"Source Sans 3 Variable", "Segoe UI", sans-serif', size: 15, tracking: '0', headingTracking: '-0.005em' }, // untranslated: the names of fonts
};
const TYPEFACE = TYPEFACES[String(import.meta.env.VITE_RAIL8_FONT ?? '')] ?? {
  family: FONT_TEXT, size: 14, tracking: '-0.011em', headingTracking: '-0.011em',
};

/** The tokens of ProLayout's frame: its background, its side menu and its header. */
export type FrameTokens = { bgLayout?: string; sider?: Record<string, string>; header?: Record<string, string> };

/** What a look sets in one mode: Ant Design's tokens, its components' tokens, the frame's tokens and the headings' font. */
export type LookTheme = {
  token: ThemeConfig['token'];
  components: ThemeConfig['components'];
  frame: FrameTokens;
  headingFont?: string;
  /** Whether the look keeps the compact size; it does unless it says false. */
  compact?: boolean;
  /** The frame's own sizes and the cards' shadow, where the look changes them. */
  shell?: { siderWidth: number; headerHeight: number; cardShadow: string; cardRing: string; tracking: string; headingTracking: string };
};

/** Status colours whose text passes WCAG AA on their own tag background, for the cool looks. */
const STATES = {
  light: {
    colorSuccess: '#1a7f37', colorSuccessBg: '#e9f6ec', colorSuccessBorder: '#a9dbb6',
    colorWarning: '#8a5a00', colorWarningBg: '#fdf3d9', colorWarningBorder: '#efd28c',
    colorError: '#c4232c', colorErrorBg: '#fdecec', colorErrorBorder: '#f3b9bb',
  },
  dark: {
    colorSuccess: '#4ac26b', colorSuccessBg: '#11291a', colorSuccessBorder: '#1f4d2c',
    colorWarning: '#e0aa3e', colorWarningBg: '#2e2410', colorWarningBorder: '#5a461b',
    colorError: '#ff7b72', colorErrorBg: '#33171a', colorErrorBorder: '#67292c',
  },
};

const FONTS = {
  crisp: { ui: '"Onest Variable", "Segoe UI", sans-serif', code: '"JetBrains Mono Variable", ui-monospace, monospace' },
  warm: { ui: '"Nunito Sans Variable", "Segoe UI", sans-serif', heading: '"Literata Variable", Georgia, serif', code: '"Source Code Pro Variable", ui-monospace, monospace' },
  dense: { ui: '"IBM Plex Sans Variable", "Segoe UI", sans-serif', code: '"IBM Plex Mono", ui-monospace, monospace' },
};

/** Crisp: a white page, cards parted by thin lines, a stronger heading weight, and the blue marking where one is. */
function crisp(dark: boolean): LookTheme {
  const c = dark
    ? { page: '#0e1116', line: '#2a303b', strong: '#3b4350', text: '#e8ebf0', tertiary: '#9ba5b4', head: '#141922', selected: '#13263d' }
    : { page: '#ffffff', line: '#e3e7ee', strong: '#cfd5df', text: '#0d1420', tertiary: '#5d6878', head: '#f7f9fc', selected: '#e8f1fc' };
  const blue = dark ? BRAND_BLUE_DARK : BRAND_BLUE;
  return {
    token: {
      fontFamily: FONTS.crisp.ui,
      fontFamilyCode: FONTS.crisp.code,
      fontWeightStrong: 700,
      colorTextBase: c.text,
      colorTextTertiary: c.tertiary,
      colorTextDescription: c.tertiary,
      ...STATES[dark ? 'dark' : 'light'],
      colorBgLayout: c.page,
      colorBgContainer: c.page,
      colorBorderSecondary: c.line,
      colorBorder: c.strong,
      colorSplit: c.line,
      boxShadowTertiary: `0 0 0 1px ${c.line}`,
    },
    components: {
      Card: { headerFontSize: 17 },
      Table: { headerBg: c.head, headerSplitColor: 'transparent', borderColor: c.line },
      Tabs: { itemSelectedColor: blue, inkBarColor: blue },
      Typography: { fontWeightStrong: 700 },
    },
    frame: {
      bgLayout: c.page,
      header: { colorBgHeader: c.page },
      sider: { colorMenuBackground: c.page, colorBgMenuItemSelected: c.selected, colorTextMenuSelected: blue, colorMenuItemDivider: c.line },
    },
  };
}

/** Warm: an off-white paper, a serif for headings over a humanist sans, softer corners, and a terracotta accent for where one is. */
function warm(dark: boolean): LookTheme {
  const c = dark
    ? { page: '#1b1814', card: '#24201b', line: '#3a332b', text: '#f2ebe0', tertiary: '#b5aa9a', accent: '#f0a273', accentBg: '#3a281d', head: '#2b2620', success: '#7cc48a', successBg: '#1f3325', successLine: '#36573f', warning: '#e3b25a', warningBg: '#3a2e17', warningLine: '#5e4a22', error: '#f08a7e', errorBg: '#3d211d', errorLine: '#66352e' }
    : { page: '#f6f1e9', card: '#fffdf9', line: '#e8dfd1', text: '#2a241f', tertiary: '#6b6156', accent: '#a8401a', accentBg: '#f8e6da', head: '#faf5ee', success: '#27703f', successBg: '#e8f3ea', successLine: '#b5d8bf', warning: '#9a5c00', warningBg: '#fbf0dc', warningLine: '#ecd09a', error: '#b83226', errorBg: '#fbe9e5', errorLine: '#efbdb4' };
  return {
    token: {
      fontFamily: FONTS.warm.ui,
      fontFamilyCode: FONTS.warm.code,
      borderRadius: 9,
      borderRadiusLG: 14,
      borderRadiusSM: 6,
      colorTextBase: c.text,
      colorTextTertiary: c.tertiary,
      colorTextDescription: c.tertiary,
      colorBgLayout: c.page,
      colorBgContainer: c.card,
      colorBorderSecondary: c.line,
      colorSplit: c.line,
      colorSuccess: c.success,
      colorSuccessBg: c.successBg,
      colorSuccessBorder: c.successLine,
      colorWarning: c.warning,
      colorWarningBg: c.warningBg,
      colorWarningBorder: c.warningLine,
      colorError: c.error,
      colorErrorBg: c.errorBg,
      colorErrorBorder: c.errorLine,
      boxShadowTertiary: `0 0 0 1px ${c.line}`,
    },
    components: {
      Card: { headerFontSize: 18 },
      Table: { headerBg: c.head },
      Tabs: { itemSelectedColor: c.accent, inkBarColor: c.accent, itemHoverColor: c.accent },
    },
    frame: {
      bgLayout: c.page,
      header: { colorBgHeader: c.page },
      sider: { colorMenuBackground: c.page, colorBgMenuItemSelected: c.accentBg, colorTextMenuSelected: c.accent, colorMenuItemDivider: c.line },
    },
    headingFont: FONTS.warm.heading,
  };
}

/** Dense professional: smaller type, tight corners, high contrast, a dark side menu in both modes, and monospace for values. */
function dense(dark: boolean): LookTheme {
  const c = dark
    ? { page: '#0b0b0d', card: '#121215', line: '#27272c', strong: '#3a3a42', text: '#f4f4f5', secondary: '#c4c4cc', tertiary: '#9a9aa4', head: '#18181c' }
    : { page: '#ffffff', card: '#ffffff', line: '#e2e2e6', strong: '#c8c8d0', text: '#09090b', secondary: '#3f3f46', tertiary: '#5b5b64', head: '#f6f6f7' };
  const menu = dark
    ? { bg: '#050506', text: '#c4c4cc', title: '#8f8f99', selectedBg: '#1d2b3d', selected: '#ffffff', divider: '#1f1f24', hover: '#16161a', disabled: '#6e6e78' }
    : { bg: '#16161a', text: '#d0d0d6', title: '#9696a0', selectedBg: '#24364f', selected: '#ffffff', divider: '#2a2a30', hover: '#222228', disabled: '#7c7c86' };
  return {
    token: {
      fontFamily: FONTS.dense.ui,
      fontFamilyCode: FONTS.dense.code,
      fontSize: 15,
      borderRadius: 3,
      borderRadiusLG: 4,
      borderRadiusSM: 2,
      fontWeightStrong: 600,
      colorText: c.text,
      colorTextHeading: c.text,
      colorTextSecondary: c.secondary,
      colorTextTertiary: c.tertiary,
      colorTextDescription: c.tertiary,
      colorTextLabel: c.secondary,
      colorBgLayout: c.page,
      colorBgContainer: c.card,
      colorBorderSecondary: c.line,
      colorSplit: c.line,
      colorBorder: c.strong,
      ...STATES[dark ? 'dark' : 'light'],
      boxShadowTertiary: `0 0 0 1px ${c.line}`,
    },
    components: {
      Card: { headerFontSize: 15 },
      Menu: { itemDisabledColor: menu.disabled },
      Table: { headerBg: c.head, headerColor: c.secondary, headerSplitColor: 'transparent' },
      Descriptions: { colorTextTertiary: c.secondary },
    },
    frame: {
      bgLayout: c.page,
      header: { colorBgHeader: c.card },
      sider: {
        colorMenuBackground: menu.bg,
        colorTextMenu: menu.text,
        colorTextMenuTitle: menu.title,
        colorTextMenuSecondary: menu.text,
        colorTextMenuSelected: menu.selected,
        colorTextMenuItemHover: menu.selected,
        colorTextMenuActive: menu.selected,
        colorBgMenuItemSelected: menu.selectedBg,
        colorBgMenuItemHover: menu.hover,
        colorBgMenuItemActive: menu.hover,
        colorMenuItemDivider: menu.divider,
        colorBgCollapsedButton: menu.bg,
        colorTextCollapsedButton: menu.text,
        colorTextCollapsedButtonHover: menu.selected,
      },
    },
  };
}

/**
 * Like Colony: Colony's theme and frame, from its sources. A light cool page with white surfaces: the side menu, the
 * header and the cards, which carry a soft shadow and 10 px corners; Inter; the default (not compact) density; tables
 * with a sunken header and no column splits; muted status colours. Rail8's own blue stays the primary colour, and the
 * few of Colony's text and status colours that fall below WCAG AA are darkened until they pass.
 */
function colony(dark: boolean): LookTheme {
  const c = dark ? FRAME_DARK : { ...FRAME_LIGHT, ...BACKGROUND };
  const shadow = c.shadow;
  const blue = dark ? BRAND_BLUE_DARK : BRAND_BLUE;
  return {
    compact: false,
    token: {
      fontFamily: TYPEFACE.family,
      fontFamilyCode: FONT_CODE,
      fontSize: TYPEFACE.size,
      fontWeightStrong: 600,
      borderRadius: 6,
      borderRadiusLG: 10,
      motionDurationMid: '0.18s',
      motionEaseOut: 'cubic-bezier(0.22, 0.61, 0.36, 1)',
      colorText: c.text,
      colorTextHeading: c.text,
      colorTextSecondary: c.secondary,
      colorTextLabel: c.secondary,
      colorTextTertiary: c.tertiary,
      colorTextDescription: c.tertiary,
      colorTextQuaternary: c.muted,
      colorTextPlaceholder: c.muted,
      colorBgLayout: c.bg,
      colorBgContainer: c.surface,
      colorBgElevated: c.raised,
      colorFillAlter: c.sunken,
      colorBgContainerDisabled: c.sunken,
      colorBorder: c.border,
      colorBorderSecondary: c.border,
      colorSplit: c.soft,
      colorSuccess: c.success,
      colorSuccessBg: c.successBg,
      colorSuccessBorder: c.successBg,
      colorWarning: c.warning,
      colorWarningBg: c.warningBg,
      colorWarningBorder: c.warningBg,
      colorError: c.error,
      colorErrorBg: c.errorBg,
      colorErrorBorder: c.errorBg,
      boxShadowSecondary: shadow,
      boxShadowTertiary: shadow,
    },
    components: {
      Layout: { bodyBg: c.bg, headerBg: c.surface, siderBg: c.surface, headerHeight: 60, headerPadding: '0 16px' },
      Menu: { itemBorderRadius: 6, itemMarginInline: 8, activeBarWidth: 0 },
      Card: { borderRadiusLG: 10 },
      Table: { headerBg: c.sunken, headerSplitColor: 'transparent', borderColor: c.soft, rowHoverBg: c.sunken },
    },
    frame: {
      bgLayout: c.bg,
      header: { colorBgHeader: c.surface },
      sider: {
        colorMenuBackground: c.surface,
        colorBgMenuItemSelected: c.selected,
        colorTextMenuSelected: blue,
        colorTextMenu: c.secondary,
        colorTextMenuTitle: c.tertiary,
        colorMenuItemDivider: c.soft,
        colorBgMenuItemHover: c.sunken,
      },
    },
    shell: { siderWidth: 232, headerHeight: 60, cardShadow: shadow, cardRing: c.ring, tracking: TYPEFACE.tracking, headingTracking: TYPEFACE.headingTracking },
  };
}

/** The tokens of `look` in the dark or the light mode; today's look sets none. */
export function lookTheme(look: Look, dark: boolean): LookTheme {
  if (look === 'colony') return colony(dark);
  if (look === 'crisp') return crisp(dark);
  if (look === 'warm') return warm(dark);
  if (look === 'dense') return dense(dark);
  return { token: {}, components: {}, frame: {} };
}
