import { ArrowDownOutlined, ArrowUpOutlined, DeleteOutlined, PlusCircleOutlined } from '@ant-design/icons';
import { Alert, AutoComplete, Button, Flex, Form, Input, Segmented, Select, Table, Tabs, Typography, type AutoCompleteProps } from 'antd';
import { createContext, useContext, useId, useState, type ReactNode } from 'react';
import { say, useText, type Texts } from '../../language';
import { ActionIcon, RowActions, type RowAction } from '../../rows';
import { FieldControl, helpTip } from '../FieldControl';
import { RawOptions } from '../RawOptions';
import type { Op } from './edit';
import { addEntry, addOtherwise, addWay, copyWay, moveRow, removeRow, removeWay, renameEntry, setField, setKeys, setPropKind, stepsHeld } from './ops';
import { FLOW_PARTS, STEP_KEYS, stepTabFields } from './steps';
import { stepKind } from '../../stepLabels';
import type { FlowNode, FlowProblem, Path, StepField, StepForm, ValueField } from './types';
import { RetryOnField } from './RetryOnField';
import { pointer } from './view';
import { holdsWays } from './ways';

/** What the panel may change while the flow is edited. */
export interface PanelEdit {
  /**
   * Told the operations a change makes, or how to build them (a refusal of either is shown), and the key of the field it
   * changes: changes of one field in a row are undone at once. Answers whether the change was made.
   */
  change: (ops: Op[] | (() => Op[]), key?: string | null) => boolean;
  /** Told whether the field of `key` holds text that cannot become a value, which cannot be saved. */
  invalid: (key: string, bad: boolean) => void;
  /** Moves the selected step up (-1) or down (1) in its list. */
  move: (by: -1 | 1) => void;
  /** Deletes the selected step. */
  remove: () => void;
  /** Copies the selected step right after it, the copy and every step in it with new ids. */
  duplicate: () => void;
  /** The ids of the steps and ways of the file, which a new one never takes. */
  ids: ReadonlySet<string>;
  /** Whether the selected step can move up, and down, in its list. */
  up: boolean;
  down: boolean;
  /** The other lists of steps the selected step can be moved to the end of, with their names. */
  lists: { path: Path; label: string }[];
  /** Moves the selected step to the end of the list at `list`. */
  moveTo: (list: Path) => void;
  /** Renames the process `from` to `to`, and every call of it. */
  renameProcess: (from: string, to: string) => void;
  /** Deletes the process `name`. */
  deleteProcess: (name: string) => void;
  /** Asks for the name and the first step of a new process. */
  addProcess: () => void;
  /** Changes each time the text is set from outside the form (undo, save, reload): controls holding text of their own start again. */
  generation: number;
}

const shown = (value: unknown) => (value === undefined || value === null ? '' : typeof value === 'string' ? value : JSON.stringify(value));

const samePath = (a: Path, b: Path) => a.length === b.length && a.every((s, i) => b[i] === s);

/** Names the place of a problem by the step, process or flow it is in, and its field. */
const PlaceOf = createContext<(path: Path) => string>(pointer);

/** The problems at `path`, as a list, each after the name of its place. */
function Problems({ problems }: { problems: FlowProblem[] }) {
  const place = useContext(PlaceOf);
  if (problems.length === 0) return null;
  return (
    <Flex vertical>
      {problems.map((p, i) => (
        <Typography.Text key={i} type={p.warning === true ? 'warning' : 'danger'}>
          {place(p.path)}: {p.message}
        </Typography.Text>
      ))}
    </Flex>
  );
}

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);

/** What the form calls `field`: its label, else its name. */
const labelOf = (texts: Texts, field: StepField) => (field.label === undefined ? field.name : say(texts, field.label));

/** The problems at `at` or inside it. */
const inside = (problems: FlowProblem[], at: Path) => problems.filter((p) => at.every((s, i) => p.path[i] === s));

/**
 * One value of a row of a table: a select for a choice or true or false, else a text input, which takes empty text as
 * a value when its field is required. Read-only it shows the value.
 */
function Cell({ field, value, label, problem, onChange }: { field: StepField; value: unknown; label: string; problem: boolean; onChange?: (value: unknown) => void }) {
  const { t } = useText();
  const status = problem ? 'error' : undefined;
  if (onChange === undefined || field.type === 'list' || field.type === 'map' || field.type === 'raw') return <>{shown(value)}</>;
  if (field.type === 'choice' || field.type === 'boolean') {
    const values = field.type === 'boolean' ? ['true', 'false'] : (field.choices ?? []);
    return (
      <Select
        aria-label={label}
        virtual={false}
        value={shown(value)}
        status={status}
        aria-invalid={problem}
        options={[
          { value: '', label: t('endpoints.field.notSet') },
          ...(value !== undefined && value !== null && !values.includes(shown(value)) ? [{ value: shown(value), label: shown(value) }] : []),
          ...values.map((v) => ({ value: v, label: v })),
        ]}
        onChange={(chosen) => onChange(chosen === '' ? undefined : field.type === 'boolean' ? chosen === 'true' : chosen)}
      />
    );
  }
  return (
    <Input
      aria-label={label}
      value={shown(value)}
      status={status}
      aria-invalid={problem}
      onChange={({ target: { value: text } }) => onChange(text === '' && !field.required ? undefined : text)}
    />
  );
}

/**
 * The ways of a router as a table: one row per way, by its name and its condition, with how many steps it holds, then
 * its otherwise. While the flow is edited a way's name and condition change in place, and a way is added at the end,
 * moved up or down, copied, and removed with its steps, after a question when it holds any; never the last way with a
 * condition, whose Remove says why not. An otherwise is added when the router has none.
 */
function WaysTable({
  field,
  values,
  at,
  problems,
  edit,
}: {
  field: Extract<StepField, { type: 'list' }>;
  values: Record<string, unknown>;
  at: Path;
  problems: FlowProblem[];
  edit?: PanelEdit;
}) {
  const texts = useText();
  const { t } = texts;
  const routes = Array.isArray(values.routes) ? (values.routes as unknown[]) : [];
  const otherwise = isRecord(values.otherwise) ? values.otherwise : undefined;
  const router = at.slice(0, -1);
  const label = labelOf(texts, field);
  type Row = { key: number; way: unknown; path: Path };
  const rows: Row[] = [...routes.map((way, i) => ({ key: i, way, path: [...at, i] })), ...(otherwise === undefined ? [] : [{ key: -1, way: otherwise, path: [...router, 'otherwise'] }])];
  // the question asked before a way with steps goes: by its number and name, or as the otherwise
  const question = ({ key, way }: Row) => {
    const count = stepsHeld(way);
    if (count === 0) return {};
    const name = isRecord(way) && typeof way.name === 'string' && way.name !== '' ? way.name : undefined;
    const title =
      key < 0
        ? t('flows.panel.otherwise.remove', { count })
        : name === undefined
          ? t('flows.panel.way.remove', { number: key + 1, count })
          : t('flows.panel.way.removeNamed', { number: key + 1, name, count });
    return { confirm: { title } };
  };
  const actions = (row: Row): RowAction[] => {
    const i = row.key;
    const remove: RowAction = {
      key: 'remove', icon: 'delete', label: t('flows.panel.row.remove'), danger: true, run: () => void edit?.change(() => removeWay(values, row.path)),
      ...question(row),
      ...(i >= 0 && routes.length <= 1 ? { may: t('flows.ways.last') } : {}),
    };
    if (i < 0) return [remove];
    return [
      ...(i > 0 ? [{ key: 'up', icon: 'up' as const, label: t('flows.panel.up'), rare: true, run: () => void edit?.change(moveRow(at, i, i - 1)) }] : []),
      ...(i < routes.length - 1 ? [{ key: 'down', icon: 'down' as const, label: t('flows.panel.down'), rare: true, run: () => void edit?.change(moveRow(at, i, i + 1)) }] : []),
      { key: 'duplicate', icon: 'duplicate', label: t('flows.panel.duplicate'), rare: true, run: () => void edit?.change(() => copyWay(edit.ids, values, row.path, row.way)) },
      remove,
    ];
  };
  const cell = (f: StepField) => (_: unknown, row: Row) => {
    const way = isRecord(row.way) ? row.way : {};
    if (row.key < 0 && f.name === 'when') return <Typography.Text type="secondary">{t('flows.field.route.otherwise')}</Typography.Text>;
    const number = row.key < 0 ? routes.length + 1 : row.key + 1;
    return (
      <Cell
        field={f}
        value={way[f.name]}
        label={t('flows.panel.way.cell', { name: labelOf(texts, f), row: number })}
        problem={inside(problems, [...row.path, f.name]).length > 0}
        {...(edit === undefined || !isRecord(row.way)
          ? {}
          : { onChange: (next: unknown) => edit.change(setField(row.path, way, f.name, next, f.required), pointer([...row.path, f.name])) })}
      />
    );
  };
  return (
    <Form.Item label={label} tooltip={helpTip(texts, label, say(texts, field.help))}>
      <Table
        aria-label={label}
        size="small"
        pagination={false}
        dataSource={rows}
        columns={[
          ...field.item.map((f) => ({ title: labelOf(texts, f), key: f.name, render: cell(f) })),
          { title: t('flows.panel.way.steps'), key: 'steps', render: (_: unknown, { way }: Row) => stepsHeld(way) },
          ...(edit === undefined ? [] : [{ title: t('flows.panel.rowActions'), key: 'actions', render: (_: unknown, row: Row) => <RowActions actions={actions(row)} /> }]),
        ]}
      />
      {edit !== undefined && (
        <Flex gap="small" wrap>
          <Button type="link" icon={<PlusCircleOutlined aria-hidden />} onClick={() => edit.change(() => addWay(edit.ids, router, values))}>
            {t('flows.panel.way.add')}
          </Button>
          {otherwise === undefined && (
            <Button type="link" icon={<PlusCircleOutlined aria-hidden />} onClick={() => edit.change(() => addOtherwise(edit.ids, router, values))}>
              {t('flows.panel.otherwise.add')}
            </Button>
          )}
        </Flex>
      )}
      <Problems problems={inside(problems, at)} />
    </Form.Item>
  );
}

/**
 * A text input that offers `offers` below it and takes any other text too. Opened, it lists them all; once something is
 * typed, those that hold it, in any case.
 */
function OfferInput({ offers, ...props }: Omit<AutoCompleteProps<string>, 'options' | 'showSearch' | 'onOpenChange' | 'virtual'> & { offers: string[] }) {
  const [typed, setTyped] = useState(false);
  return (
    <AutoComplete
      {...props}
      virtual={false}
      options={offers.map((value) => ({ value, label: value }))}
      showSearch={{
        filterOption: (input, option) => !typed || String(option?.value).toLowerCase().includes(input.toLowerCase()),
        onSearch: () => setTyped(true),
      }}
      onOpenChange={(open) => {
        if (open) setTyped(false);
      }}
    />
  );
}

/**
 * The key of an entry of a map field, while the flow is edited: offered the field's `offers` that no other entry has,
 * renamed in place to one chosen, or when the field loses the focus or Enter is pressed, and held as typed, unsaveable,
 * while it is empty, taken or does not match the field's pattern. A `warning` the check gives its key marks it.
 */
function EntryKey({ field, name, taken, at, edit, warning }: { field: Extract<StepField, { type: 'map' }>; name: string; taken: string[]; at: Path; edit: PanelEdit; warning: boolean }) {
  const { t } = useText();
  const [text, setText] = useState(name);
  const key = `${pointer([...at, name])}#key`;
  const wrong =
    text === ''
      ? t('flows.panel.key.empty')
      : text !== name && taken.includes(text)
        ? t('flows.panel.key.taken')
        : field.key.pattern !== undefined && !new RegExp(`^(?:${field.key.pattern})$`).test(text)
          ? t('flows.panel.key.pattern', { pattern: field.key.pattern })
          : null;
  const commit = () => {
    if (wrong !== null) return;
    edit.invalid(key, false);
    edit.change(renameEntry(at, name, text));
  };
  return (
    <>
      <OfferInput
        aria-label={t('flows.panel.key.label', { name })}
        offers={(field.key.offers ?? []).filter((offer) => offer === name || !taken.includes(offer))}
        value={text}
        status={wrong !== null ? 'error' : warning ? 'warning' : undefined}
        aria-invalid={wrong !== null}
        onChange={(next: string) => {
          setText(next);
          edit.invalid(key, next !== name);
        }}
        onSelect={(chosen: string) => {
          setText(chosen);
          edit.invalid(key, false);
          edit.change(renameEntry(at, name, chosen));
        }}
        onBlur={commit}
        onInputKeyDown={(event) => {
          if (event.key === 'Enter') commit();
        }}
      />
      {wrong !== null && <Typography.Text type="danger">{wrong}</Typography.Text>}
    </>
  );
}

/**
 * A map field as a table: one row per entry, its key and its value. While the flow is edited an entry's value changes
 * in place, its key is renamed in place, and an entry is added at the end, under the first key offered that no entry has,
 * and removed, but the last one: its Remove says why not. Under the table is why no key is offered, when the field says.
 */
function MapTable({
  field,
  values,
  at,
  problems,
  edit,
}: {
  field: Extract<StepField, { type: 'map' }>;
  values: Record<string, unknown>;
  at: Path;
  problems: FlowProblem[];
  edit?: PanelEdit;
}) {
  const texts = useText();
  const { t } = texts;
  const value = values[field.name];
  const entries = isRecord(value) ? Object.entries(value) : [];
  const keys = entries.map(([k]) => k);
  const label = labelOf(texts, field);
  return (
    <Form.Item label={label} tooltip={helpTip(texts, label, say(texts, field.help))} extra={edit === undefined ? undefined : field.key.none}>
      <Table
        aria-label={label}
        size="small"
        pagination={false}
        dataSource={entries.map(([name, value]) => ({ key: name, name, value }))}
        columns={[
          {
            title: t('flows.panel.key.column'),
            key: 'name',
            render: (_, row) =>
              edit === undefined ? (
                row.name
              ) : (
                <EntryKey key={edit.generation} field={field} name={row.name} taken={keys} at={at} edit={edit} warning={problems.some((p) => p.entryKey === true && samePath(p.path, [...at, row.name]))} />
              ),
          },
          {
            title: labelOf(texts, field.value),
            key: 'value',
            render: (_, row) => (
              <Cell
                field={field.value}
                value={row.value}
                label={t('flows.panel.entry', { name: labelOf(texts, field.value), row: row.name })}
                problem={inside(problems, [...at, row.name]).some((p) => p.entryKey !== true)}
                {...(edit === undefined
                  ? {}
                  : { onChange: (next: unknown) => edit.change(setField(at, value as Record<string, unknown>, row.name, next, true), pointer([...at, row.name])) })}
              />
            ),
          },
          ...(edit === undefined
            ? []
            : [
                {
                  title: t('flows.panel.rowActions'),
                  key: 'actions',
                  // an entry is removed but the only one, whose Remove says why not
                  render: (_: unknown, row: { name: string }) => (
                    <RowActions
                      actions={[
                        {
                          key: 'remove', icon: 'delete', label: t('flows.panel.row.remove'), danger: true, run: () => void edit.change(removeRow(at, row.name)),
                          ...(entries.length > 1 ? {} : { may: t('flows.panel.row.last') }),
                        },
                      ]}
                    />
                  ),
                },
              ]),
        ]}
      />
      {edit !== undefined && (
        <Button type="link" icon={<PlusCircleOutlined aria-hidden />} onClick={() => edit.change(addEntry(at.slice(0, -1), values, field.name, '', field.key.offers))}>
          {t('flows.panel.addRow')}
        </Button>
      )}
      <Problems problems={inside(problems, at)} />
    </Form.Item>
  );
}

/** How a field marks the problem the check gives it: a warning as a warning, anything else as an error. */
const statusOf = (problem: FlowProblem | undefined) => (problem === undefined ? undefined : problem.warning === true ? 'warning' : 'error');

/**
 * The form item of a field that picks or offers values: its label, with its help behind an icon, and under it `none`,
 * why there is nothing to choose, while the field is `empty`, and the field's problem. A value held is judged by its
 * problem alone. `id` is the control's, and the help's id is `id-help`.
 */
function ChoiceItem({ field, id, empty, none, problem, children }: { field: ValueField; id: string; empty: boolean; none: string | undefined; problem: FlowProblem | undefined; children: ReactNode }) {
  const texts = useText();
  const label = labelOf(texts, field);
  return (
    <Form.Item
      label={label}
      htmlFor={id}
      required={field.required}
      validateStatus={statusOf(problem)}
      tooltip={helpTip(texts, label, say(texts, field.help))}
      help={
        <div id={`${id}-help`}>
          {empty && none !== undefined && <div>{none}</div>}
          {problem !== undefined && <div>{problem.message}</div>}
        </div>
      }
    >
      {children}
    </Form.Item>
  );
}

/**
 * A field that picks an object by its name, while the flow is edited: a select searched by the names, with "Not set",
 * and the default when there is one, when the field may be empty, and each choice's note, when it has one, below its name
 * in the list. A refused choice is listed but cannot be chosen, with why as its note. With none to choose it is
 * disabled, and its help says why.
 */
function PickField({ field, pick, value, problem, onChange }: { field: ValueField; pick: NonNullable<ValueField['pick']>; value: unknown; problem?: FlowProblem; onChange: (value: unknown) => void }) {
  const texts = useText();
  const { t } = texts;
  const id = `${useId()}-${field.name}`;
  const choices = field.choices ?? [];
  const current = typeof value === 'string' && value !== '' ? value : undefined;
  const label = labelOf(texts, field);
  const status = statusOf(problem);
  return (
    <ChoiceItem field={field} id={id} empty={current === undefined} none={pick.none} problem={problem}>
      <Select
        id={id}
        aria-label={label}
        aria-describedby={`${id}-help`}
        aria-invalid={status === 'error'}
        aria-required={field.required}
        status={status}
        virtual={false}
        showSearch={{ optionFilterProp: 'label' }}
        allowClear={field.required !== true}
        placeholder={field.default === undefined ? t('endpoints.field.notSet') : t('endpoints.field.notSetDefault', { value: String(field.default) })}
        loading={pick.loading === true}
        disabled={choices.length === 0 && current === undefined}
        value={current}
        options={[
          ...(current !== undefined && !choices.includes(current) ? [{ value: current, label: field.choiceLabels?.[current] ?? current, note: undefined }] : []),
          ...choices.map((c) => {
            const label = field.choiceLabels?.[c] ?? c;
            const refused = field.refusedChoices?.[c];
            const note = refused ?? field.choiceNotes?.[c];
            return { value: c, label, note, disabled: refused !== undefined, 'aria-label': label, ...(note === undefined ? {} : { 'aria-description': note }) };
          }),
        ]}
        optionRender={({ data }) => (
          <Flex vertical>
            <span>{data.label}</span>
            {data.note !== undefined && <Typography.Text type="secondary">{data.note}</Typography.Text>}
          </Flex>
        )}
        onChange={(chosen: string | undefined) => onChange(chosen)}
      />
    </ChoiceItem>
  );
}

/**
 * A text field, while the flow is edited, that offers the values the flow sets and takes any other: `none` under it
 * says why none is offered, and a warning the check gives marks it as a warning, not an error.
 */
function OfferField({ field, offer, value, problem, onChange }: { field: ValueField; offer: NonNullable<ValueField['offer']>; value: unknown; problem?: FlowProblem; onChange: (value: unknown) => void }) {
  const texts = useText();
  const { t } = texts;
  const id = `${useId()}-${field.name}`;
  const status = statusOf(problem);
  return (
    <ChoiceItem field={field} id={id} empty={shown(value) === ''} none={offer.none} problem={problem}>
      <OfferInput
        id={id}
        aria-label={labelOf(texts, field)}
        aria-describedby={`${id}-help`}
        aria-invalid={status === 'error'}
        aria-required={field.required}
        status={status}
        allowClear={field.required !== true}
        placeholder={t('endpoints.field.notSet')}
        offers={offer.values}
        value={shown(value)}
        onChange={(text: string | undefined) => onChange(text === undefined || text === '' ? undefined : text)}
      />
    </ChoiceItem>
  );
}

/**
 * The fields of a form, but hidden ones, each with its value from `values` and its problem, and editable with `edit`;
 * a list is the ways of a router, and a map is a table.
 */
function Fields({ fields, values, at, problems, edit }: { fields: StepField[]; values: Record<string, unknown>; at: Path; problems: FlowProblem[]; edit?: PanelEdit }) {
  const texts = useText();
  const { t } = texts;
  return (
    <Form className="rail8-property-form" size="small" labelAlign="start" labelWrap colon={false}>
      {fields.map((f) => {
        if (f.type !== 'list' && f.type !== 'map' && f.hidden === true) return null;
        const path = [...at, ...f.name.split('.')];
        const value = f.name.split('.').reduce<unknown>((v, k) => (typeof v === 'object' && v !== null ? (v as Record<string, unknown>)[k] : undefined), values);
        if (f.type === 'list') return <WaysTable key={f.name} field={f} values={values} at={path} problems={problems} {...(edit === undefined ? {} : { edit })} />;
        if (f.type === 'map' && (value === undefined || value === null)) {
          return (
            <Form.Item key={f.name} label={labelOf(texts, f)} tooltip={helpTip(texts, labelOf(texts, f), say(texts, f.help))}>
              <Typography.Text type="secondary">{t('endpoints.field.notSet')}</Typography.Text>
              {edit !== undefined && (
                <Button
                  type="link"

                  icon={<PlusCircleOutlined aria-hidden />}
                  onClick={() => edit.change(addEntry(at, values, f.name, ''))}
                >
                  {t('flows.panel.addRow')}
                </Button>
              )}
            </Form.Item>
          );
        }
        const own = edit === undefined ? {} : { edit };
        if (f.type === 'map') return <MapTable key={f.name} field={f} values={values} at={path} problems={problems} {...own} />;
        const problem = problems.find((p) => samePath(p.path, path));
        const key = pointer(path);
        // setting the field, and what goes with the value chosen
        const set = (next: unknown) => edit?.change([...setField(at, values, f.name, next, f.required), ...(typeof next === 'string' ? (f.alsoChanges?.[next] ?? []) : [])], key);
        if (f.pick !== undefined && edit !== undefined) {
          return <PickField key={`${edit.generation}-${f.name}`} field={f} pick={f.pick} value={value} onChange={set} {...(problem === undefined ? {} : { problem })} />;
        }
        if (f.offer !== undefined && edit !== undefined) {
          return <OfferField key={`${edit.generation}-${f.name}`} field={f} offer={f.offer} value={value} onChange={set} {...(problem === undefined ? {} : { problem })} />;
        }
        return (
          <FieldControl
            key={`${edit?.generation ?? 0}-${f.name}`}
            field={f as ValueField}
            value={value}
            readOnly={edit === undefined}
            onChange={set}
            onInvalid={(bad) => edit?.invalid(key, bad)}
            {...(problem === undefined ? {} : { problem: problem.message })}
            {...(f.pick?.none === undefined ? {} : { note: f.pick.none })}
            // a field that names an object chooses it from a list that grows
            plain={(f.pick === undefined && f.reference === undefined) || 'select'}
          />
        );
      })}
    </Form>
  );
}

/**
 * The fields of a setProp: its prop; then what it sets the prop to, a constant or the value of an expression, the
 * expression when the file holds one; then the fields of that kind, the constant, or the expression with its language
 * and its default. Choosing the other kind takes away the keys of the one before.
 */
function SetPropFields({ fields, values, at, problems, edit }: { fields: StepField[]; values: Record<string, unknown>; at: Path; problems: FlowProblem[]; edit?: PanelEdit }) {
  const texts = useText();
  const { t } = texts;
  const kind = values.value !== undefined && values.value !== null ? 'value' : 'set';
  const named = (names: string[]) => fields.filter((f) => names.includes(f.name));
  const editing = edit === undefined ? {} : { edit };
  const label = t('flows.field.setProp.kind');
  return (
    <Flex vertical>
      <Fields fields={named(['prop'])} values={values} at={at} problems={problems} {...editing} />
      <Form className="rail8-property-form" size="small" labelAlign="start" labelWrap colon={false}>
        <Form.Item label={label} tooltip={helpTip(texts, label, t('flows.help.setProp.kind'))}>
          <Segmented
            aria-label={label}
            aria-readonly={edit === undefined}
            value={kind}
            options={[
              { value: 'set', label: t('flows.field.setProp.kind.set') },
              { value: 'value', label: t('flows.field.setProp.kind.value') },
            ]}
            onChange={(next) => edit?.change(setPropKind(at, values, next === 'value' ? 'value' : 'set'))}
          />
        </Form.Item>
      </Form>
      <Fields fields={named(kind === 'set' ? ['set'] : ['value', 'language', 'default'])} values={values} at={at} problems={problems} {...editing} />
    </Flex>
  );
}

/**
 * A step's form in tabs: General, its name, the same for every kind of step; then the tabs of its kind, named `kind`,
 * its settings on the first and each tab of its form that holds a field on one of its own; then On error, which faults of
 * a send are retried, when they can be shown; then Processing, what every step but a process call shares. It opens on the
 * first tab of its kind.
 */
function StepTabs({ node, form, kind, problems, edit }: { node: FlowNode; form: StepForm; kind: string; problems: FlowProblem[]; edit?: PanelEdit }) {
  const texts = useText();
  const { t } = texts;
  const [tab, setTab] = useState('own');
  // a send's retryOn is on its own tab while it can be shown there
  const own = Object.fromEntries(Object.entries(form.values).filter(([k]) => !STEP_KEYS.has(k) && (k !== 'retryOn' || form.retry === undefined)));
  const described = new Set(form.settings.fields.map((f) => f.name));
  // a router's table of branches holds its otherwise as its last row
  if (holdsWays(form.values)) described.add('otherwise');
  const undescribed = Object.fromEntries(Object.entries(own).filter(([k]) => !described.has(k)));
  // the problems in the place of a hidden field that no field shown holds, such as a key of the adapter's settings that no field describes
  const pathOf = (f: StepField) => [...form.path, ...f.name.split('.')];
  const hidden = form.settings.fields.filter((f) => f.type !== 'list' && f.type !== 'map' && f.hidden === true).map(pathOf);
  const held = new Set(form.settings.fields.filter((f) => f.type === 'list' || f.type === 'map' || f.hidden !== true).map((f) => pointer(pathOf(f))));
  const unheld = problems.filter((p) => hidden.some((h) => h.every((s, i) => p.path[i] === s)) && !held.has(pointer(p.path)));
  const [name, ...processing] = stepTabFields(texts, String(form.values.type));
  // a send whose adapter is on its line keeps its own tab only for keys that neither describes
  const ownShown = node.line === undefined || form.missing !== undefined || Object.keys(undescribed).length > 0 || unheld.length > 0;
  // the tabs of the form beyond its first, each with the fields on it; a field on the first or on no tab of the form is on the kind's
  const others = form.settings.tabs.slice(1).filter((one) => form.settings.fields.some((f) => f.tab === one.id && (f.type === 'list' || f.type === 'map' || f.hidden !== true)));
  const onOther = new Set(others.map((one) => one.id));
  const fieldsOn = (id: string | null) => form.settings.fields.filter((f) => (id === null ? !onOther.has(f.tab) : f.tab === id));
  const editing = edit === undefined ? {} : { edit };
  return (
    <Tabs
      activeKey={tab === 'own' && !ownShown ? 'general' : tab}
      onChange={setTab}
      aria-label={t('flows.panel.tabs')}
      items={[
        {
          key: 'general',
          label: t('flows.panel.general'),
          children: (
            <Fields fields={[name!]} values={form.values} at={form.path} problems={problems} {...editing} />
          ),
        },
        ...(ownShown ? [{
          key: 'own',
          label: kind,
          children: (
            <Flex vertical gap="middle">
              {form.missing !== undefined && <Alert type="info" showIcon title={form.missing} />}
              {form.settings.described &&
                (form.values.type === 'setProp' ? (
                  <SetPropFields fields={fieldsOn(null)} values={form.values} at={form.path} problems={problems} {...editing} />
                ) : (
                  <Fields fields={fieldsOn(null)} values={form.values} at={form.path} problems={problems} {...editing} />
                ))}
              {(!form.settings.described || Object.keys(undescribed).length > 0) && (
                <RawOptions
                  key={`${node.id}-${edit?.generation ?? 0}`}
                  options={form.settings.described ? undescribed : own}
                  readOnly={edit === undefined}
                  onChange={(next) => edit?.change(setKeys(form.path, form.settings.described ? undescribed : own, next), `${pointer(form.path)}#raw`)}
                  onInvalid={(bad) => edit?.invalid(`${pointer(form.path)}#raw`, bad)}
                />
              )}
              {form.strays !== undefined && <Strays key={`${node.id}-strays-${edit?.generation ?? 0}`} strays={form.strays} {...editing} />}
              <Problems problems={unheld} />
            </Flex>
          ),
        }] : []),
        ...(node.line === undefined ? others : []).map((one) => ({
          key: `tab-${one.id}`,
          label: one.label,
          children: <Fields fields={fieldsOn(one.id)} values={form.values} at={form.path} problems={problems} {...editing} />,
        })),
        ...(form.retry === undefined
          ? []
          : [{ key: 'onError', label: t('flows.panel.onError'), children: <RetryOnField form={form} retry={form.retry} problems={problems} {...editing} /> }]),
        ...(processing.length === 0
          ? []
          : [
              {
                key: 'processing',
                label: t('flows.panel.processing'),
                children: <Fields fields={processing} values={form.values} at={form.path} problems={problems} {...editing} />,
              },
            ]),
      ]}
    />
  );
}

/** The keys of an adapter's settings that no field of its form describes, in a raw editor; editable with `edit`. */
function Strays({ strays, edit }: { strays: NonNullable<StepForm['strays']>; edit?: PanelEdit }) {
  const key = `${pointer(strays.path)}#raw`;
  return (
    <RawOptions
      options={strays.values}
      readOnly={edit === undefined}
      onChange={(next) => edit?.change(setKeys(strays.path, strays.values, next), key)}
      onInvalid={(bad) => edit?.invalid(key, bad)}
    />
  );
}

/**
 * The adapter on the line of the sender or the send `node`: its name and which line it is, then its form in tabs: General,
 * the adapter chosen by name, the connection, the limits or the schedule, and the fields of the first tab of the adapter's
 * form; then each other tab of that form that holds a field. The keys of the adapter's settings no field describes, and the
 * problems no field shown holds, follow on General. Editable with `edit`.
 */
function LinePanel({ node, problems, edit }: { node: FlowNode & { line: NonNullable<FlowNode['line']> }; problems: FlowProblem[]; edit?: PanelEdit }) {
  const { t } = useText();
  const [tab, setTab] = useState('general');
  const { form } = node.line;
  const visible = (f: StepField) => f.type === 'list' || f.type === 'map' || f.hidden !== true;
  const others = form.settings.tabs.slice(1).filter((one) => form.settings.fields.some((f) => f.tab === one.id && visible(f)));
  const onOther = new Set(others.map((one) => one.id));
  const held = new Set(form.settings.fields.filter(visible).map((f) => pointer([...form.path, ...f.name.split('.')])));
  const editing = edit === undefined ? {} : { edit };
  return (
    <Flex vertical gap="middle">
      <div>
        <Typography.Title level={2}>{node.line.adapter ?? t('flows.canvas.line.none')}</Typography.Title>
        <Typography.Text type="secondary">{t(node.kind === 'from' ? 'flows.panel.line.sender' : 'flows.panel.line.receiver')}</Typography.Text>
      </div>
      <Tabs
        activeKey={tab}
        onChange={setTab}
        aria-label={t('flows.panel.tabs')}
        items={[
          {
            key: 'general',
            label: t('flows.panel.general'),
            children: (
              <Flex vertical gap="middle">
                <Fields fields={form.settings.fields.filter((f) => !onOther.has(f.tab))} values={form.values} at={form.path} problems={problems} {...editing} />
                {form.strays !== undefined && <Strays key={`${node.id}-strays-${edit?.generation ?? 0}`} strays={form.strays} {...editing} />}
                <Problems problems={problems.filter((p) => !held.has(pointer(p.path)))} />
              </Flex>
            ),
          },
          ...others.map((one) => ({
            key: `tab-${one.id}`,
            label: one.label,
            children: <Fields fields={form.settings.fields.filter((f) => f.tab === one.id)} values={form.values} at={form.path} problems={problems} {...editing} />,
          })),
        ]}
      />
    </Flex>
  );
}

/**
 * The flow's own settings as a form, its keys that no field describes in a raw editor, and the problems of the flow that
 * no field shows. With `edit` they are editable, and a process can be added.
 */
function FlowSettings({ form, problems, edit }: { form: StepForm; problems: FlowProblem[]; edit?: PanelEdit }) {
  const { t } = useText();
  const described = new Set(form.settings.fields.map((f) => f.name.split('.')[0]!));
  const undescribed = Object.fromEntries(Object.entries(form.values).filter(([k]) => !described.has(k) && !FLOW_PARTS.has(k)));
  const fields = new Set(form.settings.fields.filter((f) => f.type === 'list' || f.type === 'map' || f.hidden !== true).map((f) => pointer(f.name.split('.'))));
  const rest = problems.filter((p) => p.path.length === 0 || (p.path[0] !== 'steps' && p.path[0] !== 'processes' && !fields.has(pointer(p.path))));
  return (
    <Flex vertical gap="middle">
      <Fields fields={form.settings.fields} values={form.values} at={[]} problems={problems} {...(edit === undefined ? {} : { edit })} />
      {form.strays !== undefined && <Strays key={`flow-strays-${edit?.generation ?? 0}`} strays={form.strays} {...(edit === undefined ? {} : { edit })} />}
      {Object.keys(undescribed).length > 0 && (
        <RawOptions
          key={`flow-${edit?.generation ?? 0}`}
          options={undescribed}
          readOnly={edit === undefined}
          onChange={(next) => edit?.change(setKeys([], undescribed, next), '#raw')}
          onInvalid={(bad) => edit?.invalid('#raw', bad)}
        />
      )}
      <Problems problems={rest} />
      {edit !== undefined && (
        <div>
          <Button size="small" icon={<PlusCircleOutlined aria-hidden />} onClick={edit.addProcess}>
            {t('flows.panel.addProcess')}
          </Button>
        </div>
      )}
    </Flex>
  );
}

/** A process's lane while the flow is edited: its name, which renames it and every call of it, and Delete while no step calls it. */
function LaneEdit({ name, calls, edit }: { name: string; calls: FlowNode[]; edit: PanelEdit }) {
  const { t } = useText();
  const [text, setText] = useState(name);
  const unnamed = calls.filter((c) => c.defaultName).length;
  return (
    <Form layout="vertical">
      <Form.Item label={t('flows.panel.name')} htmlFor={`lane-${name}`}>
        <Flex gap="small" wrap>
          <div style={{ flex: 1 }}>
            <Input aria-label={t('flows.panel.name')} id={`lane-${name}`} value={text} onChange={({ target: { value: next } }) => setText(next)} />
          </div>
          <Button size="small" icon={<ActionIcon name="edit" />} disabled={text === name || text === ''} onClick={() => edit.renameProcess(name, text)}>
            {t('flows.panel.rename')}
          </Button>
        </Flex>
        {unnamed > 0 && (
          <Typography.Text type="warning">{t('flows.panel.unnamed', { count: unnamed, name })}</Typography.Text>
        )}
      </Form.Item>
      <Flex align="center" gap="small" wrap>
        <Button danger size="small" icon={<DeleteOutlined aria-hidden />} disabled={calls.length > 0} onClick={() => edit.deleteProcess(name)}>
          {t('flows.panel.deleteProcess')}
        </Button>
        {calls.length > 0 && (
          <Typography.Text type="secondary">{t('flows.panel.callers', { count: calls.length, names: calls.map((c) => c.label).join(', ') })}</Typography.Text>
        )}
      </Flex>
    </Form>
  );
}

export interface FlowPanelProps {
  /** The flow's title, which heads its own settings. */
  title: string;
  /** The form of the flow's own settings. */
  settings?: StepForm;
  /** The node selected, or null for the flow's own settings. */
  node: FlowNode | null;
  /** True when the adapter line of the selected sender or send is shown, rather than the node. */
  line?: boolean;
  /** The flow a `to` of the selected node calls, when it calls one. */
  calls?: FlowNode;
  /** The steps that call the process of the selected lane, when a lane is selected. */
  laneCalls?: FlowNode[];
  problems: FlowProblem[];
  /** Shows the endpoint file at this path in the component's form, read-only. */
  endpointForm: (path: string) => ReactNode;
  openEndpoint: (path: string) => void;
  openFlow: (path: string) => void;
  /** Names the place of a problem, by the step, process or flow it is in. */
  place: (path: Path) => string;
  /** What may be changed while the flow is edited; without it the panel only shows. */
  edit?: PanelEdit;
}

/**
 * What the properties below the canvas show of the selection: a step's name and kind, and its form in tabs, an endpoint in its
 * component's form, a link to a flow called, a process's lane, or, when nothing is selected or the arrival is, the flow's
 * own settings. While the flow is edited, a step that is not locked can be moved within its list or to another, and
 * deleted, and its fields changed; a process renamed, deleted while no step calls it, and added; and the flow's own
 * settings changed.
 */
export function FlowPanel({ place, ...props }: FlowPanelProps) {
  return (
    <PlaceOf.Provider value={place}>
      <Panel {...props} />
    </PlaceOf.Provider>
  );
}

function Panel({ title, settings, node, line, calls, laneCalls, problems, endpointForm, openEndpoint, openFlow, edit }: Omit<FlowPanelProps, 'place'>) {
  const texts = useText();
  const { t } = texts;
  const own = edit === undefined ? {} : { edit };
  if (line === true && node?.line !== undefined) {
    return <LinePanel key={`${node.id}#line`} node={{ ...node, line: node.line }} problems={problems} {...(edit === undefined || node.locked !== undefined ? {} : { edit })} />;
  }
  if (node === null) {
    return (
      <Flex vertical gap="middle">
        <Typography.Title level={2}>{title}</Typography.Title>
        {settings !== undefined && <FlowSettings key={edit?.generation ?? 0} form={settings} problems={problems} {...own} />}
      </Flex>
    );
  }
  const at = node.path;
  const mine = problems.filter((p) => at.every((s, i) => p.path[i] === s));
  const opens = node.opens;
  const flowLink = calls?.opens !== undefined && 'flow' in calls.opens ? calls.opens.flow : opens !== undefined && 'flow' in opens ? opens.flow : undefined;
  const editable = edit !== undefined && node.kind === 'step' && node.locked === undefined ? edit : undefined;
  // what the node is, in words: the sender, a receiver of a choice, or a step by its kind; a process says it in its heading
  const kind =
    node.kind === 'from' ? t('flows.canvas.sender') : node.kind === 'destination' ? t('flows.canvas.receiver') : node.type === undefined ? undefined : stepKind(texts, node.type, node.adapter);
  return (
    <Flex vertical gap="middle">
      <div>
        <Typography.Title level={2}>{node.kind === 'lane' ? t('flows.change.process', { name: node.label }) : node.label}</Typography.Title>
        {kind !== node.label && <Typography.Text type="secondary">{kind}</Typography.Text>}
      </div>
      {editable !== undefined && (
        <Flex gap="small" wrap>
          <Button size="small" icon={<ArrowUpOutlined aria-hidden />} disabled={!editable.up} onClick={() => editable.move(-1)}>
            {t('flows.panel.up')}
          </Button>
          <Button size="small" icon={<ArrowDownOutlined aria-hidden />} disabled={!editable.down} onClick={() => editable.move(1)}>
            {t('flows.panel.down')}
          </Button>
          <Button size="small" icon={<ActionIcon name="duplicate" />} onClick={editable.duplicate}>
            {t('flows.panel.duplicate')}
          </Button>
          <Button danger size="small" icon={<DeleteOutlined aria-hidden />} onClick={editable.remove}>
            {t('flows.panel.delete')}
          </Button>
          {editable.lists.length > 0 && (
            <Select
              aria-label={t('flows.panel.moveTo.label')}
              placeholder={t('flows.panel.moveTo')}
              value={undefined}
              virtual={false}
              options={editable.lists.map((l) => ({ value: pointer(l.path), label: l.label }))}
              onChange={(chosen) => {
                const list = editable.lists.find((l) => pointer(l.path) === chosen);
                if (list !== undefined) editable.moveTo(list.path);
              }}
            />
          )}
        </Flex>
      )}
      {edit !== undefined && node.kind === 'lane' && <LaneEdit key={`${node.id}-${edit.generation}`} name={node.label} calls={laneCalls ?? []} edit={edit} />}
      {node.locked !== undefined && <Alert type="info" showIcon title={node.locked} />}
      {node.kind === 'lane' && node.runs === 0 && <Typography.Text>{t('flows.panel.uncalled')}</Typography.Text>}
      {node.form === undefined && mine.length > 0 && <Problems problems={mine} />}
      {node.form !== undefined && (
        <StepTabs key={node.id} node={node} form={node.form} kind={kind ?? ''} problems={mine} {...(editable === undefined ? {} : { edit: editable })} />
      )}
      {node.form !== undefined && mine.some((p) => p.path.length <= at.length) && <Problems problems={mine.filter((p) => p.path.length <= at.length)} />}
      {flowLink !== undefined && (
        <div>
          <Button icon={<ActionIcon name="open" />} onClick={() => openFlow(flowLink)}>{t('flows.panel.openFlow', { name: calls?.label ?? node.label })}</Button>
        </div>
      )}
      {opens !== undefined && 'endpoint' in opens && (
        <Flex vertical gap="middle">
          <div>
            <Button icon={<ActionIcon name="open" />} onClick={() => openEndpoint(opens.endpoint)}>{t('flows.panel.openEndpoint')}</Button>
          </div>
          {endpointForm(opens.endpoint)}
        </Flex>
      )}
      {node.kind === 'from' && settings !== undefined && (
        <div>
          <Typography.Title level={3}>{title}</Typography.Title>
          <FlowSettings key={edit?.generation ?? 0} form={settings} problems={problems} {...own} />
        </div>
      )}
    </Flex>
  );
}
