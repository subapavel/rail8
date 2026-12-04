import { describe, expect, test } from 'vitest';
import { auditActionName, auditSubject } from './audit';
import { textsIn } from './language';

describe('what an audit row acted on, in words', () => {
  test('names each subject the node writes by its names and their relations, never by the key that joins them', () => {
    const en = textsIn('en');
    expect(auditSubject(en, 'user/anna')).toBe('User anna');
    expect(auditSubject(en, 'message/m-1')).toBe('Message m-1');
    expect(auditSubject(en, 'package/orders')).toBe('Package orders');
    expect(auditSubject(en, 'secret/bank.tls')).toBe('Secret bank.tls');
    expect(auditSubject(en, 'repository/orders')).toBe('Repository orders');
    expect(auditSubject(en, 'token-ceiling')).toBe('The longest life of a token');
    expect(auditSubject(en, 'emergency-key')).toBe('Emergency key');
    expect(auditSubject(en, 'artifact/orders/order-in')).toBe('Flow order-in in orders');
    expect(auditSubject(en, 'config/connection/erp/rest')).toBe('Connection rest of erp');
    expect(auditSubject(en, 'config/connection/acme/erp/rest')).toBe('Connection rest of erp (acme)');
    expect(auditSubject(en, 'config/system/erp')).toBe('System erp');
    expect(auditSubject(en, 'config/system/acme/erp')).toBe('System erp (acme)');
    expect(auditSubject(en, 'config/mocks')).toBe('Mocks');
    expect(auditSubject(en, 'config/import')).toBe('Configuration');
  });

  test('says the same in Czech, with Connection and System translated as the Systems screens translate them', () => {
    const cs = textsIn('cs');
    expect(auditSubject(cs, 'artifact/orders/order-in')).toBe('Tok order-in v balíčku orders');
    expect(auditSubject(cs, 'config/connection/acme/erp/rest')).toBe('Spojení rest systému erp (acme)');
    expect(auditSubject(cs, 'config/system/acme/erp')).toBe('Systém erp (acme)');
  });

  test('shows a subject of a shape it does not know as the node sent it', () => {
    expect(auditSubject(textsIn('en'), 'node/node-a')).toBe('node/node-a');
  });
});

describe('an audit act in words', () => {
  test('names the acts on connections and systems, the mocks and the import', () => {
    const en = textsIn('en');
    expect(auditActionName(en, 'config.consent')).toBe('Consented to a change');
    expect(auditActionName(en, 'config.activate')).toBe('Activated a change');
    expect(auditActionName(en, 'config.start')).toBe('Started');
    expect(auditActionName(en, 'config.stop')).toBe('Stopped');
    expect(auditActionName(en, 'config.mocks')).toBe('Switched the mocks');
    expect(auditActionName(en, 'config.import')).toBe('Imported');
    expect(auditActionName(textsIn('cs'), 'config.activate')).toBe('Aktivace změny');
  });
});
