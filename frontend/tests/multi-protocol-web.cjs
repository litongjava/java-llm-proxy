// Run after packaging. Unlike the IPC fixture, use the JAR's web console and real config API.
const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { once } = require('node:events');
const fs = require('node:fs');
const net = require('node:net');
const http = require('node:http');
const path = require('node:path');
const { setTimeout: delay } = require('node:timers/promises');

const root = path.resolve(__dirname, '../..');
const jar = process.env.PROXY_JAR || path.join(root, 'target/java-llm-proxy-1.0.0.jar');

async function exercise(browser, url, locale, upstream) {
  const page = await browser.newPage();
  page.setDefaultTimeout(5000);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.addInitScript(lang => localStorage.setItem('easy-cli-proxy-api.locale', lang), locale);
  await page.goto(url);
  assert.equal(await page.evaluate(() => window.isSecureContext), false);
  await page.locator('input[type=password]').fill('web-test-admin');
  await page.locator('button[type=submit]').click();
  const openTab = async () => {
    await page.getByText(locale === 'en' ? 'API Access' : 'API 接入', { exact: true }).first().click();
    await page.locator('.provider-category-panel button').filter({ hasText: 'Multi-Protocol' }).click();
  };
  const dialog = page.locator('.api-provider-dialog');
  const add = async container => {
    await page.locator(container).getByRole('button', { name: locale === 'en' ? 'Add API Key' : '添加 API Key' }).click();
    assert.deepEqual(errors, []);
    await dialog.locator('.multi-protocol-fields').waitFor();
    assert.equal(await dialog.locator('.provider-group-key').count(), 1);
  };
  const close = () => dialog.locator('.config-dialog-heading button').click();
  const save = () => dialog.locator('button[type=submit]').click();
  const name = dialog.locator('.provider-dialog-basic-grid input').first();
  const row = page.locator('.real-provider-row');
  const alert = page.getByRole('alert');
  await openTab();
  await add('.api-access-heading-tools');
  await close();
  await add('.management-empty');
  await save();
  await alert.filter({ hasText: /service name|服务名称/ }).waitFor();
  await name.fill('Example');
  await save();
  await alert.filter({ hasText: /key/i }).waitFor();
  await dialog.locator('.provider-group-key button.danger').click();
  await save();
  await alert.filter({ hasText: /API key|密钥/i }).waitFor();
  await dialog.locator('.provider-group-heading button').click();
  await dialog.locator('input[type=password]').fill('dummy-key');
  await save();
  await alert.filter({ hasText: /default conversion protocol|默认转换协议/ }).waitFor();
  await dialog.getByLabel('OpenAI Responses', { exact: true }).check();
  await save();
  await alert.filter({ hasText: /Base URL/ }).waitFor();
  await dialog.getByLabel('OpenAI Responses Base URL', { exact: true }).fill(upstream);
  const transport = dialog.locator('select[aria-label*="Responses"]');
  const showAdvanced = async () => {
    if (!(await transport.isVisible())) await dialog.locator('.provider-advanced-settings > summary').click();
  };
  await showAdvanced();
  assert.equal(await transport.inputValue(), 'auto');
  await transport.selectOption('http');
  if (locale === 'en') {
    await transport.scrollIntoViewIfNeeded();
    await page.screenshot({ path: path.join(root, 'temp/responses-group.png') });
  }
  const configPath = '**/config/api-keys/multi-protocol';
  const failWrite = route => route.request().method() === 'POST'
    ? route.fulfill({ status: 500, json: { error: 'Test write rejected' } }) : route.continue();
  await page.route(configPath, failWrite);
  await save();
  await alert.filter({ hasText: 'Test write rejected' }).waitFor();
  assert.equal(await name.inputValue(), 'Example');
  await page.unroute(configPath, failWrite);
  await save();
  await row.filter({ hasText: 'Example' }).waitFor();
  await page.reload();
  await openTab();
  await row.filter({ hasText: 'Example' }).waitFor();
  assert.equal(await page.locator('.management-empty').count(), 0);
  await add('.api-access-heading-tools');
  await close();
  await row.locator('.provider-row-actions button.quiet').click();
  assert.equal(await transport.inputValue(), 'http');
  if (locale === 'en') {
    await close();
    // Only the browser resends. The HTTP record should carry the refusal diagnostic.
    const id = await page.evaluate(async () => {
      const socket = new WebSocket(`ws://${location.host}/v1/responses?key=web-test-client`);
      const request = { model: 'ui-test', input: 'Hello' };
      const failure = await new Promise((resolve, reject) => {
        socket.onopen = () => socket.send(JSON.stringify({ ...request, type: 'response.create' }));
        socket.onmessage = event => resolve(JSON.parse(event.data));
        socket.onerror = () => reject(new Error('Upgrade failed'));
      });
      socket.close();
      if (failure.error?.reason !== 'configured_http') throw new Error(JSON.stringify(failure));
      const response = await fetch('/v1/responses', { method: 'POST', body: JSON.stringify(request),
        headers: { 'Content-Type': 'application/json', Authorization: 'Bearer web-test-client',
          'X-LLM-Proxy-Fallback-Id': failure.error.fallback_id } });
      if (!response.ok) throw new Error(`POST ${response.status}`);
      return response.headers.get('x-request-id');
    });
    await page.getByText('Usage', { exact: true }).first().click();
    await page.getByText('Request Details', { exact: true }).first().click();
    await page.locator(`[aria-label="Request Detail: ${id}"]`).click();
    await page.locator('.proxy-request-dialog p').filter({ hasText: 'Client: http → Upstream: http · HTTP fallback: configured_http' }).waitFor();
    await page.screenshot({ path: path.join(root, 'temp/responses-detail.png') });
    await page.keyboard.press('Escape');
    await openTab();
    await row.locator('.provider-row-actions button.quiet').click();
  }
  await showAdvanced();
  await transport.selectOption('auto');
  await name.fill('Updated');
  await save();
  await row.filter({ hasText: 'Updated' }).waitFor();
  await row.locator('.provider-row-actions button.danger').click();
  await page.getByRole('button', { name: locale === 'en' ? 'Delete' : '删除', exact: true }).last().click();
  await page.locator('.management-empty').waitFor();
  assert.deepEqual(errors, []);
  await page.close();
  console.log(`PASS ${locale}: HTTP Add, validation, failed write, save, reload, edit, delete`);
}

(async () => {
  const listener = net.createServer().listen(0, '127.0.0.1');
  await once(listener, 'listening');
  const { port } = listener.address();
  listener.close();
  await once(listener, 'close');
  fs.mkdirSync(path.join(root, 'temp'), { recursive: true });
  const dir = fs.mkdtempSync(path.join(root, 'temp/multi-web-'));
  const proxy = spawn('java', ['-jar', path.resolve(jar), '--server.address=127.0.0.1', `--server.port=${port}`,
    `--proxy.data-dir=${dir}/data`, `--proxy.auth-dir=${dir}/auth`, `--proxy.config=${dir}/config.yaml`,
    '--proxy.management-token=web-test-admin', '--proxy.api-key=web-test-client'], { cwd: dir, stdio: 'ignore' });
  let browser;
  const upstream = http.createServer((req, res) => {
    req.resume();
    res.writeHead(200, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ id: 'ui-response', object: 'response', output: [], status: 'completed' }));
  }).listen(0, '127.0.0.1');
  await once(upstream, 'listening');
  try {
    for (let i = 0; i < 100; i++) {
      assert.equal(proxy.exitCode, null, `Could not start ${jar}`);
      if (await fetch(`http://127.0.0.1:${port}/`).then(r => r.ok, () => false)) break;
      await delay(100);
    }
    // Chromium treats localhost as secure even over HTTP. Use a real insecure origin, not a crypto stub.
    browser = await chromium.launch({ executablePath: process.env.CHROME_PATH,
      args: ['--host-resolver-rules=MAP proxy.test 127.0.0.1', '--no-proxy-server'] });
    for (const locale of ['en', 'zh-CN']) await exercise(browser, `http://proxy.test:${port}/`, locale,
      `http://127.0.0.1:${upstream.address().port}/v1`);
  } finally {
    upstream.close();
    await browser?.close();
    if (proxy.exitCode === null && proxy.kill()) await once(proxy, 'exit');
    fs.rmSync(dir, { recursive: true, force: true });
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
