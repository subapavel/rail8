import type { Texts } from './language';

/** A system or a connection as the node lists it: its key, whose segments are split by `/`, and its name, when it has one. */
export interface Named {
  key: string;
  name?: string;
}

/** The partner of `system`: the first segment of its key when the key has two; null for a system of no partner. */
export const partnerOf = (system: Named): string | null => (system.key.includes('/') ? system.key.slice(0, system.key.indexOf('/')) : null);

/** The name a person reads for `system`: its name, else the last segment of its key. */
export const systemName = (system: Named): string => system.name ?? system.key.slice(system.key.lastIndexOf('/') + 1);

/** The name a person reads for `connection`: its name, else the last segment of its key. */
export const connectionName = (connection: Named): string => connection.name ?? connection.key.slice(connection.key.lastIndexOf('/') + 1);

/** `system`'s name with its partner, as a tab names it: `erp (acme)`, or the name alone for a system of no partner. */
export const systemTitle = ({ t }: Texts, system: Named): string => {
  const partner = partnerOf(system);
  return partner === null ? systemName(system) : t('systems.withPartner', { name: systemName(system), partner });
};
