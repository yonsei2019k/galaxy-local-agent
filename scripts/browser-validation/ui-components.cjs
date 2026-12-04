// 디자인 2.0 공용 부품 6종 미리보기(web-ui/ui-preview.html)를 Vite 개발 서버로 띄우고 Chromium으로 찍는다.
// 사용: node ui-components.cjs [출력 폴더]  (기본: .local/sdd/2026-12-05-design-v2/shots/phase1)
// 폭 360·393·412에서 전체 페이지와 아래 시트를 열어 찍고, 움직임 줄이기 설정으로 한 번 더 찍는다.
const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { chromium } = require('playwright');

const repo = path.resolve(__dirname, '..', '..');
const webUi = path.join(repo, 'web-ui');
const out = path.resolve(process.argv[2] || path.join(repo, '.local', 'sdd', '2026-12-05-design-v2', 'shots', 'phase1'));

(async () => {
  fs.mkdirSync(out, { recursive: true });
  const vite = await import(pathToFileURL(path.join(webUi, 'node_modules', 'vite', 'dist', 'node', 'index.js')).href);
  const server = await vite.createServer({ root: webUi, configFile: false, logLevel: 'error', server: { host: '127.0.0.1', port: 0 } });
  await server.listen();
  const base = server.resolvedUrls.local[0];
  const browser = await chromium.launch({ headless: true, ...(process.env.CHAT_VISUAL_CHANNEL ? { channel: process.env.CHAT_VISUAL_CHANNEL } : {}) });
  const written = [];
  try {
    for (const reducedMotion of ['no-preference', 'reduce']) {
      for (const width of [360, 393, 412]) {
        const page = await browser.newPage({ viewport: { width, height: 860 }, deviceScaleFactor: 2, reducedMotion });
        const errors = [];
        page.on('pageerror', err => errors.push(String(err)));
        page.on('console', msg => { if (msg.type() === 'error') errors.push(msg.text()); });
        await page.goto(new URL('ui-preview.html', base).href);
        await page.waitForSelector('.zu-preview');
        await page.evaluate(() => document.fonts.ready);
        const suffix = `${width}${reducedMotion === 'reduce' ? '-reduced' : ''}`;
        const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
        if (overflow > 0) errors.push(`horizontal overflow ${overflow}px`);
        const full = path.join(out, `components-${suffix}.png`);
        await page.screenshot({ path: full, fullPage: true });
        written.push(full);
        await page.getByRole('button', { name: '아래 시트 열기' }).click();
        await page.waitForSelector('dialog.zu-sheet[open] .zu-row');
        await page.waitForTimeout(reducedMotion === 'reduce' ? 50 : 400);
        const sheet = path.join(out, `sheet-${suffix}.png`);
        await page.screenshot({ path: sheet });
        written.push(sheet);
        // Touch targets: every button is at least 44px tall on the web (48 in the tokens). Small pills are drawn
        // 36 high and extend their hit area with a ::after layer above and below.
        const small = await page.evaluate(() => [...document.querySelectorAll('button')]
          .map(b => {
            const extra = b.classList.contains('zu-pill--small') ? -2 * parseFloat(getComputedStyle(b, '::after').top || '0') : 0;
            return { text: b.textContent || b.getAttribute('aria-label'), h: b.getBoundingClientRect().height + extra };
          })
          .filter(b => b.h > 0 && b.h < 44));
        if (small.length) errors.push(`small touch targets: ${JSON.stringify(small)}`);
        if (errors.length) throw new Error(`${suffix}: ${errors.join('; ')}`);
        await page.close();
      }
    }
  } finally {
    await browser.close();
    await server.close();
  }
  for (const file of written) console.log('wrote', path.relative(repo, file));
})().catch(err => { console.error(err); process.exit(1); });
