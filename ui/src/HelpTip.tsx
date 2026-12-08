import { QuestionCircleOutlined } from '@ant-design/icons';
import { theme, Tooltip, type TooltipProps } from 'antd';
import type { ReactNode } from 'react';
import { useText, type Texts } from './language';

/** A help icon opens its text on hover and on focus, so a keyboard reaches it as a mouse does. */
const TRIGGER: TooltipProps['trigger'] = ['hover', 'focus'];

/** The question mark icon that stands for a help text: reached by Tab and named "About" `name` for a screen reader. */
function icon({ t }: Texts, name: string) {
  return <QuestionCircleOutlined role="img" tabIndex={0} aria-label={t('frame.about', { name })} />;
}

/**
 * The `tooltip` of a form field (Form.Item) whose label is `label`: its help text `help` behind a question mark icon
 * beside the label, shown on hover and on focus. None when the field has no help.
 */
export function helpTip(texts: Texts, label: string, help: ReactNode) {
  if (help === '' || help === undefined || help === null) return undefined;
  return { title: help, trigger: TRIGGER, icon: icon(texts, label) };
}

/**
 * The help text `help` of what `name` heads, such as a card's title, behind a question mark icon placed after it, in the
 * colour of a description, shown on hover and on focus.
 */
export function HelpIcon({ name, help }: { name: string; help: ReactNode }) {
  const texts = useText();
  const { token } = theme.useToken();
  return (
    <Tooltip title={help} trigger={TRIGGER}>
      <span style={{ marginInlineStart: token.marginXS, color: token.colorTextDescription, fontSize: token.fontSize, fontWeight: 'normal' }}>{icon(texts, name)}</span>
    </Tooltip>
  );
}
