import type { EndpointSettings } from './settings';

// the texts of any component; this module adds how an endpoint's settings show in them
export { componentText, ENGLISH, PLATFORM, type ComponentTexts, type TextBundle } from '../componentTexts';
import { componentText, type ComponentTexts } from '../componentTexts';

/**
 * `settings` of a component of `scheme` as they show in `texts`' language: each tab's label, each field's label and
 * help, and each choice's label that the component describes, translated; the UI's own texts, such as the reply's
 * limit, as they are.
 */
export function translatedSettings(settings: EndpointSettings, scheme: string, texts: ComponentTexts): EndpointSettings {
  if (texts.bundles.size === 0) return settings;
  const say = (key: string | undefined, english: string) => componentText(texts, scheme, key, english);
  return {
    ...settings,
    tabs: settings.tabs.map((tab) => ({ ...tab, label: say(tab.labelKey, tab.label) })),
    fields: settings.fields.map((field) => ({
      ...field,
      ...(typeof field.label === 'string' ? { label: say(field.labelKey, field.label) } : {}),
      ...(typeof field.help === 'string' ? { help: say(field.helpKey, field.help) } : {}),
      ...(field.choiceLabels === undefined
        ? {}
        : { choiceLabels: Object.fromEntries(Object.entries(field.choiceLabels).map(([value, label]) => [value, say(field.choiceKeys?.[value], label)])) }),
    })),
  };
}
