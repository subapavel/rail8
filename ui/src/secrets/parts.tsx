import { Flex, Tag, Typography } from 'antd';
import { msg, say, useText, type Message, type Texts } from '../language';
import type { SecretKind, SecretUser } from './api';

/** The words of each kind of secret. */
export const KIND_WORDS: Record<SecretKind, Message> = {
  value: msg('secrets.kind.value'),
  credentials: msg('secrets.kind.credentials'),
  'key-pair': msg('secrets.kind.keyPair'),
};

/** The ids of the words of each kind of user, each taking the user's `id`. */
const USER_WORDS: Record<string, string> = {
  flow: 'secrets.user.flow',
  drain: 'secrets.user.drain',
  connection: 'secrets.user.connection',
  credential: 'secrets.user.credential',
  platform: 'secrets.user.platform',
};

/** The ids of the words of each kind of user that belongs to a package, each taking the user's `name` and its `package`. */
const IN_PACKAGE_WORDS: Record<string, string> = {
  flow: 'secrets.user.flowIn',
  drain: 'secrets.user.drainIn',
};

/**
 * A user of a secret in words: a flow, whose id is its package and its name joined by a slash, reads "Flow order-in in
 * orders"; a connection, whose id is its system's partner if it has one, its system and its name joined by slashes, reads
 * "Connection rest of erp (acme)"; any other user reads by its id; a kind of user the screen does not know shows its id.
 */
export function userWords({ t }: Texts, user: SecretUser): string {
  const cut = user.id.lastIndexOf('/');
  if (Object.hasOwn(IN_PACKAGE_WORDS, user.kind) && cut > 0) {
    return t(IN_PACKAGE_WORDS[user.kind]!, { name: user.id.slice(cut + 1), package: user.id.slice(0, cut) });
  }
  const segments = user.id.split('/');
  if (user.kind === 'connection' && (segments.length === 2 || segments.length === 3)) {
    const [name, system, partner] = segments.reverse();
    return partner === undefined ? t('secrets.user.connectionOf', { name, system }) : t('secrets.user.connectionOfPartner', { name, system, partner });
  }
  return Object.hasOwn(USER_WORDS, user.kind) ? t(USER_WORDS[user.kind]!, { id: user.id }) : `${user.kind} ${user.id}`;
}

/** The users of a secret as tags, and how many more there are than `usedBy` names; `-` when it has none. */
export function UsedBy({ usedBy, users }: { usedBy: readonly SecretUser[]; users: number }) {
  const texts = useText();
  if (users === 0 && usedBy.length === 0) return '-';
  return (
    <Flex wrap gap="small">
      {usedBy.map((user) => (
        <Tag key={`${user.kind}/${user.id}`}>{userWords(texts, user)}</Tag>
      ))}
      {users > usedBy.length && <Typography.Text type="secondary">{texts.t('secrets.user.more', { count: users - usedBy.length })}</Typography.Text>}
    </Flex>
  );
}

/** The kind of a secret in words. */
export const kindWords = (texts: Texts, kind: SecretKind) => say(texts, KIND_WORDS[kind]);
