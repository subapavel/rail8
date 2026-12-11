// Takes the pictures of the application's frame with the Playwright the repository already has: each scene at 1440×900
// and 1920×1080, or at the sizes the scene names, in the light and the dark theme, over the fake world of scripts/pictures/world.ts and the fake mapping
// service. With --pro it also takes the matching pages of the Ant Design Pro demo, the reference the frame follows,
// which needs the network. Run it from ui/:
//
//   node scripts/pictures.mjs [--out <folder>] [--scene <name>[,<name>…]] [--pro]
//
// It builds the page scripts/pictures/index.html, serves the build on port 4175 and writes one PNG per picture to the
// folder (../docs/ui/frame by default), named <scene>-<width>x<height>-<theme>.png, and the demo's pages to its
// subfolder pro/, named <page>-<width>x<height>-<theme>.png.
import { mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import { parseArgs } from 'node:util';
import { chromium } from 'playwright';
import { build, preview } from 'vite';

const config = resolve(import.meta.dirname, 'pictures/vite.config.ts');
const { values } = parseArgs({
  options: { out: { type: 'string', default: '../docs/ui/frame' }, scene: { type: 'string' }, pro: { type: 'boolean', default: false } },
});

const SIZES = [
  { width: 1440, height: 900 },
  { width: 1920, height: 1080 },
];
const THEMES = ['light', 'dark'];
/** The smaller of the sizes alone, for a scene of one field. */
const SMALL = [SIZES[0]];

/** Chooses the language `name`, as the language lists itself, with the header's language switch. */
const speak = (name) => async (page) => {
  await page.getByRole('button', { name: /^Language: / }).click();
  await page.getByRole('menuitem', { name, exact: true }).click();
};
/** Opens the list of the select labelled `label` in the dialog. */
const list = (label) => (page) => page.getByRole('dialog').getByRole('combobox', { name: label, exact: true }).click();
/** Chooses `option` in the select labelled `label` in the dialog. */
const choose = (label, option) => async (page) => {
  await list(label)(page);
  await page.getByRole('listbox').getByRole('option', { name: option, exact: true }).click();
};
/** Opens the screen `name` from the side menu. */
const menu = (name) => (page) => page.getByRole('navigation', { name: 'Screens' }).getByRole('menuitem', { name, exact: true }).click();
/** Opens the package `name` from its row on the Packages screen. */
const pkg = (name) => (page) => shown(page).getByRole('table', { name: 'Packages' }).getByRole('button', { name, exact: true }).click();
/** Chooses the page's own tab whose name starts with `name`. */
const tab = (name) => (page) => shown(page).getByRole('tab', { name: new RegExp(`^${name}`) }).click();
/** Expands the row of the table `table` that holds `text`. */
const expand = (table, text) => (page) =>
  shown(page).getByRole('table', { name: table }).getByRole('row').filter({ hasText: text }).getByRole('button', { name: /expand row/i }).click();
/** Presses the page's button `name`, in the shown tab or in a dialog. */
const press = (name) => (page) => page.getByRole('button', { name, exact: true }).click();
/** Opens the menu of the button `name` in the shown tab, such as More or Add, and waits until it has opened. */
const open = (name) => async (page) => {
  await shown(page).getByRole('button', { name, exact: true }).click();
  await page.locator('.ant-dropdown:not(.ant-dropdown-hidden)').waitFor();
};
/** Chooses `item` in the menu of the button `name` in the shown tab. */
const pickIn = (name, item) => async (page) => {
  await open(name)(page);
  await page.getByRole('menuitem', { name: item, exact: true }).click();
};
/** Collapses the side menu to its icons. */
const collapse = (page) => page.getByRole('button', { name: 'Collapse menu' }).click();
/** Opens the page again behind the session's gate, with `scene` as its `session` (out, first, in, none, admin, developer, secrets or failed). */
const visit = (scene) => (page) => page.goto(`${page.url().split('?')[0]}?session=${scene}`);
/** Opens the page again behind the session's gate as `scene` says, over a node whose lists hold no row. */
const emptyAs = (scene) => (page) => page.goto(`${page.url().split('?')[0]}?session=${scene}&lists=empty`);
/** Opens the page again over a node whose counts by status answer as `answer` (bound, ended or no-route) says. */
const counting = (answer) => (page) => page.goto(`${page.url().split('?')[0]}?counts=${answer}`);
/** Opens the expander `name` of the recorded text of the failure the message's alert shows. */
const detail = (name) => (page) => shown(page).getByRole('alert').getByRole('button', { name, exact: true }).click();
/** Opens the page again over a working folder whose invoice files and invoice-out flow have settings that are not finished. */
const unfinished = (page) => page.goto(`${page.url().split('?')[0]}?settings=unfinished`);
/** Opens the page again over a node that refuses every deploy for a flow that did not start. */
const refusing = (page) => page.goto(`${page.url().split('?')[0]}?deploy=refused`);
/** Opens the page again with Home over a node that `answer` (empty or loading) describes. */
const overview = (answer) => (page) => page.goto(`${page.url().split('?')[0]}?overview=${answer}`);
/**
 * Chooses the interval in the Messages search form's select `range`, in its language as `words` names its texts, and types
 * `start` as the interval's start, which leaves the panel open on its end.
 */
const interval = (start, words = { range: 'Time range', option: 'Interval', from: 'Start date' }) => async (page) => {
  await shown(page).getByRole('combobox', { name: words.range, exact: true }).click();
  await page.getByRole('listbox').getByRole('option', { name: words.option, exact: true }).click();
  await shown(page).getByPlaceholder(words.from, { exact: true }).click();
  await shown(page).getByPlaceholder(words.from, { exact: true }).fill(start);
  await page.keyboard.press('Enter');
};
/** Types `text` into the field labelled `label`. */
const fill = (label, text) => (page) => page.getByLabel(label, { exact: true }).fill(text);
/** Rests the pointer on what `locate` finds, where the picture is taken, so its hover shows. */
const hover = (locate) => Object.assign((page) => locate(page).hover(), { resting: true });
/** Leaves the pointer near the right end of what `locate` finds, past the end of its text, and waits for its tooltip. */
const hoverEnd = (locate) =>
  Object.assign(
    async (page) => {
      const { width, height } = await locate(page).boundingBox();
      await locate(page).hover({ position: { x: width - 16, y: height / 2 } });
      await page.getByRole('tooltip').waitFor();
    },
    { resting: true },
  );
/** Rests the pointer on the help icon named `name`, such as "About Host", and waits for its help text. */
const help = (name) =>
  Object.assign(
    async (page) => {
      await page.getByRole('img', { name, exact: true }).hover();
      await page.getByRole('tooltip').waitFor();
    },
    { resting: true },
  );
/** Presses `action` in the row of the user `name` on the Users screen. */
const row = (name, action) => (page) =>
  shown(page).getByRole('table', { name: 'Users' }).getByRole('row').filter({ hasText: name }).first().getByRole('button', { name: action, exact: true }).click();
/** Presses `action` in the popover that asks about `name`. */
const confirmIn = (name, action) => (page) => page.getByRole('tooltip').filter({ hasText: `${name}?` }).getByRole('button', { name: action, exact: true }).click();
/** Ticks the checkbox labelled `label` in the open dialog. */
const check = (label) => (page) => page.getByRole('dialog').getByLabel(label, { exact: true }).check();
/** Ticks the row of the Changes table that names a file as `phrase`, such as "Flow orders in flows". */
const pick = (phrase) => (page) => shown(page).getByRole('table', { name: 'Changes' }).getByRole('checkbox', { name: `Choose ${phrase}`, exact: true }).check();
/** Ends the session of the page, so the login shows over its tabs. */
const end = (page) => page.evaluate(() => window.endSession());
/** Opens the message `id` in a tab of its own, by its id typed beside Open on the Messages screen. */
const message = (id) => async (page) => {
  await shown(page).getByLabel('Message id', { exact: true }).fill(id);
  await shown(page).getByRole('button', { name: 'Open', exact: true }).click();
};
/** Chooses the message `id` in the list of the Messages screen, which shows it beside the list. */
const beside = (id) => (page) => shown(page).getByRole('table', { name: 'Messages' }).getByRole('button', { name: id, exact: true }).click();
/** The scene `steps` taken at the window sizes `sizes` instead of the usual ones. */
const sized = (sizes, steps) => Object.assign(steps, { sizes });
/** Scrolls the shown message's timeline to the top of the page. */
const timeline = (page) => shown(page).getByRole('region', { name: 'Timeline', exact: true }).evaluate((region) => region.scrollIntoView({ block: 'start' }));
/** Scrolls the shown message's table of the steps of attempt 1 to the top of the page. */
const stepsTable = (page) => shown(page).getByRole('table', { name: 'Steps of attempt 1', exact: true }).evaluate((table) => table.scrollIntoView({ block: 'start' }));
/** The tree of the artifacts of the shown tab. */
const tree = (page) => shown(page).getByRole('table', { name: 'Artifacts' });
/** Opens the artifact `name` from the tree of the shown tab, or chooses the folder `name` in it. */
const artifact = (name) => (page) => tree(page).getByRole('button', { name, exact: true }).click();
/** Shows only the artifacts of the kind `kind`, as its button above the tree names it, such as Flows. */
const only = (kind) => (page) => shown(page).getByRole('radiogroup').getByText(new RegExp(`^${kind} \\d+$`)).click();
/** Closes the folder `name` of the tree of the shown tab. */
const fold = (name) => (page) =>
  tree(page).getByRole('row').filter({ has: page.getByRole('button', { name, exact: true }) }).getByRole('button', { name: /collapse/i }).click();
/** Opens Quick open with Ctrl+K and types `text` into it. */
const quick = (text) => async (page) => {
  await page.keyboard.press('Control+k');
  // the dialog's one field, named in the language shown
  await page.getByRole('dialog').getByRole('textbox').fill(text);
};
/** Opens the first artifact Quick open finds by `text`. */
const found = (text) => [quick(text), (page) => page.keyboard.press('Enter')];
/** Opens the screen `name` from the header's breadcrumb, which is the shown tab's. */
const crumb = (name) => (page) => page.getByRole('navigation', { name: 'Breadcrumb' }).getByText(name, { exact: true }).click();
/** Opens the folder `name`, which is no package and which Packages does not list, from the breadcrumb of its mapping `mapping`. */
const folder = (name, mapping) => [...found(mapping), crumb(name)];
/** Opens the page again over a working folder that holds nothing. */
const emptyFolder = (page) => page.goto(`${page.url().split('?')[0]}?workspace=empty`);
/** Opens the page again on a server that has no working folder. */
const noFolder = (page) => page.goto(`${page.url().split('?')[0]}?workspace=none`);
/** Presses `action` in the row of the secret `name` on the Secrets screen. */
const secret = (name, action) => (page) =>
  shown(page).getByRole('table', { name: 'Secrets' }).getByRole('row').filter({ hasText: name }).first().getByRole('button', { name: action, exact: true }).click();
/** Chooses the kind `kind` in the open dialog. */
const kind = (kind) => (page) => page.getByRole('dialog').getByRole('radiogroup').getByText(kind, { exact: true }).click();
/** Scrolls the shown tab until the heading `name` is in view. */
const reveal = (name) => (page) => shown(page).getByRole('heading', { name, exact: true }).scrollIntoViewIfNeeded();
/** A private key and a certificate as a person pastes them: their PEM form only, no real key. */
const PEM_KEY = '-----BEGIN PRIVATE KEY-----\nMC4CAQAwBQYDK2VwBCIEIPictureOnlyNotAKey0000000000000000000\n-----END PRIVATE KEY-----';
const PEM_CERTIFICATE = '-----BEGIN CERTIFICATE-----\nMIIBszCCAWWgAwIBAgIUPictureOnlyNotACertificate000000000000\n-----END CERTIFICATE-----';
/** Opens the Secrets screen as a secret administrator. */
const secrets = [visit('secrets'), menu('Secrets')];
/** Opens the mapping order-id-copy of the folder mappings, which is no package, in its studio. */
const studio = found('order-id-copy');
/** Opens the flow orders of the package orders. */
const orders = [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('orders')];
/** Scrolls the shown tab until the combobox `name` is in view. */
const into = (name) => (page) => shown(page).getByRole('combobox', { name, exact: true }).scrollIntoViewIfNeeded();
/** Clicks into the combobox `name` in the shown tab, which opens its list when it has one. */
const opens = (name) => (page) => shown(page).getByRole('combobox', { name, exact: true }).click();
/** Opens the pictures with the orders flow as `variant` names it: constant, expression, unset, old, sets, refused or stray. */
const ordersAs = (variant) => (page) => page.goto(`${page.url().split('?')[0]}?orders=${variant}`);
/** Opens the flow whose router sends each invoice by its currency. */
const byCurrency = [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoices-by-currency')];
/** The table of the branches of the router the properties show. */
const branches = (page) => page.getByRole('table', { name: 'Branches', exact: true });
/** Opens the flow of the credit notes, with a mapping step and a jq script step, of the package orders. */
const creditNotes = [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('credit-note-out')];
/** Opens the endpoint `name` of the package orders. */
const endpointOf = (name) => [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact(name)];
/** Opens the system `name` from the row of the Systems screen that holds `text`, as a developer, or as `session` names. */
const systemOf = (name, text, session = 'developer') => [
  visit(session),
  menu('Systems'),
  (page) => shown(page).getByRole('table', { name: 'Systems' }).getByRole('row').filter({ hasText: text }).getByRole('button', { name, exact: true }).click(),
];
/** Opens ACME's ERP. */
const acmeErp = systemOf('ACME ERP', 'ACME-ERP-DEV');
/** Opens ACME's ERP, as someone who may write the systems. */
const acmeErpWriting = systemOf('ACME ERP', 'ACME-ERP-DEV', 'config');
/** Opens Globex's ERP, which no deployed flow uses, as someone who may write the systems. */
const globexErp = systemOf('Globex ERP', 'GLOBEX-ERP-DEV', 'config');
/** Opens the directory, which a flow uses and the environment lacks, as someone who may write the systems. */
const directory = systemOf('Not set in this environment', 'Staff to the directory', 'config');
/** Opens the CRM, whose connection the environment lacks, as someone who may write the systems. */
const crm = systemOf('CRM', 'Our customer database', 'config');
/** Presses `action` (Edit, Create, as the language shown names it) in the corner of the shown system's page. */
const systemAction = (action) => (page) => shown(page).getByRole('button', { name: action, exact: true }).first().click();
/** Presses `action` in the row of the shown system's connection that holds `text`. */
const connectionAction = (text, action) => (page) =>
  shown(page).getByRole('table', { name: /^(Connections|Spojení)$/ }).getByRole('row').filter({ hasText: text }).getByRole('button', { name: action, exact: true }).click();
/** Opens Partners as someone who may write the partners. */
const partnersWriting = [visit('config'), menu('Parties')];
/** Opens billing. */
const billing = systemOf('Billing', 'BILLING-DEV');
/** Opens billing, as someone who may write the systems. */
const billingWriting = systemOf('Billing', 'BILLING-DEV', 'config');
/** Presses Where used in the row of the shown system's connection that holds `text`. */
const used = (text) => (page) =>
  shown(page).getByRole('table', { name: 'Connections' }).getByRole('row').filter({ hasText: text }).getByRole('button', { name: 'Where used', exact: true }).click();
/** Presses Where used in the corner of the shown system's page. */
const systemUsed = (page) => shown(page).getByRole('button', { name: 'Where used', exact: true }).first().click();
/** Selects the target field `name` on the studio's Definition tab, which shows its expression on the canvas. */
const target = (name) => (page) =>
  shown(page).getByRole('region', { name: 'target message' }).getByRole('table', { name: 'target fields' }).getByRole('button', { name, exact: true }).click();

/** The steps that show each scene, from the application as it starts, with Home open. */
const SCENES = {
  home: [],
  'home-empty': [overview('empty')],
  'home-loading': [overview('loading')],
  'home-cs': [speak('Čeština')],
  'home-empty-cs': [overview('empty'), speak('Čeština')],
  'home-loading-cs': [overview('loading'), speak('Čeština')],
  'home-hour-cs': [speak('Čeština'), hover((page) => page.getByRole('list', { name: 'Zprávy po hodinách', exact: true }).getByRole('listitem').nth(6))],
  packages: [menu('Packages')],
  'packages-search': [menu('Packages'), fill('Search packages', 'order')],
  'packages-empty': [emptyFolder, menu('Packages')],
  'packages-empty-cs': [emptyFolder, menu('Packages'), speak('Čeština')],
  'packages-server': [noFolder, menu('Packages')],
  'packages-server-cs': [noFolder, menu('Packages'), speak('Čeština')],
  'package-changes': [menu('Packages'), pkg('orders'), expand('Changes', /^ordersin tests/)],
  'package-artifacts': [menu('Packages'), pkg('orders'), tab('Artifacts')],
  'package-history': [menu('Packages'), pkg('orders'), tab('History')],
  'package-dependencies': [menu('Packages'), pkg('orders'), tab('Dependencies')],
  'package-used-by': [menu('Packages'), pkg('customers'), tab('Used by')],
  'package-deploy': [menu('Packages'), pkg('orders'), press('Deploy…')],
  'package-deployed': [menu('Packages'), pkg('orders'), press('Deploy…'), press('Deploy')],
  'package-deploy-refused': [refusing, menu('Packages'), pkg('orders'), press('Deploy…'), press('Deploy')],
  'package-deploy-refused-cs': [refusing, menu('Packages'), pkg('orders'), speak('Čeština'), press('Nasadit…'), press('Nasadit')],
  'package-commit': [menu('Packages'), pkg('orders'), press('Commit…')],
  'package-discard': [menu('Packages'), pkg('orders'), pick('order-to-idoc.xsl in flows'), pick('Test legacy in tests'), pick('order-4711.xml in fixtures'), press('Discard changes…'), fill('Type 3 to discard 3 files. They cannot be brought back.', '3')],
  'package-discard-one': [menu('Packages'), pkg('orders'), pick('Mapping order-to-idoc in mappings'), press('Discard changes…')],
  'package-push-refused': [menu('Packages'), pkg('orders'), pickIn('More', 'Push')],
  'package-clean': [menu('Packages'), pkg('mapping-corpus')],
  'package-clean-cs': [menu('Packages'), pkg('mapping-corpus'), speak('Čeština')],
  'package-changes-cs': [menu('Packages'), pkg('orders'), speak('Čeština')],
  'package-pool': [menu('Packages'), pkg('orders'), tab('Overview')],
  'package-pool-cs': [menu('Packages'), pkg('orders'), speak('Čeština'), tab('Přehled')],
  'package-undeployed': [menu('Packages'), pkg('common')],
  'package-undeployed-cs': [menu('Packages'), pkg('common'), speak('Čeština')],
  'package-more-cs': [menu('Packages'), pkg('orders'), speak('Čeština'), open('Další')],
  'package-add': [menu('Packages'), pkg('orders'), tab('Artifacts'), open('Add')],
  'package-add-cs': [menu('Packages'), pkg('orders'), speak('Čeština'), tab('Artefakty'), open('Přidat')],
  'packages-get': [menu('Packages'), press('Get a package…'), fill('Address', 'https://git.example.com/acme/invoices.git')],
  'packages-get-refused': [menu('Packages'), press('Get a package…'), fill('Address', 'https://git.example.com/acme/payroll.git'), press('Get')],
  'packages-got': [menu('Packages'), press('Get a package…'), fill('Address', 'https://git.example.com/acme/invoices.git'), press('Get')],
  'packages-new': [menu('Packages'), press('New package'), fill('Title', 'Invoices to the partner')],
  'packages-new-refused': [menu('Packages'), press('New package'), fill('Title', 'Notes'), press('Create')],
  'menu-collapsed': [menu('Packages'), pkg('orders'), collapse],
  'menu-collapsed-cs': [menu('Packages'), pkg('orders'), collapse, speak('Čeština')],
  canvas: [...studio, tab('Definition')],
  login: [visit('out')],
  'login-refused': [visit('out'), fill('Name', 'anna'), fill('Password', 'not the password'), press('Log in')],
  'first-password': [visit('first')],
  'first-password-generated': [visit('first'), press('Generate')],
  'first-password-refused': [visit('first'), fill('The password you logged in with', 'not the first one'), press('Generate'), press('Change the password')],
  'session-home': [visit('in')],
  'session-asking': [visit('in'), menu('Packages'), end],
  'session-failed': [visit('failed')],
  'session-menu-why': [visit('in'), hoverEnd((page) => page.getByRole('navigation', { name: 'Screens' }).getByRole('menuitem', { name: 'Users', exact: true }))],
  'session-refused-tab': [visit('in'), menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('order-to-idoc')],
  messages: [menu('Messages')],
  'messages-completed': [menu('Messages'), beside('m-7f39')],
  'messages-failed-chosen': sized([...SIZES, { width: 1280, height: 800 }], [menu('Messages'), beside('m-7f3a')]),
  'messages-failed-chosen-grip': [menu('Messages'), beside('m-7f3a'), hover((page) => shown(page).getByRole('button', { name: 'Resize the list with arrow keys' }))],
  'messages-failed-chosen-cs': [menu('Messages'), beside('m-7f3a'), speak('Čeština')],
  'messages-failed-chosen-steps': [menu('Messages'), beside('m-7f3a'), stepsTable],
  'messages-narrow': sized([{ width: 1024, height: 768 }], [menu('Messages')]),
  'messages-failed': [menu('Messages'), press('Failed 1')],
  'messages-key': [menu('Messages'), fill('Key name', 'order'), fill('Key value', 'A-6'), press('Search')],
  'messages-interval': [menu('Messages'), interval('2026-11-01 06:30')],
  'messages-interval-cs': [menu('Messages'), speak('Čeština'), interval('2026-11-01 06:30', { range: 'Časový rozsah', option: 'Interval', from: 'Od' })],
  'messages-bound': [counting('bound'), menu('Messages')],
  'messages-counts-ended': [counting('ended'), menu('Messages')],
  'messages-no-route': [counting('no-route'), menu('Messages')],
  message: [menu('Messages'), message('m-7f3a')],
  'message-payload': [menu('Messages'), message('m-7f3a'), press('Show the payload after step 2 of attempt 1')],
  'session-no-body': [visit('in'), menu('Messages'), message('m-7f3a')],
  'message-no-audit': [visit('in'), menu('Messages'), message('m-7f39')],
  'session-no-deployments': [visit('none'), menu('Packages')],
  'session-no-deployment': [visit('none'), menu('Packages'), pkg('orders')],
  users: [visit('admin'), menu('Users'), expand('Users', 'anna')],
  'users-roles': [visit('admin'), menu('Users'), row('alice', 'Roles…'), check('Message bodies')],
  'users-new': [visit('admin'), menu('Users'), press('New user'), fill('Name', 'dana'), check('Operator'), press('Create')],
  'users-refused': [visit('admin'), menu('Users'), row('alice', 'Block'), confirmIn('alice', 'Block')],
  'users-refused-cs': [
    visit('admin'),
    menu('Users'),
    speak('Čeština'),
    (page) => shown(page).getByRole('row').filter({ hasText: 'alice' }).first().getByRole('button', { name: 'Zablokovat', exact: true }).click(),
    confirmIn('alice', 'Zablokovat'),
  ],
  'users-tokens': [visit('admin'), menu('Users'), expand('Users', 'ci-deploy')],
  'users-token-new': [visit('admin'), menu('Users'), row('ci-deploy', 'New token…'), fill('Name', 'release')],
  'my-tokens': [visit('admin'), menu('My tokens')],
  'my-tokens-empty': [emptyAs('admin'), menu('My tokens')],
  'my-tokens-empty-cs': [emptyAs('admin'), menu('My tokens'), speak('Čeština')],
  'my-tokens-new': [visit('admin'), menu('My tokens'), press('New token'), fill('Name', 'build-server'), fill('The password you log in with', 'alice password')],
  'my-tokens-new-cs': [visit('admin'), menu('My tokens'), speak('Čeština'), press('Nový token'), fill('Jméno', 'build-server'), fill('Heslo, kterým se přihlašujete', 'alice password')],
  'my-tokens-new-help-cs': [
    visit('admin'),
    menu('My tokens'),
    speak('Čeština'),
    press('Nový token'),
    fill('Jméno', 'build-server'),
    help('Nápověda: Heslo, kterým se přihlašujete'),
  ],
  'my-tokens-issued': [visit('admin'), menu('My tokens'), press('New token'), fill('Name', 'build-server'), fill('The password you log in with', 'alice password'), press('Issue')],
  'my-tokens-wrong-password': [visit('admin'), menu('My tokens'), press('New token'), fill('Name', 'build-server'), fill('The password you log in with', 'not it'), press('Issue')],
  tokens: [visit('admin'), menu('Tokens')],
  audit: [visit('admin'), menu('Audit')],
  'audit-filtered': [visit('admin'), menu('Audit'), fill('User', 'anna'), press('Query')],
  'tokens-ceiling': [visit('admin'), menu('Tokens'), press('Change…'), fill('Longest life of a token', '30')],
  'login-de': [visit('out'), speak('Deutsch')],
  'login-cs': [visit('out'), speak('Čeština')],
  'login-ru': [visit('out'), speak('Русский')],
  'users-de': [visit('admin'), menu('Users'), expand('Users', 'anna'), speak('Deutsch')],
  'users-cs': [visit('admin'), menu('Users'), expand('Users', 'anna'), speak('Čeština')],
  'users-ru': [visit('admin'), menu('Users'), expand('Users', 'anna'), speak('Русский')],
  'endpoint-http-out': endpointOf('erp-out'),
  'endpoint-sftp-in': endpointOf('invoice-files'),
  'endpoint-sftp-in-polling': [...endpointOf('invoice-files'), tab('Polling')],
  'endpoint-http-out-cs': [...endpointOf('erp-out'), speak('Čeština')],
  'endpoint-sftp-in-help': [...endpointOf('invoice-files'), help('About Host')],
  'endpoint-sftp-in-help-cs': [...endpointOf('invoice-files'), speak('Čeština'), help('Nápověda: Hostitel')],
  'endpoint-sftp-in-cs': [...endpointOf('invoice-files'), speak('Čeština')],
  'endpoint-sftp-in-polling-cs': [...endpointOf('invoice-files'), tab('Polling'), speak('Čeština')],
  'endpoint-problems': [unfinished, ...endpointOf('invoice-files'), tab('Polling')],
  'endpoint-problems-cs': [unfinished, ...endpointOf('invoice-files'), tab('Polling'), speak('Čeština')],
  flow: orders,
  'flow-named': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out')],
  'flow-named-problems': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Show the problems')],
  'flow-named-sender': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Inspect Billing › SFTP outbox'), press('Maximize properties'),
    (page) => page.getByRole('combobox', { name: 'Sender connection', exact: true }).scrollIntoViewIfNeeded()],
  'flow-named-sender-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Prohlédnout Billing › SFTP outbox'), press('Maximalizovat vlastnosti'),
    (page) => page.getByRole('combobox', { name: 'Spojení odesílatele', exact: true }).scrollIntoViewIfNeeded()],
  'flow-named-edit': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Inspect Billing › SFTP outbox'), press('Maximize properties'),
    (page) => page.getByRole('textbox', { name: 'Rounds every', exact: true }).scrollIntoViewIfNeeded()],
  'flow-named-edit-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit'), press('Prohlédnout Billing › SFTP outbox'), press('Maximalizovat vlastnosti'),
    (page) => page.getByRole('textbox', { name: 'Kola každých', exact: true }).scrollIntoViewIfNeeded()],
  'flow-sender-problems': [unfinished, menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Inspect Billing › SFTP outbox'), press('Maximize properties'), tab('Polling'),
    (page) => page.getByText('must be one of', { exact: false }).first().scrollIntoViewIfNeeded()],
  'flow-sender-problems-cs': [unfinished, menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Prohlédnout Billing › SFTP outbox'), press('Maximalizovat vlastnosti'), tab('Dotazování'),
    (page) => page.getByText('musí být jedna z hodnot', { exact: false }).first().scrollIntoViewIfNeeded()],
  'flow-lines': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit')],
  'flow-lines-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit')],
  'flow-line-receiver': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Receiver adapter HTTP')],
  'flow-line-receiver-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit'), press('Adaptér příjemce HTTP')],
  'flow-line-sender': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Sender adapter SFTP'), tab('Polling')],
  'flow-line-sender-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit'), press('Adaptér odesílatele SFTP'), tab('Dotazování')],
  'flow-adapter-send': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Receiver adapter HTTP'), press('Maximize properties')],
  'flow-adapter-send-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit'), press('Adaptér příjemce HTTP'), press('Maximalizovat vlastnosti')],
  'flow-send-retry': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Inspect partner'), press('Maximize properties'), tab('On error')],
  'flow-send-retry-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit'), press('Prohlédnout partner'), press('Maximalizovat vlastnosti'), tab('Při chybě')],
  'flow-send-retry-earlier': [...creditNotes, press('Inspect partner'), press('Maximize properties'), tab('On error')],
  'flow-send-retry-earlier-cs': [...creditNotes, speak('Čeština'), press('Prohlédnout partner'), press('Maximalizovat vlastnosti'), tab('Při chybě')],
  'flow-folded': [...creditNotes, press('Collapse flow')],
  'flow-folded-cs': [...creditNotes, speak('Čeština'), press('Sbalit tok')],
  'flow-mapping-step': [...creditNotes, press('Inspect toPartnerFormat'), press('Maximize properties')],
  'flow-mapping-step-cs': [...creditNotes, speak('Čeština'), press('Prohlédnout toPartnerFormat'), press('Maximalizovat vlastnosti')],
  'flow-script-step': [...creditNotes, press('Inspect addTotals'), press('Maximize properties'), tab('Processing')],
  'flow-script-step-cs': [...creditNotes, speak('Čeština'), press('Prohlédnout addTotals'), press('Maximalizovat vlastnosti'), tab('Zpracování')],
  'flow-connections': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Receiver adapter HTTP'),
    (page) => page.getByRole('combobox', { name: 'Receiver connection', exact: true }).click()],
  'flow-connections-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit'), press('Adaptér příjemce HTTP'),
    (page) => page.getByRole('combobox', { name: 'Spojení příjemce', exact: true }).click()],
  'flow-adapters': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Inspect Billing › SFTP outbox'),
    (page) => page.getByRole('combobox', { name: 'Sender adapter', exact: true }).click()],
  'flow-adapters-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), speak('Čeština'), press('Upravit'), press('Prohlédnout Billing › SFTP outbox'),
    (page) => page.getByRole('combobox', { name: 'Adaptér odesílatele', exact: true }).click()],
  'flow-settings': [...orders, press('Maximize properties')],
  'flow-settings-cs': [...orders, speak('Čeština'), press('Maximalizovat vlastnosti')],
  'flow-route': [...orders, press('Inspect Router'), press('Maximize properties')],
  'flow-language': [...orders, press('Edit'), press('Inspect Router'), press('Maximize properties')],
  'flow-language-open': [...orders, press('Edit'), press('Inspect Router'), press('Maximize properties'),
    (page) => shown(page).getByRole('combobox', { name: 'Expression language', exact: true }).click()],
  'flow-route-cs': [...orders, speak('Čeština'), press('Prohlédnout Směrování'), press('Maximalizovat vlastnosti')],
  'flow-route-last-branch': [...orders, press('Edit'), press('Inspect Router'), press('Maximize properties'),
    hover((page) => branches(page).getByRole('row').nth(1).getByRole('button', { name: 'Remove', exact: true }).locator('..'))],
  'flow-route-last-branch-cs': [...orders, speak('Čeština'), press('Upravit'), press('Prohlédnout Směrování'), press('Maximalizovat vlastnosti'),
    hover((page) => page.getByRole('table', { name: 'Větve', exact: true }).getByRole('row').nth(1).getByRole('button', { name: 'Odebrat', exact: true }).locator('..'))],
  'flow-receiver-remove': [...orders, press('Edit'), press('Inspect partner-foreign'), hover((page) => page.getByRole('button', { name: 'Delete selected', exact: true }))],
  'flow-receiver-remove-cs': [...orders, speak('Čeština'), press('Upravit'), press('Prohlédnout partner-foreign'), hover((page) => page.getByRole('button', { name: 'Smazat vybrané', exact: true }))],
  'flow-ways': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoices-by-currency')],
  'flow-ways-ends': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoices-by-region')],
  'flow-ways-three': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoices-by-partner')],
  'flow-palette': [...byCurrency, press('Edit'), press('Add a step: After the step validate'), hover((page) => page.getByRole('menuitem', { name: /^Router/ }))],
  'flow-palette-added': [...byCurrency, press('Edit'), press('Add a step: After the step validate'), (page) => page.getByRole('menuitem', { name: /^Router/ }).click()],
  'flow-way-add': [...byCurrency, press('Edit'), press('Inspect By currency'), hover((page) => page.getByRole('button', { name: 'Add branch', exact: true }))],
  'flow-way-added': [...byCurrency, press('Edit'), press('Inspect By currency'), press('Add branch')],
  'flow-way-added-problems': [...byCurrency, press('Edit'), press('Inspect By currency'), press('Add branch'), press('Show the problems')],
  'flow-way-added-problems-cs': [...byCurrency, press('Edit'), press('Inspect By currency'), press('Add branch'), press('Show the problems'), speak('Čeština')],
  'flow-way-added-problems-de': [...byCurrency, press('Edit'), press('Inspect By currency'), press('Add branch'), press('Show the problems'), speak('Deutsch')],
  'flow-way-added-problems-ru': [...byCurrency, press('Edit'), press('Inspect By currency'), press('Add branch'), press('Show the problems'), speak('Русский')],
  'flow-way-step-inserted': [...byCurrency, press('Edit'), press('Add a step: First step of the branch Otherwise'), (page) => page.getByRole('menuitem', { name: /^Filter/ }).click()],
  'flow-way-move': [...byCurrency, press('Edit'), press('Inspect By currency'), async (page) => {
    await branches(page).getByRole('row').nth(2).getByRole('button', { name: 'More actions', exact: true }).click();
    await page.locator('.ant-dropdown:not(.ant-dropdown-hidden)').waitFor();
  }, hover((page) => page.getByRole('menuitem', { name: 'Move up', exact: true }))],
  'flow-way-remove': [...byCurrency, press('Edit'), press('Inspect By currency'), async (page) => {
    await branches(page).getByRole('row').nth(1).getByRole('button', { name: 'Remove', exact: true }).click();
    await page.getByRole('tooltip').filter({ hasText: 'Remove branch 1' }).waitFor();
  }],
  'flow-receiver-line-remove': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Receiver adapter HTTP'),
    hover((page) => page.getByRole('button', { name: 'Delete selected', exact: true }))],
  'flow-receiver-line-removed': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('invoice-out'), press('Edit'), press('Receiver adapter HTTP'), press('Delete selected')],
  'flow-palette-set-prop': [...byCurrency, press('Edit'), press('Add a step: After the step validate'), hover((page) => page.getByRole('menuitem', { name: /^Set prop/ }))],
  'flow-set-prop-constant': [ordersAs('constant'), ...orders, press('Edit'), press('Inspect choose partner'), press('Maximize properties')],
  'flow-set-prop-expression': [ordersAs('expression'), ...orders, press('Edit'), press('Inspect choose partner'), press('Maximize properties'), help('About Default')],
  'flow-fork-router': [...orders],
  'flow-fork-constant': [ordersAs('constant'), ...orders],
  'flow-fork-expression': [ordersAs('expression'), ...orders],
  'flow-fork-unset': [ordersAs('unset'), ...orders, press('Show the problems')],
  'flow-route-prop-gone': [ordersAs('old'), ...orders, press('Edit'), press('Inspect Router'), press('Show the problems')],
  // the fields whose values another step of the same flow sets: the ordering key, a send's prop and the values of its entries
  'flow-order-key': sized(SMALL, [ordersAs('sets'), ...orders, press('Edit'), press('Maximize properties'), into('Ordering key')]),
  'flow-order-key-open': sized(SMALL, [ordersAs('sets'), ...orders, press('Edit'), press('Maximize properties'), into('Ordering key'), opens('Ordering key')]),
  'flow-order-key-empty': sized(SMALL, [ordersAs('unset'), ...orders, press('Edit'), press('Maximize properties'), into('Ordering key')]),
  'flow-order-key-stray': sized(SMALL, [ordersAs('stray'), ...orders, press('Edit'), press('Maximize properties'), into('Ordering key')]),
  'flow-by-prop': sized(SMALL, [ordersAs('sets'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties')]),
  'flow-by-prop-open': sized(SMALL, [ordersAs('sets'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties'), opens('Chosen by prop')]),
  'flow-by-prop-empty': sized(SMALL, [ordersAs('unset'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties'), opens('Chosen by prop')]),
  'flow-by-prop-stray': sized(SMALL, [ordersAs('stray'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties')]),
  'flow-prop-value': sized(SMALL, [ordersAs('sets'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties'), into('Value domestic')]),
  'flow-prop-value-open': sized(SMALL, [ordersAs('sets'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties'), press('Add a row'), into('Value neighbour'), opens('Value neighbour')]),
  'flow-prop-value-added': sized(SMALL, [ordersAs('sets'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties'), press('Add a row'), into('Value neighbour')]),
  'flow-order-key-refused': sized(SMALL, [ordersAs('refused'), ...orders, press('Edit'), press('Maximize properties'), into('Ordering key')]),
  'flow-order-key-refused-open': sized(SMALL, [ordersAs('refused'), ...orders, press('Edit'), press('Maximize properties'), into('Ordering key'), opens('Ordering key')]),
  'flow-by-prop-unset': sized(SMALL, [ordersAs('unset'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties')]),
  'flow-prop-value-empty': sized(SMALL, [ordersAs('expression'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties'), into('Value domestic'), opens('Value domestic')]),
  'flow-prop-value-stray': sized(SMALL, [ordersAs('constant'), ...orders, press('Edit'), press('Inspect partner'), press('Maximize properties'), into('Value foreign')]),
  'flow-de': [...orders, speak('Deutsch')],
  'flow-cs': [...orders, speak('Čeština')],
  'flow-ru': [...orders, speak('Русский')],
  'package-de': [menu('Packages'), pkg('orders'), speak('Deutsch')],
  'package-cs': [menu('Packages'), pkg('orders'), speak('Čeština')],
  'package-ru': [menu('Packages'), pkg('orders'), speak('Русский')],
  'message-de': [visit('in'), menu('Messages'), message('m-7f39'), speak('Deutsch')],
  'message-cs': [visit('in'), menu('Messages'), message('m-7f39'), speak('Čeština')],
  'message-failed-cs': [visit('in'), menu('Messages'), message('m-7f3a'), speak('Čeština')],
  'message-failure-detail': [menu('Messages'), message('m-7f3a'), detail('Recorded detail')],
  'message-failure-detail-cs': [menu('Messages'), message('m-7f3a'), speak('Čeština'), detail('Zaznamenaný detail')],
  'message-sparse-cs': [visit('in'), menu('Messages'), fill('Message id', 'm-7f36'), press('Open'), speak('Čeština')],
  'message-process': [visit('in'), menu('Messages'), fill('Message id', 'm-7f35'), press('Open')],
  'message-process-cs': [visit('in'), menu('Messages'), fill('Message id', 'm-7f35'), press('Open'), speak('Čeština')],
  'message-ru': [visit('in'), menu('Messages'), message('m-7f39'), speak('Русский')],
  'message-way': [visit('in'), menu('Messages'), fill('Message id', 'm-7f34'), press('Open'), timeline],
  'message-way-otherwise': [visit('in'), menu('Messages'), fill('Message id', 'm-7f33'), press('Open'), timeline],
  'message-way-ended': [visit('in'), menu('Messages'), fill('Message id', 'm-7f32'), press('Open'), timeline],
  'message-way-nested': [visit('in'), menu('Messages'), fill('Message id', 'm-7f31'), press('Open'), timeline],
  'message-way-nested-table': [visit('in'), menu('Messages'), fill('Message id', 'm-7f31'), press('Open'), stepsTable],
  'message-way-twins': [visit('in'), menu('Messages'), fill('Message id', 'm-7f30'), press('Open'), timeline],
  'message-way-unknown': [visit('in'), menu('Messages'), fill('Message id', 'm-7f2e'), press('Open'), timeline],
  'message-before-ways': [visit('in'), menu('Messages'), fill('Message id', 'm-7f2f'), press('Open'), timeline],
  'quick-open': [quick('order')],
  'quick-open-cs': [speak('Čeština'), quick('order')],
  folder: folder('mappings', 'order-id-copy'),
  'folder-new-mapping': [...folder('mappings', 'order-id-copy'), pickIn('Add', 'New mapping')],
  'package-new-flow': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('credit-notes'), pickIn('Add', 'New flow'), fill('Title', 'Returns from the shop'), choose('Arrives at', 'orders-in'), list('Sends to')],
  'package-new-flow-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), artifact('credit-notes'), speak('Čeština'), pickIn('Přidat', 'Nový tok'), fill('Název', 'Vratky z e-shopu'), choose('Přichází na', 'orders-in'), list('Posílá na')],
  'package-new-flow-none': [menu('Packages'), pkg('common'), tab('Artifacts'), pickIn('Add', 'New flow'), fill('Title', 'Returns from the shop')],
  'flow-add-call': [menu('Packages'), pkg('orders'), tab('Artifacts'), (page) => tree(page).getByRole('button', { name: 'invoices', exact: true }).last().click(), press('Edit'), press('Add a step: After the step Send to an endpoint')],
  'flow-step-problems': [
    menu('Packages'), pkg('orders'), tab('Artifacts'), (page) => tree(page).getByRole('button', { name: 'invoices', exact: true }).last().click(), press('Edit'),
    press('Add a step: After the step Send to an endpoint'), (page) => page.getByRole('menuitem', { name: /^Check required values/ }).click(), press('Show the problems'),
  ],
  'flow-step-name': [menu('Packages'), pkg('orders'), tab('Artifacts'), (page) => tree(page).getByRole('button', { name: 'invoices', exact: true }).last().click(), press('Edit'),
    press('Inspect Send to an endpoint'), tab('General'), fill('Name', 'Send to the partner')],
  'flow-step-name-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), (page) => tree(page).getByRole('button', { name: 'invoices', exact: true }).last().click(), speak('Čeština'), press('Upravit'),
    press('Prohlédnout Odeslání na endpoint'), tab('Obecné'), fill('Jméno', 'Odeslat partnerovi')],
  'flow-add-call-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), (page) => tree(page).getByRole('button', { name: 'invoices', exact: true }).last().click(), speak('Čeština'), press('Upravit'), press('Přidat krok: Za krokem Odeslání na endpoint')],
  'package-demo-artifacts': [menu('Packages'), pkg('demo'), tab('Artifacts'), fold('endpoints'), fold('fixtures'), fold('flows')],
  'package-demo-files': [menu('Packages'), pkg('demo'), tab('Artifacts'), only('Other')],
  'package-artifacts-cs': [menu('Packages'), pkg('orders'), tab('Artifacts'), speak('Čeština')],
  'package-artifacts-filtered': [menu('Packages'), pkg('orders'), tab('Artifacts'), only('Flows'), fill('Filter by name', 'billing')],
  'package-folder-namespace': [menu('Packages'), pkg('orders'), tab('Artifacts'), press('Edit folder billing/credit-notes…'), fill('Namespace', 'urn:acme:orders:billing:credit-notes')],
  'canvas-de': [...studio, tab('Definition'), target('OrderId'), speak('Deutsch')],
  'canvas-cs': [...studio, tab('Definition'), target('OrderId'), speak('Čeština')],
  'canvas-ru': [...studio, tab('Definition'), target('OrderId'), speak('Русский')],
  systems: [visit('developer'), menu('Systems')],
  'systems-cs': [visit('developer'), menu('Systems'), speak('Čeština')],
  'systems-empty': [emptyAs('developer'), menu('Systems')],
  'systems-empty-cs': [emptyAs('developer'), menu('Systems'), speak('Čeština')],
  'partners-empty': [emptyAs('developer'), menu('Parties')],
  'partners-empty-cs': [emptyAs('developer'), menu('Parties'), speak('Čeština')],
  partners: partnersWriting,
  'partners-cs': [...partnersWriting, speak('Čeština')],
  'partner-new': [...partnersWriting, press('New party'), fill('Name', 'Umbrella Corporation'), fill('Description', 'Our new party for spare parts.')],
  'partner-new-cs': [...partnersWriting, speak('Čeština'), press('Nová protistrana'), fill('Název', 'Umbrella Corporation'), fill('Popis', 'Naše nová protistrana pro náhradní díly.')],
  'partner-edit': [...partnersWriting, (page) => shown(page).getByRole('table', { name: 'Parties' }).getByRole('row').filter({ hasText: 'Initech' }).getByRole('button', { name: 'Edit', exact: true }).click()],
  'partner-edit-cs': [...partnersWriting, speak('Čeština'), (page) => shown(page).getByRole('table', { name: 'Protistrany' }).getByRole('row').filter({ hasText: 'Initech' }).getByRole('button', { name: 'Upravit', exact: true }).click()],
  'system-edit': [...acmeErpWriting, systemAction('Edit')],
  'system-edit-cs': [...acmeErpWriting, speak('Čeština'), systemAction('Upravit')],
  'system-move': [...globexErp, systemAction('Edit'), list('Party')],
  'system-move-cs': [...globexErp, speak('Čeština'), systemAction('Upravit'), list('Protistrana')],
  'system-create': [...directory, systemAction('Create'), fill('Name', 'Staff directory'), fill('Instance name', 'LDAP-DEV')],
  'system-create-cs': [...directory, speak('Čeština'), systemAction('Vytvořit'), fill('Název', 'Adresář zaměstnanců'), fill('Název instance', 'LDAP-DEV')],
  'connection-edit': [...billingWriting, connectionAction('Archive', 'Edit')],
  'connection-edit-cs': [...billingWriting, speak('Čeština'), connectionAction('Archive', 'Upravit')],
  'connection-create': [...crm, connectionAction('Missing', 'Create'), fill('Name', 'Customer API')],
  'connection-create-cs': [...crm, speak('Čeština'), connectionAction('Chybí', 'Vytvořit'), fill('Název', 'Zákaznické API')],
  system: [...acmeErpWriting, expand('Connections', 'REST API')],
  'system-cs': [...acmeErpWriting, expand('Connections', 'REST API'), speak('Čeština')],
  'system-where-used': [...acmeErp, systemUsed],
  'system-where-used-cs': [...acmeErp, systemUsed, speak('Čeština')],
  'connection-where-used': [...billing, used('SFTP outbox')],
  'connection-where-used-cs': [...acmeErp, used('REST API'), speak('Čeština')],
  'where-used-step': [...acmeErp, used('REST API'), press('At step partner')],
  'where-used-step-cs': [...acmeErp, used('REST API'), speak('Čeština'), press('V kroku partner')],
  'message-connection-cs': [menu('Messages'), message('m-7f3a'), speak('Čeština')],
  'messages-cs': [menu('Messages'), speak('Čeština')],
  secrets: [visit('developer'), menu('Secrets'), expand('Secrets', 'partner.sftp')],
  'secrets-key': [visit('developer'), menu('Secrets'), reveal('Keys of the live nodes')],
  'secrets-new-value': [...secrets, press('New secret'), fill('Name', 'billing.api'), fill('Value', 'picture only')],
  'secrets-new-credentials': [...secrets, press('New secret'), fill('Name', 'crm.login'), kind('Credentials'), fill('User', 'rail8-integration'), fill('Password', 'picture only')],
  'secrets-new-key-pair': [...secrets, press('New secret'), fill('Name', 'bank.tls'), kind('Key pair'), fill('Private key', PEM_KEY), fill('Certificates', PEM_CERTIFICATE)],
  'secrets-delete': [...secrets, secret('erp.token', 'Delete…'), fill('Type erp.token to delete it.', 'erp.token')],
  'secrets-cs': [visit('secrets'), menu('Secrets'), speak('Čeština')],
  'secrets-empty': [emptyAs('secrets'), menu('Secrets')],
  'secrets-empty-cs': [emptyAs('secrets'), menu('Secrets'), speak('Čeština')],
  'git-refused-home': [],
  'git-refused-packages': [menu('Packages')],
};

/** What the node answers for its check of the git credentials in the scenes whose name starts with `git-refused`. */
const REFUSED = {
  credentials: 'REFUSED',
  repository: 'orders',
  reason: 'orders at refs/heads/release: credentials refused',
  checkedAt: '2026-11-24T08:15:00Z',
};

/** The page of the Ant Design Pro demo that matches each picture taken of it, and whether its menu is collapsed. */
const PRO = {
  workplace: { path: '/dashboard/workplace' },
  'table-list': { path: '/list/table-list' },
  'profile-advanced': { path: '/profile/advanced' },
  'profile-advanced-collapsed': { path: '/profile/advanced', collapsed: true },
};
const DEMO = 'https://preview.pro.ant.design';

/** The panel of the workspace tab that is shown. */
const shown = (page) => page.locator('.rail8-panel').filter({ visible: true });

/** Waits until nothing on `page` is loading and its fonts are in. */
async function settled(page) {
  await page.locator('.ant-spin-spinning, .ant-skeleton-active').first().waitFor({ state: 'detached', timeout: 10_000 }).catch(() => {});
  await page.evaluate(() => document.fonts.ready);
  // the menu and the tabs move their ink bar and width in a short transition
  await page.waitForTimeout(400);
}

/** Takes the pictures of `scenes` of the application served at `base` into `out`. */
async function application(browser, base, scenes, out) {
  for (const scene of scenes) {
    for (const size of SCENES[scene].sizes ?? SIZES) {
      for (const theme of THEMES) {
        const context = await browser.newContext({ viewport: size, deviceScaleFactor: 1, colorScheme: theme });
        if (scene.startsWith('git-refused')) await context.route('**/admin/git', (route) => route.fulfill({ json: REFUSED }));
        const page = await context.newPage();
        await page.goto(`${base}scripts/pictures/index.html`);
        await settled(page);
        for (const step of SCENES[scene]) {
          await step(page);
          await settled(page);
        }
        // the pointer rests on an empty corner of the content, so no control shows its hover, unless the scene ends on one
        if (!SCENES[scene].at(-1)?.resting) await page.mouse.move(size.width - 1, size.height - 1);
        await settled(page);
        const file = `${scene}-${size.width}x${size.height}-${theme}.png`;
        await page.screenshot({ path: resolve(out, file), animations: 'disabled' });
        console.log(file);
        await context.close();
      }
    }
  }
}

/** Takes the pictures of the Ant Design Pro demo into `out`, signed in with the account its sign-in page shows. */
async function pro(out) {
  const proxy = process.env.HTTPS_PROXY ?? process.env.https_proxy;
  const browser = await chromium.launch(proxy ? { proxy: { server: proxy } } : {});
  try {
    for (const size of SIZES) {
      for (const theme of THEMES) {
        const page = await browser.newPage({ viewport: size, deviceScaleFactor: 1 });
        await page.goto(`${DEMO}/user/login`, { waitUntil: 'domcontentloaded', timeout: 60_000 });
        await page.locator('#username').fill('admin');
        await page.locator('#password').fill('ant.design');
        await page.getByRole('button', { name: 'Login' }).click();
        await page.waitForURL((url) => !url.pathname.includes('/user/login'), { timeout: 30_000 });
        for (const [name, { path, collapsed }] of Object.entries(PRO)) {
          await page.goto(`${DEMO}${path}`, { waitUntil: 'domcontentloaded', timeout: 60_000 });
          await page.locator('.ant-pro-layout-content').waitFor({ timeout: 30_000 });
          if (theme === 'dark') await darken(page);
          if (collapsed) await page.locator('.ant-pro-sider-collapsed-button').click();
          // the demo draws its charts and tables after it loads
          await page.waitForTimeout(4000);
          const file = `${name}-${size.width}x${size.height}-${theme}.png`;
          await page.screenshot({ path: resolve(out, file), animations: 'disabled' });
          console.log(`pro/${file}`);
        }
        await page.close();
      }
    }
  } finally {
    await browser.close();
  }
}

/** Chooses the dark page style in the demo's settings drawer, then closes the drawer by a click beside it. */
async function darken(page) {
  await page.locator('.ant-pro-setting-drawer-handle').click();
  await page.locator('.ant-pro-setting-drawer-block-checkbox-item-realDark').click();
  const mask = page.locator('.ant-drawer-mask');
  await mask.click({ position: { x: 8, y: 8 } });
  await mask.waitFor({ state: 'hidden' });
}

const wanted = values.scene === undefined ? Object.keys(SCENES) : values.scene.split(',').filter((name) => name !== '');
const unknown = wanted.filter((name) => !(name in SCENES));
if (unknown.length > 0) throw new Error(`no scene ${unknown.join(', ')}: the scenes are ${Object.keys(SCENES).join(', ')}`);

const out = resolve(process.cwd(), values.out);
await mkdir(out, { recursive: true });
await build({ configFile: config, logLevel: 'warn' });
const server = await preview({ configFile: config });
const browser = await chromium.launch();
try {
  await application(browser, server.resolvedUrls.local[0], wanted, out);
} finally {
  await browser.close();
  await new Promise((done) => server.httpServer.close(done));
}
if (values.pro) {
  await mkdir(resolve(out, 'pro'), { recursive: true });
  await pro(resolve(out, 'pro'));
}
