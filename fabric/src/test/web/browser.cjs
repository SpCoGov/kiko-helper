const { chromium } = require('playwright');

/**
 * 依次尝试本地 Edge、Chrome 与 Playwright 默认 Chromium 启动无头浏览器。
 */
async function launchBrowser() {
  for (const options of [
    { channel: 'msedge', headless: true },
    { channel: 'chrome', headless: true },
    { headless: true }
  ]) {
    try {
      return await chromium.launch(options);
    } catch (_) {
      // 当前浏览器通道不可用时继续尝试回退通道
    }
  }
  throw new Error('未找到可用的 Edge、Chrome 或 Chromium 无头浏览器');
}

module.exports = { launchBrowser };
