// With the pictures Vite server running, capture the monitor comparison in the given directory.
import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
import { join } from 'node:path';
import { chromium } from 'playwright';

const output = process.argv[2];
if (!output) throw new Error('Pass the directory in which to save the PNGs.');
await mkdir(output, { recursive: true });
const base = 'http://127.0.0.1:4517/scripts/pictures/index.html?start=messages';
const browser = await chromium.launch({ channel: process.env.PICTURES_BROWSER ?? 'msedge' });
try {
  const page = await browser.newPage({ viewport: { width: 1600, height: 1040 }, timezoneId: 'Europe/Prague', locale: 'cs-CZ' });
  const errors = [];
  page.on('pageerror', (err) => errors.push(err.message));
  await page.addInitScript(
    (theme) => {
      localStorage.setItem('rail8.language', 'cs');
      localStorage.setItem('rail8.theme', theme);
    },
    process.argv[3] === 'dark' ? 'dark' : 'light',
  );
  const snap = async (name) => {
    await page.evaluate(() => document.fonts.ready);
    await page.mouse.move(2, 2);
    await page.screenshot({ path: join(output, name + '.png'), animations: 'disabled' });
    console.log(name);
  };
  await page.goto(base);
  await page.getByText('m-7f3a', { exact: true }).first().waitFor();
  await snap('rail8-00-soucasny-monitor');
  await page.goto(base + '&monitor=proposal&lang=cs');
  const flows = page.getByRole('heading', { name: 'Provoz podle toku' });
  await flows.waitFor();
  await page.getByRole('button', { name: /Orders to the partner · Selhalo/ }).waitFor();
  assert.equal(await page.getByText('Byznys klíč', { exact: true }).count(), 0);
  await snap('rail8-01-prehled');
  const group = page.getByRole('switch', { name: 'Seskupit podle balíčku' });
  await group.click();
  assert.equal(await group.getAttribute('aria-checked'), 'false');
  await group.click();
  const failures = page.getByRole('button', { name: /Orders to the partner · Selhalo/ });
  const n = Number(await failures.innerText());
  await failures.click();
  await page.getByRole('heading', { name: 'Seznam zpráv · ' + n, exact: true }).waitFor();
  assert.equal(await page.getByText('Byznys klíč', { exact: true }).count(), 0);
  await page.getByRole('button', { name: 'Další filtry' }).click();
  await snap('rail8-02-zpravy');
  await page.getByRole('checkbox', { name: 'Jen s opakováním' }).check();
  await page.getByRole('checkbox', { name: 'Jen s uloženým trace' }).check();
  await page.getByRole('button', { name: 'm-7f3a', exact: true }).click();
  await page.getByRole('heading', { name: 'm-7f3a', exact: true }).waitFor();
  await page.getByText('order = A-7', { exact: true }).waitFor();
  await page
    .getByText(/Connection refused/)
    .first()
    .waitFor();
  await snap('rail8-03-detail-chyby');
  await page.getByRole('button', { name: 'Map to the partner’s format', exact: true }).click();
  await page.getByText('Před krokem', { exact: true }).waitFor();
  await snap('rail8-04-trace-mapovani');
  for (const name of ['Hlavičky', 'Vlastnosti', 'Události', 'Obsah']) await page.getByRole('tab', { name, exact: true }).click();
  await page.getByText('Pokus 1', { exact: true }).click();
  await page.getByRole('button', { name: 'Send to ACME', exact: true }).click();
  await page
    .getByText(/stopped by dirk/)
    .first()
    .waitFor();
  await page.getByRole('button', { name: 'Trace pro tok', exact: true }).click();
  await page.getByRole('button', { name: 'Ukončit trace' }).click();
  await page.getByRole('button', { name: 'Trace pro tok', exact: true }).click();
  await page.getByRole('button', { name: 'Zapnout trace', exact: true }).waitFor();
  await snap('rail8-05-trace-toku');
  await page.getByRole('button', { name: 'Zapnout trace', exact: true }).click();
  await page.getByRole('button', { name: 'Ukončit trace' }).waitFor();
  await page.getByRole('button', { name: 'Zavřít', exact: true }).last().click();
  await page
    .getByRole('tab', { name: /Zprávy/ })
    .first()
    .click();
  await page.getByRole('checkbox', { name: 'Jen s uloženým trace' }).uncheck();
  await page.getByRole('button', { name: 'm-813a', exact: true }).click();
  await page.getByText('Obsah tohoto pokusu se neukládal.', { exact: true }).waitFor();
  await snap('rail8-06-bez-trace');
  // Start at an old failure, then inspect a fresh message that arrives during its flow's trace window.
  await page.clock.install();
  await page.goto(base + '&monitor=proposal&lang=cs&traceExample=m-813a');
  await page.getByRole('heading', { name: 'm-813a', exact: true }).waitFor({ timeout: 6000 });
  const dialog = page.getByRole('dialog');
  const traceButton = page.getByRole('button', { name: 'Trace pro tok', exact: true }).first();
  await traceButton.click();
  await dialog.getByRole('button', { name: 'Zapnout trace', exact: true }).click();
  await dialog.getByRole('button', { name: 'Simulovat příchod zprávy' }).click();
  const generated = dialog.getByRole('button', { name: 'm-a001', exact: true });
  await generated.waitFor();
  await snap('rail8-trace-zachyt');
  await generated.click();
  await page.getByRole('heading', { name: 'm-a001', exact: true }).waitFor();
  await page.getByText('Krok skončil chybou před vytvořením výstupu.', { exact: true }).waitFor();
  await page.getByRole('button', { name: 'Map document', exact: true }).click();
  await page.getByRole('tab', { name: 'Hlavičky', exact: true }).click();
  await page.getByRole('cell', { name: 'X-Document-Type', exact: true }).waitFor();
  assert.equal(await page.getByRole('cell', { name: 'X-Message-ID', exact: true }).count(), 0);
  await snap('rail8-trace-hlavicky');
  await page.getByRole('switch', { name: 'Pouze změny' }).click();
  await page.getByRole('cell', { name: 'X-Message-ID', exact: true }).waitFor();
  await page.getByRole('tab', { name: 'Vlastnosti', exact: true }).click();
  await page.getByRole('cell', { name: 'targetSystem', exact: true }).waitFor();
  await page.getByRole('tab', { name: 'Obsah', exact: true }).click();
  await snap('rail8-trace-obsah');
  await page.getByRole('tab', { name: 'Události', exact: true }).click();
  await page.getByRole('cell', { name: 'Krok dokončen', exact: true }).waitFor();
  await page
    .getByRole('tab', { name: /m-813a/ })
    .first()
    .click();
  await page.getByText('Obsah tohoto pokusu se neukládal.', { exact: true }).waitFor();
  await page.getByRole('button', { name: 'Trace pro tok', exact: true }).first().click();
  await dialog.getByRole('button', { name: 'Ukončit trace' }).click();
  await page
    .getByRole('tab', { name: /m-a001/ })
    .first()
    .click();
  await page.getByRole('button', { name: 'Trace pro tok', exact: true }).first().click();
  await dialog.getByRole('button', { name: 'Zapnout trace' }).click();
  await page.clock.fastForward('10:01');
  await dialog.getByRole('button', { name: 'Zapnout trace' }).waitFor();
  assert.equal(await dialog.getByRole('button', { name: 'Simulovat příchod zprávy' }).count(), 0);
  await dialog.getByRole('button', { name: 'Zavřít', exact: true }).last().click();
  await page.getByRole('tab', { name: 'Hlavičky', exact: true }).click();
  await page.getByRole('cell', { name: 'X-Document-Type', exact: true }).waitFor();
  await page
    .getByRole('tab', { name: /Zprávy/ })
    .first()
    .click();
  await page
    .getByRole('row')
    .filter({ has: page.getByRole('button', { name: 'Invoice delivery', exact: true }) })
    .getByRole('button', { name: 'Zapnout' })
    .click();
  await dialog.getByRole('button', { name: 'Zapnout trace', exact: true }).click();
  await dialog.getByRole('button', { name: 'Simulovat příchod zprávy' }).click();
  assert.equal(await dialog.getByRole('button', { name: 'm-a001', exact: true }).count(), 0);
  await dialog.getByRole('button', { name: 'm-a002', exact: true }).click();
  await page.getByText('Invoice delivery', { exact: true }).last().waitFor();
  await page.getByRole('button', { name: 'Map document', exact: true }).click();
  await page.getByText('<invoice id="D-9002" />', { exact: true }).waitFor();
  await page
    .getByRole('tab', { name: /Zprávy/ })
    .first()
    .click();
  await page.getByRole('button', { name: /Orders to the partner · Selhalo/ }).click();
  await page.getByRole('button', { name: 'm-a001', exact: true }).waitFor();
  assert.equal(await page.getByRole('button', { name: 'm-a002', exact: true }).count(), 0);
  assert.deepEqual(errors, []);
  console.log('Verified drill-down count:', n);
} finally {
  await browser.close();
}
