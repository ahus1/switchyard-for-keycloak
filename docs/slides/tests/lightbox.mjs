import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { extname, resolve, sep } from 'node:path';
import { chromium } from 'playwright-chromium';

const override = process.argv.includes('--override');
const absolute = override || process.argv.includes('--absolute');
const prefix = absolute ? '/slides/conference/' : '/deck/';
const root = resolve(import.meta.dirname, `../dist/conference${override ? '-override' : absolute ? '-absolute' : ''}`);
const mime = {
  '.css': 'text/css',
  '.html': 'text/html',
  '.js': 'text/javascript',
  '.json': 'application/json',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
  '.webp': 'image/webp',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
};
const server = createServer(async (request, response) => {
  try {
    const path = decodeURIComponent(new URL(request.url, 'http://localhost').pathname);
    if (!path.startsWith(prefix)) {
      response.writeHead(404).end();
      return;
    }
    const relative = path.slice(prefix.length);
    const file = resolve(root, !relative || !extname(relative) ? 'index.html' : relative);
    if (!file.startsWith(`${root}${sep}`)) {
      response.writeHead(403).end();
      return;
    }
    const content = await readFile(file);
    response.writeHead(200, { 'Content-Type': mime[extname(file)] ?? 'application/octet-stream' }).end(content);
  } catch {
    response.writeHead(404).end();
  }
});

await new Promise((resolveListen, reject) => {
  server.once('error', reject);
  server.listen(0, '127.0.0.1', resolveListen);
});
const base = `http://127.0.0.1:${server.address().port}${prefix}`;
const slideUrl = no => `${base}${!absolute || override ? '#/' : ''}${no}`;
let browser;
try {
  browser = await chromium.launch();
  const context = await browser.newContext({ viewport: { width: 1280, height: 720 }, colorScheme: 'light', hasTouch: true });
  await context.route('**/*', route =>
    new URL(route.request().url()).origin === new URL(base).origin ? route.continue() : route.abort());
  const page = await context.newPage();
  await page.addInitScript(() => localStorage.setItem('slidev-wake-lock', 'false'));
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));

  await page.goto(base);
  const pairedImage = page.locator('[data-screenshot-src="screenshots/status-preparation.webp"]').first();
  const bareImage = page.locator('[data-screenshot-src="screenshots/replication-lag.webp"]').first();
  await pairedImage.waitFor({ state: 'attached', timeout: 15000 });
  await bareImage.waitFor({ state: 'attached', timeout: 15000 });
  const pairedSlide = await pairedImage.evaluate(element => element.closest('.slidev-page').dataset.slidevNo);
  const bareSlide = await bareImage.evaluate(element => element.closest('.slidev-page').dataset.slidevNo);

  await page.goto(slideUrl(pairedSlide));
  await page.reload();
  const trigger = page.locator('#slide-content .slidev-page:visible .sy-screenshot-trigger').first();
  await trigger.waitFor({ state: 'visible' });
  const initialUrl = page.url();
  const triggerAlt = await trigger.getAttribute('data-screenshot-alt');
  await trigger.click();
  const dialog = page.getByRole('dialog', { name: 'Screenshot viewer' });
  const image = dialog.locator('img');
  await dialog.waitFor({ state: 'visible' });
  assert.equal(page.url(), initialUrl);
  assert.equal(await image.getAttribute('alt'), triggerAlt);
  assert.match(await image.getAttribute('src'), /status-preparation-light\.webp$/);
  await image.evaluate(async element => { await element.decode(); });
  const dimensions = await image.evaluate(element => ({
    width: element.clientWidth,
    height: element.clientHeight,
    naturalWidth: element.naturalWidth,
    naturalHeight: element.naturalHeight,
  }));
  assert.ok(dimensions.width <= 1280 && dimensions.height <= 720);
  assert.ok(Math.abs(dimensions.width / dimensions.height - dimensions.naturalWidth / dimensions.naturalHeight) < 0.01);
  assert.equal(await dialog.getByRole('button').count(), 0);

  await page.keyboard.press('ArrowLeft');
  assert.match(await image.getAttribute('src'), /status-preparation-light\.webp$/);
  await page.keyboard.press('ArrowRight');
  assert.match(await image.getAttribute('src'), /status-preflight-passed-light\.webp$/);
  await page.keyboard.press('ArrowRight');
  assert.match(await image.getAttribute('src'), /status-preflight-passed-light\.webp$/);
  await page.keyboard.press('ArrowLeft');
  assert.match(await image.getAttribute('src'), /status-preparation-light\.webp$/);
  assert.equal(page.url(), initialUrl);

  await page.evaluate(() => document.querySelector('[title="Switch to dark mode theme"]').click());
  await page.waitForFunction(() => document.querySelector('.sy-lightbox-image')?.getAttribute('src')?.endsWith('-dark.webp'));
  assert.equal(await image.getAttribute('alt'), triggerAlt);
  await page.evaluate(() => document.querySelector('[title="Switch to light mode theme"]').click());
  await page.waitForFunction(() => document.querySelector('.sy-lightbox-image')?.getAttribute('src')?.endsWith('-light.webp'));

  await page.keyboard.press('Escape');
  await dialog.waitFor({ state: 'detached' });
  assert.equal(await trigger.evaluate(element => document.activeElement === element), true);
  assert.equal(page.url(), initialUrl);

  await trigger.press('Enter');
  await dialog.waitFor({ state: 'visible' });
  await page.keyboard.press('Tab');
  assert.ok(await dialog.evaluate(element => element.contains(document.activeElement) || document.activeElement === document.body));
  await page.keyboard.press('Escape');
  await dialog.waitFor({ state: 'detached' });
  await trigger.click();
  await dialog.waitFor({ state: 'visible' });
  await image.click();
  await dialog.waitFor({ state: 'detached' });
  assert.equal(await trigger.evaluate(element => document.activeElement === element), true);
  await trigger.click();
  await dialog.waitFor({ state: 'visible' });
  await page.mouse.click(2, 2);
  await dialog.waitFor({ state: 'detached' });
  assert.equal(await trigger.evaluate(element => document.activeElement === element), true);
  await page.keyboard.press('ArrowRight');
  await page.waitForURL(url => url.toString() !== initialUrl, { timeout: 3000 });

  await page.goto(slideUrl(pairedSlide));
  await trigger.waitFor({ state: 'visible' });
  await trigger.tap();
  await dialog.waitFor({ state: 'visible' });
  await image.tap();
  await dialog.waitFor({ state: 'detached' });
  assert.equal(page.url(), initialUrl);
  await page.keyboard.press('ArrowLeft');
  await page.waitForURL(url => url.toString() !== initialUrl, { timeout: 3000 });

  await page.goto(slideUrl(bareSlide));
  const bare = page.locator('#slide-content .slidev-page:visible [data-screenshot-src="screenshots/replication-lag.webp"]').first();
  await bare.click();
  await dialog.waitFor({ state: 'visible' });
  assert.match(await image.getAttribute('src'), /replication-lag-light\.webp$/);
  await page.keyboard.press('ArrowRight');
  await page.keyboard.press('ArrowLeft');
  assert.match(await image.getAttribute('src'), /replication-lag-light\.webp$/);
  await page.keyboard.press('Escape');
  await dialog.waitFor({ state: 'detached' });

  await page.goto(`${base}?print=true`);
  await page.locator('img.sy-screenshot').first().waitFor({ state: 'attached' });
  assert.equal(await page.locator('.sy-screenshot-trigger').count(), 0);
  assert.equal(await page.locator('dialog.sy-lightbox').count(), 0);
  assert.ok(await page.locator('img.sy-screenshot').count() >= 2);
  assert.deepEqual(errors, []);
  await context.close();
  console.log(`Screenshot lightbox browser checks passed (${override ? 'explicit router mode' : absolute ? 'absolute' : 'relative'} base).`);
} finally {
  await browser?.close();
  await new Promise(resolveClose => server.close(resolveClose));
}
