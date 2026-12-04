import { ApiOutlined } from '@ant-design/icons';
import { msg } from '../language';
import type { Screen } from '../screens';
import type { SystemsApi } from './api';
import { SystemList } from './SystemList';

/**
 * The Systems screen over `api`, in the Configure group: every system of the node's environment with its instance name
 * and its connections, each with its adapter, its state and the flows that can reach it, never a value. It is read-only.
 */
export function systemsScreen(api: SystemsApi): Screen {
  return {
    id: 'systems',
    title: msg('systems.screen'),
    group: msg('frame.group.configure'),
    icon: <ApiOutlined />,
    description: msg('systems.screen.description'),
    action: 'deployment.read',
    render: () => <SystemList api={api} />,
  };
}
