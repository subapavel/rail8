import { mergeConfig } from 'vite';
import config from '../vite.config.ts';
import { uiPort } from '../server/uiPort.ts';

// Each concurrently running stack server owns the dependency chunks its browser imports.
export default mergeConfig(config, { cacheDir: `node_modules/.vite-stack-${uiPort(process.env.RAIL8_UI_PORT)}` });
