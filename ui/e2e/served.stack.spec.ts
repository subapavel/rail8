import { expect, test, type Page } from '@playwright/test';
import { collectProblems } from './problems';
import { servedPort } from './stack-workspace';

// The UI's server outside development, over HTTPS with a certificate the browser is told to take.
test.use({ viewport: { width: 1440, height: 900 }, baseURL: `https://localhost:${servedPort}`, ignoreHTTPSErrors: true });

const admin = process.env.RAIL8_ADMIN_URL ?? 'http://127.0.0.1:8081';
const token = process.env.RAIL8_ADMIN_TOKEN ?? '';
// Users are never deleted, so each run has a name of its own.
const run = (Number.MAX_SAFE_INTEGER - Date.now()).toString(36);
const NAME = `e2e-${run}-served`;
const PASSWORD = 'the person on the served UI chose this one';
// the roles the other screens of the node ask for, which the administrator gives themselves on Users
const ROLES = ['Operator', 'Secret administrator', 'Connection administrator', 'Party administrator'];
// the screens that use only /session and /admin, in the navigation's words
const SCREENS = ['Home', 'Messages', 'Users', 'Tokens', 'My tokens', 'Audit', 'Parties', 'Systems', 'Secrets'];

let first = '';

// The administrator, made with the emergency key as `rail8 user add` makes one: the node answers the first password once.
test.beforeAll(async ({ request }) => {
  const created = await request.post(`${admin}/admin/users`, {
    headers: { authorization: `Bearer ${token}` },
    data: { name: NAME, kind: 'person', roles: ['administrator'] },
  });
  expect(created.status(), await created.text()).toBe(201);
  first = ((await created.json()) as { firstPassword: string }).firstPassword;
});

const shown = (page: Page) => page.locator('.rail8-panel').filter({ visible: true });

test("serves the node's screens under the page's policy, logs in with the cookie of an HTTPS origin, and has no working folder", async ({ page }) => {
  const problems = collectProblems(page);
  // a part of the page that its policy blocks is a problem, whichever way the browser would report it
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => console.error(`the page's policy blocked ${event.violatedDirective}: ${event.blockedURI}`));
  });
  const answer = await page.goto('/');
  expect(answer?.status()).toBe(200);
  expect(answer?.headers()['content-security-policy']).toContain("script-src 'self';");

  await page.getByLabel('Name', { exact: true }).fill(NAME);
  await page.getByLabel('Password', { exact: true }).fill(first);
  await page.getByRole('button', { name: 'Log in', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'Change the first password' })).toBeVisible();
  await page.getByLabel('The password you logged in with', { exact: true }).fill(first);
  await page.getByLabel('New password', { exact: true }).fill(PASSWORD);
  await page.getByLabel('Repeat the new password', { exact: true }).fill(PASSWORD);
  await page.getByRole('button', { name: 'Change the password', exact: true }).click();
  expect((await page.context().cookies()).filter((cookie) => cookie.name === '__Host-rail8-session').map(({ secure, httpOnly }) => ({ secure, httpOnly }))).toEqual([
    { secure: true, httpOnly: true },
  ]);

  const menu = page.getByRole('navigation', { name: 'Screens' });
  // the administrator's other roles, written through this server
  await menu.getByRole('menuitem', { name: 'Users', exact: true }).click();
  await shown(page).getByRole('table', { name: 'Users' }).getByRole('row').filter({ hasText: NAME }).getByRole('button', { name: 'Roles…', exact: true }).click();
  const roles = page.getByRole('dialog', { name: `Roles of ${NAME}` });
  for (const role of ROLES) await roles.getByLabel(role, { exact: true }).check();
  await roles.getByRole('button', { name: 'Save', exact: true }).click();
  await expect(page.getByText(`${NAME} gets Operator`)).toBeVisible();

  for (const name of SCREENS) {
    await menu.getByRole('menuitem', { name, exact: true }).click();
    await expect(menu.getByRole('menuitem', { name, exact: true })).toHaveAttribute('aria-current', 'page');
    await expect(shown(page).getByRole('heading', { level: 1 }).first()).toBeVisible();
    await expect(shown(page).getByRole('alert').filter({ hasText: /could not|cannot|does not answer/ })).toHaveCount(0);
  }

  await menu.getByRole('menuitem', { name: 'Packages', exact: true }).click();
  await expect(shown(page).getByRole('heading', { name: 'No working folder', level: 2 })).toBeVisible();
  await expect(shown(page).getByText(/This server has no working folder, so packages are not edited here\./)).toBeVisible();

  await page.getByRole('button', { name: 'Log out', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'Log in', level: 2 })).toBeVisible();
  // the browser logs the 401 of a page logged out, and the 404 of the list of packages on a server without a folder
  const expected = /^Failed to load resource: the server responded with a status of (401 \(Unauthorized\)|404 \(Not Found\))$/;
  expect(problems.filter((problem) => !expected.test(problem))).toEqual([]);
});
