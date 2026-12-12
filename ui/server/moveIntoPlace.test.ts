import { lstat, mkdir, mkdtemp, readdir, readFile, rename, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, describe, expect, test, vi } from 'vitest';

// What another program does after the target is inspected, before the move.
const between = vi.hoisted(() => ({ run: undefined as undefined | (() => Promise<void>) }));

vi.mock('node:fs/promises', async (original) => {
  const real = await original<typeof import('node:fs/promises')>();
  return {
    ...real,
    lstat: async (...args: Parameters<typeof real.lstat>) => {
      try {
        return await real.lstat(...(args as [string]));
      } finally {
        const run = between.run;
        between.run = undefined;
        await run?.();
      }
    },
  };
});

const { moveIntoPlace } = await import('./workingFolder.ts');

describe('moveIntoPlace', () => {
  let dir: string | undefined;
  afterEach(async () => {
    between.run = undefined;
    if (dir !== undefined) await rm(dir, { recursive: true, force: true });
    dir = undefined;
  });

  const folders = async () => {
    dir = await mkdtemp(join(tmpdir(), 'rail8-move-'));
    await mkdir(join(dir, '.hidden', 'orders'), { recursive: true });
    await writeFile(join(dir, '.hidden', 'orders', 'package.yaml'), 'name: orders\n');
    return { from: join(dir, '.hidden', 'orders'), to: join(dir, 'orders') };
  };

  test('puts the folder in place by one rename', async () => {
    const { from } = await folders();
    const to = join(dir!, 'customer orders');

    expect(await moveIntoPlace(from, to)).toBe(true);
    expect(await readFile(join(to, 'package.yaml'), 'utf8')).toBe('name: orders\n');
    expect(await readdir(join(dir!, '.hidden'))).toEqual([]);
  });

  test.each([
    ['an empty folder', (to: string) => mkdir(to)],
    ['a file', (to: string) => writeFile(to, 'mine\n')],
  ])('moves nothing over %s that is there already', async (_, make) => {
    const { from, to } = await folders();
    await make(to);
    const before = await lstat(to);

    expect(await moveIntoPlace(from, to)).toBe(false);
    const after = await lstat(to);
    expect([after.dev, after.ino]).toEqual([before.dev, before.ino]);
    expect(await readdir(join(dir!, '.hidden'))).toEqual(['orders']);
  });

  test.each(['folder', 'file'])('keeps a %s another program put at the target just before the rename', async (kind) => {
    const { from, to } = await folders();
    let other: { dev: number; ino: number } | undefined;
    between.run = async () => {
      // POSIX has claimed the name. Keep the claim's inode alive while another program takes the name.
      if (process.platform !== 'win32') await rename(to, `${to}.claim`);
      if (kind === 'folder') await mkdir(to);
      else await writeFile(to, 'mine\n');
      const made = await lstat(to);
      other = { dev: made.dev, ino: made.ino };
    };

    expect(await moveIntoPlace(from, to)).toBe(false);
    const after = await lstat(to);
    expect({ dev: after.dev, ino: after.ino }).toEqual(other);
    if (kind === 'folder') expect(await readdir(to)).toEqual([]);
    else expect(await readFile(to, 'utf8')).toBe('mine\n');
    expect(await readdir(join(dir!, '.hidden'))).toEqual(['orders']);
  });
});
