// 浏览器冒烟测试：把主要流程点一遍，全程不许有控制台报错 / 页面异常，关键画面截图到 tests/.out/。
// 先起站：.venv/bin/python tests/ui/serve.py 5093 &（同一个 JWT 密钥，自己签 cookie 进门；验证码只有 login() 那一步走）
// 跑：NODE_PATH=<装了 playwright 的 node_modules> CHROME_PATH=<chrome-headless-shell> node tests/ui/smoke.js
// 每次要新起一个 serve.py（用的是空库）。
const {chromium} = require('playwright');
const assert = require('assert');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const BASE = process.env.BASE || 'http://127.0.0.1:5093';
const SECRET = process.env.JWT_SECRET || 'u'.repeat(48);
const OUT = path.join(__dirname, '..', '.out');
const ADMIN = '999999999';

const b64 = o => Buffer.from(JSON.stringify(o)).toString('base64url');
function jwt(sub) {
  const now = Math.floor(Date.now() / 1000);
  const h = b64({alg: 'HS256', typ: 'JWT'});
  const p = b64({tg: sub, iat: now, exp: now + 3600});
  return `${h}.${p}.${crypto.createHmac('sha256', SECRET).update(`${h}.${p}`).digest('base64url')}`;
}

const errors = [];
function watch(page, tag) {
  page.on('console', m => { if (m.type() === 'error') errors.push(`[${tag}] console: ${m.text()}`); });
  page.on('pageerror', e => errors.push(`[${tag}] pageerror: ${e.message}`));
}
const api = (page, method, part) => page.waitForResponse(r => r.url().includes(part) && r.request().method() === method && r.ok());
const shot = (page, name) => page.screenshot({path: path.join(OUT, `${name}.png`)});
// 点侧栏换清单：hashchange 是异步的，等标题换过来、页面画完再往下（不然字会打进上一个清单）
async function nav(page, name) {
  await page.click(`.nav-item:has-text("${name}")`);
  await page.waitForSelector(`.head-title:text-is("${name}")`);
  await settle(page);
}
let current = '';
const step = name => { current = name; console.log('·', name); };
const state = (page, fn, arg) => page.evaluate(fn, arg);
// 页面按帧合并重画：接口回来以后等两帧，DOM 才是最终的
const settle = page => page.evaluate(() => new Promise(r => requestAnimationFrame(() => requestAnimationFrame(r))));
// 记任务列表每次变样后「没完成 | 已完成」的标题；flips 看某一条在「没完成」里进进出出了几回
async function watchRows(page) {
  await page.evaluate(() => {
    const snap = () => ['.rows[data-sort] .task', '.task.done'].map(s =>
      [...document.querySelectorAll(`#task-area ${s} .t-title`)].map(e => e.textContent).join(',')).join(' | ');
    window.__rows = [snap()];
    new MutationObserver(() => { const s = snap(); if (s !== window.__rows.at(-1)) window.__rows.push(s); })
      .observe(document.getElementById('task-area'), {childList: true, subtree: true});
  });
}
const flips = (rows, title) => rows.map(s => (s.split(' | ')[0].split(',').includes(title) ? '开' : '完'))
  .filter((x, i, a) => !i || x !== a[i - 1]);
const sleep = ms => new Promise(r => setTimeout(r, ms));
// 重要性「紧急」的红字 = 浅色主题的 --danger（#d92d20）
const RED = 'rgb(217, 45, 32)';
const color = (page, sel) => page.locator(sel).evaluate(e => getComputedStyle(e).color);
// 接口晚点回：服务器当场就处理（先后照发出的顺序），回包压 ms 毫秒再给页面
const slow = (page, glob, ms) => page.route(glob, async route => {
  const resp = await route.fetch();
  await sleep(ms);
  await route.fulfill({response: resp});
});
// 鼠标先移开量一次行底色，再停到行中间量一次
async function rowBgs(page, sel) {
  const row = page.locator(sel);
  const bg = () => row.evaluate(el => getComputedStyle(el).backgroundColor);
  await page.mouse.move(1, 1);
  const before = await bg();
  const b = await row.boundingBox();
  await page.mouse.move(b.x + b.width / 2, b.y + b.height / 2);
  return [before, await bg()];
}
// 按住把手，把能拖的第一行一点点拖到第二行下面（Pointer Events），等排序接口回来
async function dragFirstDown(page) {
  const rows = page.locator('.rows[data-sort="manual"] .task');
  const g = await rows.nth(0).locator('.grip').boundingBox();
  const second = await rows.nth(1).boundingBox();
  const x = g.x + g.width / 2, y = g.y + g.height / 2;
  await page.mouse.move(x, y);
  await page.mouse.down();
  for (let i = 1; i <= 10; i++) await page.mouse.move(x, y + (second.y + second.height * 0.8 - y) * i / 10);
  await Promise.all([api(page, 'POST', '/api/reorder'), page.mouse.up()]);
  await settle(page);
}
// 「我的一天」：按住把手，把某一条拖到某个时段那组的标题上（= 那组最前面；空组也行）
const partRows = (page, part) => page.$$eval(`.part[data-part="${part}"] .task .t-title`, els => els.map(e => e.textContent));
async function dragToPart(page, title, part) {
  const g = await page.locator(`.part .task:has-text("${title}") .grip`).boundingBox();
  const to = await page.locator(`.part[data-part="${part}"] .group-head`).boundingBox();
  const x = g.x + g.width / 2, y = g.y + g.height / 2;
  await page.mouse.move(x, y);
  await page.mouse.down();
  for (let i = 1; i <= 10; i++) await page.mouse.move(x, y + (to.y + to.height / 2 - y) * i / 10);
  const into = await page.$$eval('.drop-line', ls => ls.map(l => l.dataset.into));
  const [resp] = await Promise.all([api(page, 'POST', '/api/reorder'), page.mouse.up()]);
  assert.deepStrictEqual(into, [{'': '没安排', morning: '上午', noon: '中午', afternoon: '下午', evening: '晚上'}[part]], '落点线上该标去哪组');
  await settle(page);
  return resp.request().postDataJSON();
}
// 手指拖：CDP 发真触摸（Playwright 的 touchscreen 只有 tap），接触面按真手指给 32px——
// Chrome 的触摸校准拿这块面积找「可点」的元素，把手不算可点的话，pointerdown 会被改派给旁边的勾选按钮，
// 浏览器接着当成滑动（手机上列表在顶上就是下拉刷新），排序接口不会来
async function touchDrag(page, x, y, toY, hold = 150) {
  const cdp = await page.context().newCDPSession(page);
  const touch = (type, y) => cdp.send('Input.dispatchTouchEvent', {type, touchPoints: [{x, y, radiusX: 16, radiusY: 16}]});
  const sent = page.waitForResponse(r => r.url().includes('/api/reorder') && r.ok(), {timeout: 5000})
    .catch(() => { throw new Error(`从 (${x}, ${y}) 手指拖没起来：被浏览器当成滑动了`); });
  await touch('touchStart', y);
  for (let i = 1; i <= 10; i++) await touch('touchMove', y + (toY - y) * i / 10);
  // 松手前停一下（真手指拖完也停住）。不停：开发机 的 Chrome 158 当成甩了一下起惯性，紧接着的点按被拿去停惯性、吞掉（2026-11-30）
  for (let i = 0; i < 3; i++) { await sleep(hold / 3); await touch('touchMove', toY); }
  await cdp.send('Input.dispatchTouchEvent', {type: 'touchEnd', touchPoints: []});
  await sent;
  await cdp.detach();
  await settle(page);
}

let lastPage = null;
async function newPage(browser, opts, tag) {
  const ctx = await browser.newContext({locale: 'zh-CN', timezoneId: 'Europe/London', ...opts});
  await ctx.addCookies([{name: 'td_auth', value: jwt(ADMIN), url: BASE}]);
  const page = await ctx.newPage();
  watch(page, tag);
  lastPage = page;
  return page;
}

async function desktop(browser) {
  const page = await newPage(browser, {viewport: {width: 1280, height: 860}}, 'desktop');
  await page.goto(`${BASE}/#/myday`);
  await page.waitForSelector('#app:not([hidden])');

  step('「我的一天」标题带农历');
  assert.match(await page.textContent('.head-sub'), /农历.+年.+月/);

  step('在「任务」里添加');
  await nav(page, '任务');
  await page.waitForFunction(() => location.hash.startsWith('#/list/'));
  await Promise.all([api(page, 'POST', '/api/tasks'), (async () => {
    await page.fill('#add-input', '买月饼');
    await page.press('#add-input', 'Enter');
  })()]);
  await page.waitForSelector('.task:has-text("买月饼")');

  step('鼠标悬停任务行变色');
  const [bg0, bg1] = await rowBgs(page, '.task:has-text("买月饼")');
  assert.notStrictEqual(bg1, bg0, '桌面悬停任务行没变色');

  step('打开详情、加步骤');
  await page.click('.task:has-text("买月饼") .t-title');
  await page.waitForSelector('#detail:not([hidden]) .d-title');
  assert.strictEqual(await page.inputValue('.d-title'), '买月饼');
  await Promise.all([api(page, 'POST', '/steps'), (async () => {
    await page.fill('#d-step-add', '带购物袋');
    await page.press('#d-step-add', 'Enter');
  })()]);
  await page.waitForSelector('.step input[value="带购物袋"]');

  step('截止日期：农历模式选 2027 年八月十五');
  await page.click('.d-row[data-a="due"]');
  await page.click('.menu-item:has-text("选择日期")');
  await page.waitForSelector('.dp');
  await page.click('[data-mode="lunar"]');
  await page.selectOption('[data-l="y"]', '2027');
  await page.selectOption('[data-l="m"]', '8');
  await page.selectOption('[data-l="d"]', '15');
  assert.match(await page.textContent('.dp-sum'), /2027年9月15日/);
  assert.match(await page.textContent('.dp-sum'), /中秋/);
  await shot(page, 'desktop-datepicker-lunar');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.dp [data-a="save"]')]);
  await page.waitForSelector('.d-row[data-a="due"].set');
  assert.match(await page.textContent('.d-row[data-a="due"]'), /农历八月十五.*中秋/);

  step('重复：每年（农历）');
  await page.click('.d-row[data-a="repeat"]');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("每年（农历）")')]);
  await page.waitForSelector('.d-row[data-a="repeat"]:has-text("每年农历八月十五")');
  assert.match(await page.textContent('.task:has-text("买月饼") .t-meta'), /每年农历八月十五/);
  await shot(page, 'desktop-detail');

  step('完成 → 生成明年中秋那一条');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('#detail .d-title-row .check')]);
  await page.waitForSelector('#toast.show:has-text("下一次")');
  const next = await state(page, () => {
    const t = [...__todo.S.tasks.values()].find(x => x.title === '买月饼' && !x.completed_at);
    return t && {due: t.due, steps: t.steps.map(s => s.done), expect: Lunar.fromYmd(2028, 8, 15).getSolar().toYmd()};
  });
  assert.ok(next, '没有生成下一次');
  assert.strictEqual(next.due, next.expect);
  assert.deepStrictEqual(next.steps, [false]);

  step('星标 → 「重要」；加到「我的一天」');
  const nextRow = page.locator('.rows .task:not(.done):has-text("买月饼")');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), nextRow.locator('.star').click()]);
  await nav(page, '重要');
  await page.waitForSelector('.task:has-text("买月饼")');
  await page.click('.task:has-text("买月饼") .t-title');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.d-row[data-a="myday"]')]);
  await nav(page, '我的一天');
  await page.waitForSelector('.task:has-text("买月饼")');

  step('重要性：详情里点「紧急」→ 列表、详情标题标红，星标红；右键菜单取消紧急 = 退回重要');
  await page.click('.task:has-text("买月饼") .t-title');
  await page.waitForSelector('.d-level [data-v="1"].on');  // 刚点过星标 = 重要
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.d-level [data-v="2"]')]);
  await settle(page);
  assert.strictEqual(await state(page, () => [...__todo.S.tasks.values()].find(t => t.title === '买月饼' && !t.completed_at).importance), 2);
  assert.strictEqual(await color(page, '.task.urgent:has-text("买月饼") .t-title'), RED);
  assert.strictEqual(await color(page, '#detail .d-title'), RED);
  assert.strictEqual(await color(page, '.task:has-text("买月饼") .star'), RED);
  assert.strictEqual(await page.locator('.nav-item:has-text("重要") .count').textContent(), '1');  // 紧急也算重要
  await shot(page, 'importance-urgent');
  await page.click('.task:has-text("买月饼")', {button: 'right'});
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("取消紧急")')]);
  await settle(page);
  assert.strictEqual(await page.locator('#task-area .task.urgent').count(), 0);
  assert.notStrictEqual(await color(page, '.task:has-text("买月饼") .t-title'), RED);
  assert.strictEqual(await page.locator('.d-level [data-v="1"].on').count(), 1);
  await page.click('.task:has-text("买月饼")', {button: 'right'});
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("标为紧急")')]);
  await page.waitForSelector('.task.urgent:has-text("买月饼")');  // 留着紧急：下面推迟的勾选框里也该是红的

  step('计划内：分组');
  await nav(page, '计划内');
  await page.waitForSelector('.group-head:has-text("以后")');

  step('今天到期的自动进「我的一天」（不设 my_day）');
  await Promise.all([api(page, 'POST', '/api/tasks'), (async () => {
    await page.fill('#add-input', '交电费');
    await page.press('#add-input', 'Enter');
  })()]);
  assert.strictEqual(await state(page, () => [...__todo.S.tasks.values()].find(t => t.title === '交电费').my_day), null);
  await nav(page, '我的一天');
  await page.click('.task:has-text("交电费") .t-title');
  await page.waitForSelector('.d-row[data-a="myday-auto"]');
  await nav(page, '计划内');

  step('还没做：逾期 / 今天 / 无日期 分组');
  assert.ok(await state(page, () => !!document.getElementById('i-alert')), '侧栏「还没做」的图标');
  await nav(page, '还没做');
  for (const k of ['overdue', 'today', 'no_date']) await page.waitForSelector(`.group-head[data-group="${k}"]`);
  assert.strictEqual(await page.locator('.group-head[data-group="today"] + .rows .task:has-text("交电费")').count(), 1);
  assert.strictEqual(await page.locator('.group-head[data-group="overdue"] + .group-empty').count(), 1);
  assert.strictEqual(await page.locator('[data-act="sort"]').count(), 0);
  await shot(page, 'open');

  step('推迟到明天：右键菜单一条、标题按钮挑几条推（默认不勾）');
  await nav(page, '我的一天');
  const tmr = await state(page, () => { const d = new Date(Date.parse(__todo.S.today) + 86400000); return d.toISOString().slice(0, 10); });
  await page.click('.task:has-text("交电费")', {button: 'right'});
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("推迟到明天")')]);
  await settle(page);
  assert.strictEqual(await state(page, () => [...__todo.S.tasks.values()].find(t => t.title === '交电费').due), tmr);
  assert.strictEqual(await page.locator('#task-area .task:has-text("交电费")').count(), 0);
  assert.match(await page.textContent('#toast'), /已推迟到明天/);
  await Promise.all([api(page, 'POST', '/api/tasks'), (async () => { await page.fill('#add-input', '洗车'); await page.press('#add-input', 'Enter'); })()]);
  await settle(page);
  // 先只推「买月饼」：「洗车」不勾就留在今天
  await page.click('[data-act="postpone-all"]');
  assert.strictEqual(await page.locator('.dlg.pick .pick-row').count(), 2);
  assert.strictEqual(await page.locator('.dlg.pick input:checked').count(), 0);
  assert.ok(await page.isDisabled('.dlg.pick [data-a="yes"]'));
  assert.strictEqual(await page.textContent('.dlg.pick [data-a="yes"]'), '推迟');
  assert.strictEqual(await color(page, '.pick-row:has-text("买月饼") > span'), RED);  // 紧急的标红，推之前看一眼
  assert.notStrictEqual(await color(page, '.pick-row:has-text("洗车") > span'), RED);
  await page.click('.pick-row:has-text("买月饼") input');
  assert.strictEqual(await page.textContent('.dlg.pick [data-a="yes"]'), '推迟 1 条');
  await shot(page, 'postpone-pick');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.dlg [data-a="yes"]')]);
  await settle(page);
  assert.strictEqual(await state(page, () => [...__todo.S.tasks.values()].find(t => t.title === '买月饼' && !t.completed_at).my_day), tmr);
  assert.strictEqual(await page.locator('#task-area .rows .task:not(.done):has-text("洗车")').count(), 1);
  // 全选推剩下的；再点是全不选，推不了
  await page.click('[data-act="postpone-all"]');
  await page.click('.dlg.pick [data-a="all"]');
  assert.strictEqual(await page.textContent('.dlg.pick [data-a="all"]'), '全不选');
  await page.click('.dlg.pick [data-a="all"]');
  assert.ok(await page.isDisabled('.dlg.pick [data-a="yes"]'));
  await page.click('.dlg.pick [data-a="all"]');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.dlg [data-a="yes"]')]);
  await settle(page);
  assert.strictEqual(await page.locator('#task-area .rows .task:not(.done)').count(), 0);
  assert.strictEqual(await page.locator('[data-act="postpone-all"]').count(), 0);
  await shot(page, 'postponed');

  step('推迟重复任务：两种排法不一样才问（每周问、每天不问）');
  const tmrWd = await state(page, async () => {
    const day = n => new Date(Date.parse(__todo.S.today) + n * 86400000);
    const iso = d => d.toISOString().slice(0, 10);
    const post = b => fetch('/api/tasks', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(b)});
    await post({title: '对账', due: iso(day(-1)), repeat: {freq: 'week', weekdays: [day(-1).getUTCDay() || 7], auto: true}});
    await post({title: '吃维生素', due: iso(day(0)), repeat: {freq: 'day', auto: true}});
    return day(1).getUTCDay() || 7;
  });
  await page.reload();
  await page.waitForSelector('#task-area .task:has-text("吃维生素")');
  await page.click('.task:has-text("吃维生素")', {button: 'right'});
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("推迟到明天")')]);
  assert.strictEqual(await page.locator('.menu-item:has-text("按推迟的日期重算")').count(), 0);
  await page.click('.task:has-text("对账")', {button: 'right'});
  await Promise.all([api(page, 'POST', '/api/postpone/preview'), page.click('.menu-item:has-text("推迟到明天")')]);
  await page.waitForSelector('.menu-item:has-text("重复日期不变")');
  await shot(page, 'postpone-choice');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("按推迟的日期重算")')]);
  await settle(page);
  const dz = await state(page, () => [...__todo.S.tasks.values()].find(t => t.title === '对账'));
  assert.deepStrictEqual([dz.due, dz.repeat.weekdays], [tmr, [tmrWd]]);
  assert.match(await page.textContent('#toast'), /以后每周/);

  step('逾期的推迟到今天：右键菜单一条（每周的问怎么排）、「还没做」逾期组标题一键全推');
  const td = await state(page, async () => {
    const day = n => new Date(Date.parse(__todo.S.today) + n * 86400000);
    const iso = d => d.toISOString().slice(0, 10);
    const post = b => fetch('/api/tasks', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(b)});
    await post({title: '写周报', due: iso(day(-2)), repeat: {freq: 'week', weekdays: [day(-2).getUTCDay() || 7], auto: true}});
    await post({title: '还信用卡', due: iso(day(-3)), remind_at: `${iso(day(-3))}T09:00`});
    await post({title: '浇花', due: iso(day(-1)), repeat: {freq: 'day', auto: true}});
    return __todo.S.today;
  });
  await page.reload();
  await nav(page, '还没做');
  await page.waitForSelector('.group-head[data-group="overdue"] [data-act="overdue-today"]');
  await page.click('.task:has-text("写周报")', {button: 'right'});
  await Promise.all([api(page, 'POST', '/api/postpone/preview'), page.click('.menu-item:has-text("推迟到今天")')]);
  await page.waitForSelector('.menu-item:has-text("重复日期不变")');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("重复日期不变")')]);
  await settle(page);
  const wk = await state(page, () => [...__todo.S.tasks.values()].find(t => t.title === '写周报'));
  assert.deepStrictEqual([wk.due, wk.repeat_text.startsWith('每周')], [td, true]);
  assert.match(await page.textContent('#toast'), /已推迟到今天/);
  await shot(page, 'overdue-today-btn');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('[data-act="overdue-today"]')]);
  await settle(page);
  const late = await state(page, () => ['还信用卡', '浇花'].map(n => [...__todo.S.tasks.values()].find(t => t.title === n)));
  assert.deepStrictEqual(late.map(t => t.due), [td, td]);
  assert.strictEqual(late[0].remind_at, `${td}T09:00`);
  assert.strictEqual(await page.locator('.group-head[data-group="overdue"] + .group-empty').count(), 1);
  assert.strictEqual(await page.locator('[data-act="overdue-today"]').count(), 0);
  assert.match(await page.textContent('#toast'), /2 条已推迟到今天/);

  step('自定义重复：农历初一、十五');
  await nav(page, '任务');
  await Promise.all([api(page, 'POST', '/api/tasks'), (async () => {
    await page.fill('#add-input', '拜神');
    await page.press('#add-input', 'Enter');
  })()]);
  await page.click('.task:has-text("拜神") .t-title');
  await page.click('.d-row[data-a="repeat"]');
  await page.click('.menu-item:has-text("自定义")');
  await page.click('[data-tab="lunar"]');
  const ld = await state(page, () => { const [y, m, d] = __todo.S.today.split('-').map(Number); return Solar.fromYmd(y, m, d).getLunar().getDay(); });
  for (const d of [1, 15]) if (d !== ld) await page.click(`[data-ld="${d}"]`);
  if (ld !== 1 && ld !== 15) await page.click(`[data-ld="${ld}"]`);
  await page.waitForSelector('.rp-preview:has-text("每月农历初一、十五")');
  await shot(page, 'desktop-custom-repeat');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.rp-dlg [data-a="save"]')]);
  await page.waitForSelector('.d-row[data-a="repeat"]:has-text("每月农历初一、十五")');
  const lday = await state(page, () => {
    const t = [...__todo.S.tasks.values()].find(x => x.title === '拜神');
    const [y, m, d] = t.due.split('-').map(Number);
    return Solar.fromYmd(y, m, d).getLunar().getDay();
  });
  assert.ok([1, 15].includes(lday), `截止日期的农历日是 ${lday}`);

  step('新建清单，把任务挪过去');
  await page.click('#new-list');
  await page.fill('.dlg input', '家里');
  await Promise.all([api(page, 'POST', '/api/lists'), page.click('.dlg button[type="submit"]')]);
  await page.waitForSelector('.head-title:has-text("家里")');
  await nav(page, '任务');
  await page.click('.task:has-text("拜神") .t-title');
  const homeId = await state(page, () => __todo.S.lists.find(l => l.name === '家里').id);
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.selectOption('#d-move', homeId)]);
  await nav(page, '家里');
  await page.waitForSelector('.task:has-text("拜神")');

  step('批量完成：标题按钮挑几条（默认不勾）');
  for (const t of ['擦窗', '拖地', '倒垃圾']) {
    await Promise.all([api(page, 'POST', '/api/tasks'), (async () => { await page.fill('#add-input', t); await page.press('#add-input', 'Enter'); })()]);
  }
  await settle(page);
  await page.click('[data-act="complete-many"]');
  assert.strictEqual(await page.locator('.dlg.pick .pick-row').count(), 4);
  assert.strictEqual(await page.locator('.dlg.pick input:checked').count(), 0);
  assert.ok(await page.isDisabled('.dlg.pick [data-a="yes"]'));
  await page.click('.pick-row:has-text("擦窗") input');
  await page.click('.pick-row:has-text("倒垃圾") input');
  assert.strictEqual(await page.textContent('.dlg.pick [data-a="yes"]'), '完成 2 条');
  await shot(page, 'complete-pick');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.dlg [data-a="yes"]')]);
  await page.waitForSelector('#toast:has-text("已完成 2 条")');
  await settle(page);
  const doneNow = await state(page, () => [...__todo.S.tasks.values()].filter(t => ['擦窗', '拖地', '倒垃圾'].includes(t.title) && t.completed_at)
    .map(t => t.title).sort());
  assert.deepStrictEqual(doneNow, ['倒垃圾', '擦窗']);
  assert.strictEqual(await page.locator('#task-area .rows .task:not(.done):has-text("拖地")').count(), 1);
  assert.strictEqual(await page.locator('#task-area .rows .task:not(.done):has-text("拜神")').count(), 1);

  step('搜索');
  await page.fill('#search', '月饼');
  await page.waitForSelector('.task:has-text("买月饼")');
  assert.strictEqual(await page.locator('.task:has-text("拜神")').count(), 0);
  await page.fill('#search', '');

  step('拖动排序');
  await nav(page, '任务');
  for (const t of ['甲', '乙']) {
    await Promise.all([api(page, 'POST', '/api/tasks'), (async () => { await page.fill('#add-input', t); await page.press('#add-input', 'Enter'); })()]);
  }
  const titles = () => page.$$eval('.rows[data-sort="manual"] .task .t-title', els => els.map(e => e.textContent));
  await settle(page);
  const before = await titles();
  assert.strictEqual(before[0], '乙');
  await dragFirstDown(page);
  const after = await titles();
  assert.deepStrictEqual(after.slice(0, 2), [before[1], before[0]]);
  assert.ok(await page.locator('#detail').isHidden(), '拖完不该顺手打开详情');

  step('「我的一天」自定义顺序：拖动，刷新后还在');
  await nav(page, '我的一天');
  for (const t of ['丙', '丁']) {
    await Promise.all([api(page, 'POST', '/api/tasks'), (async () => { await page.fill('#add-input', t); await page.press('#add-input', 'Enter'); })()]);
  }
  await settle(page);
  assert.deepStrictEqual((await titles()).slice(0, 2), ['丁', '丙']);  // 没排过的：新的在上面
  await dragFirstDown(page);
  assert.deepStrictEqual((await titles()).slice(0, 2), ['丙', '丁']);
  assert.ok(await state(page, () => [...__todo.S.tasks.values()].every(t => t.title !== '丙' || t.myday_pos === 1)));
  await shot(page, 'myday-manual');
  await page.reload();
  await page.waitForSelector('.head-title:text-is("我的一天")');
  await settle(page);
  assert.deepStrictEqual((await titles()).slice(0, 2), ['丙', '丁']);
  await page.click('[data-act="sort"]');
  await page.waitForSelector('.menu-item:has-text("自定义顺序") .tick');
  await page.keyboard.press('Escape');

  step('「我的一天」分时段：提醒按钟点自动归，别的在最上面「没安排」，空的只留组名');
  const partHeads = () => page.$$eval('.part .group-head', els => els.map(e => e.textContent));
  const dayPart = title => state(page, t => [...__todo.S.tasks.values()].find(x => x.title === t && !x.completed_at).day_part, title);
  const loose = await partRows(page, '');
  assert.deepStrictEqual(loose.slice(0, 2), ['丙', '丁']);
  assert.deepStrictEqual(await partRows(page, 'morning'), ['还信用卡']);  // 前面推到今天的，提醒是 09:00
  assert.deepStrictEqual(await partHeads(), [`没安排${loose.length}`, '上午1', '中午', '下午', '晚上']);
  await page.evaluate(today => Promise.all([['十点', '10:59'], ['十一点', '11:00'], ['三点', '15:00']].map(([title, tm]) =>
    fetch('/api/tasks', {method: 'POST', headers: {'Content-Type': 'application/json'},
      body: JSON.stringify({title, my_day: true, remind_at: `${today}T${tm}`})}))), await state(page, () => __todo.S.today));
  await page.reload();
  await page.waitForSelector('.part .task:has-text("三点")');
  await settle(page);
  assert.deepStrictEqual(await partHeads(), [`没安排${loose.length}`, '上午2', '中午1', '下午1', '晚上']);
  assert.deepStrictEqual([await partRows(page, 'morning'), await partRows(page, 'noon'), await partRows(page, 'afternoon')],
    [['十点', '还信用卡'], ['十一点'], ['三点']]);

  step('「我的一天」分时段：拖进空的「晚上」、拖回提醒那组、拖进「没安排」，刷新后还在');
  let sent = await dragToPart(page, '丁', 'evening');
  const tid = await state(page, () => [...__todo.S.tasks.values()].find(t => t.title === '丁').id);
  assert.deepStrictEqual(sent.day_part, {[tid]: 'evening'});
  assert.strictEqual(sent.ids.at(-1), tid, '拖到最后一组，顺序里也该排最后');
  assert.deepStrictEqual(await partRows(page, 'evening'), ['丁']);
  await dragToPart(page, '三点', 'evening');
  assert.deepStrictEqual(await partRows(page, 'evening'), ['三点', '丁']);  // 落在标题上 = 那组最前面
  assert.strictEqual(await dayPart('三点'), 'evening');
  await shot(page, 'myday-parts');
  await dragToPart(page, '三点', 'afternoon');
  assert.strictEqual(await dayPart('三点'), null, '拖回提醒本来就归的那组 = 跟着提醒走');
  await dragToPart(page, '三点', '');
  assert.strictEqual(await dayPart('三点'), 'none');
  assert.strictEqual((await partRows(page, ''))[0], '三点');
  await page.reload();
  await page.waitForSelector('.part .task:has-text("三点")');
  await settle(page);
  assert.strictEqual((await partRows(page, ''))[0], '三点');
  assert.deepStrictEqual(await partRows(page, 'evening'), ['丁']);
  // 同一组里只有一条：拖一下又放回去，什么都不发
  let posts = 0;
  const count = r => { if (r.url().includes('/api/reorder')) posts++; };
  page.on('request', count);
  const g1 = await page.locator('.part .task:has-text("丁") .grip').boundingBox();
  await page.mouse.move(g1.x + 5, g1.y + g1.height / 2);
  await page.mouse.down();
  for (const dy of [5, 10, 15, 8]) await page.mouse.move(g1.x + 5, g1.y + g1.height / 2 + dy);
  await page.mouse.up();
  await settle(page);
  page.off('request', count);
  assert.strictEqual(posts, 0);
  assert.strictEqual(await page.locator('.drop-line').count(), 0);

  step('「我的一天」分时段：没存上就退回原来那组');
  await page.route('**/api/reorder', route => route.fulfill({status: 500, contentType: 'application/json', body: '{"error":"测试：存不上"}'}));
  const order = await titles();
  const g2 = await page.locator('.part .task:has-text("丁") .grip').boundingBox();
  const h2 = await page.locator('.part[data-part="noon"] .group-head').boundingBox();
  await page.mouse.move(g2.x + 5, g2.y + g2.height / 2);
  await page.mouse.down();
  for (let i = 1; i <= 10; i++) await page.mouse.move(g2.x + 5, g2.y + g2.height / 2 + (h2.y + 5 - g2.y - g2.height / 2) * i / 10);
  await page.mouse.up();
  await page.waitForSelector('#toast.show:has-text("存不上")');
  await settle(page);
  await page.unrouteAll({behavior: 'wait'});
  assert.deepStrictEqual(await titles(), order);
  assert.deepStrictEqual(await partRows(page, 'evening'), ['丁']);
  for (let i = errors.length - 1; i >= 0; i--) if (errors[i].includes('500')) errors.splice(i, 1);  // 上面故意回的 500，浏览器会记一条

  step('「我的一天」分时段：右键「安排时段」；详情里点，再点一下亮着的 = 放回「没安排」');
  await page.click('.part .task:has-text("丙")', {button: 'right'});
  assert.match(await page.textContent('.menu-item:has-text("安排时段")'), /没安排/);
  await page.click('.menu-item:has-text("安排时段")');
  await page.waitForSelector('.menu-item:has-text("没安排") .tick');
  assert.deepStrictEqual(await page.$$eval('.menu-item', els => els.map(e => e.textContent.trim())), ['上午', '中午', '下午', '晚上', '没安排']);
  await shot(page, 'part-menu');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.menu-item:has-text("中午")')]);
  await settle(page);
  assert.ok((await partRows(page, 'noon')).includes('丙'));
  await page.click('.part .task:has-text("丙") .t-title');
  await page.waitForSelector('.d-part [data-v="noon"].on');
  assert.strictEqual(await page.locator('.d-part small').count(), 0);
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.d-part [data-v="morning"]')]);
  await settle(page);
  assert.ok((await partRows(page, 'morning')).includes('丙'));
  await shot(page, 'detail-part');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.d-part [data-v="morning"]')]);
  await settle(page);
  assert.ok((await partRows(page, '')).includes('丙'));
  assert.strictEqual(await dayPart('丙'), null);
  assert.strictEqual(await page.locator('.d-part .on').count(), 0);
  await page.click('.part .task:has-text("十一点") .t-title');
  await page.waitForSelector('.d-part [data-v="noon"].on');
  assert.strictEqual(await page.textContent('.d-part small'), '按提醒');
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.d-part [data-v="noon"]')]);
  await settle(page);
  assert.strictEqual(await dayPart('十一点'), 'none');
  assert.deepStrictEqual(await partRows(page, 'noon'), []);
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), page.click('.d-part [data-v="noon"]')]);
  await settle(page);
  assert.strictEqual(await dayPart('十一点'), null);
  // 别的排序：照样分组，组内按它排，没有把手
  await Promise.all([api(page, 'PATCH', '/api/settings'), (async () => {
    await page.click('[data-act="sort"]');
    await page.click('.menu-item:has-text("创建时间")');
  })()]);
  await settle(page);
  assert.strictEqual(await page.locator('.part').count(), 5);
  assert.strictEqual(await page.locator('.part .grip').count(), 0);
  assert.deepStrictEqual(await partRows(page, 'evening'), ['丁']);
  await Promise.all([api(page, 'PATCH', '/api/settings'), (async () => {
    await page.click('[data-act="sort"]');
    await page.click('.menu-item:has-text("自定义顺序")');
  })()]);
  await settle(page);

  step('勾完成「叮」一声；设置里关掉就不响');
  await nav(page, '任务');
  await page.evaluate(() => {
    window.__osc = 0;
    const C = window.AudioContext, orig = C.prototype.createOscillator;
    C.prototype.createOscillator = function () { window.__osc++; return orig.call(this); };
  });
  const check = name => page.locator(`.rows .task:not(.done):has-text("${name}") .check`);
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), check('乙').click()]);
  const osc = await state(page, () => window.__osc);
  assert.ok(osc > 0, '勾完成没响');
  await page.click('#me-btn');
  await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-k="sound"]')]);
  await page.keyboard.press('Escape');
  assert.strictEqual(await state(page, () => __todo.S.settings.sound), false);
  await Promise.all([api(page, 'POST', '/api/tasks'), (async () => { await page.fill('#add-input', '戊'); await page.press('#add-input', 'Enter'); })()]);
  await Promise.all([api(page, 'PATCH', '/api/tasks/'), check('戊').click()]);
  assert.strictEqual(await state(page, () => window.__osc), osc, '关掉了还响');
  await page.click('#me-btn');
  await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-k="sound"]')]);
  await page.keyboard.press('Escape');

  step('设置：标题栏图标换顺序（推迟 ↔ 批量完成；排序挪到最左），刷新后还在');
  const heads = () => page.$$eval('#main-head [data-act]', bs => bs.map(b => b.dataset.act).filter(a => a !== 'home'));
  assert.deepStrictEqual(await heads(), ['complete-many', 'sort', 'list-menu']);
  await page.click('#me-btn');
  await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-move="complete-many"][data-d="1"]')]);
  for (let i = 0; i < 3; i++) {
    await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-move="sort"][data-d="-1"]')]);
  }
  assert.ok(await page.isDisabled('[data-move="sort"][data-d="-1"]'));
  await shot(page, 'head-order');
  await page.keyboard.press('Escape');
  assert.deepStrictEqual(await state(page, () => __todo.S.settings.head_order), ['sort', 'postpone-all', 'complete-many', 'suggest']);
  await settle(page);
  assert.deepStrictEqual(await heads(), ['sort', 'complete-many', 'list-menu']);
  await page.reload();
  await page.waitForSelector('.head-title');
  await settle(page);
  assert.deepStrictEqual(await heads(), ['sort', 'complete-many', 'list-menu']);
  await page.evaluate(() => fetch('/api/settings', {method: 'PATCH', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({head_order: []})}));
  await page.reload();
  await page.waitForSelector('.head-title');
  await settle(page);

  step('设置：关掉农历显示');
  await page.click('#me-btn');
  await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-k="lunar"]')]);
  await page.keyboard.press('Escape');
  await nav(page, '计划内');
  assert.strictEqual(await page.locator('.t-meta .lunar').count(), 0);
  await page.click('#me-btn');
  await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-k="lunar"]')]);
  await page.keyboard.press('Escape');
  assert.ok(await page.locator('.t-meta .lunar').count() > 0);

  step('设置：每日汇总开 / 关');
  await page.click('#me-btn');
  await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-digest="on"]')]);
  assert.strictEqual(await state(page, () => __todo.S.settings.digest_at), '08:30');
  await shot(page, 'settings-digest');
  await Promise.all([api(page, 'PATCH', '/api/settings'), page.click('[data-digest="on"]')]);
  assert.strictEqual(await state(page, () => __todo.S.settings.digest_at), '');
  await page.keyboard.press('Escape');

  step('设置：API 令牌——生成、拿它调接口、删除');
  await page.click('#me-btn');
  await page.click('[data-a="tokens"]');
  await page.waitForSelector('.dlg.tokens');
  await page.click('.dlg.tokens [data-a="new"]');
  await page.fill('.dlg input.field', '冒烟');
  await Promise.all([api(page, 'POST', '/api/tokens'), page.click('.dlg button[type="submit"]')]);
  await page.waitForSelector('.dlg.tokens .token-row:has-text("冒烟")');
  const secret = await page.inputValue('.token-copy input');
  assert.ok(secret.startsWith('td_'));
  const said = await page.inputValue('.token-prompt');
  assert.ok(said.includes(`令牌：${secret}`) && said.includes('/api.md') && said.includes('待办接口（冒烟）'), said);
  await shot(page, 'desktop-tokens');
  const viaToken = await fetch(`${BASE}/api/bootstrap`, {headers: {Authorization: `Bearer ${secret}`}});
  assert.strictEqual(viaToken.status, 200);
  assert.strictEqual((await viaToken.json()).me.id, ADMIN);
  await page.click('.token-row:has-text("冒烟") [data-del]');
  await Promise.all([api(page, 'DELETE', '/api/tokens/'), page.click('.dlg [data-a="yes"]')]);
  await page.waitForSelector('.dlg.tokens');
  assert.strictEqual(await page.locator('.token-row').count(), 0);
  await page.click('.dlg.tokens [data-a="close"]');
  assert.strictEqual((await fetch(`${BASE}/api/bootstrap`, {headers: {Authorization: `Bearer ${secret}`}})).status, 401);

  step('删除任务');
  await nav(page, '任务');
  await page.click('.task:has-text("甲") .t-title');
  await page.click('#detail [data-a="delete"]');
  await Promise.all([api(page, 'DELETE', '/api/tasks/'), page.click('.dlg [data-a="yes"]')]);
  await page.waitForSelector('.task:has-text("甲")', {state: 'detached'});
  assert.ok(await page.locator('#detail').isHidden());

  step('白名单页：加人、移除（点两下确认）');
  await page.goto(`${BASE}/admin.html`);
  await page.waitForSelector(`.acc:has-text("${ADMIN}")`);
  await Promise.all([api(page, 'POST', '/api/admin/accounts'), (async () => {
    await page.fill('#id', '123456789');
    await page.fill('#note', '测试');
    await page.click('#add button[type="submit"]');
  })()]);
  await page.waitForSelector('.acc:has-text("123456789")');
  await page.click('[data-del="123456789"]');
  await Promise.all([api(page, 'DELETE', '/api/admin/accounts/'), page.click('[data-del="123456789"]')]);
  await page.waitForSelector('.acc:has-text("123456789")', {state: 'detached'});
  await page.goto(`${BASE}/`);

  step('刷新后数据还在');
  await page.reload();
  await page.waitForSelector('#app:not([hidden])');
  await nav(page, '计划内');
  await page.waitForSelector('.task:has-text("买月饼")');
  await shot(page, 'desktop-planned');
  await page.context().close();
}

async function mobile(browser) {
  const page = await newPage(browser, {viewport: {width: 390, height: 844}, isMobile: true, hasTouch: true}, 'mobile');
  await page.goto(`${BASE}/`);
  await page.waitForSelector('#app:not([hidden])');
  step('手机：首页是清单');
  assert.strictEqual(await page.evaluate(() => document.body.className), 'm-home');
  await shot(page, 'mobile-home');
  step('手机：进清单、开详情、返回');
  await page.tap('.nav-item:has-text("计划内")');
  await page.waitForFunction(() => document.body.className === 'm-list');
  await page.tap('.task:has-text("买月饼") .t-title');
  await page.waitForFunction(() => document.body.className === 'm-detail');
  await shot(page, 'mobile-detail');
  await page.tap('.d-top [data-a="close"]');
  await page.waitForFunction(() => document.body.className === 'm-list');
  // iOS WebKit 点完 :hover 粘在手指位置：勾完一条，下一行挪过来就整行变灰，接口回来重画再闪一下
  step('手机：任务行不吃 hover');
  assert.ok(await page.evaluate(() => matchMedia('(hover: none)').matches), '手机上下文不是 (hover: none)');
  await settle(page);
  const [bg0, bg1] = await rowBgs(page, '.task:has-text("买月饼")');
  assert.strictEqual(bg1, bg0, '手机上悬停任务行变色了');
  await shot(page, 'mobile-list');
  await page.tap('.head-back');
  await page.waitForFunction(() => document.body.className === 'm-home');
  step('手机：「我的一天」有拖动把手');
  await page.tap('.nav-item:has-text("我的一天")');
  await page.waitForFunction(() => document.body.className === 'm-list');
  assert.ok(await page.locator('.rows[data-sort="manual"] .task .grip').count() >= 2);
  await shot(page, 'mobile-myday');
  step('手机：手指拖把手排序（按在图标正中、屏幕最左的行上沿、图标右边 24px 都算）');
  const rows = page.locator('.rows[data-sort="manual"] .task');
  const ids = () => rows.evaluateAll(rs => rs.map(r => r.dataset.id));
  // right：曲面屏录屏里对着图标按，落点偏右到 +18 那下被校准给了勾选按钮（当时把手只到 +13）
  for (const where of ['icon', 'edge', 'right']) {
    const before = await ids();
    const r0 = await rows.nth(0).boundingBox(), r1 = await rows.nth(1).boundingBox();
    const ic = await rows.nth(0).locator('.grip .ic').boundingBox();
    const [x, y] = where === 'edge' ? [3, r0.y + 3] : [ic.x + ic.width / 2 + (where === 'right' ? 24 : 0), r0.y + r0.height / 2];
    await touchDrag(page, x, y, r1.y + r1.height * 0.8);
    assert.deepStrictEqual((await ids()).slice(0, 2), [before[1], before[0]], where);
  }
  step('手机：手指把一条拖到别的时段');
  const first = (await partRows(page, ''))[0];
  const grip = await page.locator('.part[data-part=""] .task .grip .ic').first().boundingBox();
  const head = await page.locator('.part[data-part="morning"] .group-head').boundingBox();
  await touchDrag(page, grip.x + grip.width / 2, grip.y + grip.height / 2, head.y + head.height / 2);
  assert.strictEqual((await partRows(page, 'morning'))[0], first);
  assert.ok(!(await partRows(page, '')).includes(first));
  await shot(page, 'mobile-myday-parts');
  step('手机：按住把手停一下，不弹那一行的菜单；按在标题上照样弹');
  // CDP 的假触摸不会触发长按，contextmenu 自己发（真安卓 Chrome 上按住约半秒就来，2026-12-16 在模拟器上核过）
  const cdp = await page.context().newCDPSession(page);
  const press = async sel => {
    const b = await page.locator(sel).first().boundingBox();
    await cdp.send('Input.dispatchTouchEvent', {type: 'touchStart', touchPoints: [{x: b.x + 6, y: b.y + b.height / 2, radiusX: 4, radiusY: 4}]});
    await page.locator(sel).first().evaluate(el => el.dispatchEvent(new MouseEvent('contextmenu', {bubbles: true, cancelable: true})));
    const n = await page.locator('.menu-item').count();
    await cdp.send('Input.dispatchTouchEvent', {type: 'touchCancel', touchPoints: []});
    return n;
  };
  assert.strictEqual(await press('.part .task .grip .ic'), 0);
  assert.ok(await press('.part .task .t-title') > 0);
  await page.keyboard.press('Escape');
  await cdp.detach();
  step('手机：要去的组在屏幕外面，拖到底边停住，列表自己滚过去');
  await page.setViewportSize({width: 390, height: 480});
  await settle(page);
  await page.evaluate(() => { document.getElementById('task-area').scrollTop = 0; });
  const far = (await partRows(page, ''))[0];
  const area = await page.locator('#task-area').boundingBox();
  const evening = await page.locator('.part[data-part="evening"]').boundingBox();
  assert.ok(evening.y > area.y + area.height, '「晚上」该在屏幕外面');
  const g0 = await page.locator('.part[data-part=""] .task .grip .ic').first().boundingBox();
  const bottom = await page.evaluate(() => { const a = document.getElementById('task-area'); return a.scrollHeight - a.clientHeight; });
  let farthest = 0;
  const spy = setInterval(() => page.evaluate(() => document.getElementById('task-area').scrollTop).then(v => { farthest = Math.max(farthest, v); }, () => {}), 100);
  await touchDrag(page, g0.x + g0.width / 2, g0.y + g0.height / 2, area.y + area.height - 12, 1800);
  clearInterval(spy);
  assert.ok(farthest <= bottom + 1, `滚过头了：${farthest} > ${bottom}`);
  assert.ok((await partRows(page, 'evening')).includes(far), JSON.stringify(await partRows(page, 'evening')));
  step('手机：360 宽的详情里「时段」一行放得下');
  await page.setViewportSize({width: 360, height: 780});
  await page.tap('.part .task:has-text("十一点") .t-title');
  await page.waitForFunction(() => document.body.className === 'm-detail');
  await page.locator('.d-part').scrollIntoViewIfNeeded();
  const fit = await page.evaluate(() => {
    const row = document.querySelector('.d-part').getBoundingClientRect();
    const bs = [...document.querySelectorAll('.d-part .seg button')].map(b => b.getBoundingClientRect());
    const lbl = document.querySelector('.d-part .lbl');
    const lines = new Range();
    lines.selectNodeContents(lbl.firstChild);
    return {tops: new Set(bs.map(b => b.top)).size, over: bs.at(-1).right - row.right, high: Math.max(...bs.map(b => b.height)),
      label: lines.getClientRects().length, page: document.documentElement.scrollWidth - innerWidth};
  });
  assert.ok(fit.tops === 1 && fit.over <= 0 && fit.high < 44 && fit.label === 1 && fit.page <= 0, JSON.stringify(fit));
  await shot(page, 'mobile-detail-part');
  await page.tap('.d-top [data-a="close"]');
  await page.waitForFunction(() => document.body.className === 'm-list');
  await page.setViewportSize({width: 390, height: 844});
  await settle(page);
  step('手机：点「添加」按钮能加上（照 iOS：按下时输入框失焦、按钮不拿焦点）');
  // iOS 的 WebKit（iPhone 上的 Chrome 也是）点按钮不给按钮焦点，手指按下输入框就失焦。按钮要是只看 :focus-within，
  // 当场就没了，松手落到输入框上、click 给了表单，没提交（2026-11-21）。Chromium 会把焦点给按钮，这里照 iOS 来一遍
  await page.tap('#add-input');
  await page.keyboard.type('检查胎压');
  await page.evaluate(() => document.addEventListener('mousedown', e => {
    if (!e.target.closest('.add-go')) return;
    e.preventDefault();
    document.activeElement.blur();
  }, {capture: true, once: true}));
  const added = page.waitForResponse(r => r.url().endsWith('/api/tasks') && r.request().method() === 'POST' && r.ok(),
    {timeout: 5000}).catch(() => { throw new Error('点了「添加」，任务没发出去'); });
  await page.tap('.add-go');
  await added;
  await settle(page);
  assert.strictEqual(await page.inputValue('#add-input'), '');
  assert.ok(await state(page, () => [...__todo.S.tasks.values()].some(t => t.title === '检查胎压')));
  assert.ok(!(await page.isVisible('.add-go')), '加完、没焦点了，「添加」按钮该收起来');
  // 2026-11-30 iPhone Chrome：离上次拉过了 30 秒，切回页面就整份重拉；服务器已按勾之前读好整份，
  // 拿它一盖，勾掉的那条冒回来、等勾选请求回来再消失（一闪一跳）；勾选请求先回来的话就一直显示没勾。两种先后都试
  for (const [name, bootMs, patchMs] of [['整份先回', 200, 900], ['勾选先回', 900, 100]]) {
    step(`手机：切回页面马上勾一条，整份重拉不把它冒回来（${name}）`);
    const title = `切回来就勾·${name}`;
    await page.evaluate(ts => Promise.all(ts.map(title => fetch('/api/tasks', {method: 'POST',
      headers: {'Content-Type': 'application/json'}, body: JSON.stringify({title, my_day: true})}))), [title, `别动·${name}`]);
    await page.reload();
    await page.waitForSelector(`.task:has-text("${title}")`);
    await settle(page);
    await watchRows(page);
    let read;
    const readOld = new Promise(r => { read = r; });
    let gets = 0;
    await page.route('**/api/bootstrap', async route => {
      const first = ++gets === 1;
      const resp = await route.fetch();
      if (first) { read(); await sleep(bootMs); }
      await route.fulfill({response: resp});
    });
    await slow(page, '**/api/tasks/*', patchMs);
    await page.evaluate(() => { __todo.S.loadedAt = 0; document.dispatchEvent(new Event('visibilitychange')); });
    await readOld;  // 服务器已经按勾之前读好了整份
    await page.tap(`.rows[data-sort] .task:has-text("${title}") .check`);
    await page.waitForFunction(() => __todo.S.loadedAt > 0);
    await settle(page);
    await page.unrouteAll({behavior: 'wait'});
    assert.deepStrictEqual(flips(await state(page, () => window.__rows), title), ['开', '完'], `${name}：勾掉的冒回来了`);
    assert.ok(await state(page, t => !![...__todo.S.tasks.values()].find(x => x.title === t).completed_at, title), `${name}：最后显示没勾`);
    assert.strictEqual(gets, 2, `${name}：拉的路上勾过，那份该作废重拉`);
  }
  step('手机：同一条勾上马上又取消，先回来的那个请求不把它翻回去');
  if (await page.getAttribute('[data-act="done-toggle"]', 'aria-expanded') !== 'true') await page.tap('[data-act="done-toggle"]');
  await settle(page);
  await watchRows(page);
  await slow(page, '**/api/tasks/*', 400);
  const twice = page.waitForResponse(r => r.url().includes('/api/tasks/') && r.request().method() === 'PATCH'
    && r.request().postDataJSON().completed === false);
  await page.tap('.rows[data-sort] .task:has-text("检查胎压") .check');
  await page.tap('.task.done:has-text("检查胎压") .check');
  await twice;
  await settle(page);
  await page.unrouteAll({behavior: 'wait'});
  assert.deepStrictEqual(flips(await state(page, () => window.__rows), '检查胎压'), ['开', '完', '开']);
  await page.tap('[data-act="done-toggle"]');
  await page.tap('.head-back');
  await page.waitForFunction(() => document.body.className === 'm-home');
  step('手机：日历是底部抽屉');
  await page.tap('.nav-item:has-text("任务")');
  await page.tap('.task .t-title >> nth=0');
  await page.tap('.d-row[data-a="due"]');
  await page.tap('.menu-item:has-text("选择日期")');
  await page.waitForSelector('.pop.sheet .dp');
  await shot(page, 'mobile-datepicker');
  step('iOS：能打字的框都不小于 16px（小了一点进去整页放大）');
  // 只有 iOS 认 -webkit-touch-callout，Chromium 不进那段 @supports：把里面的规则原位抄出来套上再量
  const small = await page.evaluate(() => {
    for (const sheet of document.styleSheets) {
      for (let i = sheet.cssRules.length - 1; i >= 0; i--) {
        const r = sheet.cssRules[i];
        if ((r.conditionText || '').includes('-webkit-touch-callout')) {
          for (const x of [...r.cssRules].reverse()) sheet.insertRule(x.cssText, i + 1);
        }
      }
    }
    return [...document.querySelectorAll('input, select, textarea')]
      .filter(el => !['checkbox', 'radio', 'hidden'].includes(el.type) && !el.readOnly)
      .filter(el => parseFloat(getComputedStyle(el).fontSize) < 16)
      .map(el => el.id || el.className || el.tagName);
  });
  assert.deepStrictEqual(small, []);
  await page.context().close();
}

async function dark(browser) {
  const page = await newPage(browser, {viewport: {width: 1280, height: 860}, colorScheme: 'dark'}, 'dark');
  await page.goto(`${BASE}/#/planned`);
  await page.waitForSelector('.task');
  step('深色模式');
  const bg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor);
  assert.notStrictEqual(bg, 'rgb(244, 245, 247)');
  await shot(page, 'dark-planned');
  await page.context().close();
}

// 一加手机拨静音键会发一个 F3，网页不拦，安卓 Chrome 就打开「在网页中查找」（装到桌面的没有工具栏，只见右边一条白的盖着）
async function f3(browser) {
  const UA = 'Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Mobile Safari/537.36';
  // 开着「桌面版网站」的安卓：UA 跟 Linux 电脑一样；isMobile 会带上 onorientationchange，跟真安卓一样
  const DESK = 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36';
  for (const [tag, opts, blocked] of [
    ['安卓', {userAgent: UA}, true],
    ['安卓开着「桌面版网站」', {userAgent: DESK, isMobile: true, hasTouch: true}, true],
    ['电脑', {}, false],
  ]) {
    step(`${tag}：F3 ${blocked ? '拦下来' : '照旧归浏览器（查找下一个）'}`);
    const page = await newPage(browser, opts, tag);
    for (const url of ['/', '/login.html', '/admin.html']) {
      await page.goto(BASE + url);
      await page.evaluate(() => addEventListener('keydown', e => { window.__f3 = e.key === 'F3' && e.defaultPrevented; }));
      await page.keyboard.press('F3');
      assert.strictEqual(await page.evaluate(() => window.__f3), blocked, url);
    }
    await page.context().close();
  }
}

// 登录页真走一遍。知道我号的人没有这一页的 nonce：猜错、再来要，都碰不到我刚要的码
async function login(browser) {
  step('登录：别人拿着我的号猜错，我刚要的码照样能用');
  const ctx = await browser.newContext({locale: 'zh-CN'});
  const page = lastPage = await ctx.newPage();
  watch(page, '登录');
  const stranger = (what, body) => fetch(`${BASE}/api/auth/${what}`, {method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({tg_account: ADMIN, ...body})}).then(r => r.status);
  await page.goto(BASE + '/login.html');
  await page.fill('#chat-id', ADMIN);
  await page.click('#send-btn');
  await page.waitForSelector('#s2.active');
  const code = await (await fetch(BASE + '/__dev/code')).text();
  assert.match(code, /^\d{6}$/);
  assert.strictEqual(await stranger('verify-code', {code: code === '000000' ? '000001' : '000000'}), 401);
  assert.strictEqual(await stranger('verify-code', {code, nonce: 'other'}), 401);
  assert.strictEqual(await stranger('send-code', {nonce: 'other'}), 429);
  await page.click('.otp-input');
  await page.keyboard.type(code);
  await page.click('#verify-btn');
  await page.waitForSelector('.nav-item');
  await ctx.close();
}

// 到点提醒（网页推送，2026-12-18）。无头 Chrome 的上下文相当于无痕，订不了真推送：PushManager 换成假的
// （假订阅存在 localStorage，刷新后还在），别的都是真的：sw.js 注册、服务端存订阅、CDP 往 sw.js 里推一条看通知。
// 真推送（Google 的推送服务）手动试过：见 docs/推送.md。
async function pushes(browser) {
  const ecdh = crypto.createECDH('prime256v1');
  ecdh.generateKeys();
  const keys = {p256dh: ecdh.getPublicKey().toString('base64url'), auth: crypto.randomBytes(16).toString('base64url')};
  const page = await newPage(browser, {viewport: {width: 1280, height: 860}}, '推送');
  const ctx = page.context();
  await ctx.grantPermissions(['notifications'], {origin: BASE});
  await ctx.addInitScript(k => {
    const b64 = u8 => btoa(String.fromCharCode(...u8)).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    const unb64 = s => Uint8Array.from(atob(s.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
    const load = () => {
      const raw = localStorage.getItem('__fake_sub');
      if (!raw) return null;
      const {endpoint, key} = JSON.parse(raw);
      return {endpoint, options: {applicationServerKey: unb64(key).buffer},
        toJSON: () => ({endpoint, expirationTime: null, keys: k}),
        unsubscribe: async () => { localStorage.removeItem('__fake_sub'); return true; }};
    };
    PushManager.prototype.subscribe = async function (opts) {
      const endpoint = `https://fcm.googleapis.com/fcm/send/smoke-${Math.random().toString(36).slice(2)}`;
      localStorage.setItem('__fake_sub', JSON.stringify({endpoint, key: b64(new Uint8Array(opts.applicationServerKey))}));
      return load();
    };
    PushManager.prototype.getSubscription = async function () { return load(); };
  }, keys);
  const hint = async () => {
    await page.click('#me-btn');
    const t = await page.textContent('[data-a="push"] small');
    await page.keyboard.press('Escape');
    return t;
  };
  const subs = () => page.evaluate(async () => (await (await fetch('/api/push')).json()).subs);
  const remindRow = () => page.textContent('#d-rows .d-row[data-a="remind"]');
  await page.goto(`${BASE}/#/myday`);
  await page.waitForSelector('#app:not([hidden])');
  const t = await page.evaluate(async () => (await (await fetch('/api/tasks', {method: 'POST', headers: {'Content-Type': 'application/json'},
    body: JSON.stringify({title: '推送冒烟', remind_at: '2099-01-01T09:00'})})).json()));

  step('到点提醒：设置里「这个浏览器：没开」；详情写「这个浏览器没开到点提醒」');
  await page.reload();
  await page.waitForSelector('#app:not([hidden])');
  assert.strictEqual(await hint(), '这个浏览器：没开');
  await page.evaluate(id => { location.hash = `#/task/${id}`; }, t.id);
  await page.waitForSelector('#d-rows .d-row[data-a="remind"]');
  assert.match(await remindRow(), /这个浏览器没开到点提醒/);

  step('到点提醒：点「开提醒」→ 注册 sw.js、订阅报给服务端，详情改写「到点在这个浏览器上提醒」');
  await page.click('#me-btn');
  await page.click('[data-a="push"]');
  await page.waitForSelector('.dlg.push [data-a="on"]');
  await shot(page, 'push-off');
  await Promise.all([api(page, 'POST', '/api/push/subs'), page.click('.dlg.push [data-a="on"]')]);
  await page.waitForSelector('.dlg.push [data-a="test"]');
  assert.match(await page.textContent('.dlg.push'), /开着：.*（这个浏览器）/s);
  await shot(page, 'push-on');
  const mine = await page.evaluate(() => localStorage.getItem('td_push'));
  const [only, ...more] = await subs();
  assert.deepStrictEqual([only.id, more.length], [mine, 0]);
  assert.match(only.label, /^Chrome · (Linux|Mac|Windows)$/);  // 跟着跑测试的机器
  await page.route('**/api/push/test', r => r.fulfill({json: {ok: true}}));  // 假订阅推不过去：只看按钮接没接上
  await page.click('.dlg.push [data-a="test"]');
  await page.waitForSelector('#toast.show:has-text("推过去了")');
  await page.keyboard.press('Escape');
  assert.match(await remindRow(), /到点在这个浏览器上提醒/);

  step('到点提醒：刷新后补报一次，还开着（同一个订阅）');
  await Promise.all([api(page, 'POST', '/api/push/subs'), page.reload()]);
  await page.waitForSelector('#d-rows .d-row[data-a="remind"]');
  assert.strictEqual(await page.evaluate(() => localStorage.getItem('td_push')), mine);
  await page.waitForFunction(() => /到点在这个浏览器上提醒/.test(document.querySelector('#d-rows').textContent));

  step('到点提醒：推一条进 sw.js（CDP），弹出来的标题、按钮、换掉同一条的上一个');
  const cdp = await ctx.newCDPSession(page);
  const regs = [];
  cdp.on('ServiceWorker.workerRegistrationUpdated', e => regs.push(...e.registrations));
  await cdp.send('ServiceWorker.enable');
  await page.waitForFunction(() => navigator.serviceWorker.controller);
  for (let i = 0; i < 20 && !regs.some(r => r.scopeURL === `${BASE}/` && !r.isDeleted); i++) await sleep(50);
  const reg = regs.find(r => r.scopeURL === `${BASE}/` && !r.isDeleted);
  for (const body of ['今天截止', '跟进 · 今天截止']) {
    await cdp.send('ServiceWorker.deliverPushMessage', {origin: `${BASE}/`, registrationId: reg.registrationId,
      data: JSON.stringify({title: '推送冒烟', body, id: t.id, at: 4070908800, tz: 'Asia/Shanghai'})});
  }
  // waitForFunction 不等 Promise（Promise 本身就算真）：这边轮询
  const shown = () => page.evaluate(async () => (await (await navigator.serviceWorker.ready).getNotifications())
    .map(n => [n.title, n.body, n.tag, n.actions.map(a => a.title).join('/')]));
  let notes = [];
  for (let i = 0; i < 50 && !notes.some(n => n[1] === '跟进 · 今天截止'); i++) { await sleep(100); notes = await shown(); }
  assert.deepStrictEqual(notes, [['推送冒烟', '跟进 · 今天截止', t.id, '完成/10 分钟后']]);

  step('到点提醒：点了通知 → 打开那条；通知上的「10 分钟后」「完成」在 sw.js 里带 Cookie 改服务端，页面跟着重拉');
  // 无头浏览器点不了系统通知：直接调 sw.js 里点通知时调的那几个函数（open / act / laterAt），跑在真的 service worker 里
  const [sw] = ctx.serviceWorkers();
  const d = {title: '推送冒烟', id: t.id, tz: 'Asia/Shanghai'};
  await sw.evaluate(async () => (await self.registration.getNotifications()).forEach(n => n.close()));  // 点通知时先关它
  await page.evaluate(() => { location.hash = '#/important'; });
  await page.waitForSelector('#detail', {state: 'hidden'});
  await sw.evaluate(x => open(x), d);
  await page.waitForFunction(id => __todo.selected === id, t.id);
  const later = await sw.evaluate(async x => { const at = laterAt(x.tz, 10); await act(x, {remind_at: at}, '推迟上'); return at; }, d);
  await page.waitForFunction(([id, at]) => __todo.S.tasks.get(id).remind_at === at, [t.id, later]);
  await sw.evaluate(x => act(x, {completed: true}, '标上完成'), d);
  await page.waitForFunction(id => __todo.S.tasks.get(id).completed_at, t.id);
  assert.strictEqual(await sw.evaluate(async () => (await self.registration.getNotifications()).length), 0);  // 都改成了：没弹「没改成」

  step('到点提醒：点通知时页面正好在整份重拉（切回前台起的那次），推来的是没见过的任务 → 等拉完再打开，不报「不在了」');
  const fresh = await page.evaluate(async () => (await (await fetch('/api/tasks', {method: 'POST',
    headers: {'Content-Type': 'application/json'}, body: JSON.stringify({title: '别处建的'})})).json()));
  let release, boots = 0;
  const held = new Promise(r => { release = r; });
  await page.route('**/api/bootstrap', async r => { boots++; await held; await r.continue(); });
  await page.evaluate(() => { __todo.S.loadedAt = 0; dispatchEvent(new Event('focus')); });  // 切回前台：起一次整份重拉，压着不回
  for (let i = 0; i < 50 && !boots; i++) await sleep(20);
  assert.strictEqual(boots, 1);
  await sw.evaluate(x => open(x), {title: '别处建的', id: fresh.id, tz: 'Asia/Shanghai'});
  await sleep(300);  // 消息到了，页面在等
  release();
  await page.waitForFunction(id => __todo.selected === id, fresh.id, {timeout: 5000});
  assert.strictEqual(boots, 2);  // 压着的那次 + 点通知要的那次（压着的那次可能是推来以前起的）
  assert.strictEqual(await page.locator('#toast.show:has-text("不在了")').count(), 0);
  await page.unroute('**/api/bootstrap');

  step('到点提醒：别的浏览器上把这个删了 → 这里刷新后当关了，不加回去');
  await page.evaluate(async id => fetch(`/api/push/subs/${id}`, {method: 'DELETE'}), mine);
  await page.reload();
  await page.waitForSelector('#app:not([hidden])');
  await page.waitForFunction(() => !localStorage.getItem('td_push') && !localStorage.getItem('__fake_sub'));
  assert.deepStrictEqual(await subs(), []);
  assert.strictEqual(await hint(), '这个浏览器：没开');

  step('到点提醒：「关掉提醒」；再开，退出登录时一起退订（服务端删掉）');
  await page.click('#me-btn');
  await page.click('[data-a="push"]');
  await Promise.all([api(page, 'POST', '/api/push/subs'), page.click('.dlg.push [data-a="on"]')]);
  await page.waitForSelector('.dlg.push [data-a="off"]');
  await Promise.all([api(page, 'DELETE', '/api/push/subs/'), page.click('.dlg.push [data-a="off"]')]);
  await page.waitForSelector('.dlg.push [data-a="on"]');
  assert.deepStrictEqual(await subs(), []);
  await Promise.all([api(page, 'POST', '/api/push/subs'), page.click('.dlg.push [data-a="on"]')]);
  await page.waitForSelector('.dlg.push [data-a="off"]');
  assert.strictEqual((await subs()).length, 1);
  await page.keyboard.press('Escape');
  await page.click('#me-btn');
  await Promise.all([page.waitForURL('**/login.html'), page.click('[data-a="logout"]')]);
  const serverSubs = async () => (await (await fetch(`${BASE}/api/push`, {headers: {Cookie: `td_auth=${jwt(ADMIN)}`}})).json()).subs;
  assert.deepStrictEqual(await serverSubs(), []);
  assert.strictEqual(await page.evaluate(() => localStorage.getItem('__fake_sub')), null);

  step('到点提醒：「试一条」时推送服务说订阅失效（410）→ 这边也当关了，对话框换成「开提醒」');
  await ctx.addCookies([{name: 'td_auth', value: jwt(ADMIN), url: BASE}]);
  await page.goto(`${BASE}/#/myday`);
  await page.waitForSelector('#app:not([hidden])');
  await page.click('#me-btn');
  await page.click('[data-a="push"]');
  await Promise.all([api(page, 'POST', '/api/push/subs'), page.click('.dlg.push [data-a="on"]')]);
  await page.waitForSelector('.dlg.push [data-a="test"]');
  await page.unroute('**/api/push/test');
  await page.route('**/api/push/test', async r => {  // 跟 app.py 一样：推送服务回 410 → 服务端删掉那份、回 410
    for (const s of await serverSubs()) await fetch(`${BASE}/api/push/subs/${s.id}`, {method: 'DELETE', headers: {Cookie: `td_auth=${jwt(ADMIN)}`}});
    await r.fulfill({status: 410, json: {error: '这个浏览器的订阅已经失效了：再点「开提醒」'}});
  });
  await page.click('.dlg.push [data-a="test"]');
  await page.waitForSelector('.dlg.push [data-a="on"]');
  await page.waitForSelector('#toast.show:has-text("失效")');
  assert.deepStrictEqual(await page.evaluate(() => [localStorage.getItem('td_push'), localStorage.getItem('__fake_sub')]), [null, null]);
  await page.keyboard.press('Escape');
  assert.strictEqual(await hint(), '这个浏览器：没开');
  for (let i = errors.length - 1; i >= 0; i--) if (errors[i].includes('410')) errors.splice(i, 1);  // 上面故意回的 410

  step('到点提醒：退出登录时服务端没删成（500）也照样退订，不然退出以后这里还弹这人的提醒');
  await page.click('#me-btn');
  await page.click('[data-a="push"]');
  await Promise.all([api(page, 'POST', '/api/push/subs'), page.click('.dlg.push [data-a="on"]')]);
  await page.waitForSelector('.dlg.push [data-a="off"]');
  await page.keyboard.press('Escape');
  await page.route('**/api/push/subs/*', r => (r.request().method() === 'DELETE' ? r.fulfill({status: 500, json: {error: '坏了'}}) : r.continue()));
  await page.click('#me-btn');
  await Promise.all([page.waitForURL('**/login.html'), page.click('[data-a="logout"]')]);
  assert.strictEqual(await page.evaluate(() => localStorage.getItem('__fake_sub')), null);
  assert.strictEqual((await serverSubs()).length, 1);  // 服务端那份留着：下回推的时候推送服务回 410，自己删掉
  for (let i = errors.length - 1; i >= 0; i--) if (errors[i].includes('500')) errors.splice(i, 1);  // 上面故意回的 500
  await ctx.close();

  step('到点提醒：iPhone 上没装到主屏幕 → 说先添加到主屏幕');
  const ios = await newPage(browser, {viewport: {width: 390, height: 844}, isMobile: true, hasTouch: true,
    userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/143.0 Mobile/15E148 Safari/604.1'}, 'iPhone');
  await ios.context().addInitScript(() => { delete window.PushManager; });  // iPhone 的浏览器标签页里没有推送
  await ios.goto(`${BASE}/#/`);
  await ios.waitForSelector('#app:not([hidden])');
  await ios.click('#me-btn');
  assert.strictEqual(await ios.textContent('[data-a="push"] small'), 'iPhone 要先添加到主屏幕');
  await ios.click('[data-a="push"]');
  await ios.waitForSelector('.dlg.push');
  assert.match(await ios.textContent('.dlg.push'), /分享 → 添加到主屏幕/);
  assert.strictEqual(await ios.locator('.dlg.push [data-a="on"]').count(), 0);
  await shot(ios, 'push-iphone');
  await ios.context().close();
}

(async () => {
  fs.mkdirSync(OUT, {recursive: true});
  const browser = await chromium.launch({executablePath: process.env.CHROME_PATH});
  try {
    await desktop(browser);
    await mobile(browser);
    await dark(browser);
    await f3(browser);
    await login(browser);
    await pushes(browser);
    assert.deepStrictEqual(errors, [], '控制台有报错');
    console.log('全部通过');
  } catch (e) {
    console.error(`✗ 在「${current}」这一步：${e.message}`);
    if (errors.length) console.error(errors.join('\n'));
    if (lastPage && !lastPage.isClosed()) {
      await shot(lastPage, 'FAIL').catch(() => {});
      console.error(`当时的画面：${path.join(OUT, 'FAIL.png')}  hash=${await lastPage.evaluate(() => location.hash).catch(() => '?')}`);
    }
    process.exitCode = 1;
  } finally {
    await browser.close();
  }
})();
