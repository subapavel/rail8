import { AUDIT_ACTIONS, auditActionName, type AuditRow } from '../audit';
import { flowWords } from '../keys';
import { instant, type Texts } from '../language';
import type { Role } from './api';
import { ROLE_NAMES } from './UserList';

const isRecord = (value: unknown): value is Record<string, unknown> => typeof value === 'object' && value !== null && !Array.isArray(value);
const text = (value: unknown): string | undefined => (typeof value === 'string' && value !== '' ? value : undefined);
const count = (value: unknown): number | undefined => (typeof value === 'number' && Number.isFinite(value) ? value : undefined);
const texts = (value: unknown): string[] => (Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : []);

/** The words of the secret kinds the store writes. */
const SECRET_KINDS: Record<string, string> = { value: 'secrets.kind.value', credentials: 'secrets.kind.credentials', 'key-pair': 'secrets.kind.keyPair' };

/**
 * What an audit row records besides its act, subject and actor, as sentences in `texts`' language: how a login went, the
 * roles, tokens and sessions a change of users touched, what a deploy or a change of the configuration did, a message's
 * flow by its name and package. Ids, hashes, digests, generations and paths the node writes beside them are left out; the
 * address the call came from stays. A row of an act it does not know shows its detail as the node wrote it, without the
 * id of a token. `-` when nothing is left.
 */
export function auditDetail(words: Texts, row: Pick<AuditRow, 'action' | 'detail'>): string {
  const { t } = words;
  const d = row.detail;
  if (!AUDIT_ACTIONS.includes(row.action)) {
    const shown = Object.fromEntries(Object.entries(d).filter(([field]) => field !== 'token'));
    return Object.keys(shown).length === 0 ? '-' : JSON.stringify(shown);
  }
  const out: string[] = [];
  const say = (id: string, values?: Record<string, string | number>) => out.push(t(id, values));
  const roles = (ids: string[]) => ids.map((id) => ROLE_NAMES[id as Role] ?? id).join(', ');
  const flow = text(d.flow);
  const sessions = count(d.sessions);
  switch (row.action) {
    case 'login':
      if (d.firstPassword === true) say('audit.detail.firstPassword');
      if (text(d.device) !== undefined) say('audit.detail.device');
      if (text(d.issued) !== undefined) say('audit.detail.issued');
      break;
    case 'login.refused':
      if (text(d.reason) !== undefined) say('audit.detail.refused', { reason: text(d.reason)!.replaceAll('-', '_') });
      if (count(d.failures) !== undefined) say('audit.detail.failures', { failures: count(d.failures)! });
      break;
    case 'user.create':
      if (text(d.kind) !== undefined) say('audit.detail.userKind', { kind: text(d.kind)! });
      if (texts(d.roles).length > 0) say('audit.detail.roles', { roles: roles(texts(d.roles)) });
      break;
    case 'user.roles':
      if (texts(d.added).length > 0) say('audit.detail.rolesAdded', { roles: roles(texts(d.added)) });
      if (texts(d.removed).length > 0) say('audit.detail.rolesRemoved', { roles: roles(texts(d.removed)) });
      if (d.self === true) say('audit.detail.ownRoles');
      break;
    case 'token.issue':
      if (text(d.name) !== undefined && text(d.expiresAt) !== undefined) say('audit.detail.tokenUntil', { name: text(d.name)!, until: instant(words, text(d.expiresAt)!) });
      if (text(d.replaced) !== undefined) say('audit.detail.tokenReplaced');
      break;
    case 'token.revoke':
      if (text(d.name) !== undefined) say('audit.detail.token', { name: text(d.name)! });
      break;
    case 'token.ceiling':
      if (count(d.from) !== undefined && count(d.to) !== undefined) say('audit.detail.ceiling', { from: count(d.from)!, to: count(d.to)!, shortened: count(d.shortened) ?? 0 });
      break;
    case 'emergency-key.use': {
      const asked = text(d.action);
      if (d.allowed === true && asked !== undefined && AUDIT_ACTIONS.includes(asked)) say('audit.detail.allowedTo', { action: auditActionName(words, asked) });
      else if (typeof d.allowed === 'boolean') say(d.allowed ? 'audit.detail.allowed' : 'audit.detail.notAllowed');
      break;
    }
    case 'message.retry':
      if (flow !== undefined) say('audit.detail.flow', { flow: flowWords(words, flow) });
      if (count(d.attempt) !== undefined) say('audit.detail.attempt', { attempt: count(d.attempt)! });
      break;
    case 'message.cancel':
      if (flow !== undefined) say('audit.detail.flow', { flow: flowWords(words, flow) });
      if (count(d.step) !== undefined) say('audit.detail.step', { step: count(d.step)! });
      if (text(d.reason) !== undefined) say('audit.detail.reason', { reason: text(d.reason)! });
      break;
    case 'work.release':
    case 'work.discard':
      if (text(d.messageId) !== undefined && flow !== undefined) say('audit.detail.messageOfFlow', { id: text(d.messageId)!, flow: flowWords(words, flow) });
      break;
    case 'feed.repair':
      if (d.call === 'rebuild') say('audit.detail.feedRebuild');
      else if (d.call === 'renumber') say('audit.detail.feedRenumber');
      else if (d.call === 'skip' && count(d.rows) !== undefined) say('audit.detail.feedSkip', { rows: count(d.rows)! });
      break;
    case 'deploy':
      if (d.outcome === 'deployed') {
        if (text(d.package) !== undefined && text(d.version) !== undefined) say('audit.detail.deployed', { name: text(d.package)!, version: text(d.version)! });
        else if (text(d.package) !== undefined) say('audit.detail.package', { name: text(d.package)! });
        const author = text(d.author)?.replace(/\s*<[^>]*>\s*$/, '');
        if (author) say('audit.detail.author', { author });
      } else if (text(d.outcome) !== undefined) {
        say('audit.detail.deployFailed', { outcome: text(d.outcome)!, error: (text(d.error) ?? '').replace(/\.$/, '') });
      }
      break;
    case 'undeploy':
      if (text(d.version) !== undefined) say('audit.detail.version', { version: text(d.version)! });
      break;
    case 'config.consent':
    case 'config.activate':
      if (d.withdrawn === true) say('audit.detail.withdrawn');
      if (count(d.version) !== undefined) say('audit.detail.version', { version: count(d.version)! });
      if (Array.isArray(d.changed)) say('audit.detail.changed', { count: d.changed.length });
      if (text(d.note) !== undefined) say('audit.detail.note', { note: text(d.note)! });
      for (const send of Array.isArray(d.sends) ? d.sends.filter(isRecord) : []) {
        if (text(send.secret) !== undefined && text(send.server) !== undefined) say('audit.detail.sends', { secret: text(send.secret)!, server: text(send.server)! });
      }
      if (d.consentedByThisAct === true) say('audit.detail.consented');
      break;
    case 'config.mocks':
      if (typeof d.allowed === 'boolean') say(d.allowed ? 'audit.detail.mocksAllowed' : 'audit.detail.mocksNotAllowed');
      break;
    case 'config.import': {
      const objects = Array.isArray(d.objects) ? d.objects.filter(isRecord) : [];
      const of = (change: string) => objects.filter((object) => object.change === change).length;
      say('audit.detail.imported', { created: of('created'), changed: of('changed'), unchanged: of('unchanged') });
      if (Array.isArray(d.blockers) && d.blockers.length > 0) say('audit.detail.blockers', { count: d.blockers.length });
      if (text(d.note) !== undefined) say('audit.detail.note', { note: text(d.note)! });
      break;
    }
    case 'secret.create':
    case 'secret.overwrite':
    case 'secret.delete': {
      const kind = SECRET_KINDS[text(d.kind) ?? ''];
      if (kind !== undefined) say('audit.detail.kind', { kind: t(kind) });
      if (text(d.notAfter) !== undefined) say('audit.detail.certificateEnds', { at: instant(words, text(d.notAfter)!) });
      if (text(d.node) !== undefined) say('audit.detail.fromEnvironment', { node: text(d.node)! });
      if (d.confirmed === true) say('audit.detail.confirmed');
      if (count(d.userCount) !== undefined) say('audit.detail.users', { count: count(d.userCount)! });
      break;
    }
    case 'secret.key-changed':
      if (count(d.rows) !== undefined) say('audit.detail.resealed', { rows: count(d.rows)! });
      break;
  }
  if (sessions !== undefined) say('audit.detail.sessions', { sessions });
  if (text(d.remote) !== undefined) say('audit.detail.remote', { remote: text(d.remote)! });
  return out.length === 0 ? '-' : out.join(' ');
}
