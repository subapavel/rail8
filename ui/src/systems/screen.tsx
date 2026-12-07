import { ApiOutlined, ShopOutlined } from '@ant-design/icons';
import { msg, textsIn, currentLanguage } from '../language';
import type { Screen } from '../screens';
import type { SystemConnection, SystemEntry, SystemsApi } from './api';
import { connectionName, systemTitle } from './parts';
import { PartnerList } from './PartnerList';
import { SystemList } from './SystemList';
import { SystemTab } from './SystemTab';
import { WhereUsed } from './WhereUsed';

const CONFIGURE = msg('frame.group.configure');

/**
 * The tab of the flows that use `system`, or only its `connection`: its id is `where-used:` and the key of what it is
 * about, its title names it.
 */
export function whereUsedTab(api: SystemsApi, system: SystemEntry, connection?: SystemConnection): Screen {
  const texts = textsIn(currentLanguage());
  const name =
    connection === undefined
      ? systemTitle(texts, system)
      : texts.t('systems.connection.in', {
          connection: connectionName(texts, connection),
          system: systemTitle(texts, system),
        });
  return {
    id: `where-used:${connection?.key ?? system.key}`,
    title: msg('systems.whereUsed.of', { name }),
    group: CONFIGURE,
    icon: <ApiOutlined aria-hidden />,
    action: 'deployment.uses',
    render: (open) => <WhereUsed api={api} systemKey={system.key} connectionKey={connection?.key} name={name} open={open} />,
  };
}

/** The tab of `system`: its id is `system:` and the system's key, its title its name with its partner. */
export function systemTab(api: SystemsApi, system: SystemEntry): Screen {
  const title = systemTitle(textsIn(currentLanguage()), system);
  return {
    id: `system:${system.key}`,
    title,
    group: CONFIGURE,
    icon: <ApiOutlined aria-hidden />,
    action: 'deployment.uses',
    render: (open) => <SystemTab api={api} systemKey={system.key} title={title} onWhereUsed={(s, c) => open(whereUsedTab(api, s, c))} />,
  };
}

/** The Partners screen over `api`, in the Configure group: the partners of the environment, each with its systems, created and renamed there. */
export function partnersScreen(api: SystemsApi): Screen {
  return {
    id: 'partners',
    title: msg('systems.partners'),
    group: CONFIGURE,
    icon: <ShopOutlined />,
    description: msg('systems.partners.description'),
    action: 'deployment.uses',
    render: (open) => <PartnerList api={api} onOpen={(system) => open(systemTab(api, system))} />,
  };
}

/**
 * The Systems screen over `api`, in the Configure group: every system of the node's environment, each opening its tab
 * with its connections, their types and their states, never a value, where they are renamed, described and created.
 */
export function systemsScreen(api: SystemsApi): Screen {
  return {
    id: 'systems',
    title: msg('systems.screen'),
    group: CONFIGURE,
    icon: <ApiOutlined />,
    description: msg('systems.screen.description'),
    action: 'deployment.uses',
    render: (open) => <SystemList api={api} onOpen={(system) => open(systemTab(api, system))} />,
  };
}
