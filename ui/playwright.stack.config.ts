import { defineConfig } from '@playwright/test';
import { deployPort, deployWorkspace, servedCertificates, servedPort, sessionPort, stackWorkspace } from './e2e/stack-workspace';
import { uiPort } from './server/uiPort';

// The @stack scenarios: the UI's development server, whose /api requests it answers itself over a working folder and the
// real node. The node is the quickstart's, started by `docker compose up` from the repository root, with its admin API
// on 127.0.0.1:8081 (RAIL8_ADMIN_URL to change it) and two credentials exported: RAIL8_ADMIN_TOKEN, the node's emergency key, and RAIL8_TOKEN, the token of a developer's account that `rail8 bootstrap` writes. The working folder is a
// temporary copy of the mapping corpus that e2e/stack-setup.mjs prepares. The deploy scenario has a development server
// of its own, on the next port, over the quickstart's working folder ~/rail8-workspace, the one the node deploys from.
// The users scenario and the scenario of the quickstart's change of a mapping have one on the port after that, over the
// quickstart's working folder too, started without a token, so that a person logs in. The served scenario has the UI's
// server outside development on the port after that: built, started through bin/rail8-ui over HTTPS with a certificate
// made as it starts, and with no variable but its own and PATH.
const port = uiPort(process.env.RAIL8_UI_PORT);
const admin = process.env.RAIL8_ADMIN_URL ?? 'http://127.0.0.1:8081';
const certificate = `${servedCertificates}/certificate.pem`;
const key = `${servedCertificates}/key.pem`;

export default defineConfig({
  testDir: 'e2e',
  testMatch: '**/*.stack.spec.ts',
  // One studio at a time, as one person uses it: the node runs at most 4 calls of the mapping module at once and answers
  // any more with 503 busy, which two studios loading together can reach.
  workers: 1,
  use: {
    baseURL: `http://localhost:${port}`,
  },
  webServer: [
    {
      command: `rm -rf ${stackWorkspace} && cp -r ../mapping/corpus ${stackWorkspace} && node e2e/stack-setup.mjs ${stackWorkspace} && exec npm run dev`,
      url: `http://localhost:${port}/`,
      env: { RAIL8_WORKSPACE: stackWorkspace },
      reuseExistingServer: false,
    },
    {
      command: `mkdir -p ${deployWorkspace} && exec npm run dev`,
      url: `http://localhost:${deployPort}/`,
      env: { RAIL8_WORKSPACE: deployWorkspace, RAIL8_UI_PORT: String(deployPort) },
      reuseExistingServer: false,
    },
    {
      command: `mkdir -p ${deployWorkspace} && exec npm run dev`,
      url: `http://localhost:${sessionPort}/`,
      // blank is unset: without a token the server runs in session mode
      env: { RAIL8_WORKSPACE: deployWorkspace, RAIL8_ADMIN_TOKEN: '', RAIL8_TOKEN: '', RAIL8_UI_PORT: String(sessionPort) },
      reuseExistingServer: false,
    },
    {
      command: [
        `rm -rf ${servedCertificates} && mkdir -p ${servedCertificates}`,
        `openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj /CN=localhost -addext subjectAltName=DNS:localhost -keyout ${key} -out ${certificate} 2> /dev/null`,
        'npm run build',
        `exec env -i PATH="$PATH" RAIL8_UI_ORIGIN=https://localhost:${servedPort} RAIL8_UI_PORT=${servedPort} RAIL8_UI_TLS_CERT=${certificate} RAIL8_UI_TLS_KEY=${key} RAIL8_ADMIN_URL=${admin} ../bin/rail8-ui`,
      ].join(' && '),
      url: `https://localhost:${servedPort}/live`,
      ignoreHTTPSErrors: true,
      // the build of the screens comes first
      timeout: 300_000,
      reuseExistingServer: false,
    },
  ],
});
