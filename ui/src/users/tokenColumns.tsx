import type { ReactNode } from 'react';
import { instant, useText, type Texts } from '../language';
import { RowActions, UserName } from '../rows';
import { useMay } from '../SessionGate';
import type { LiveToken } from './api';

/** The tokens on one page of a list. */
export const TOKENS_PAGE_SIZE = 25;

/** A column of a list of tokens, which antd's Table and ProTable both take. */
export interface TokenColumn<T> {
  title: string;
  key: string;
  width?: number;
  render: (value: unknown, token: T) => ReactNode;
}

/**
 * The columns of a list of tokens, with titles in `texts`' language: its name, its id, when and by whom it was issued, its expiry and its last use; with
 * `user`, the column of the user each token belongs to first; with `revoke`, a Revoke in each row that asks first and is
 * disabled, saying why, when the caller may not do `action`.
 */
export function tokenColumns<T extends LiveToken>(
  texts: Texts,
  {
    user,
    revoke,
  }: {
  user?: (token: T) => string;
    revoke?: { action: string; run: (token: T) => Promise<void> };
  },
): TokenColumn<T>[] {
  const { t } = texts;
  const columns: TokenColumn<T>[] = [
    { title: t('users.token'), key: 'name', render: (_, token) => token.name },
    { title: t('users.token.issued'), key: 'createdAt', render: (_, token) => t('users.atBy', { at: instant(texts, token.createdAt), name: token.createdBy }) },
    { title: t('users.token.expires'), key: 'expiresAt', width: 210, render: (_, token) => instant(texts, token.expiresAt) },
    { title: t('users.token.lastUsed'), key: 'lastUsedAt', width: 210, render: (_, token) => (token.lastUsedAt === null ? '-' : instant(texts, token.lastUsedAt)) },
  ];
  if (user !== undefined) columns.unshift({ title: t('users.user'), key: 'user', render: (_, token) => <UserName name={user(token)} /> });
  if (revoke !== undefined) {
    columns.push({
      title: t('users.actions'),
      key: 'actions',
      width: 140,
      render: (_, token) => (
        <Revoke
          action={revoke.action}
          title={user === undefined ? t('users.token.revoke.question', { token: token.name }) : t('users.token.revoke.questionOf', { token: token.name, name: user(token) })}
          run={() => revoke.run(token)}
        />
      ),
    });
  }
  return columns;
}

/** Revoke, which asks `title` before it runs `run`, and is disabled, saying why, when the caller may not do `action`. */
function Revoke({ action, title, run }: { action: string; title: string; run: () => Promise<void> }) {
  const { t } = useText();
  const may = useMay(action);
  return (
    <RowActions
      actions={[{ key: 'revoke', icon: 'revoke', label: t('users.token.revoke'), danger: true, may, confirm: { title, description: t('users.token.revoke.description') }, run }]}
    />
  );
}
