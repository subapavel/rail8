import { describe, expect, test } from 'vitest';
import { auditDetail } from './auditDetail';
import { auditActionName, auditSubject } from '../audit';
import { textsIn } from '../language';

const en = textsIn('en');
const detail = (action: string, fields: Record<string, unknown>) => auditDetail(en, { action, detail: fields });

describe('what an audit row records besides, in sentences', () => {
  test('says how someone logged in or why the login was refused, and from where', () => {
    expect(detail('login', { firstPassword: true, remote: '10.0.4.7', device: '3f9a0c1d2e4b5a6f', issued: '0a1b2c3d4e5f6071' })).toBe(
      'With a first password. On a remembered device. This device is remembered from now on. From 10.0.4.7.',
    );
    expect(detail('login.refused', { reason: 'wrong-password', failures: 3, remote: '10.0.4.7' })).toBe('The password was wrong. 3 failures in a row. From 10.0.4.7.');
  });

  test('names the roles, the token and the sessions a change of users touched, never a token\'s id', () => {
    expect(detail('user.create', { kind: 'technical', roles: ['developer', 'operator'], remote: '10.0.4.7' })).toBe(
      'A technical user. Roles: Developer, Operator. From 10.0.4.7.',
    );
    expect(detail('user.roles', { added: ['message-bodies'], removed: [], self: true })).toBe('Gets Message bodies. Their own roles.');
    expect(detail('user.block', { sessions: 2 })).toBe('2 sessions ended.');
    expect(detail('token.issue', { token: 'a1b2c3d4e5f60718', name: 'ci-deploy', expiresAt: '2027-03-04T10:00:00Z', replaced: 'ffee0011ffee0011' })).toBe(
      'Token ci-deploy, valid until Mar 4, 2027, 10:00 UTC. It replaces the token of the same name.',
    );
    expect(detail('token.revoke', { token: 'a1b2c3d4e5f60718', name: 'ci-deploy' })).toBe('Token ci-deploy.');
    expect(detail('token.ceiling', { from: 365, to: 90, shortened: 1 })).toBe('From 365 to 90 days; 1 token shortened.');
  });

  test('says whether the emergency key was let through, without the path it asked for', () => {
    expect(detail('emergency-key.use', { method: 'POST', path: '/admin/users/anna/block', allowed: true, action: 'user.block', remote: '10.0.4.7' })).toBe(
      'Allowed: Blocked a user. From 10.0.4.7.',
    );
    expect(detail('emergency-key.use', { method: 'GET', path: '/admin/x', allowed: false, action: null })).toBe('Refused.');
  });

  test('names a message\'s flow by its name and package, without the rows, hashes and step keys of the queue', () => {
    expect(detail('message.retry', { flow: 'demo/orders', attempt: 3, partitionKey: null, seq: 991 })).toBe('Flow orders in demo. Attempt 3.');
    expect(
      detail('message.cancel', { flow: 'demo/orders', step: 2, stepName: 'orders/validate', bodyHash: 'sha-256:ab12', bodySize: 11, reason: 'duplicate', error: 'x', seq: 4 }),
    ).toBe('Flow orders in demo. At step 2. Reason: duplicate.');
    expect(detail('work.discard', { flow: 'demo/orders', messageId: 'm-7f3a', partitionKey: null, lostAt: '2026-11-17T10:05:00Z' })).toBe(
      'Message m-7f3a of flow orders in demo.',
    );
  });

  test('says what a deploy did, with the commit\'s author by name only and no commit id', () => {
    expect(
      detail('deploy', { repository: 'orders', commit: '024ef1e0'.repeat(5), author: 'Eva Horak <eva@acme.example>', expect: 'any', outcome: 'deployed', package: 'orders', version: '1.4.0', replaces: 'none' }),
    ).toBe('Package orders 1.4.0. A commit by Eva Horak.');
    expect(detail('deploy', { repository: 'orders', commit: 'main', expect: 'any', outcome: 'deployed', package: 'orders' })).toBe('Package orders.');
    expect(detail('deploy', { repository: 'orders', commit: 'main', expect: 'any', outcome: 'refused', error: 'the flow orders/order-in does not parse' })).toBe(
      'Refused: the flow orders/order-in does not parse.',
    );
    expect(detail('undeploy', { version: '1.4.0', repository: 'orders', commit: '024ef1e0'.repeat(5) })).toBe('Version 1.4.0.');
  });

  test('says what a change of the configuration did, counting the settings and naming no digest or generation', () => {
    expect(detail('config.consent', { kind: 'connection', key: 'erp/rest', digest: 'ab'.repeat(32), sends: [{ secret: 'erp.token', server: 'erp.acme.example' }] })).toBe(
      'Sends Secret erp.token to erp.acme.example.',
    );
    expect(detail('config.consent', { kind: 'connection', key: 'erp/rest', withdrawn: true })).toBe('Consent withdrawn.');
    expect(detail('config.activate', { kind: 'connection', key: 'erp/rest', version: 4, generation: 17, changed: ['url', 'timeout'], confirm: 'cd'.repeat(32), note: 'new host' })).toBe(
      'Version 4. 2 settings changed. Note: new host.',
    );
    expect(detail('config.start', { kind: 'system', key: 'erp', generation: 18 })).toBe('-');
    expect(detail('config.mocks', { allowed: false, generation: 19 })).toBe('Mocks not allowed.');
    expect(
      detail('config.import', {
        scope: {},
        objects: [
          { kind: 'system', key: 'erp', change: 'created', fields: [] },
          { kind: 'connection', key: 'erp/rest', change: 'changed', fields: ['url'] },
          { kind: 'connection', key: 'erp/sftp', change: 'unchanged', fields: [] },
        ],
        blockers: [],
      }),
    ).toBe('1 created, 1 changed, 1 unchanged.');
  });

  test('says what a write of the secret store did, without fingerprints or key ids', () => {
    expect(detail('secret.create', { kind: 'key-pair', fingerprint: '9e1f00aa', notAfter: '2027-03-01T00:00:00Z' })).toBe('Key pair. The certificate ends Mar 1, 2027, 00:00 UTC.');
    expect(detail('secret.create', { kind: 'value', variables: ['RAIL8_SECRET_SFTP_PASSWORD'], node: 'node-a' })).toBe('Plain value. From the environment of node-a.');
    expect(detail('secret.delete', { kind: 'credentials', confirmed: true, users: [], userCount: 2 })).toBe('Credentials. Confirmed by its name. 2 users.');
    expect(detail('secret.key-changed', { oldKey: 'a1b2c3d4e5f60718', newKey: 'ffee0011ffee0011', rows: 5 })).toBe('5 rows sealed again.');
  });

  test('shows a row it has no sentences for as the node wrote it, without a token\'s id, and - when nothing is left', () => {
    expect(detail('node.restart', { reason: 'upgrade', token: 'a1b2c3d4e5f60718' })).toBe('{"reason":"upgrade"}');
    expect(detail('logout', {})).toBe('-');
  });

  test('says it in Czech', () => {
    expect(auditDetail(textsIn('cs'), { action: 'user.block', detail: { sessions: 2, remote: '10.0.4.7' } })).toBe('Skončily 2 relace. Z adresy 10.0.4.7.');
  });
});

describe('the repairs of the feed', () => {
  test('names the stream by its title and says what the repair did, never a transaction or a key', () => {
    expect(auditActionName(en, 'feed.repair')).toBe('Repaired the message history');
    expect(auditSubject(en, 'feed/history')).toBe('Message history');
    expect(detail('feed.repair', { stream: 'history', call: 'rebuild', remote: '10.0.4.7' })).toBe('Everything the database holds is sent to ClickHouse again. From 10.0.4.7.');
    expect(detail('feed.repair', { stream: 'history', call: 'renumber' })).toBe('Renumbered after a restore into a new cluster: everything is sent to ClickHouse again.');
    expect(detail('feed.repair', { stream: 'history', call: 'skip', rows: 2 })).toBe('2 rows ClickHouse refused are left out of the history for good.');
    expect(detail('feed.repair', { stream: 'history', call: 'skip', rows: 1 })).toBe('1 row ClickHouse refused is left out of the history for good.');
  });
});

describe('the subjects of the queue and the secret store', () => {
  test('names held or lost work by its message, and the secret store in words', () => {
    expect(auditSubject(en, 'work/991', { messageId: 'm-7f3a' })).toBe('Message m-7f3a');
    expect(auditSubject(en, 'secret-store')).toBe('The secret store');
  });

  test('names the acts of the secret store', () => {
    expect(auditActionName(en, 'secret.create')).toBe('Created a secret');
    expect(auditActionName(en, 'secret.overwrite')).toBe('Overwrote a secret');
    expect(auditActionName(en, 'secret.delete')).toBe('Deleted a secret');
    expect(auditActionName(en, 'secret.key-changed')).toBe('Sealed the secrets under a new key');
  });
});
