const { chromium } = require(process.env.PLAYWRIGHT_MODULE || 'playwright');
const assert = require('node:assert/strict');

// Use the production Web UI (vite preview or the JAR), never a real OAuth session.
const base = new URL(process.env.OAUTH_COPY_TEST_BASE_URL || 'http://127.0.0.1:8318');
const url = 'https://example.invalid/authorize?scope=a%2Fb&state=test&challenge=' + 'x'.repeat(500);

(async () => {
  const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH, headless: true });
  try {
    const page = await browser.newPage();
    page.setDefaultTimeout(8000);
    await page.addInitScript(() => {
      localStorage.setItem('easy-cli-proxy-api.locale', 'en');
      localStorage.setItem('cpa-gui.web-token.v1', 'fixture');
    });
    await page.route('**/*', route => {
      const { origin, pathname } = new URL(route.request().url());
      if (origin !== base.origin) return route.abort();
      if (!/^\/(api|v8)\//.test(pathname)) return route.continue();
      const data = pathname === '/v8/management/oauth/auth-url'
        ? { url, state: 'test', flow: 'authorization_code' }
        : { files: [], running: true, status: 'wait' };
      return route.fulfill({ json: { ok: true, data } });
    });
    await page.goto(base.href);
    await page.getByRole('button', { name: 'OAuth', exact: true }).click();
    const card = page.locator('.oauth-card').filter({ hasText: 'Antigravity OAuth' });
    await card.getByRole('button', { name: 'Sign In', exact: true }).click();
    const copy = card.getByRole('button', { name: 'Copy Link', exact: true });
    const input = card.getByRole('textbox');
    const notice = page.locator('.action-feedback-message');
    const checkPaste = async () => {
      await input.fill('');
      await input.press('ControlOrMeta+v');
      assert.equal(await input.inputValue(), url);
    };

    // LAN HTTP has no Clipboard API. Simulate its absence when testing on localhost.
    await page.evaluate(() => {
      if (isSecureContext) Object.defineProperty(navigator, 'clipboard', { configurable: true, value: undefined });
    });
    await copy.click();
    assert.equal(await notice.innerText(), 'Sign-in link copied');
    await checkPaste();

    await page.evaluate(() => {
      Object.defineProperty(navigator, 'clipboard', { configurable: true, value: {
        writeText: async () => { throw new DOMException('Denied', 'NotAllowedError'); },
      } });
      window.addEventListener('copy', event => { window.copied = event.clipboardData.getData('text/plain'); }, { once: true });
    });
    await copy.click();
    assert.equal(await page.evaluate(() => window.copied), url);

    await page.evaluate(() => { document.execCommand = () => false; });
    await copy.click();
    await notice.filter({ hasText: 'Ctrl+C' }).waitFor();
    assert.equal(await page.evaluate(() => getSelection().toString()), url);
    await page.keyboard.press('ControlOrMeta+c');
    await checkPaste();

    await page.evaluate(() => { navigator.clipboard.writeText = async text => { window.nativeCopy = text; }; });
    await copy.click();
    await notice.filter({ hasText: 'Sign-in link copied' }).waitFor();
    assert.equal(await page.evaluate(() => window.nativeCopy), url);
    console.log('OAuth Copy Link passed: missing API, denied permission, manual selection and native write.');
  } finally {
    await browser.close();
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
