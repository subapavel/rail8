import { execFileSync } from 'node:child_process';
import { cpSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { expect, test, type APIRequestContext, type Page } from '@playwright/test';
import { collectProblems } from './problems';
import { deployWorkspace, sessionPort } from './stack-workspace';
import { edit, node, quickOpen, save, selectTarget, setParameters } from './studio';

test.use({ viewport: { width: 1440, height: 900 }, baseURL: `http://localhost:${sessionPort}` });

// The quickstart's "Change a mapping and see it", from the demo as its first run makes it and from a working copy made
// before the greeting moved into its folder: the flow greet sent a person, its mapping found in the folder greeting and
// changed in the studio, committed and deployed from Packages, and the person sent again.
const checkout = fileURLToPath(new URL('../..', import.meta.url));
// Git for Windows ships the shell for the quickstart commands alongside its Git installation.
const bash = process.platform === 'win32'
  ? join(execFileSync('git', ['--exec-path'], { encoding: 'utf8' }).trim(), '../../../bin/bash.exe')
  : 'bash';
const repository = join(deployWorkspace, 'demo');
const admin = process.env.RAIL8_ADMIN_URL ?? 'http://127.0.0.1:8081';
const key = process.env.RAIL8_ADMIN_TOKEN ?? '';
const token = process.env.RAIL8_TOKEN ?? '';
// the node's HTTP port, where the quickstart publishes every inbound HTTP endpoint
const greet = 'http://127.0.0.1:8080/http/greet';
const PERSON = { name: 'Ann', city: 'Brno' };
// users are never deleted, so each run has a name of its own
const USER = `e2e-${(Number.MAX_SAFE_INTEGER - Date.now()).toString(36)}-dev`;
const PASSWORD = 'the developer chose this one';
const TEXT = '/Greeting/Text';
// The first page load precedes the UI login.
const LOGIN_CHALLENGE = 'Failed to load resource: the server responded with a status of 401 (Unauthorized)';

const git = (...args: string[]) => execFileSync('git', args, { cwd: repository, stdio: 'pipe' });

/** Commits every file of the working copy with `message`. */
function commitAll(message: string) {
  git('add', '-A');
  git('commit', '-q', '-m', message);
}

/** Deploys the test fixture from the same Git commit the UI will open. */
async function deployFixture(request: APIRequestContext, expected: 'any' | 'none') {
  const deployed = await request.post(`${admin}/admin/deploy`, {
    headers: { authorization: `Bearer ${token}` },
    data: { repository: 'demo', commit: git('rev-parse', 'HEAD').toString().trim(), expect: expected },
  });
  expect(deployed.status(), await deployed.text()).toBe(200);
}

/** The demo as its first run makes it: the package copied into the working folder and committed. */
function firstRun() {
  cpSync(join(checkout, 'examples', 'demo'), repository, { recursive: true });
  git('init', '-q', '-b', 'main');
  git('config', 'user.name', 'Stack Scenario');
  git('config', 'user.email', 'stack@example.com');
  writeFileSync(join(repository, '.gitattributes'), '* -text\n');
  commitAll('The demo');
}

/**
 * A working copy made before the greeting moved into its folder, with the flow, its test, its mapping and its schemas in
 * flows/, mappings/ and structures/, deployed; then the quickstart's commands for an older copy, as it gives them, run
 * from the repository root, and the result committed.
 */
async function olderCopy(request: APIRequestContext) {
  firstRun();
  const move = (from: string, to: string) => {
    mkdirSync(dirname(join(repository, to)), { recursive: true });
    renameSync(join(repository, from), join(repository, to));
  };
  move('greeting/greet.yaml', 'flows/greet.yaml');
  move('greeting/greet.test.yaml', 'flows/greet.test.yaml');
  move('greeting/mappings/greeting.mapping.json', 'mappings/greeting.mapping.json');
  move('greeting/structures/greeting', 'structures/greeting');
  rmSync(join(repository, 'greeting'), { recursive: true });
  const flow = join(repository, 'flows', 'greet.yaml');
  writeFileSync(flow, readFileSync(flow, 'utf8').replace('mapping: greeting/mappings/', 'mapping: mappings/'));
  commitAll('The demo before the greeting folder');
  await deployFixture(request, 'none');

  const quickstart = readFileSync(join(checkout, 'docs', 'QUICKSTART.md'), 'utf8');
  const commands = /A working copy of the demo in[\s\S]*?```sh\n([\s\S]*?)```/.exec(quickstart.replaceAll('\r\n', '\n'))?.[1];
  expect(commands, 'the commands for an older copy in docs/QUICKSTART.md').toBeDefined();
  execFileSync(bash, ['-ec', commands!.replaceAll('~/rail8-workspace/demo', '"$RAIL8_E2E_REPO"')], {
    cwd: checkout, stdio: 'pipe', env: { ...process.env, RAIL8_E2E_REPO: repository.replaceAll('\\', '/') },
  });
  commitAll('The greeting in its folder');
  expect(git('ls-files', 'greeting').toString().split('\n')).toEqual(expect.arrayContaining(['greeting/folder.yaml', 'greeting/greet.yaml', 'greeting/mappings/greeting.mapping.json']));
  expect(git('ls-files', 'flows/greet.yaml', 'flows/greet.test.yaml', 'mappings', 'structures').toString()).toBe('');
}

// the person who holds the roles the owner gives himself on the first run
test.beforeAll(async ({ request }) => {
  // the emergency key makes an administrator, who chooses a password and gives himself the other roles, as the owner does
  const created = await request.post(`${admin}/admin/users`, {
    headers: { authorization: `Bearer ${key}` },
    data: { name: USER, kind: 'person', roles: ['administrator'] },
  });
  expect(created.status(), await created.text()).toBe(201);
  const first = ((await created.json()) as { firstPassword: string }).firstPassword;
  const session = async (password: string) => {
    const opened = await request.post(`${admin}/admin/sessions`, { data: { name: USER, password } });
    expect(opened.status(), await opened.text()).toBe(201);
    return { authorization: `Bearer ${((await opened.json()) as { session: string }).session}` };
  };
  const changed = await request.post(`${admin}/admin/me/password`, { headers: await session(first), data: { current: first, next: PASSWORD } });
  expect(changed.status(), await changed.text()).toBe(204);
  const given = await request.post(`${admin}/admin/users/${USER}/roles`, {
    headers: await session(PASSWORD),
    data: { add: ['developer', 'operator', 'message-bodies'], remove: [] },
  });
  expect(given.status(), await given.text()).toBe(200);
});

/** Logs in as the person with the password he chose. */
async function logIn(page: Page) {
  await page.getByLabel('Name', { exact: true }).fill(USER);
  await page.getByLabel('Password', { exact: true }).fill(PASSWORD);
  await page.getByRole('button', { name: 'Log in', exact: true }).click();
}

const shown = (page: Page) => page.locator('.rail8-panel').filter({ visible: true });
const menu = (page: Page, name: string) => page.getByRole('navigation', { name: 'Screens' }).getByRole('menuitem', { name, exact: true }).click();

/** Opens the demo's tab from the Packages screen. */
async function openDemo(page: Page) {
  await menu(page, 'Packages');
  await shown(page).getByRole('table', { name: 'Packages' }).getByRole('button', { name: 'demo', exact: true }).click();
  // the head names the package by the title its package.yaml gives
  await expect(shown(page).getByRole('heading', { level: 1, name: 'Demo invoices and orders' })).toBeVisible();
}

for (const [start, make, how] of [
  ['the demo as its first run makes it', firstRun, 'none'],
  ['a working copy from before the greeting folder', olderCopy, 'any'],
] as const) {
  test.describe(`@stack the real node, from ${start}`, () => {
    test.beforeAll(async ({ request }) => {
      const undeployed = await request.delete(`${admin}/admin/packages/demo?expect=any`, { headers: { authorization: `Bearer ${token}` } });
      expect([200, 204, 404], await undeployed.text()).toContain(undeployed.status());
      rmSync(repository, { recursive: true, force: true });
      await make(request);
      await deployFixture(request, how);
    });

    test('the greeting mapping opens from its package and from Quick open', async ({ page }) => {
      const problems = collectProblems(page);
      await page.goto('/');
      await logIn(page);
      await openDemo(page);
      await shown(page).getByRole('tab', { name: /^Artifacts/ }).click();
      const tree = shown(page).getByRole('table', { name: 'Artifacts' });
      await expect(tree.getByRole('row').filter({ hasText: /^greetingFolder/ }).first()).toBeVisible();
      await tree.getByRole('row').filter({ hasText: /Mapping/ }).getByRole('button', { name: 'greeting', exact: true }).click();
      const title = page.getByRole('heading', { level: 1, name: 'greeting' });
      await expect(title).toBeVisible();
      await page.getByRole('button', { name: 'Close greeting', exact: true }).click();
      await expect(title).toBeHidden();
      await quickOpen(page, 'greeting', 'demo');
      await expect(title).toBeVisible();
      const crumbs = page.getByRole('navigation', { name: 'Breadcrumb' }).filter({ visible: true }).getByRole('listitem');
      await expect(crumbs).toHaveText(['Design', 'Packages', 'demo', 'greeting']);
      await expect(page.getByRole('navigation', { name: 'Screens' }).getByRole('menuitem', { name: 'Packages', exact: true })).toHaveAttribute('aria-current', 'page');
      expect(problems.filter((problem) => problem !== LOGIN_CHALLENGE)).toEqual([]);
    });

    test('a person greeted, the mapping changed in the studio, committed and deployed, and the change in the reply and in Messages', async ({ page, request }) => {
      await walk(page, request);
    });
  });
}

/** The walk of the quickstart's section over the demo the node runs. */
async function walk(page: Page, request: APIRequestContext) {
  const problems = collectProblems(page);

  // 1. the person sent to the flow as the demo deploys it
  const before = await request.post(greet, { data: PERSON });
  expect(before.status(), await before.text()).toBe(200);
  expect(await before.text()).toContain('<Text>Hello, Ann</Text>');

  // 2. the mapping opened in the studio, its constant changed and saved
  await page.goto('/');
  await logIn(page);
  await quickOpen(page, 'greeting', 'demo');
  await expect(page.getByRole('heading', { level: 1, name: 'greeting' })).toBeVisible();
  await page.getByRole('tab', { name: 'Definition', exact: true }).click();
  await edit(page);
  await selectTarget(page, TEXT);
  await setParameters(page, 'constant', { Value: 'Hi, ' });
  await expect(node(page, /^Node function constant/)).toContainText('value Hi,');
  await save(page, 'greeting');

  // 3. Commit and deploy from the package's tab: the check swaps the flow greet, then the deploy
  await openDemo(page);
  await shown(page).getByRole('button', { name: 'Commit…', exact: true }).click();
  const commit = page.getByRole('dialog', { name: 'Commit to main' });
  await commit.getByLabel('Message', { exact: true }).fill('Greet with Hi');
  await commit.getByRole('button', { name: 'Commit and deploy' }).click();
  const deploy = page.getByRole('dialog', { name: 'Deploy to this node' });
  await expect(deploy.getByRole('row', { name: /^Swaps/ })).toContainText('demo/greet');
  await deploy.getByRole('button', { name: 'Deploy', exact: true }).click();
  await expect(deploy).toContainText('This node runs the commit now, in place of the one it ran before.');
  await expect(deploy.getByRole('row', { name: /^Swapped/ })).toContainText('demo/greet');
  await deploy.getByText('Close', { exact: true }).click();

  // 4. the person sent again: the reply greets with Hi, and so does the payload Messages shows after the mapping
  const after = await request.post(greet, { data: PERSON });
  expect(after.status(), await after.text()).toBe(200);
  expect(await after.text()).toContain('<Text>Hi, Ann</Text>');

  await menu(page, 'Messages');
  await shown(page).getByRole('combobox', { name: 'Flow' }).click();
  await page.getByRole('option', { name: 'Greeting from a mapping in Demo invoices and orders', exact: true }).click();
  const list = shown(page).getByRole('table', { name: 'Messages' });
  // newest first: the top row is the message just sent
  await list.getByRole('row').filter({ hasText: 'Completed' }).first().getByRole('button').first().click();
  await expect(shown(page).getByRole('table', { name: 'Steps of attempt 1' })).toContainText('greeting');
  await shown(page).getByRole('button', { name: 'Show the payload for step 1 of attempt 1' }).click();
  await expect(shown(page).getByRole('region', { name: 'Payload for step 1 (greeting), attempt 1' })).toContainText('<Text>Hi, Ann</Text>');
  await shown(page).getByRole('button', { name: 'Inspect step 1, attempt 1' }).click();
  const detail = shown(page).getByRole('region', { name: 'Step 1, attempt 1', exact: true });
  await expect(detail.getByText('Step output', { exact: true })).toBeVisible();
  await detail.getByRole('tab', { name: 'Payload' }).click();
  await expect(detail.getByRole('tabpanel')).toContainText('<Text>Hi, Ann</Text>');
  expect(problems.filter((problem) => problem !== LOGIN_CHALLENGE)).toEqual([]);
}
