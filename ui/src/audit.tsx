import { useText, type Texts } from './language';
import { connectionParts, flowParts } from './keys';

/** How a caller proved who it is, as the audit records it; `declared` for rows written before users existed. */
export type Via = 'session' | 'token' | 'emergency-key' | 'shared-token' | 'local' | 'declared';

/** One row of the audit, as the node answers it. */
export interface AuditRow {
  id: number;
  /** When it was written, as an ISO-8601 instant. */
  at: string;
  /** What was done, such as `message.retry`, `login` or `user.roles`. */
  action: string;
  /** Who did it: a user's name, `emergency-key`, or the name a caller declared before users existed. */
  actor: string;
  via: Via;
  /** The id of the session or token, never its secret; null for the others. */
  credential: string | null;
  /** What the row records besides, such as the `step` of a body viewed. */
  detail: Record<string, unknown>;
}

/** The ways a caller proves who it is, each with the id of its words, `audit.via.<way>`. */
const VIAS: readonly Via[] = ['session', 'token', 'emergency-key', 'shared-token', 'local', 'declared'];

/**
 * The acts the audit records, by id, in the order the Audit screen offers them in its filter; the words of each are the
 * text of `audit.action.<id>`.
 */
export const AUDIT_ACTIONS: readonly string[] = [
  'login',
  'login.refused',
  'logout',
  'password.change',
  'user.create',
  'user.roles',
  'user.block',
  'user.unblock',
  'user.password-reset',
  'session.end',
  'token.issue',
  'token.revoke',
  'token.ceiling',
  'emergency-key.use',
  'message.body.view',
  'message.retry',
  'message.cancel',
  'work.release',
  'work.discard',
  'feed.repair',
  'deploy',
  'undeploy',
  'config.consent',
  'config.activate',
  'config.start',
  'config.stop',
  'config.mocks',
  'config.import',
  'secret.create',
  'secret.overwrite',
  'secret.delete',
  'secret.key-changed',
];

/** The words of the act `id` in `texts`' language; an act the list does not know shows its id. */
export const auditActionName = ({ t }: Texts, id: string) => (AUDIT_ACTIONS.includes(id) ? t(`audit.action.${id}`) : id);

/** What a row of the audit did, for people, in `texts`' language; an act the list does not know shows its id. */
export function auditAction(texts: Texts, row: Pick<AuditRow, 'action' | 'detail'>): string {
  if (row.action === 'message.body.view' && typeof row.detail.step === 'number') return texts.t('audit.action.message.body.view.step', { step: row.detail.step });
  return auditActionName(texts, row.action);
}

/** How the row's caller proved who they are: in a session, with a token, and so on, never the id of either. */
export function AuditHow({ row }: { row: Pick<AuditRow, 'via'> }) {
  const { t } = useText();
  return <>{VIAS.includes(row.via) ? t(`audit.via.${row.via}`) : row.via}</>;
}

/** The kinds of subject named by one name after the kind, each with the text `audit.subject.<kind>`. */
const SUBJECTS: readonly string[] = ['user', 'message', 'package', 'secret'];

/** The subjects that are one thing of their own, each with the text `audit.subject.<id>`. */
const SINGLE_SUBJECTS: Record<string, string> = {
  'token-ceiling': 'audit.subject.tokenCeiling',
  'emergency-key': 'audit.subject.emergencyKey',
  'config/mocks': 'audit.subject.mocks',
  'config/import': 'audit.subject.import',
  'secret-store': 'audit.subject.secretStore',
  'feed/history': 'audit.subject.messageHistory',
};

/**
 * What an audit row acted on, for people, in `texts`' language. The node writes a subject as its kind and its key joined
 * by slashes, or as the id of a thing of its own; each reads by its names and their relations:
 * - `user/anna`, `message/m-1`, `package/orders`, `secret/bank.tls`: "User anna", and so on;
 * - `repository/orders`, the repository a package is deployed from: "Repository orders";
 * - `artifact/orders/order-in`, a flow in its package: "Flow order-in in orders";
 * - `config/connection/acme/erp/rest`, a connection of a system of a partner: "Connection rest of erp (acme)"; without
 *   the partner, `config/connection/erp/rest`: "Connection rest of erp";
 * - `config/system/acme/erp`, a system of a partner: "System erp (acme)"; without the partner: "System erp";
 * - `work/991`, a row of the queue held or lost, by the message `detail` names: "Message m-7f3a";
 * - `token-ceiling`, `emergency-key`, `config/mocks`, `config/import` and `secret-store`: "The longest life of a token",
 *   "Emergency key", "Mocks", "Configuration" and "The secret store".
 * A subject of another shape shows as it is.
 */
export function auditSubject({ t }: Texts, subject: string, detail: Record<string, unknown> = {}): string {
  if (Object.hasOwn(SINGLE_SUBJECTS, subject)) return t(SINGLE_SUBJECTS[subject]!);
  if (subject.startsWith('work/') && typeof detail.messageId === 'string') return t('audit.subject.message', { name: detail.messageId });
  const cut = subject.indexOf('/');
  const kind = subject.slice(0, cut);
  const key = subject.slice(cut + 1);
  if (cut <= 0) return subject;
  if (SUBJECTS.includes(kind) || kind === 'repository') return t(`audit.subject.${kind}`, { name: key });
  const flow = kind === 'artifact' ? flowParts(key) : null;
  if (flow !== null) return t('audit.subject.flowIn', flow);
  const connection = key.startsWith('connection/') && kind === 'config' ? connectionParts(key.slice('connection/'.length)) : null;
  if (connection !== null) return connectionWords(connection);
  const system = key.startsWith('system/') && kind === 'config' ? key.slice('system/'.length).split('/') : [];
  if (system.length === 1) return t('audit.subject.system', { name: system[0] });
  if (system.length === 2) return t('audit.subject.systemOfPartner', { name: system[1], partner: system[0] });
  return subject;

  function connectionWords({ name, system, partner }: { name: string; system: string; partner?: string }) {
    return partner === undefined ? t('audit.subject.connection', { name, system }) : t('audit.subject.connectionOfPartner', { name, system, partner });
  }
}

/** Who acted, for people: the emergency key in words, anyone else by their name. */
export const auditActor = ({ t }: Texts, row: Pick<AuditRow, 'actor' | 'via'>): string =>
  row.via === 'emergency-key' && row.actor === 'emergency-key' ? t('audit.via.emergency-key') : row.actor;
