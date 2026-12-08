import { Alert, Form, Input, Select, Space } from 'antd';
import { useEffect, useId, useState } from 'react';
import type { NewArtifactProps } from '../../artifacts';
import type { EndpointsApi, RetryCondition } from '../api';
import { useText, type Texts } from '../../language';
import { MountedModal } from '../../MountedModal';
import { FlowsError, type FlowsApi } from './api';
import { edit } from './edit';
import { defaultsOf, type RetryEntry } from './retryOn';
import { freshId, randomDraw, type Draw } from './stepIds';
import { freeSlug, MAX_TITLE, titleRule } from '../../titles';

/**
 * What the New flow dialog holds: the file's path within its folder, whether it was typed rather than made from the id,
 * the flow's title, the endpoints chosen for its first keys ('' until one is), the ids its package's flows have, which
 * the id made from the title is kept free of, the names of its package's inbound and outbound endpoints, sorted, and
 * the scheme of each, and the faults each adapter offers a send to retry, by its scheme, which are none known when the
 * node cannot tell; each null while it is read.
 */
interface Draft {
  path: string;
  pathTyped: boolean;
  title: string;
  from: string;
  to: string;
  taken: ReadonlySet<string> | null;
  inbound: readonly string[] | null;
  outbound: readonly string[] | null;
  schemes: Readonly<Record<string, string>>;
  offered: Readonly<Record<string, RetryCondition[]>> | null;
}

type Typed = 'path' | 'title';

/** Why each value of `draft` cannot make a flow, by its name, in `texts`' language. */
function wrongOf({ t }: Texts, draft: Draft): Partial<Record<Typed, string>> {
  const wrong: Partial<Record<Typed, string>> = {};
  if (!/^[^/].*\.ya?ml$/.test(draft.path) || draft.path.split('/').includes('..')) wrong.path = t('flows.new.badPath');
  const title = titleRule(draft.title.trim());
  if (title !== null) wrong.title = t(`flows.new.title.${title}`, { max: MAX_TITLE });
  return wrong;
}

/** The id of the flow `draft` makes: its title's slug, free of its package's flows' ids. */
const idOf = (draft: Draft) => freeSlug(draft.title.trim(), draft.taken ?? new Set());

/**
 * The text of a new flow: the least the schema takes, a synchronous flow titled `title` arriving at the endpoint `from`
 * with one step that sends to the endpoint `to` and retries the faults `retryOn`, else by the earlier rules, under an id
 * drawn by `draw`.
 */
export const newFlowText = (title: string, id: string, from: string, to: string, retryOn: readonly RetryEntry[] | undefined, draw: Draw = randomDraw) =>
  edit('', {
    op: 'add',
    path: [],
    value: {
      schemaVersion: 1,
      kind: 'flow',
      title,
      id,
      version: '0.1.0',
      from: { endpoint: from },
      delivery: { mode: 'sync' },
      limits: { maxBodyBytes: 1048576 },
      steps: [{ type: 'to', id: freshId(new Set(), draw), endpoint: to, ...(retryOn === undefined ? {} : { retryOn }) }],
    },
  });

/**
 * The New flow dialog, which its parent removes on `onClose`: the flow's title, its file's path within `folder`, made in the folder `within`,
 * else in `flows/`, from the id the title gives until the path is typed, and the endpoint it arrives at and the one its
 * step sends to, each chosen by name from the inbound and the outbound endpoints of `folder` that `endpoints` lists; a
 * package with none of one says to create one first. The id is the title's slug, made free of the ids of the flows
 * already in `folder`; the dialog reads both, and the node's components, as it opens. The step retries the faults its
 * adapter retries by default, or by the earlier rules when the node cannot tell which it offers. Create writes a flow file that does not exist yet in
 * `folder`, then closes, tells `onCreated` and opens it with `openFlow`.
 */
export function NewFlowDialog({ api, endpoints, folder, within: chosen, onCreated, onClose, openFlow }: Pick<NewArtifactProps, 'folder' | 'within' | 'onCreated'> & {
  onClose: () => void;
  api: FlowsApi;
  endpoints: EndpointsApi;
  /** Opens the flow file at `path`, relative to the working folder, whose id is `id`. */
  openFlow: (path: string, id: string) => void;
}) {
  const texts = useText();
  const { t } = texts;
  // the folder within `folder` a new flow goes in, with its slash: the one chosen, its root for '', else flows/
  const within = chosen === undefined ? 'flows/' : chosen === '' ? '' : `${chosen}/`;
  const [draft, setDraft] = useState<Draft>({ path: within, pathTyped: false, title: '', from: '', to: '', taken: null, inbound: null, outbound: null, schemes: {}, offered: null });
  const [creating, setCreating] = useState(false);
  const [failure, setFailure] = useState<string | null>(null);
  const ids = useId();
  const wrong = wrongOf(texts, draft);
  const ready = draft.taken !== null && draft.offered !== null && draft.from !== '' && draft.to !== '' && Object.keys(wrong).length === 0;
  const create = async () => {
    if (!ready) return;
    const path = `${folder}/${draft.path}`;
    const title = draft.title.trim();
    const id = idOf(draft);
    const offered = draft.offered?.[draft.schemes[draft.to] ?? ''] ?? [];
    setCreating(true);
    setFailure(null);
    try {
      await api.save(path, newFlowText(title, id, draft.from, draft.to, offered.length > 0 ? defaultsOf(offered) : undefined), null);
      onClose();
      onCreated();
      openFlow(path, id);
    } catch (error) {
      setFailure(error instanceof FlowsError && error.status === 412 ? t('flows.new.exists', { path }) : error instanceof Error ? error.message : String(error));
    } finally {
      setCreating(false);
    }
  };
  // the endpoints and the flows of the folder, read as the dialog opens
  useEffect(() => {
    endpoints.list().then(
      ({ items }) => {
        const mine = items.flatMap((item) => ('id' in item && item.path.startsWith(`${folder}/`) ? [item] : []));
        const named = (direction: 'in' | 'out') => mine.filter((e) => e.direction === direction).map((e) => e.id).sort((a, b) => a.localeCompare(b));
        setDraft((d) => ({ ...d, inbound: named('in'), outbound: named('out'), schemes: Object.fromEntries(mine.map((e) => [e.id, e.scheme])) }));
      },
      (error: unknown) => setFailure(error instanceof Error ? error.message : String(error)),
    );
    endpoints.components().then(
      ({ items }) => setDraft((d) => ({ ...d, offered: Object.fromEntries(items.flatMap((c) => (c.retryOn === undefined ? [] : [[c.scheme, c.retryOn]]))) })),
      () => setDraft((d) => ({ ...d, offered: {} })),
    );
    api.list().then(
      ({ items }) => {
        const ids = items.flatMap((item) => ('id' in item && item.path.startsWith(`${folder}/`) ? [item.id] : []));
        setDraft((d) => {
          const read = { ...d, taken: new Set(ids) };
          return d.pathTyped || d.title.trim() === '' ? read : { ...read, path: `${within}${idOf(read)}.yaml` };
        });
      },
      (error: unknown) => {
        setFailure(error instanceof Error ? error.message : String(error));
        setDraft((d) => ({ ...d, taken: new Set() }));
      },
    );
  }, [api, endpoints, folder, within]);
  /** The choice of the endpoint `name`, among `names`, by name and searchable; with none to choose, it says to create one first. */
  const endpointField = (name: 'from' | 'to', names: readonly string[] | null, label: string, help: string, none: string) => {
    const empty = names !== null && names.length === 0;
    return (
      <Form.Item label={label} required htmlFor={`${ids}-${name}`} validateStatus={empty ? 'warning' : undefined} help={<span id={`${ids}-${name}-help`}>{empty ? none : help}</span>}>
        <Select
          id={`${ids}-${name}`}
          aria-label={label}
          aria-describedby={`${ids}-${name}-help`}
          virtual={false}
          showSearch={{ optionFilterProp: 'label' }}
          placeholder={t('flows.new.endpoint')}
          loading={names === null && failure === null}
          disabled={empty}
          value={draft[name] || undefined}
          options={(names ?? []).map((n) => ({ value: n, label: n }))}
          onChange={(value: string) => setDraft((d) => ({ ...d, [name]: value }))}
        />
      </Form.Item>
    );
  };
  const field = (name: Typed, label: string, help: string) => {
    const issue = draft[name] ? wrong[name] : undefined;
    const input = (
      <Input
        required
        id={`${ids}-${name}`}
        aria-label={label}
        aria-describedby={`${ids}-${name}-help`}
        aria-invalid={issue !== undefined}
        value={draft[name]}
        onChange={({ target: { value: text } }) =>
          setDraft((d) =>
            name === 'title' && !d.pathTyped
              ? { ...d, title: text, path: text.trim() === '' ? within : `${within}${idOf({ ...d, title: text })}.yaml` }
              : { ...d, [name]: text, ...(name === 'path' ? { pathTyped: true } : {}) },
          )
        }
      />
    );
    return (
      <Form.Item label={label} required htmlFor={`${ids}-${name}`} validateStatus={issue ? 'error' : undefined} help={<span id={`${ids}-${name}-help`}>{issue ?? help}</span>}>
        {name === 'path' ? (
          <Space.Compact block>
            <Space.Addon>{`${folder}/`}</Space.Addon>
            {input}
          </Space.Compact>
        ) : (
          input
        )}
      </Form.Item>
    );
  };

  return (
    <MountedModal
      title={t('flows.new')}
      okText={t('flows.new.create')}
      confirmLoading={creating}
      okButtonProps={{ 'aria-label': t('flows.new.create'), 'aria-busy': creating, htmlType: 'submit', form: `${ids}-form`, disabled: creating || !ready }}
      cancelButtonProps={{ disabled: creating }}
      onCancel={() => !creating && onClose()}
    >
      <p>{t('flows.new.hint')}</p>
      <Form layout="vertical" id={`${ids}-form`} onFinish={() => void create()}>
        {field('title', t('flows.new.title'), t('flows.new.title.help'))}
        {field('path', t('flows.new.file'), t('flows.new.path.help'))}
        {endpointField('from', draft.inbound, t('flows.new.from'), t('flows.new.from.help'), t('flows.new.from.none'))}
        {endpointField('to', draft.outbound, t('flows.new.to'), t('flows.new.to.help'), t('flows.new.to.none'))}
        {failure !== null && <Alert type="error" showIcon title={t('flows.new.failed')} description={failure} />}
      </Form>
    </MountedModal>
  );
}
