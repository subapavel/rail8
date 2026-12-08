import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { adminProxy } from './adminProxy';
import { gateContract } from './gateContract';
import { uiSession, type Mode } from './session';

const origin = 'http://localhost:5173';
const mode: Mode = { kind: 'session', cookie: 'rail8-session', secure: false };

// The development server's composition, as vite.config.ts mounts it: the session gate, then the proxy.
gateContract('the development server', async (target) => {
  const gate = uiSession({ mode, origins: [origin], target });
  const proxy = adminProxy({ target, origins: [origin] });
  const server = createServer((req, res) => gate(req, res, () => proxy(req, res, () => res.writeHead(404).end('next'))));
  await new Promise<void>((done) => server.listen(0, '127.0.0.1', done));
  return {
    base: `http://127.0.0.1:${(server.address() as AddressInfo).port}`,
    cookie: 'rail8-session',
    origin,
    close: () =>
      new Promise((done) => {
        server.closeAllConnections();
        server.close(() => done());
      }),
  };
});
