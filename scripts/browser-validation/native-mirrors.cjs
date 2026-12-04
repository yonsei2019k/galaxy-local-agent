// 디자인 2.0 3단계: 네이티브(Compose) 화면을 같은 공용 부품으로 그린 웹 거울(web-ui/ui-preview.html?screen=...)을 찍는다.
// 보관함·할 수 있는 일·설정·개인정보와 권한·나의 집순이. 기기 사진이 아니다. 실기 사진은 따로 필요하다.
// 사용: node native-mirrors.cjs [출력 폴더]  (기본: .local/sdd/2026-12-05-design-v2/shots/phase3)
// 폭 360·393·412, 일반과 움직임 줄이기. 가로 넘침, 44px보다 작은 버튼, 줄 맨 앞이 아닌 점토 아이콘, 줄 안의 선 아이콘을 실패로 본다.
const fs = require('node:fs');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const { chromium } = require('playwright');

const repo = path.resolve(__dirname, '..', '..');
const webUi = path.join(repo, 'web-ui');
const out = path.resolve(process.argv[2] || path.join(repo, '.local', 'sdd', '2026-12-05-design-v2', 'shots', 'phase3'));
const screens = ['archive', 'capabilities', 'settings', 'privacy', 'me'];

(async () => {
  fs.mkdirSync(out, { recursive: true });
  const vite = await import(pathToFileURL(path.join(webUi, 'node_modules', 'vite', 'dist', 'node', 'index.js')).href);
  const server = await vite.createServer({ root: webUi, configFile: false, logLevel: 'error', server: { host: '127.0.0.1', port: 0 } });
  await server.listen();
  const base = server.resolvedUrls.local[0];
  const browser = await chromium.launch({ headless: true, ...(process.env.CHAT_VISUAL_CHANNEL ? { channel: process.env.CHAT_VISUAL_CHANNEL } : {}) });
  const failures = [];
  let shots = 0;
  try {
    for (const reducedMotion of ['no-preference', 'reduce']) {
      for (const [width, height] of [[360, 800], [393, 852], [412, 915]]) {
        for (const screen of screens) {
          const page = await browser.newPage({ viewport: { width, height }, deviceScaleFactor: 2, reducedMotion });
          const errors = [];
          page.on('pageerror', err => errors.push(String(err)));
          await page.goto(new URL(`ui-preview.html?screen=${screen}`, base).href);
          await page.waitForSelector('[data-mirror]');
          await page.evaluate(async () => {
            await document.fonts.ready;
            for (const animation of document.getAnimations()) { try { animation.finish(); } catch { animation.pause(); } }
          });
          const report = await page.evaluate(() => {
            const problems = [];
            const overflow = document.documentElement.scrollWidth - document.documentElement.clientWidth;
            if (overflow > 0) problems.push(`horizontal overflow ${overflow}px`);
            for (const b of document.querySelectorAll('button')) {
              const small = b.matches('.zu-pill--small, .zu-mirror-segment') ? 48 : b.getBoundingClientRect().height;
              if (small > 0 && small < 44) problems.push(`small button ${b.textContent || b.getAttribute('aria-label')}`);
            }
            for (const clay of document.querySelectorAll('[data-clay]')) {
              const row = clay.parentElement;
              if (!row?.classList.contains('zu-row') || row.firstElementChild !== clay) problems.push(`clay not leading: ${clay.getAttribute('data-clay')}`);
            }
            for (const icon of document.querySelectorAll('.zu-row [data-icon]')) {
              if (!icon.closest('.zu-row-chevron')) problems.push(`line icon in a row: ${icon.getAttribute('data-icon')}`);
            }
            return problems;
          });
          errors.push(...report);
          const name = `phase3-${screen}-${width}${reducedMotion === 'reduce' ? '-reduced' : ''}.png`;
          await page.screenshot({ path: path.join(out, name), fullPage: true });
          shots++;
          if (errors.length) failures.push(`${name}: ${errors.join('; ')}`);
          await page.close();
        }
      }
    }
  } finally {
    await browser.close();
    await server.close();
  }
  console.log(`native mirrors: ${shots} shots in ${path.relative(repo, out)}, ${failures.length} failures`);
  if (failures.length) { console.error(failures.join('\n')); process.exit(1); }
})().catch(err => { console.error(err); process.exit(1); });
