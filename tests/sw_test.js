// static/sw.js 在 node 里跑：假的 self / registration / clients / fetch，派发 push、notificationclick 看它干了什么。
// 由 tests/test_sw.py 调（没有 node 就跳过）；也能直接 node tests/sw_test.js。过了印 ok，不过抛异常、退出码非 0。
const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const SRC = fs.readFileSync(path.join(__dirname, '..', 'static', 'sw.js'), 'utf8');
const NOW = 1797296400000;  // 2026-12-15 09:00 上海
// sw.js 在另一个 realm 里跑，它造的数组 / 对象跟这边的原型不同，deepStrictEqual 不认：记下来时先转成这边的
const plain = x => JSON.parse(JSON.stringify(x));

function load({wins = [], fetchImpl} = {}) {
  const calls = {shown: [], fetched: [], opened: [], claimed: 0, skipped: 0};
  const listeners = {};
  const ctx = {
    URL,
    console,
    clients: {
      claim: async () => { calls.claimed++; },
      matchAll: async () => wins,
      openWindow: async url => { calls.opened.push(url); },
    },
    registration: {showNotification: async (title, opts) => { calls.shown.push(plain({title, ...opts})); }},
    skipWaiting: () => { calls.skipped++; },
    addEventListener: (type, fn) => { listeners[type] = fn; },
    fetch: async (url, init) => {
      calls.fetched.push(plain({url, ...init, body: JSON.parse(init.body)}));
      return fetchImpl ? fetchImpl() : {ok: true, status: 200};
    },
  };
  ctx.self = ctx;
  vm.createContext(ctx);
  vm.runInContext(`Date.now = () => ${NOW};`, ctx);
  vm.runInContext(SRC, ctx, {filename: 'sw.js'});
  const fire = async (type, ev) => {
    const waits = [];
    listeners[type]({...ev, waitUntil: p => waits.push(p)});
    await Promise.all(waits);
  };
  return {calls, fire};
}

const win = (url = 'https://todo.example/#/myday') => {
  const w = {url, posted: [], focused: 0, postMessage: m => w.posted.push(plain(m)), focus: async () => { w.focused++; }};
  return w;
};
const pushEv = d => ({data: {json: () => d, text: () => JSON.stringify(d)}});
const clickEv = (d, action = '') => {
  const n = {data: d, closed: 0, close: () => { n.closed++; }};
  return {notification: n, action};
};
const D = {title: '交电费', body: '今天截止 · 家里', id: 'task_0001', at: 1797296400, tz: 'Asia/Shanghai'};

(async () => {
  // 装上就接管
  {
    const {calls, fire} = load();
    await fire('install', {});
    await fire('activate', {});
    assert.deepStrictEqual([calls.skipped, calls.claimed], [1, 1]);
  }
  // 推过来一条提醒：标题、下面一行、同一条换掉上一个、两个按钮、时间是提醒时刻
  {
    const {calls, fire} = load();
    await fire('push', pushEv(D));
    const n = calls.shown[0];
    assert.strictEqual(n.title, '交电费');
    assert.strictEqual(n.body, '今天截止 · 家里');
    assert.strictEqual(n.tag, 'task_0001');
    assert.strictEqual(n.renotify, true);
    assert.strictEqual(n.timestamp, 1797296400000);
    assert.deepStrictEqual(n.actions.map(a => a.title), ['完成', '10 分钟后']);
    assert.deepStrictEqual(n.data, D);
  }
  // 「试一条」：没有任务 id，不带按钮；推来的不是 JSON 也照样弹
  {
    const {calls, fire} = load();
    await fire('push', pushEv({title: '试一条', body: '到点提醒就长这样'}));
    await fire('push', {data: {json: () => { throw new SyntaxError('x'); }, text: () => 'hello'}});
    assert.deepStrictEqual(calls.shown.map(n => [n.title, n.body, n.tag, n.actions.length]),
      [['试一条', '到点提醒就长这样', 'todo-test', 0], ['待办提醒', 'hello', 'todo-test', 0]]);
  }
  // 点通知：有开着的待办页面 → 切过去、让它打开那条；登录页、白名单页不算
  {
    const admin = win('https://todo.example/admin.html'), app = win();
    const {calls, fire} = load({wins: [admin, app]});
    const ev = clickEv(D);
    await fire('notificationclick', ev);
    assert.strictEqual(ev.notification.closed, 1);
    assert.deepStrictEqual(app.posted, [{type: 'open', id: 'task_0001'}]);
    assert.deepStrictEqual([app.focused, admin.focused, admin.posted.length, calls.opened.length], [1, 0, 0, 0]);
  }
  // 没有开着的待办页面 → 开一个，直接到那条
  {
    const {calls, fire} = load({wins: [win('https://todo.example/login.html')]});
    await fire('notificationclick', clickEv(D));
    await fire('notificationclick', clickEv({title: '试一条'}));
    assert.deepStrictEqual(calls.opened, ['/#/task/task_0001', '/']);
  }
  // 「完成」：带着 Cookie 改服务端，开着的页面重拉
  {
    const app = win();
    const {calls, fire} = load({wins: [app]});
    await fire('notificationclick', clickEv(D, 'done'));
    const f = calls.fetched[0];
    assert.deepStrictEqual([f.url, f.method, f.credentials, f.headers['Content-Type']],
      ['/api/tasks/task_0001', 'PATCH', 'same-origin', 'application/json']);
    assert.deepStrictEqual(f.body, {completed: true});
    assert.deepStrictEqual(app.posted, [{type: 'changed'}]);
    assert.deepStrictEqual([calls.shown.length, calls.opened.length], [0, 0]);
  }
  // 「10 分钟后」：按用户时区（不是这台机器的时区）算到分钟
  {
    const {calls, fire} = load();
    await fire('notificationclick', clickEv(D, 'later'));
    await fire('notificationclick', clickEv({...D, tz: 'Europe/London'}, 'later'));
    assert.deepStrictEqual(calls.fetched.map(f => f.body), [{remind_at: '2026-12-15T09:10'}, {remind_at: '2026-12-15T01:10'}]);
  }
  // 没改成：再弹一条说清楚（不带按钮，点它打开那条）
  {
    let mode = 401;
    const {calls, fire} = load({fetchImpl: () => {
      if (mode === 'down') throw new TypeError('Failed to fetch');
      return {ok: false, status: mode};
    }});
    await fire('notificationclick', clickEv(D, 'done'));
    mode = 'down';
    await fire('notificationclick', clickEv(D, 'later'));
    mode = 404;
    await fire('notificationclick', clickEv(D, 'done'));
    assert.deepStrictEqual(calls.shown.map(n => [n.title, n.body, n.tag, n.actions.length]), [
      ['没标上完成：交电费', '登录过期了，点开处理', 'task_0001', 0],
      ['没推迟上：交电费', '网络不通，点开处理', 'task_0001', 0],
      ['没标上完成：交电费', '这条任务已经不在了，点开处理', 'task_0001', 0],
    ]);
    assert.strictEqual(calls.shown[0].data.id, 'task_0001');
  }
  console.log('ok');
})().catch(e => { console.error(e); process.exit(1); });
