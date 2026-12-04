import { useText, type Texts } from './language';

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
  'deploy',
  'undeploy',
  'config.consent',
  'config.activate',
  'config.start',
  'config.stop',
  'config.mocks',
  'config.import',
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

/** The kinds of thing an audit row's subject names, each with the words of `audit.subject.<kind>`. */
/** The kinds of subject named by one name after the kind, each with the text `audit.subject.<kind>`. */
const SUBJECTS: readonly string[] = ['user', 'message', 'package', 'secret'];

/**
 * What an audit row acted on, for people, in `texts`' language. The node writes a subject as its kind and its key joined
 * by slashes; each reads by its names and their relations:
 * - `user/anna`, `message/m-1`, `package/orders`, `secret/bank.tls`: "User anna", and so on;
 * - `repository/orders`, the repository a package is deployed from: "Package orders";
 * - `artifact/orders/order-in`, a flow in its package: "Flow order-in in orders";
 * - `config/connection/acme/erp/rest`, a connection of a system of a partner: "Connection rest of erp (acme)"; without
 *   the partner, `config/connection/erp/rest`: "Connection rest of erp";
 * - `config/system/acme/erp`, a system of a partner: "System erp (acme)"; without the partner: "System erp";
 * - `config/mocks` and `config/import`: "Mocks" and "Configuration".
 * A subject of another shape shows as it is.
 */
export function auditSubject({ t }: Texts, subject: string): string {
  const [kind, ...rest] = subject.split('/');
  const key = rest.join('/');
  if (kind === undefined || rest.length === 0) return subject;
  if (SUBJECTS.includes(kind)) return t(`audit.subject.${kind}`, { name: key });
  if (kind === 'repository') return t('audit.subject.package', { name: key });
  if (kind === 'artifact' && rest.length === 2) return t('audit.subject.flowIn', { name: rest[1], package: rest[0] });
  if (kind !== 'config') return subject;
  const [config, ...segments] = rest;
  if (config === 'mocks' && segments.length === 0) return t('audit.subject.mocks');
  if (config === 'import' && segments.length === 0) return t('audit.subject.import');
  if (config === 'connection' && (segments.length === 2 || segments.length === 3)) {
    const [name, system, partner] = segments.reverse();
    return partner === undefined ? t('audit.subject.connection', { name, system }) : t('audit.subject.connectionOfPartner', { name, system, partner });
  }
  if (config === 'system' && (segments.length === 1 || segments.length === 2)) {
    const [name, partner] = segments.reverse();
    return partner === undefined ? t('audit.subject.system', { name }) : t('audit.subject.systemOfPartner', { name, partner });
  }
  return subject;
}
