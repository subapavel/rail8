import { Alert, Form, Input, Select, Spin, Typography } from 'antd';
import { useEffect, useId, useState } from 'react';
import { useText, type Texts } from '../language';
import { MountedModal } from '../MountedModal';
import { refusalOf } from '../refusal';
import { MAX_TITLE, titleRule } from '../titles';
import { SystemsError, type NamedKind, type SystemConnection, type SystemEntry, type SystemList, type SystemsApi } from './api';
import { flowTitle, usedBy } from './parts';

/** The most characters a description holds. */
const MAX_DESCRIPTION = 1000;

/** What is wrong with `name` as a name, in words, or undefined when it is one. */
function nameProblem({ t }: Texts, name: string): string | undefined {
  const problem = titleRule(name.trim());
  return problem === null ? undefined : t(`systems.name.${problem}`, { max: MAX_TITLE });
}

/** The titles of the flows of `list` whose ids are `ids`, in that order, each once; a flow the list does not hold is a removed flow. */
function flowTitles(texts: Texts, list: SystemList, ids: readonly string[]): string[] {
  const uses = list.systems.flatMap((s) => s.connections).flatMap((c) => c.flows);
  const titles = [...new Set(ids)].map((id) => {
    const use = uses.find((u) => u.flow.id === id);
    return use === undefined ? texts.t('systems.flow.removed') : flowTitle(texts, use);
  });
  return [...new Set(titles)];
}

/** The sentence that a system keeps its partner while the flows `titles` are deployed, naming them. */
const keepsPartner = (texts: Texts, titles: readonly string[]) =>
  texts.t('systems.partner.kept', { flows: texts.intl.formatList(titles, { type: 'conjunction' }) });

/** The words for the refusal `error`: the flows a refused move names by their titles, else its own words. */
function refusalWords(texts: Texts, list: SystemList, error: unknown): string {
  if (error instanceof SystemsError && error.code === 'system-in-use') {
    const body = error.body as { flows?: unknown };
    const ids = Array.isArray(body.flows) ? body.flows.filter((f): f is string => typeof f === 'string') : [];
    return keepsPartner(texts, flowTitles(texts, list, ids));
  }
  return error instanceof Error ? error.message : String(error);
}

/** The field a refusal marks: the name for a name taken, else the field an `invalid` refusal names. */
function markedField(error: unknown): string | undefined {
  if (!(error instanceof SystemsError)) return undefined;
  if (error.code === 'name-taken') return 'name';
  const field = error.code === 'invalid' ? refusalOf(error.body).values.field : undefined;
  return typeof field === 'string' ? field : undefined;
}

/** The value the partner field holds for no partner: no partner's key is empty. */
const NO_PARTNER = '';

/** The choice of a system's partner by name among the partners of `list`, or none; `value` is the partner's key. */
function PartnerSelect({ id, list, value, onChange, disabled }: { id: string; list: SystemList; value: string; onChange: (key: string) => void; disabled?: boolean }) {
  const { t } = useText();
  return (
    <Select
      id={id}
      aria-label={t('systems.partner')}
      virtual={false}
      showSearch={{ optionFilterProp: 'label' }}
      disabled={disabled}
      value={value}
      onChange={onChange}
      options={[{ value: NO_PARTNER, label: t('systems.partner.none') }, ...list.parties.map((p) => ({ value: p.key, label: p.name }))]}
    />
  );
}

export interface NameDialogProps {
  api: SystemsApi;
  /** What the environment holds now: its partners to choose from, and the flows a refusal names by id. */
  list: SystemList;
  kind: NamedKind;
  /** The key of the object, a handle never shown; none for a new partner. */
  objectKey?: string;
  /** The system, when the object is one: its partner and the flows that keep it. */
  system?: SystemEntry;
  /** The dialog's heading. */
  title: string;
  /** Called with what was done, in words, once it is written, or with null when the dialog closes without writing. */
  onClose: (done: string | null) => void;
}

/**
 * The dialog that creates a partner, or renames and describes a partner, a system or a connection, and moves a system to
 * another partner or to none, chosen by name. It reads the object as it opens and fills its name and description; a
 * write states what it read, and when someone changed the object meanwhile it reads it again, keeps what was typed and
 * says so. The partner of a system that deployed flows use is kept, and the dialog names those flows; a move the node
 * refuses for them names them too, by their titles. A refusal shows in the UI's words, and never a key.
 */
export function NameDialog({ api, list, kind, objectKey, system, title, onClose }: NameDialogProps) {
  const texts = useText();
  const { t } = texts;
  const ids = useId();
  const creating = objectKey === undefined;
  const [etag, setEtag] = useState<string | null>(creating ? '' : null);
  const [name, setName] = useState('');
  const [description, setDescription] = useState('');
  const [partner, setPartner] = useState(system?.party?.key ?? NO_PARTNER);
  const [sending, setSending] = useState(false);
  const [refused, setRefused] = useState<{ text: string; field?: string } | null>(null);

  useEffect(() => {
    if (objectKey === undefined) return;
    let current = true;
    api.read(kind, objectKey).then(
      (read) => {
        if (!current) return;
        setEtag(read.etag);
        setName(read.name ?? '');
        setDescription(read.description ?? '');
      },
      (error: unknown) => current && setRefused({ text: error instanceof Error ? error.message : String(error) }),
    );
    return () => {
      current = false;
    };
  }, [api, kind, objectKey]);

  const flows = system === undefined ? [] : system.connections.flatMap((c) => c.flows.map((use) => use.flow.id));
  const kept = flows.length > 0 ? keepsPartner(texts, flowTitles(texts, list, flows)) : undefined;
  const wrongName = name === '' ? undefined : nameProblem(texts, name);
  const wrongDescription = [...description].length > MAX_DESCRIPTION ? t('systems.description.long', { max: MAX_DESCRIPTION }) : undefined;
  const ready = etag !== null && name.trim() !== '' && wrongName === undefined && wrongDescription === undefined && !sending;

  const send = async () => {
    if (!ready) return;
    const named = name.trim();
    const described = description.trim() === '' ? null : description.trim();
    setSending(true);
    setRefused(null);
    try {
      if (objectKey === undefined) await api.createPartner({ name: named, ...(described === null ? {} : { description: described }) });
      else {
        const moves = system !== undefined && partner !== (system.party?.key ?? NO_PARTNER);
        await api.name(kind, objectKey, { expect: etag, name: named, description: described, ...(moves ? { party: partner === NO_PARTNER ? null : partner } : {}) });
      }
      onClose(t(creating ? 'systems.created' : 'systems.saved', { name: named }));
    } catch (error) {
      const field = markedField(error);
      setRefused({ text: refusalWords(texts, list, error), ...(field === undefined ? {} : { field }) });
      if (error instanceof SystemsError && error.code === 'changed' && objectKey !== undefined) {
        setEtag(null);
        api.read(kind, objectKey).then(
          (read) => setEtag(read.etag),
          (again: unknown) => setRefused({ text: again instanceof Error ? again.message : String(again) }),
        );
      }
    } finally {
      setSending(false);
    }
  };

  const marked = (field: string) => (refused?.field === field ? ('error' as const) : undefined);
  return (
    <MountedModal
      title={title}
      onCancel={sending ? undefined : () => onClose(null)}
      okText={t(creating ? 'systems.create' : 'systems.save')}
      cancelText={t('frame.cancel')}
      confirmLoading={sending}
      okButtonProps={{ disabled: !ready, htmlType: 'submit', form: `${ids}-form` }}
    >
      <Spin spinning={etag === null && refused === null}>
        {refused !== null && <Alert type="error" showIcon title={t(creating ? 'systems.create.failed' : 'systems.save.failed')} description={refused.text} />}
        <Form id={`${ids}-form`} layout="vertical" requiredMark autoComplete="off" onFinish={() => void send()}>
          <Form.Item
            label={t('systems.name')}
            htmlFor={`${ids}-name`}
            required
            validateStatus={wrongName === undefined ? marked('name') : 'error'}
            help={wrongName}
          >
            <Input id={`${ids}-name`} value={name} onChange={(event) => setName(event.target.value)} />
          </Form.Item>
          <Form.Item
            label={t('systems.description')}
            htmlFor={`${ids}-description`}
            validateStatus={wrongDescription === undefined ? marked('description') : 'error'}
            help={wrongDescription}
          >
            <Input.TextArea id={`${ids}-description`} value={description} autoSize={{ minRows: 2, maxRows: 6 }} onChange={(event) => setDescription(event.target.value)} />
          </Form.Item>
          {system !== undefined && (
            <Form.Item label={t('systems.partner')} htmlFor={`${ids}-partner`} validateStatus={marked('party')} help={kept}>
              <PartnerSelect id={`${ids}-partner`} list={list} value={partner} onChange={setPartner} disabled={kept !== undefined} />
            </Form.Item>
          )}
        </Form>
      </Spin>
    </MountedModal>
  );
}

export interface NotSetDialogProps {
  api: SystemsApi;
  /** What the environment holds now: the partners a system is created under. */
  list: SystemList;
  /** The system the environment lacks, or the system of the connection it lacks. */
  system: SystemEntry;
  /** The connection the environment lacks; none to create the system. */
  connection?: SystemConnection;
  /** Called with what was done, in words, once it is written, or with null when the dialog closes without writing. */
  onClose: (done: string | null) => void;
}

/**
 * The dialog that creates a system or a connection that a deployed flow uses and the environment lacks, at the place the
 * flow names: it names the flows that use it, and asks for its name, and a system's instance name and its partner, chosen by
 * name or none; a connection is of the adapter the flow uses, and its settings come later. When someone created it
 * meanwhile it reads it again, keeps what was typed and says so. A refusal shows in the UI's words, and never a key.
 */
export function NotSetDialog({ api, list, system, connection, onClose }: NotSetDialogProps) {
  const texts = useText();
  const { t } = texts;
  const ids = useId();
  const kind: NamedKind = connection === undefined ? 'system' : 'connection';
  const objectKey = connection?.key ?? system.key;
  const [etag, setEtag] = useState<string | null>(null);
  const [name, setName] = useState('');
  const [instanceName, setInstanceName] = useState('');
  const [partner, setPartner] = useState(NO_PARTNER);
  const [sending, setSending] = useState(false);
  const [refused, setRefused] = useState<{ text: string; field?: string } | null>(null);

  useEffect(() => {
    let current = true;
    api.read(kind, objectKey).then(
      (read) => current && setEtag(read.etag),
      (error: unknown) => current && setRefused({ text: error instanceof Error ? error.message : String(error) }),
    );
    return () => {
      current = false;
    };
  }, [api, kind, objectKey]);

  const wrongName = name === '' ? undefined : nameProblem(texts, name);
  const ready = etag !== null && name.trim() !== '' && wrongName === undefined && (connection !== undefined || instanceName.trim() !== '') && !sending;

  const send = async () => {
    if (!ready) return;
    const named = name.trim();
    setSending(true);
    setRefused(null);
    try {
      if (connection === undefined) {
        await api.saveSystem(system.key, { expect: etag, name: named, instanceName: instanceName.trim(), ...(partner === NO_PARTNER ? {} : { party: partner }) });
      } else await api.saveConnection(connection.key, { expect: etag, name: named, adapter: connection.adapter });
      onClose(t('systems.created', { name: named }));
    } catch (error) {
      const field = markedField(error);
      setRefused({ text: error instanceof Error ? error.message : String(error), ...(field === undefined ? {} : { field }) });
      if (error instanceof SystemsError && error.code === 'changed') {
        setEtag(null);
        api.read(kind, objectKey).then(
          (read) => setEtag(read.etag),
          (again: unknown) => setRefused({ text: again instanceof Error ? again.message : String(again) }),
        );
      }
    } finally {
      setSending(false);
    }
  };

  const marked = (field: string) => (refused?.field === field ? ('error' as const) : undefined);
  return (
    <MountedModal
      title={t(connection === undefined ? 'systems.notSet.createSystem' : 'systems.notSet.createConnection')}
      onCancel={sending ? undefined : () => onClose(null)}
      okText={t('systems.create')}
      cancelText={t('frame.cancel')}
      confirmLoading={sending}
      okButtonProps={{ disabled: !ready, htmlType: 'submit', form: `${ids}-form` }}
    >
      <Spin spinning={etag === null && refused === null}>
        {refused !== null && <Alert type="error" showIcon title={t('systems.create.failed')} description={refused.text} />}
        <Form id={`${ids}-form`} layout="vertical" requiredMark autoComplete="off" onFinish={() => void send()}>
          <Form.Item>
            <Typography.Text>{usedBy(texts, connection === undefined ? system.connections : [connection])}</Typography.Text>
          </Form.Item>
          <Form.Item
            label={t('systems.name')}
            htmlFor={`${ids}-name`}
            required
            validateStatus={wrongName === undefined ? marked('name') : 'error'}
            help={wrongName}
          >
            <Input id={`${ids}-name`} value={name} onChange={(event) => setName(event.target.value)} />
          </Form.Item>
          {connection === undefined && (
            <Form.Item label={t('systems.instanceName')} htmlFor={`${ids}-instance`} required validateStatus={marked('instanceName')}>
              <Input id={`${ids}-instance`} value={instanceName} onChange={(event) => setInstanceName(event.target.value)} />
            </Form.Item>
          )}
          {connection === undefined && (
            <Form.Item label={t('systems.partner')} htmlFor={`${ids}-partner`} validateStatus={marked('party')}>
              <PartnerSelect id={`${ids}-partner`} list={list} value={partner} onChange={setPartner} />
            </Form.Item>
          )}
        </Form>
      </Spin>
    </MountedModal>
  );
}
