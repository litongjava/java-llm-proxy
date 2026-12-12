const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const assert = require('node:assert/strict');
const path = require('node:path');

(async () => {
  const { createServer } = await import('vite');
  const server = await createServer({ root: path.resolve(__dirname, '..'), configFile: false,
    esbuild: { jsx: 'automatic' }, server: { host: '127.0.0.1', port: 0 } });
  await server.listen();
  const browser = await chromium.launch();
  try {
    const url = server.resolvedUrls.local[0] + 'tests/fixtures/request-media.html';
    const page = await browser.newPage({ viewport: { width: 1340, height: 920 } });
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    await page.goto(url);
    const notice = page.getByText(/Inline media was omitted/);
    await notice.waitFor();
    const body = page.locator('#proxy-section-request-body');
    await body.getByRole('button', { name: 'Copy' }).click();
    assert.match(await page.evaluate(() => window.copied), /media omitted: audio\/wav, 256104 base64 chars/);
    await page.getByRole('button', { name: 'Format', exact: true }).click();
    await page.locator('.proxy-formatted-content code').waitFor();
    assert.match(await page.locator('#proxy-section-formatted-prompt').innerText(), /audio\/wav.*[\s\S]*Read complete/);
    assert.equal(await page.locator('audio,video,iframe,img').count(), 0);
    if (process.env.MEDIA_SCREENSHOT) await page.screenshot({ path: process.env.MEDIA_SCREENSHOT });
    await page.goto(url + '?plain');
    await body.getByText(/Hello/).waitFor();
    assert.equal(await notice.count(), 0);
    assert.deepEqual(errors, []);
    console.log('PASS: media log notice, copy, formatted tool result, no embedded media and plain request');
  } finally { await browser.close(); await server.close(); }
})().catch(error => { console.error(error); process.exit(1); });
