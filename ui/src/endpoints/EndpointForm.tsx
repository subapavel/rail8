import { CheckCircleOutlined, EditOutlined, SaveOutlined } from '@ant-design/icons';
import { ProCard } from '@ant-design/pro-components';
import { Alert, App, Button, Flex, Form, Modal, Tabs, Tag, Typography } from 'antd';
import { useEffect, useId, useState, type ReactNode } from 'react';
import { DiscardDialog } from '../DiscardDialog';
import { msg, say, useText, type Label, type Message } from '../language';
import { ReadSpinner } from '../ReadSpinner';
import { adapterNames, adapterTitle, type AdapterNames } from '../adapterTitles';
import type { UnsavedChanges } from '../screens';
import { useWorkingFile } from '../workingFiles';
import { FieldControl } from './FieldControl';
import { RawOptions } from './RawOptions';
import type { EndpointsApi, StoredEndpoint } from './api';
import { ENGLISH, PLATFORM, translatedSettings, type ComponentTexts, type TextBundle } from './componentTexts';
import { inboundAddress, optionsIn, type NodeIngress } from './inbound';
import { sameValue } from './same-value';
import { checkOptions, endpointSettings, problemText, shownFields, type EndpointSettings, type Group, type Options, type Problem, type SettingsField } from './settings';

export interface EndpointFormProps {
  api: EndpointsApi;
  /** The endpoint file's path in the working folder. */
  path: string;
  /** Given what saves the form while it has unsaved changes, so that its tab can save them before it closes, and null when it has none. */
  guardClose?: (changes: UnsavedChanges | null) => void;
}

/**
 * The component's description, while it is read, once read with its HTTP prefix and where the node takes requests, or
 * why it could not be.
 */
type Described = { kind: 'reading' } | { kind: 'read'; settings: EndpointSettings; httpPrefix: string | null; ingress: NodeIngress } | { kind: 'missing'; why: Message };

/**
 * Under the address of an in endpoint: a preview of the URL senders call, or of the path on the node's HTTP port when
 * the node names no origin, built from the options shown with the node environment's overlay laid over them.
 */
function ArrivalNote({ url, ingress, overlaid }: { url: string; ingress: NodeIngress; overlaid: boolean }) {
  const { t, rich } = useText();
  const strong = (chunks: ReactNode[]) => <strong>{chunks}</strong>;
  return (
    <>
      <Tag>{t('endpoints.arrival.preview')}</Tag> {rich(ingress.httpOrigin === null ? 'endpoints.arrival.path' : 'endpoints.arrival.senders', { url, strong })}{' '}
      {t(overlaid ? 'endpoints.arrival.builtOverlaid' : 'endpoints.arrival.built', { environment: ingress.environment })}
    </>
  );
}

/** The options as they are saved: keys whose value is undefined are left out. */
function present(options: Options): Options {
  return Object.fromEntries(Object.entries(options).filter(([, v]) => v !== undefined));
}

/** The option a problem's JSON pointer names, or null for a rule over several. */
function optionOf(path: string): string | null {
  return path === '' ? null : path.slice(1).replaceAll('~1', '/').replaceAll('~0', '~');
}

/** A key of the file that no field describes, drawn in `group` as a field of no known type. */
function undescribed(name: string, group: Group): SettingsField {
  return { name, type: 'raw', help: msg('endpoints.form.undescribed'), tab: 'general', required: false, directions: ['in', 'out'], group };
}

/** The title of each group of fields, in the order the groups are shown. */
const GROUPS: { group: Group; title: string }[] = [
  { group: 'connection', title: 'endpoints.form.group.connection' },
  { group: 'flow', title: 'endpoints.form.group.flow' },
];

/**
 * An endpoint's settings form, drawn from its component's two forms: the endpoint's id, its adapter by its title and
 * whether it receives or sends; the environments that override options; then the description's tabs, each with the fields it holds
 * that serve the endpoint's direction and are shown, in two titled groups, the connection's and the flow's, each shown
 * when it has a field, and the problems the check finds in them. In a language other than English the tabs, labels,
 * help texts and choices show the component's own translations and the platform's, asked of `api` once the scheme is
 * known, and their English where a translation is missing or cannot be had. It opens read-only; Edit, when the file may
 * be edited and the description could be read, then Cancel, Check and Save. Save writes only `config`, sending the
 * version it read, and a file changed on disk since opens a dialog. Cancel with unsaved changes asks first; while there
 * are some, `guardClose` is given the form's save, and the page asks before it unloads. Without the description the
 * file's options are shown as JSON, read-only, with the reason; for a component that does not serve the endpoint's
 * direction, as JSON with a warning.
 */
export function EndpointForm({ api, path, guardClose }: EndpointFormProps) {
  const texts = useText();
  const { t, rich } = texts;
  const [stored, setStored] = useState<StoredEndpoint | null>(null);
  const [failed, setFailed] = useState<string | null>(null);
  const [described, setDescribed] = useState<Described>({ kind: 'reading' });
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState<Options>({});
  // a new generation remounts the controls, so the text a raw editor held goes with the draft it belonged to
  const [generation, setGeneration] = useState(0);
  const [invalid, setInvalid] = useState<ReadonlySet<string>>(new Set());
  const [tab, setTab] = useState('general');
  const [check, setCheck] = useState<Problem[] | null>(null);
  const [saving, setSaving] = useState(false);
  const [saveFailure, setSaveFailure] = useState<Label | null>(null);
  const [conflict, setConflict] = useState(false);
  const { notification } = App.useApp();
  const [discarding, setDiscarding] = useState(false);
  // while a reload reads the file, Edit waits, so a draft always starts from the version it saves over
  const [reloading, setReloading] = useState(false);
  const tabsId = useId();
  const { language } = texts;
  const [translations, setTranslations] = useState<ComponentTexts>(ENGLISH);
  const [names, setNames] = useState<AdapterNames>();

  const startFrom = (next: StoredEndpoint) => {
    setStored(next);
    setDraft(next.file.config);
    setInvalid(new Set());
    setGeneration((g) => g + 1);
  };

  useEffect(() => {
    let current = true;
    api.read(path).then(
      (read) => {
        if (!current) return;
        setStored(read);
        setDraft(read.file.config);
        setGeneration((g) => g + 1);
      },
      (error: unknown) => current && setFailed(error instanceof Error ? error.message : String(error)),
    );
    return () => {
      current = false;
    };
  }, [api, path]);

  const scheme = stored?.file.scheme;
  const direction = stored?.file.direction;
  useEffect(() => {
    if (scheme === undefined || direction === undefined) return undefined;
    let current = true;
    api.components().then(
      (components) => {
        if (!current) return;
        const found = components.items.find((c) => c.scheme === scheme);
        setNames(adapterNames(components.items));
        const ingress = { environment: components.environment, httpOrigin: components.httpOrigin };
        setDescribed(
          found
            ? { kind: 'read', settings: endpointSettings(found.settings, direction), httpPrefix: found.httpPrefix, ingress }
            : { kind: 'missing', why: msg('endpoints.form.noComponent') },
        );
      },
      (error: unknown) => current && setDescribed({ kind: 'missing', why: msg('endpoints.form.componentsUnread', { reason: error instanceof Error ? error.message : String(error) }) }),
    );
    return () => {
      current = false;
    };
  }, [api, scheme, direction]);

  useEffect(() => {
    if (scheme === undefined || language === 'en') return undefined;
    let current = true;
    // a bundle that cannot be had leaves its texts in English
    const bundleOf = (of: string) => api.texts(of, language).catch(() => null);
    void Promise.all([bundleOf(scheme), bundleOf(PLATFORM)]).then(([own, platform]) => {
      if (!current) return;
      const bundles = new Map<string, TextBundle>();
      if (own !== null) bundles.set(scheme, own);
      if (platform !== null) bundles.set(PLATFORM, platform);
      setTranslations({ language, bundles });
    });
    return () => {
      current = false;
    };
  }, [api, scheme, language]);

  // a control that holds text that is no value yet holds an unsaved change too
  const unsaved = editing && stored !== null && (invalid.size > 0 || !sameValue(present(draft), stored.file.config));

  useEffect(() => {
    if (!unsaved) return undefined;
    const ask = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', ask);
    return () => window.removeEventListener('beforeunload', ask);
  }, [unsaved]);

  /** Saves the draft: true once it is saved; false when it is not, and the form says why. */
  const save = async (): Promise<boolean> => {
    if (stored === null) return false;
    setSaveFailure(null);
    if (invalid.size > 0) {
      setSaveFailure(msg('endpoints.form.invalid'));
      return false;
    }
    setSaving(true);
    try {
      startFrom(await api.save(path, present(draft), stored.etag));
      notification.success({ key: path, title: t('endpoints.form.saved', { id: stored.file.id }), duration: 8, role: 'status', closable: { 'aria-label': t('endpoints.form.saved.dismiss') } });
      return true;
    } catch (error) {
      if (error instanceof Error && 'status' in error && error.status === 412) setConflict(true);
      else setSaveFailure(error instanceof Error ? error.message : String(error));
      return false;
    } finally {
      setSaving(false);
    }
  };

  // the save handed over is the one of the latest render, which knows the draft as it is now
  useEffect(() => {
    if (!unsaved) return undefined;
    guardClose?.({ save });
    return () => guardClose?.(null);
  });

  const reload = async () => {
    setConflict(false);
    setEditing(false);
    setCheck(null);
    setReloading(true);
    try {
      startFrom(await api.read(path));
    } catch (error) {
      setFailed(error instanceof Error ? error.message : String(error));
    } finally {
      setReloading(false);
    }
  };

  useWorkingFile(path, () => unsaved, () => void reload());

  if (failed !== null) {
    return <Alert showIcon type="error" title={t('endpoints.form.unread')} description={failed} />;
  }
  if (stored === null) {
    return <ReadSpinner label={t('endpoints.form.reading')} />;
  }

  const { file } = stored;
  // the translations of another language than the one shown are not shown, while those of this one are asked for; the
  // form waits for them unless it is being edited, so a draft keeps the controls that hold it
  const translating = language !== 'en' && translations.language !== language;
  const shownTexts = translations.language === language ? translations : ENGLISH;
  const settings = described.kind === 'read' ? translatedSettings(described.settings, file.scheme, shownTexts) : null;
  const adapter = adapterTitle(texts, names, shownTexts, file.scheme);
  const options = editing ? draft : file.config;
  const problems = settings === null ? [] : checkOptions(texts, settings, present(options), file.direction);
  // a problem names a setting or a choice by its label as the form shows it
  const said = (p: Problem) => problemText(texts, p, settings?.fields ?? []);
  const problemOf = new Map<string, string>();
  for (const p of problems) {
    const option = optionOf(p.path);
    if (option !== null && !problemOf.has(option)) problemOf.set(option, said(p));
  }
  // a problem names its option by the field's label; a key no field describes has only its own name
  const labelOf = (option: string | null) => {
    const label = settings?.fields.find((f) => f.name === option)?.label;
    return label === undefined ? option : say(texts, label);
  };

  const change = (name: string, value: unknown) => {
    setCheck(null);
    setDraft((d) => ({ ...d, [name]: value }));
  };
  const markInvalid = (name: string, bad: boolean) =>
    setInvalid((set) => {
      if (set.has(name) === bad) return set;
      const next = new Set(set);
      if (bad) next.add(name);
      else next.delete(name);
      return next;
    });

  const leaveEditing = () => {
    setDiscarding(false);
    setSaveFailure(null);
    setCheck(null);
    setEditing(false);
    startFrom(stored);
  };

  const shown = settings === null ? new Set<string>() : shownFields(settings, present(options));
  const fieldsOn = (tabId: string, group: Group): SettingsField[] => {
    if (settings === null) return [];
    const fields = settings.fields.filter((f) => f.tab === tabId && f.group === group && f.directions.includes(file.direction) && shown.has(f.name));
    if (tabId !== 'general') return fields;
    // a key no field describes stands in the group whose form takes it, or in the flow's when no form does; on an in
    // endpoint the node sets flow and maxBodyBytes itself, so they are no stray key
    const named = new Set(settings.fields.map((f) => f.name));
    const strays = Object.keys(options).filter((k) => !named.has(k) && options[k] !== undefined && !(file.direction === 'in' && ['flow', 'maxBodyBytes'].includes(k)));
    return [...fields, ...strays.filter(() => (settings.stray ?? 'flow') === group).map((name) => undescribed(name, group))];
  };
  const served = settings === null || settings.served;
  const canEdit = file.editable && settings !== null;
  let arrival: ReactNode;
  if (described.kind === 'read' && described.httpPrefix !== null && file.direction === 'in') {
    const { ingress } = described;
    const overlay = file.environments.find((env) => env.name === ingress.environment);
    const url = inboundAddress(described.httpPrefix, optionsIn(present(options), file.environments, ingress.environment).address, ingress.httpOrigin);
    if (url !== null) arrival = <ArrivalNote url={url} ingress={ingress} overlaid={overlay !== undefined && Object.hasOwn(overlay.config, 'address')} />;
  }
  const tabs = settings?.tabs ?? [];
  const activeTab = tabs.some((one) => one.id === tab) ? tab : (tabs[0]?.id ?? 'general');

  return (
    <Flex vertical gap="middle">
      <Flex align="center" wrap gap="small">
        <Typography.Title level={1} style={{ margin: 0 }}>
          {file.id}
        </Typography.Title>
        <Flex align="center" role="group" aria-label={t('endpoints.list.endpoint')} gap="small">
          {adapter !== '' && <Tag color="blue">{adapter}</Tag>}
          <Tag>{t(file.direction === 'in' ? 'endpoints.direction.in' : 'endpoints.direction.out')}</Tag>
          {!file.editable && <Tag>{t('endpoints.readOnly')}</Tag>}
        </Flex>
        <Flex gap="small" wrap style={{ marginInlineStart: 'auto' }}>
          {editing ? (
            <>
              <Button type="text" onClick={() => (unsaved ? setDiscarding(true) : leaveEditing())}>
                {t('frame.cancel')}
              </Button>
              <Button icon={<CheckCircleOutlined aria-hidden />} onClick={() => setCheck(problems)}>
                {t('endpoints.form.check')}
              </Button>
              <Button type="primary" icon={<SaveOutlined aria-hidden />} disabled={!unsaved || saving || invalid.size > 0} onClick={() => void save()}>
                {t('endpoints.form.save')}
              </Button>
            </>
          ) : (
            canEdit && (
              <Button type="primary" icon={<EditOutlined aria-hidden />} disabled={reloading} onClick={() => setEditing(true)}>
                {t('endpoints.form.edit')}
              </Button>
            )
          )}
        </Flex>
      </Flex>
      {file.description !== null && <Typography.Paragraph>{file.description}</Typography.Paragraph>}
      {described.kind === 'missing' && (
        <Alert
          type="warning"
          showIcon
          title={t('endpoints.form.noDescription')}
          description={
            <>
              <p>{say(texts, described.why)}</p>
              <p>{t('endpoints.form.noDescription.hint')}</p>
            </>
          }
        />
      )}
      {!served && <Alert type="warning" showIcon title={t('endpoints.form.notServed', { adapter, direction: file.direction })} />}
      {file.environments.length > 0 && (
        <Alert
          type="info"
          showIcon
          title={t('endpoints.form.overrides')}
          description={
            <ul aria-label={t('endpoints.form.overrides.list')}>
              {file.environments.map(({ name, options: overridden }) => (
                <li key={name}>
                  <strong>{name}</strong>: {overridden.length > 0 ? overridden.join(', ') : t('endpoints.form.overrides.nothing')}
                </li>
              ))}
            </ul>
          }
        />
      )}
      {check !== null && (
        <Alert
          showIcon
          type={check.length > 0 ? 'warning' : 'success'}
          role="status"
          title={t(check.length > 0 ? 'endpoints.form.check.issues' : 'endpoints.form.check.passed')}
          closable={{ 'aria-label': t('endpoints.form.check.dismiss'), onClose: () => setCheck(null) }}
          description={
            <>
              {check.length > 0 && (
                <ul aria-label={t('endpoints.form.check.list')}>
                  {check.map((p, i) => (
                    <li key={i}>{p.path === '' ? said(p) : t('endpoints.form.check.issue', { option: labelOf(optionOf(p.path)), problem: said(p) })}</li>
                  ))}
                </ul>
              )}
              <p>{t('endpoints.form.check.again')}</p>
            </>
          }
        />
      )}
      {saveFailure !== null && <Alert type="error" showIcon title={t('endpoints.form.notSaved')} description={say(texts, saveFailure)} />}
      {described.kind === 'reading' || (described.kind === 'read' && translating && !editing) ? (
        <ReadSpinner label={t('endpoints.form.describing')} />
      ) : settings === null || !settings.described || !settings.served ? (
        <Form layout="vertical">
          <RawOptions
            key={generation}
            options={options}
            readOnly={!editing}
            onChange={(next) => {
              setCheck(null);
              setDraft(next);
            }}
            onInvalid={(bad) => markInvalid('', bad)}
          />
        </Form>
      ) : (
        <Tabs
          activeKey={activeTab}
          onChange={setTab}
          aria-label={t('endpoints.form.tabs')}
          id={tabsId}
          items={tabs.map((one) => {
            const groups = GROUPS.map((g) => ({ ...g, fields: fieldsOn(one.id, g.group) })).filter((g) => g.fields.length > 0);
            return {
              key: one.id,
              label: one.label,
              children:
                groups.length === 0 ? (
                  <p>{t(file.direction === 'in' ? 'endpoints.form.noFields.in' : 'endpoints.form.noFields.out')}</p>
                ) : (
                  <Flex vertical gap="large">
                    {groups.map(({ group, title, fields }) => (
                      <ProCard key={group} title={<h2>{t(title)}</h2>} headerBordered>
                        <Form layout="vertical" aria-label={t(title)}>
                          {fields.map((field) => (
                            <FieldControl
                              key={`${generation}-${field.name}`}
                              field={field}
                              value={options[field.name]}
                              readOnly={!editing}
                              onChange={(value) => change(field.name, value)}
                              onInvalid={(bad) => markInvalid(field.name, bad)}
                              problem={problemOf.get(field.name)}
                              {...(field.name === 'address' && arrival !== undefined ? { note: arrival } : {})}
                            />
                          ))}
                        </Form>
                      </ProCard>
                    ))}
                  </Flex>
                ),
            };
          })}
        />
      )}
      <DiscardDialog isOpen={discarding} name={file.id} onDiscard={leaveEditing} onKeepEditing={() => setDiscarding(false)} />
      <Modal open={conflict} title={t('endpoints.conflict')} okText={t('endpoints.conflict.reload')} cancelText={t('frame.discard.keep')} onOk={() => void reload()} onCancel={() => setConflict(false)}>
        <p>{rich('endpoints.conflict.hint', { name: file.id, strong: (chunks) => <strong>{chunks}</strong> })}</p>
      </Modal>
    </Flex>
  );
}
