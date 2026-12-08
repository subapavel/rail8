import { LoadingOutlined } from '@ant-design/icons';
import { App, ConfigProvider, theme, type ConfigProviderProps } from 'antd';
import { createContext, useContext, useState, type ReactNode } from 'react';
import csCZ from 'antd/locale/cs_CZ';
import deDE from 'antd/locale/de_DE';
import enUS from 'antd/locale/en_US';
import ruRU from 'antd/locale/ru_RU';
import 'dayjs/locale/cs';
import 'dayjs/locale/de';
import 'dayjs/locale/ru';
import { BRAND_BLUE, BRAND_BLUE_DARK, BRAND_INK, FONT_CODE, FONT_TEXT, FRAME_DARK, FRAME_LIGHT } from './brand';
import { useText, type Language } from './language';
import '@fontsource-variable/inter';
import '@fontsource-variable/jetbrains-mono';
import 'antd/dist/reset.css';
import './workspace.css';

/** Ant Design's own texts in each language of the UI; ProComponents and the dates of dayjs follow its `locale`. */
const ANT_LOCALES: Readonly<Record<Language, ConfigProviderProps['locale']>> = { en: enUS, de: deDE, cs: csCZ, ru: ruRU };

export type Mode = 'light' | 'dark';
const ModeContext = createContext<Mode>('light');
export const useRail8Mode = () => useContext(ModeContext);

const preference = 'rail8.theme';

/** The height of the frame's header and of the side menu's first row, in pixels. */
export const HEADER_HEIGHT = 60;

/** The width of the open side menu, in pixels. */
export const SIDER_WIDTH = 232;

/** The global tokens of both modes, which differ only in colour: Inter at 14 px, 6 px corners and 10 px on cards. */
const TOKEN = {
  fontFamily: FONT_TEXT,
  fontFamilyCode: FONT_CODE,
  fontSize: 14,
  fontWeightStrong: 600,
  borderRadius: 6,
  borderRadiusLG: 10,
  motionDurationMid: '0.18s',
  motionEaseOut: 'cubic-bezier(0.22, 0.61, 0.36, 1)',
};

/** The palette of each mode: the page, the surfaces on it, its lines, its text and its states, all AA on their backgrounds. */
const FRAME = { light: FRAME_LIGHT, dark: FRAME_DARK } as const;

/**
 * The tokens of each mode. Its primary colour and its links are the mark's blue for that mode; on the dark mode's light
 * blue a primary button writes the mark's ink, as white would be faint. White surfaces stand on a light grey page;
 * tables have a sunken header and no lines between their columns; states are muted.
 */
function seeds(mode: Mode): Pick<NonNullable<ConfigProviderProps['theme']>, 'token' | 'components'> {
  const c = FRAME[mode];
  const blue = mode === 'dark' ? BRAND_BLUE_DARK : BRAND_BLUE;
  return {
    token: {
      colorPrimary: blue,
      colorInfo: blue,
      colorText: c.text,
      colorTextHeading: c.text,
      colorTextSecondary: c.secondary,
      colorTextLabel: c.secondary,
      colorTextTertiary: c.tertiary,
      colorTextDescription: c.tertiary,
      // The faintest text is a disabled control's, which WCAG does not hold to a contrast.
      colorTextQuaternary: c.muted,
      colorTextPlaceholder: c.tertiary,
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
      boxShadowSecondary: c.shadow,
      boxShadowTertiary: c.shadow,
    },
    components: {
      Typography: { titleMarginTop: 0 },
      Layout: { bodyBg: c.bg, headerBg: c.surface, siderBg: c.surface, headerHeight: HEADER_HEIGHT, headerPadding: '0 16px' },
      Menu: { itemBorderRadius: 6, itemMarginInline: 8, activeBarWidth: 0 },
      Table: { headerBg: c.sunken, headerSplitColor: 'transparent', borderColor: c.soft, rowHoverBg: c.sunken },
      ...(mode === 'dark' ? { Button: { primaryColor: BRAND_INK } } : {}),
    },
  };
}

/** The tokens of ProLayout's frame in `mode`: the page behind it, the side menu and the header, white over the page. */
export function frameTokens(mode: Mode) {
  const c = FRAME[mode];
  return {
    bgLayout: c.bg,
    header: { colorBgHeader: c.surface },
    sider: {
      colorMenuBackground: c.surface,
      colorBgMenuItemSelected: c.selected,
      colorTextMenuSelected: mode === 'dark' ? BRAND_BLUE_DARK : BRAND_BLUE,
      colorTextMenu: c.secondary,
      colorTextMenuTitle: c.tertiary,
      colorMenuItemDivider: c.soft,
      colorBgMenuItemHover: c.sunken,
    },
  };
}

function initialMode(): Mode {
  try {
    const saved = localStorage.getItem(preference);
    if (saved === 'dark' || saved === 'light') return saved;
  } catch {
    /* Storage is optional. */
  }
  return matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

/**
 * The theme of the workspace and of everything Ant Design mounts outside it, with the notification context: the
 * default sizing, the bundled Inter and JetBrains Mono, Ant Design's texts in the language the UI shows, a loading icon that leaves a button at once, and a light or
 * dark mode. The mode starts from the choice saved in localStorage, or else from the system's preference. `children`
 * is called with whether the mode is dark and a function that switches it; a switch is saved in localStorage when the
 * browser allows it.
 */
export function Rail8Theme({ children }: { children: (dark: boolean, toggle: () => void) => ReactNode }) {
  const [mode, setMode] = useState(initialMode);
  const { language } = useText();
  const dark = mode === 'dark';
  const { token, components } = seeds(mode);
  const toggle = () => {
    const next = dark ? 'light' : 'dark';
    setMode(next);
    try {
      localStorage.setItem(preference, next);
    } catch {
      /* Use the preference for this session. */
    }
  };
  return (
    <ConfigProvider
      locale={ANT_LOCALES[language]}
      componentSize="middle"
      theme={{
        algorithm: dark ? theme.darkAlgorithm : theme.defaultAlgorithm,
        cssVar: { key: 'rail8' },
        token: { ...TOKEN, ...token },
        components,
      }}
      // A button's own loading icon is shown while it loads and removed as soon as it stops. The default one shrinks
      // away instead, and when that motion does not end, its "loading" stays in the name of a button that is done.
      button={{ loadingIcon: <LoadingOutlined /> }}
    >
      <App
        className="rail8-app"
        style={{
          colorScheme: mode,
          ['--rail8-header-height' as string]: `${HEADER_HEIGHT}px`,
          ['--rail8-card-shadow' as string]: FRAME[mode].shadow,
        }}
      >
        <ModeContext.Provider value={mode}>{children(dark, toggle)}</ModeContext.Provider>
      </App>
    </ConfigProvider>
  );
}
