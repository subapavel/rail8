import type { UiModule } from '../screens';
import { httpSystemsApi } from './api';
import { systemsScreen } from './screen';

/** The Systems screen over the node's admin API, in the Configure group, after Packages. */
export default { order: 17, screens: [systemsScreen(httpSystemsApi())] } satisfies UiModule;
