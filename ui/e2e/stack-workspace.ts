import { mkdtempSync, realpathSync, rmSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { uiPort } from '../server/uiPort';

// Workers inherit the directory allocated by the Playwright configuration process.
function runDirectory(): string {
  if (process.env.RAIL8_E2E_RUN_DIRECTORY) return process.env.RAIL8_E2E_RUN_DIRECTORY;
  const parent = realpathSync(tmpdir());
  const directory = mkdtempSync(join(parent, 'rail8-ui-stack-'));
  process.env.RAIL8_E2E_RUN_DIRECTORY = directory;
  process.once('exit', () => {
    if (dirname(directory) === parent) rmSync(directory, { recursive: true, force: true, maxRetries: 3 });
  });
  return directory;
}

const directory = runDirectory();

/**
 * The temporary copy of the mapping corpus the @stack development server uses as its working folder. The server command
 * creates it, the scenarios read it.
 */
export const stackWorkspace = join(directory, 'corpus');

/**
 * The quickstart's working folder, whose git repositories the quickstart's node deploys from: the deploy scenario's
 * development server shows it, and the scenario makes its package's repository in it.
 */
export const deployWorkspace = process.env.RAIL8_E2E_DEPLOY_WORKSPACE ?? join(homedir(), 'rail8-workspace');

/** The port of the deploy scenario's development server: the one after the port of the other scenarios' server. */
export const deployPort = uiPort(process.env.RAIL8_UI_PORT) + 1;

/**
 * The port of the development server of the users scenario and of the change of a mapping, two after the port of the
 * other scenarios' server, over the quickstart's working folder. It starts with no token, so it runs in session mode: a
 * person logs in, and every call carries their own session.
 */
export const sessionPort = uiPort(process.env.RAIL8_UI_PORT) + 2;

/**
 * The port of the UI's server outside development, three after the port of the other scenarios' server. It is started
 * as an operator starts it, through bin/rail8-ui over HTTPS, with no working folder.
 */
export const servedPort = uiPort(process.env.RAIL8_UI_PORT) + 3;

/** The folder of the certificate and key that the UI's server outside development is started with, made as it starts. */
export const servedCertificates = join(directory, 'tls');
