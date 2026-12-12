// Starts the same standalone UI launcher used outside development, over HTTPS and without a node token.
import { execFileSync } from 'node:child_process';
import { mkdirSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const directory = process.env.RAIL8_E2E_TLS_DIR;
mkdirSync(directory);
const cert = join(directory, 'certificate.pem');
const key = join(directory, 'key.pem');
execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes',
  '-days', '2', '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost', '-keyout', key, '-out', cert]);

const port = process.env.RAIL8_UI_PORT;
const env = {
  PATH: process.env.PATH,
  RAIL8_UI_PORT: port, RAIL8_UI_ORIGIN: `https://localhost:${port}`, RAIL8_ADMIN_URL: process.env.RAIL8_ADMIN_URL,
  RAIL8_UI_TLS_CERT: cert, RAIL8_UI_TLS_KEY: key,
};
const launcher = fileURLToPath(new URL('../../bin/rail8-ui', import.meta.url));
if (process.platform === 'win32') {
  execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-File', `${launcher}.ps1`], {
    env: { ...env, SystemRoot: process.env.SystemRoot, PATHEXT: process.env.PATHEXT }, stdio: 'inherit',
  });
} else {
  execFileSync(launcher, { env, stdio: 'inherit' });
}
