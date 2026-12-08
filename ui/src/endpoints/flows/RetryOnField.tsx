import { PlusCircleOutlined } from '@ant-design/icons';
import { Button, Flex, Form, Tag, Typography } from 'antd';
import { useText } from '../../language';
import { FieldControl, helpTip } from '../FieldControl';
import type { PanelEdit } from './FlowPanel';
import { setField } from './ops';
import { defaultsOf, entryOf, type RetryEntry } from './retryOn';
import type { FlowProblem, StepForm } from './types';
import { pointer } from './view';

/**
 * The faults of the send of `form` that may pass to a retry, `retryOn`, among the conditions `retry` offers: each a chip,
 * on while the list names it, with the codes of a coded one on below it and what is wrong with them; or, without a list,
 * that the earlier rules hold. With `edit`, a chip turned on or off writes the list in the order the adapter declares its
 * conditions, codes are written as typed, and a send without a list can be given the adapter's default one.
 */
export function RetryOnField({ form, retry, problems, edit }: { form: StepForm; retry: NonNullable<StepForm['retry']>; problems: FlowProblem[]; edit?: PanelEdit }) {
  const texts = useText();
  const { t } = texts;
  const at = [...form.path, 'retryOn'];
  const label = t('flows.retry.field');
  const tip = helpTip(texts, label, t('flows.retry.help'));
  const set = (next: RetryEntry[]) => edit?.change(setField(form.path, form.values, 'retryOn', next, false), pointer(at));
  const value = form.values.retryOn;
  if (!Array.isArray(value)) {
    return (
      <Form className="rail8-property-form" size="small" labelAlign="start" labelWrap colon={false}>
        <Form.Item label={label} tooltip={tip}>
          <Typography.Text type="secondary">{t('flows.retry.earlier')}</Typography.Text>
          {edit !== undefined && (
            <Button type="link" icon={<PlusCircleOutlined aria-hidden />} onClick={() => set(defaultsOf(retry.offered))}>
              {t('flows.retry.useDefaults')}
            </Button>
          )}
        </Form.Item>
      </Form>
    );
  }
  const entries = value as RetryEntry[];
  const chosen = (names: readonly string[]) =>
    set(retry.offered.filter((c) => names.includes(c.name)).map((c) => entries.find((e) => e.on === c.name) ?? entryOf(c)));
  return (
    <Form className="rail8-property-form" size="small" labelAlign="start" labelWrap colon={false}>
      <Form.Item label={label} tooltip={tip}>
        <Flex role="group" aria-label={label}>
          <Tag.CheckableTagGroup
            multiple
            disabled={edit === undefined}
            value={entries.map((e) => e.on)}
            options={retry.offered.map((c) => ({ value: c.name, label: c.label }))}
            onChange={chosen}
          />
        </Flex>
      </Form.Item>
      {entries.map((entry, i) => {
        const condition = retry.offered.find((c) => c.name === entry.on);
        if (condition?.coded !== true) return null;
        const path = [...at, i, 'codes'];
        const problem = problems.find((p) => pointer(p.path) === pointer(path));
        return (
          <FieldControl
            key={`${edit?.generation ?? 0}-${entry.on}`}
            field={{
              name: `${entry.on}.codes`,
              label: t('flows.retry.codes', { condition: condition.label }),
              help: t('flows.retry.codes.help', { min: String(condition.min), max: String(condition.max) }),
              type: 'text',
              tab: 'general',
              required: true,
              directions: ['out'],
            }}
            value={entry.codes}
            readOnly={edit === undefined}
            onChange={(next) => edit?.change(setField([...at, i], entry as unknown as Record<string, unknown>, 'codes', next, true), pointer(path))}
            onInvalid={() => {}}
            {...(problem === undefined ? {} : { problem: problem.message })}
          />
        );
      })}
    </Form>
  );
}
