import { adapterTranslations, titledSchemes } from '../../adapterTitles';
import type { Texts } from '../../language';
import { componentText, type ComponentTexts, type TextBundle } from '../componentTexts';
import { exactlyOne, KNOWN_TYPES, problemText, readForm, shownFields, type ComponentForms, type SettingsRule, type SettingsTab } from '../settings';
import { checkFields } from './steps';
import type { FlowIngress, FlowProblem, Path, ValueField } from './types';

/**
 * The translations into `language` of the texts of each adapter of `ingress` that has a title or describes a flow form,
 * each asked of `load`; English when `language` is, or the node was not asked. A bundle that cannot be had leaves that
 * adapter's texts in English.
 */
export async function adapterTextsOf(
  ingress: FlowIngress | undefined,
  language: string,
  load: (scheme: string, language: string) => Promise<TextBundle | null>,
): Promise<ComponentTexts> {
  const described = Object.entries(ingress?.forms ?? {}).flatMap(([scheme, forms]) => (forms.described.flow ? [scheme] : []));
  return adapterTranslations([...new Set([...titledSchemes(ingress?.names), ...described])], language, load);
}

/**
 * The flow form of an adapter in one direction: its fields, each named by its key in the settings, its rules over them,
 * and the tabs its fields are on, each with its label in the language asked for.
 */
export interface AdapterForm {
  fields: ValueField[];
  rules: SettingsRule[];
  tabs: SettingsTab[];
}

/**
 * The flow form of the adapter of `scheme` for a sender (`in`) or a send (`out`), as its `forms` describe it: the fields
 * that serve that direction, with their labels, help and choices in `texts`' language, a field of a type the form draws
 * no control for as a raw one; the rules whose first field is one of them; and its tabs, labelled in `texts`' language. Undefined when the forms are not known,
 * the adapter does not serve the direction, or its flow form describes nothing.
 */
export function adapterForm(forms: ComponentForms | undefined, scheme: string, direction: 'in' | 'out', texts: ComponentTexts): AdapterForm | undefined {
  if (forms === undefined || forms.reach[direction] === undefined || !forms.described.flow) return undefined;
  const read = readForm({ described: true, tabs: forms.tabs, fields: forms.flow, rules: [] });
  const text = (key: string | undefined, english: string) => componentText(texts, scheme, key, english);
  const fields = read.fields
    .filter((f) => f.directions.includes(direction))
    .map(
      (f): ValueField => ({
        ...f,
        type: KNOWN_TYPES.has(f.type) ? (f.type as ValueField['type']) : 'raw',
        label: text(f.labelKey, typeof f.label === 'string' ? f.label : f.name),
        help: text(f.helpKey, typeof f.help === 'string' ? f.help : ''),
        ...(f.choiceLabels === undefined
          ? {}
          : { choiceLabels: Object.fromEntries(Object.entries(f.choiceLabels).map(([value, label]) => [value, text(f.choiceKeys?.[value], label)])) }),
      }),
    );
  const names = new Set(fields.map((f) => f.name));
  const tabs = forms.tabs.map((tab) => ({ ...tab, label: text(tab.labelKey, tab.label) }));
  return { fields, rules: forms.rules.filter((r) => names.has(r.fields[0] ?? '')), tabs };
}

/**
 * The fields of `form` for the adapter's settings `values`, each named below `prefix` (`settings.path`); a field shown
 * only while another has one of some values is hidden while it has none of them.
 */
export function settingsFields(form: AdapterForm, prefix: string, values: Record<string, unknown>): ValueField[] {
  const shown = shownFields({ format: 2, described: true, tabs: [], fields: form.fields, rules: [] }, values);
  return form.fields.map((f) => ({ ...f, name: `${prefix}.${f.name}`, ...(shown.has(f.name) ? {} : { hidden: true as const }) }));
}

const present = (value: unknown) => value !== null && value !== undefined;

/**
 * What is wrong with the adapter's settings `values` at `at` for `form`, in `texts`' language, and the keys no field of
 * it describes: each field shown, then each such key, which a sender (`in`) or a send (`out`) with the adapter called
 * `adapter` does not take, then the rules.
 */
export function checkSettings(
  texts: Texts,
  form: AdapterForm,
  values: Record<string, unknown>,
  at: Path,
  adapter: string,
  direction: 'in' | 'out',
): { problems: FlowProblem[]; strays: Record<string, unknown> } {
  const shown = shownFields({ format: 2, described: true, tabs: [], fields: form.fields, rules: [] }, values);
  const problems = checkFields(texts, form.fields.filter((f) => shown.has(f.name)), values, at);
  const names = new Set(form.fields.map((f) => f.name));
  const strays = Object.fromEntries(Object.entries(values).filter(([key]) => !names.has(key)));
  for (const key of Object.keys(strays)) problems.push({ path: [...at, key], message: texts.t(`flows.view.setting.unknown.${direction}`, { adapter }) });
  for (const rule of form.rules) {
    if (rule.kind === 'exactlyOne' && rule.fields.filter((name) => present(values[name])).length !== 1) {
      problems.push({ path: at, message: problemText(texts, exactlyOne(rule.fields), form.fields) });
    }
  }
  return { problems, strays };
}
