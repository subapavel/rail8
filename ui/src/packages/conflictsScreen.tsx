import { BranchesOutlined } from '@ant-design/icons';
import { msg } from '../language';
import type { Screen } from '../screens';
import type { PackagesApi } from './api';
import { ConflictsTab } from './ConflictsTab';

/** The tab that settles the pull into the package `repository` that git could not merge by itself: its id is `pull:` and the repository. */
export function conflictsTab(api: PackagesApi, repository: string): Screen {
  return {
    id: `pull:${repository}`,
    title: msg('packages.conflicts.title'),
    group: msg('frame.group.design'),
    icon: <BranchesOutlined aria-hidden />,
    render: () => <ConflictsTab api={api} repository={repository} onCancel={() => {}} onFinish={() => {}} />,
  };
}
