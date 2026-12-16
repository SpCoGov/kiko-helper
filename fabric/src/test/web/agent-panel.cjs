const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const { createInterface } = require('node:readline');
const { once } = require('node:events');
const { launchBrowser } = require('./browser.cjs');

async function withFixture(check) {
  const proc = spawn(process.env.KIKO_TEST_JAVA, ['-ea', '--enable-native-access=ALL-UNNAMED',
    '-cp', process.env.KIKO_TEST_CP, 'top.spco.kiko.session.AgentPanelFixture'],
    { windowsHide: true, stdio: ['pipe', 'pipe', 'inherit'] });
  const exited = once(proc, 'close');
  const lines = createInterface({ input: proc.stdout });
  const watchdog = setTimeout(() => proc.kill(), 90000);
  try {
    let endpoint;
    for await (const line of lines) {
      const match = /^READY (\d+) (\S+)$/.exec(line);
      if (match) {
        endpoint = { url: 'http://127.0.0.1:' + match[1], login: match[2] };
        break;
      }
    }
    assert(endpoint, '未能启动本地测试面板');
    const browser = await launchBrowser();
    try {
      for (const width of [1280, 390]) await check(browser, endpoint, width);
    } finally {
      await browser.close();
    }
    proc.stdin.end();
    const [code] = await exited;
    assert.equal(code, 0, '面板提交后的服务端回归断言失败');
  } finally {
    if (proc.exitCode === null && !proc.killed) proc.kill();
    clearTimeout(watchdog);
    lines.close();
  }
}

async function submit(page, action) {
  const [reply] = await Promise.all([
    page.waitForResponse(r => r.url().endsWith('/api/agent') && r.request().postDataJSON()?.action === action),
    page.locator('#agent-editor .btn-primary').click()
  ]);
  return { status: reply.status(), body: await reply.json() };
}

async function search(page, title) {
  await page.locator('#agent-q').fill(title);
  await page.locator('#agent-search .btn-secondary').click();
  await page.locator('#agent-detail h2').filter({hasText:title}).waitFor();
}

withFixture(async (browser, endpoint, width) => {
  const errors = [];
  async function open() {
    const page = await browser.newPage({viewport:{width,height:940}});
    page.setDefaultTimeout(7000);
    page.on('pageerror', e => errors.push(e.message));
    await page.goto(endpoint.url);
    await page.fill('#login-token', endpoint.login);
    await page.press('#login-token', 'Enter');
    await page.click('[data-tab=agent]');
    await search(page, '父计划-' + width);
    return page;
  }
  const page = await open();
  const other = await open();
  const detail = page.locator('#agent-detail');
  const form = page.locator('#agent-editor');

  // 另一页更新子任务后，父计划即使处于暂停状态也不能覆盖新版本。
  await detail.locator('[data-act=plan]').click();
  await other.locator('#agent-detail [data-relative]').first().click();
  await other.getByRole('heading', {name:'东站送货', exact:true}).waitFor();
  await other.locator('[data-act=edit]').click();
  await other.fill('#agent-editor [name=goal]', '送128个玻璃');
  const edit = await submit(other, 'edit');
  assert.equal(edit.body.goal, '送128个玻璃');
  await form.locator('[data-add-node]').click();
  const added = form.locator('.flow-node').last();
  for (const [name,value] of Object.entries({key:'extra',title:'补货',goal:'另送木材',acceptance:'盘点'}))
    await added.locator('[data-field=' + name + ']').fill(value);
  const stale = await submit(page,'plan');
  assert.equal(stale.status,409);
  await form.locator('#agent-error').waitFor();
  assert.equal(await added.locator('[data-field=goal]').inputValue(),'另送木材');
  await form.locator('#agent-close').click();
  await other.close();

  // 夹具经过两秒但只推进 21 tick。面板刷新和修改优先级都应保留原目标游戏刻。
  await search(page,'倒计时-' + width);
  const countdown=detail.locator('.agent-wake [data-game-due]');
  await countdown.waitFor();
  assert.equal(await countdown.textContent(),'剩余 71979 tick（3598.95 游戏秒）');
  assert.equal(await detail.locator('[data-due]').count(),0);
  await page.evaluate(()=>window.KikoAdmin.loadAgent(true));
  assert.equal(await countdown.textContent(),'剩余 71979 tick（3598.95 游戏秒）');
  await detail.locator('[data-act=edit]').click();
  await form.locator('[name=priority]').selectOption('2');
  const timer = await submit(page,'edit');
  assert.equal(timer.status,200);
  assert.equal(timer.body.state,'waiting');
  assert.equal(timer.body.wake,0);
  assert.equal(timer.body.wake_tick - timer.body.game_tick,71979);

  // 改目标时明确做出决定。无确认、规则未改变、规则正确更新三种情形。
  await search(page,'交付任务-' + width);
  await detail.locator('[data-act=edit]').click();
  await form.locator('[name=goal]').fill('西站补到 640 个玻璃');
  await form.locator('[name=acceptance]').fill('西站箱内达到 640');
  const select = form.locator('[name=check_policy]');
  await select.waitFor();
  assert(await form.locator('.flow-policy').isVisible());
  assert(!await form.evaluate(f => f.checkValidity()));
  await select.selectOption('replace');
  await form.locator('.btn-primary').click();
  await form.locator('#agent-error').waitFor();
  assert((await form.locator('#agent-error').innerText()).includes('更新'));
  await form.locator('[data-field=x]').fill('20');
  await form.locator('[data-field=value]').fill('640');
  const changed = await submit(page,'edit');
  assert.equal(changed.status,200);
  assert.equal(changed.body.checks[0].x,20);
  assert.equal(changed.body.checks[0].value,640);
  await detail.getByText('西站箱内达到 640',{exact:true}).first().waitFor();
  await detail.locator('[data-act=verify]').click();
  assert.equal((await submit(page,'verify')).body.state,'verifying');

  await page.click('[data-board=memories]');
  await detail.locator('h2').waitFor();
  await page.click('#agent-new');
  await form.locator('[name=scope]').selectOption('world');
  await form.locator('[name=topic]').fill('惯用交付箱-'+width);
  await form.locator('[name=content]').fill('东站');
  assert.equal((await submit(page,'remember')).body.expires,0);

  await page.click('[data-board=questions]');
  await detail.locator('[data-act=answer]').click();
  assert.equal(await form.locator('[name=choice]:checked').count(),0);
  await form.locator('[name=answer]').fill('1 组');
  const answer = await submit(page,'answer');
  assert.equal(answer.body.questions[0].answer,'1 组');
  await form.waitFor({state:'hidden'});
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  await page.click('[data-tab=config]');
  const onDemand = page.locator('#cfg-fields [data-key=task_only_online] input');
  await onDemand.waitFor();
  assert.equal(await onDemand.isChecked(), false);
  assert.equal(await page.locator('[data-key=autostop],[data-key=auto_stop]').count(), 0);
  for (const enabled of [true, false]) {
    await onDemand.setChecked(enabled);
    const [reply] = await Promise.all([
      page.waitForResponse(r => r.url().endsWith('/api/config/service') && r.request().method() === 'POST'),
      page.click('#cfg-save')
    ]);
    assert.equal(reply.status(), 200);
    assert.deepEqual(reply.request().postDataJSON().values, {task_only_online:enabled});
    assert.equal((await reply.json()).values.task_only_online, enabled);
    await page.waitForFunction(() => document.querySelector('#cfg-save').disabled && !document.querySelector('#cfg-fields').inert);
    await Promise.all([
      page.waitForResponse(r => r.url().endsWith('/api/config/service') && r.request().method() === 'GET'),
      page.click('#cfg-reload')
    ]);
    await page.waitForFunction(() => !document.querySelector('#cfg-fields').inert);
    assert.equal(await onDemand.isChecked(), enabled);
    assert(await page.locator('#cfg-fields [data-key=enabled] input').isChecked());
    assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  }
  console.log('PASS · ' + width + 'px · 按需上线开关保存、重读和还原');
  assert.deepEqual(errors,[]);
  await page.close();
  console.log('PASS · ' + width + 'px · 跨页冲突、保持唤醒时间、验收变更、过期记忆、数字自定义回答');
}).catch(error => {console.error(error);process.exitCode=1;});
