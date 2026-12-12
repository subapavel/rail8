import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, describe, expect, test } from 'vitest';
import { etagOf } from '../../../server/workingFolder.ts';
import { BUILD_CLI, LOCK_REFUSALS } from '../rules.ts';
import { lockPackage, type LockCli } from './lock.ts';
import type { Call, Ran, Runner } from './runner.ts';

let temp: string;
beforeEach(async () => { temp = await mkdtemp(join(tmpdir(), 'rail8 lock ')); });
afterEach(async () => { await rm(temp, { recursive: true, force: true }); });

/** A lock of a package that declares no dependency, whose rail8 lock ends as `ran` says. */
async function lockEndingWith(ran: Ran, cli: LockCli = '/rail8/bin/rail8', calls: Call[] = []) {
  const clone = join(temp, 'orders');
  await mkdir(clone, { recursive: true });
  const manifest = 'name: orders\nversion: 1.0.0\n';
  await writeFile(join(clone, 'package.yaml'), manifest);
  const git = { run: async (call: Call) => { calls.push(call); return ran; } } as Runner;
  return lockPackage(git, (work) => work(), cli, clone, 'orders', { manifestTag: etagOf(Buffer.from(manifest)), lockTag: null, dependencies: [] });
}

describe('a lock', () => {
  test('runs the packaged CLI jar with literal path arguments once it has been built', async () => {
    const target = join(temp, 'CLI build');
    const cli = { target, java: join(temp, 'Java home', 'bin', 'java.exe') };
    const calls: Call[] = [];
    const ran = { code: 0, stdout: Buffer.alloc(0), stderr: Buffer.alloc(0) };
    await expect(lockEndingWith(ran, cli, calls)).rejects.toMatchObject({ status: 503, code: 'cli-missing', values: { build: BUILD_CLI } });
    expect(calls).toHaveLength(0);
    await mkdir(target);
    const jar = 'rail8-cli-2.0.jar';
    for (const name of [jar, 'rail8-cli-3.0-tests.jar', 'rail8-cli-3.0-sources.jar', 'rail8-cli-3.0-javadoc.jar', 'other.jar']) {
      await writeFile(join(target, name), '');
    }
    await expect(lockEndingWith(ran, cli, calls)).resolves.toEqual([]);
    expect(calls).toMatchObject([{ program: { file: cli.java }, args: ['-jar', join(target, jar), 'lock', join(temp, 'orders'), '--deps', temp] }]);
  });

  test('reads the content digest exactly from a pin printed with Windows line endings', async () => {
    const commit = 'a'.repeat(40);
    const content = `sha256:${'b'.repeat(64)}`;
    const stdout = Buffer.from(`inventory@1.0.0 inventory ${commit} ${content}\r\n`);
    await expect(lockEndingWith({ code: 0, stdout, stderr: Buffer.alloc(0) })).resolves.toEqual([{ name: 'inventory', version: '1.0.0', repository: 'inventory', commit, content }]);
  });

  test('says how to build the command line when bin/rail8 finds no jar, and not when the command line refuses its arguments', async () => {
    await expect(lockEndingWith({ code: 2, stdout: Buffer.alloc(0), stderr: Buffer.from('rail8: no cli jar in /rail8/platform/cli/target; build it first\n') })).rejects.toMatchObject({
      status: 503,
      code: 'cli-missing',
      message: LOCK_REFUSALS.missing({ cli: '/rail8/bin/rail8', build: BUILD_CLI }).error,
      values: { cli: '/rail8/bin/rail8', build: BUILD_CLI },
    });
    await expect(lockEndingWith({ code: 2, stdout: Buffer.alloc(0), stderr: Buffer.from('usage: rail8 lock <dir>\n') })).rejects.toMatchObject({
      status: 500,
      code: 'lock-failed',
      message: LOCK_REFUSALS.failed({ exitCode: 2 }).error,
      values: { exitCode: 2 },
      output: 'usage: rail8 lock <dir>',
    });
  });
});
