import type { Texts } from './language';

/**
 * A system as `GET /admin/systems` lists it, as far as its name goes: its name, null when the environment holds no such
 * system, and its partner by name, null for a system of no partner.
 */
export interface NamedSystem {
  name: string | null;
  partner: { name: string } | null;
}

/** A connection as `GET /admin/systems` lists it, as far as its name goes: null when the environment holds no such connection. */
export interface NamedConnection {
  name: string | null;
}

/** The name a person reads for `system`: its name, or that the environment does not hold it. */
export const systemName = ({ t }: Texts, system: NamedSystem): string => system.name ?? t('systems.notSet');

/** The name a person reads for `connection`: its name, or that the environment does not hold it. */
export const connectionName = ({ t }: Texts, connection: NamedConnection): string => connection.name ?? t('systems.notSet');

/** `system`'s name with its partner's, as a tab names it: `ERP (ACME)`, or the name alone for a system of no partner. */
export const systemTitle = (texts: Texts, system: NamedSystem): string =>
  system.partner === null ? systemName(texts, system) : texts.t('systems.withPartner', { name: systemName(texts, system), partner: system.partner.name });
