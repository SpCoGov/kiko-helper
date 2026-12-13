const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require('playwright');

// 在具备 Node.js 与 Playwright 的环境下运行；优先使用本地安装的 Edge，缺失时自动回退至 Chrome 或内置 Chromium。
const web = path.resolve(__dirname, '../../main/resources/web');
const html = fs.readFileSync(path.join(web, 'index.html'), 'utf8')
  .replace(/<script\b[^>]*>[\s\S]*?<\/script>/g, '')
  .replace(/<link\b[^>]*>/g, '');

const rawAppScript = fs.readFileSync(path.join(web, 'app.js'), 'utf8');
const appScript = rawAppScript.replace(
  '  init();',
  '  window.checkChat = { state: KikoAdmin.state, renderChatDetail: KikoAdmin.renderChatDetail, loadChatDetail: KikoAdmin.loadChatDetail, loadOlderChatTurns: KikoAdmin.loadOlderChatTurns }; bindEvents();'
);
assert.notEqual(appScript, rawAppScript, 'app.js 应包含启动入口 init() 以便替换为测试挂钩');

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

(async () => {
  const browser = await launchBrowser();
  try {
    for (const viewport of [{ width: 1440, height: 1000 }, { width: 390, height: 844 }]) {
      const page = await browser.newPage({ viewport });
      // 阻断一切外部网络请求，确保管理面板静态资源完全离线自包含加载
      await page.route('**/*', route => route.abort());
      await page.setContent(html);
      for (const cssFile of ['base.css', 'app.css']) {
        await page.addStyleTag({ path: path.join(web, cssFile) });
      }
      for (const jsFile of ['core.js', 'tools.js', 'chats.js', 'panels.js']) {
        await page.addScriptTag({ path: path.join(web, jsFile) });
      }
      await page.addScriptTag({ content: appScript });

      // 切换至“所有用户对话”标签页并注入初始对话夹具
      await page.evaluate(() => {
        document.getElementById('login-view').classList.add('hidden');
        document.getElementById('app-view').classList.remove('hidden');
        document.getElementById('tab-overview').classList.add('hidden');
        document.getElementById('tab-chats').classList.remove('hidden');
        document.documentElement.classList.add('chats-viewport-locked');
        document.body.classList.add('chats-viewport-locked');
        window.makeTurn = id => ({
          id, status: 'completed', prompt: `Question ${id}`, answer: 'Long answer line\n'.repeat(60),
          createdAt: 1000, finishedAt: 2000,
          toolCalls: [{ id: id * 100, tool: 'read_blocks', status: 'completed', arguments: '{}', output: 'done' }]
        });
        window.detail = { chat: { id: 1, owner: 'test', ownerName: 'Test', turnCount: 4 },
          turns: [1, 2, 3, 4].map(makeTurn), firstTurnIndex: 0, olderTurnsCount: 0, oldestTurnId: 1 };
        checkChat.state.selectedChatId = 1;
        checkChat.renderChatDetail(detail);
        window.fetch = async () => ({ ok: true, status: 200, json: async () => structuredClone(detail) });
        window.scroller = innerWidth > 1060 ? document.getElementById('chat-detail-pane') : document.scrollingElement;
      });
      const settle = () => page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
      await settle();

      // 验证工具增量更新、新轮次追加、旧轮次高度增长与窗口全量刷新均不导致视口滚动跳动
      for (const scenario of ['tool update', 'new turn', 'older message update', 'full refresh']) {
        await page.evaluate(() => {
          const card = document.getElementById('turn-card-4');
          scroller.scrollTop += card.getBoundingClientRect().top - (scroller === document.scrollingElement ? 0 : scroller.getBoundingClientRect().top) + 400;
        });
        await settle();
        const before = await page.evaluate(() => scroller.scrollTop);
        await page.evaluate(async scenario => {
          if (scenario === 'tool update') detail.turns[3].toolCalls.push({ id: 401, tool: 'read_blocks', status: 'completed', arguments: '{}', output: 'new result' });
          if (scenario === 'new turn') { detail.turns.push(makeTurn(5)); detail.chat.turnCount++; }
          if (scenario === 'older message update') detail.turns[0].answer += 'More history\n'.repeat(15);
          if (scenario === 'full refresh') checkChat.state.firstTurnIndex = -1;
          if (scenario === 'full refresh') detail = { ...detail, turns: detail.turns.slice(1), firstTurnIndex: 1 };
          await checkChat.loadChatDetail(detail.chat.id, true);
        }, scenario);
        await settle();
        const after = await page.evaluate(() => scroller.scrollTop);
        console.log(`${viewport.width}px ${scenario}: ${before} -> ${after}`);
        assert.equal(after, before, `${scenario} 在 ${viewport.width}px 视口下必须保持滚动位置不变`);
      }
      assert.equal(await page.locator('#turn-card-5').count(), 1, '新增对话轮次正常渲染');

      // 验证向上加载更早历史轮次与切换新会话时自动回到顶部
      await page.evaluate(async () => {
        detail = { ...detail, turns: [3, 4, 5, 6].map(makeTurn), firstTurnIndex: 2, olderTurnsCount: 2, oldestTurnId: 3 };
        checkChat.renderChatDetail(detail, false);
        window.fetch = async () => ({ ok: true, status: 200, json: async () => ({
          turns: [1, 2].map(makeTurn), firstTurnIndex: 0, olderTurnsCount: 0, oldestTurnId: 1
        }) });
        await checkChat.loadOlderChatTurns(2);
      });
      assert.equal(await page.locator('.turn-card').count(), 6, '更早历史轮次可正常prepend加载');
      await page.evaluate(async () => {
        detail = { ...detail, chat: { ...detail.chat, id: 2 } };
        window.fetch = async () => ({ ok: true, status: 200, json: async () => structuredClone(detail) });
        await checkChat.loadChatDetail(2);
      });
      assert.equal(await page.locator('#chat-detail-pane').evaluate(el => el.scrollTop), 0, '切换新会话时滚动条重置到顶部');

      // 验证阶段耗时诊断表 XSS 转义、模型与工具轨迹按时间穿插排序及状态流转更新
      await page.evaluate(() => {
        const base = Date.UTC(2026, 10, 27, 1);
        detail = { chat: { id: 9, ownerName: 'Timing fixture', turnCount: 1 }, turns: [{
          ...makeTurn(9), answer: 'Timing display fixture', status: 'running',
          modelCalls: [{ id: 2, createdAt: base + 3000, model: 'model_after', status: 'completed', durationMs: 1000 },
            { id: 1, createdAt: base + 1000, model: 'model_before', status: 'completed', durationMs: 500 }],
          toolCalls: [{ id: 900, createdAt: base + 2000, tool: 'read_blocks', status: 'ok', durationMs: 25 }],
          timings: [
            { id: 'count', name: '输入 Token 计数', source: 'main', detail: '请求计数接口', startedAt: base, finishedAt: base + 300, durationMs: 300, status: 'completed' },
            { id: 'waiting', name: '模型请求', source: 'main', detail: '等待网络与服务商处理 <img src=x onerror=alert(1)>', startedAt: base + 3000, finishedAt: 0, durationMs: 45000, status: 'running' }
          ]
        }] };
        checkChat.state.selectedChatId = 9;
        window.fetch = async () => ({ ok: true, status: 200, json: async () => structuredClone(detail) });
        checkChat.renderChatDetail(detail);
      });
      await settle();
      assert.equal(await page.locator('.timing-table tbody tr').count(), 2);
      assert.equal(await page.locator('[data-timing-status="running"]').count(), 1);
      assert.equal(await page.locator('.timing-table img').count(), 0, '诊断详情文本必须进行 HTML 转义防注入');
      const order = await page.locator('#turn-trace-9 > *').allTextContents();
      assert.ok(order[0].includes('model_before') && order[1].includes('read_blocks') && order[2].includes('model_after'), '模型调用与工具调用必须按时间戳顺序交错展示');
      await page.evaluate(async () => {
        detail.turns[0].timings[1].durationMs = 46000;
        await checkChat.loadChatDetail(9, true);
      });
      assert.match(await page.locator('.trace-details > summary').textContent(), /46,000/);
      await page.locator('.timing-section').scrollIntoViewIfNeeded();
      await page.screenshot({ path: path.resolve(web, '../../../../build', `timing-${viewport.width}.png`) });
      await page.evaluate(async () => {
        detail.turns[0].timings[1].status = 'failed';
        detail.turns[0].timings[1].finishedAt = detail.turns[0].timings[1].startedAt + 46000;
        await checkChat.loadChatDetail(9, true);
      });
      assert.equal(await page.locator('[data-timing-status="running"]').count(), 0);
      assert.equal(await page.locator('[data-timing-status="failed"]').count(), 1);
      await page.close();
    }
    console.log('Chat scroll checks passed.');
  } finally {
    await browser.close();
  }
})().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
