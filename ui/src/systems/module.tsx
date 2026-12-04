import type { UiModule } from '../screens';
import { httpSystemsApi } from './api';
import { partnersScreen, systemsScreen } from './screen';

const api = httpSystemsApi();

/** The Partners and Systems screens over the node's admin API, in the Configure group, after Packages. */
export default {
  order: 17,
  screens: [partnersScreen(api), systemsScreen(api)],
} satisfies UiModule;
