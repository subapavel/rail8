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
import { BRAND_BLUE, BRAND_BLUE_DARK, BRAND_INK } from './brand';
import { useText, type Language } from './language';
import { LOOK, lookTheme } from './looks';
import 'antd/dist/reset.css';
import './workspace.css';

/** Ant Design's own texts in each language of the UI; ProComponents and the dates of dayjs follow its `locale`. */
const ANT_LOCALES: Readonly<Record<Language, ConfigProviderProps['locale']>> = { en: enUS, de: deDE, cs: csCZ, ru: ruRU };

type Mode = 'light' | 'dark';
const ModeContext = createContext<Mode>('light');
export const useRail8Mode = () => useContext(ModeContext);

const preference = 'rail8.theme';

/** The global tokens of both modes, which differ only in colour. */
const TOKEN = { fontFamily: 'Inter, "Segoe UI", sans-serif', fontSize: 16, borderRadius: 5 }; // untranslated: the names of fonts

/**
 * The colour seeds of each mode: its primary colour and its links are the mark's blue for that mode, from which the
 * mode derives the rest. On the dark mode's light blue a primary button writes the mark's ink, as white would be faint.
 */
const SEEDS = {
  light: { token: { colorPrimary: BRAND_BLUE, colorInfo: BRAND_BLUE }, components: {} },
  dark: { token: { colorPrimary: BRAND_BLUE_DARK, colorInfo: BRAND_BLUE_DARK }, components: { Button: { primaryColor: BRAND_INK } } },
} as const;

/** A table's rows stand as tall as a control with its label: the compact size's small cells, padded by `paddingSM` above and below. */
const ROW_PADDING = theme.getDesignToken({ algorithm: theme.compactAlgorithm, token: TOKEN }).paddingSM;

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
 * The theme of the workspace and of everything Ant Design mounts outside it, with the notification context: compact
 * sizing, Ant Design's texts in the language the UI shows, a loading icon that leaves a button at once, and a light or
 * dark mode. The mode starts from the choice saved in localStorage, or else from the system's preference. `children`
 * is called with whether the mode is dark and a function that switches it; a switch is saved in localStorage when the
 * browser allows it.
 */
export function Rail8Theme({ children }: { children: (dark: boolean, toggle: () => void) => ReactNode }) {
  const [mode, setMode] = useState(initialMode);
  const { language } = useText();
  const dark = mode === 'dark';
  const look = lookTheme(LOOK, dark);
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
        algorithm: [dark ? theme.darkAlgorithm : theme.defaultAlgorithm, ...(look.compact === false ? [] : [theme.compactAlgorithm])],
        cssVar: { key: 'rail8' },
        token: { ...TOKEN, ...SEEDS[mode].token, ...look.token },
        components: {
          ...look.components,
          Typography: { titleMarginTop: 0, ...look.components?.Typography },
          Layout: { headerHeight: 52, ...look.components?.Layout },
          Table: { ...(look.compact === false ? {} : { cellPaddingBlockSM: ROW_PADDING }), ...look.components?.Table },
          ...SEEDS[mode].components,
        },
      }}
      // A button's own loading icon is shown while it loads and removed as soon as it stops. The default one shrinks
      // away instead, and when that motion does not end, its "loading" stays in the name of a button that is done.
      button={{ loadingIcon: <LoadingOutlined /> }}
    >
      <App
        className={`rail8-app rail8-look-${LOOK}`}
        style={{
          colorScheme: mode,
          ['--rail8-heading-font' as string]: look.headingFont,
          ['--rail8-header-height' as string]: look.shell && `${look.shell.headerHeight}px`,
          ['--rail8-card-shadow' as string]: look.shell?.cardShadow,
          ['--rail8-card-ring' as string]: look.shell?.cardRing,
          ['--rail8-tracking' as string]: look.shell?.tracking,
          ['--rail8-heading-tracking' as string]: look.shell?.headingTracking,
        }}
      >
        <ModeContext.Provider value={mode}>{children(dark, toggle)}</ModeContext.Provider>
      </App>
    </ConfigProvider>
  );
}
