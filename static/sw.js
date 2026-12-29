// 网页推送的 service worker（2026-12-18）：服务端（bot.py → webpush.py）到点推一条，这里弹系统通知。
// 只管推送和点通知：不缓存、不拦请求（没有 fetch 处理），页面照旧走网络，/v/<版本号>/ 那套不受影响。
// 推过来的：{title, body, id（任务 id，空 = 设置里的「试一条」）, at（提醒时刻 UTC 秒）, tz（用户时区）}
// 通知上的按钮照安卓 app：「完成」「10 分钟后」（Chrome 最多两个；iPhone 不显示按钮，点了打开那条）。
// 测试：tests/sw_test.js（node 里假的 self / clients / fetch）。

const ACTIONS = [{action: 'done', title: '完成'}, {action: 'later', title: '10 分钟后'}];

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));

self.addEventListener('push', e => {
  let d = {};
  try { d = (e.data && e.data.json()) || {}; } catch { d = {title: '待办提醒', body: e.data ? e.data.text() : ''}; }
  e.waitUntil(show(d));
});

function show(d, actions = !!d.id) {
  return self.registration.showNotification(d.title || '待办提醒', {
    body: d.body || '',
    tag: d.id || 'todo-test',  // 同一条任务的跟进换掉上一个，不堆一串
    renotify: true,
    icon: '/icons/icon-192.png',
    timestamp: d.at ? d.at * 1000 : Date.now(),
    actions: actions ? ACTIONS : [],
    data: d,
  });
}

self.addEventListener('notificationclick', e => {
  const n = e.notification;
  const d = n.data || {};
  n.close();
  if (d.id && e.action === 'done') e.waitUntil(act(d, {completed: true}, '标上完成'));
  else if (d.id && e.action === 'later') e.waitUntil(act(d, {remind_at: laterAt(d.tz, 10)}, '推迟上'));
  else e.waitUntil(open(d));
});

// 通知上的按钮：直接改服务端（带着网页的 Cookie），开着的页面跟着重拉。没改成就再弹一条说清楚，点它打开那条
async function act(d, body, what) {
  let res = null;
  try {
    res = await fetch(`/api/tasks/${encodeURIComponent(d.id)}`, {
      method: 'PATCH', credentials: 'same-origin', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
    });
  } catch { /* 网络不通 */ }
  if (res && res.ok) return tell({type: 'changed'});
  const why = !res ? '网络不通' : res.status === 401 ? '登录过期了' : res.status === 404 ? '这条任务已经不在了' : `出错了（${res.status}）`;
  return show({...d, title: `没${what}：${d.title || ''}`, body: `${why}，点开处理`}, false);
}

// 用户时区里 n 分钟以后，YYYY-MM-DDTHH:MM（跟安卓的 plusMinutes 一样，到分钟）
function laterAt(tz, n) {
  const f = new Intl.DateTimeFormat('en-CA', {timeZone: tz || 'Asia/Shanghai', year: 'numeric', month: '2-digit',
    day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23'});
  const p = Object.fromEntries(f.formatToParts(new Date(Date.now() + n * 60000)).map(x => [x.type, x.value]));
  return `${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}`;
}

async function tell(msg) {
  for (const c of await self.clients.matchAll({type: 'window', includeUncontrolled: true})) c.postMessage(msg);
}

// 点通知：有开着的待办页面就切过去、打开那条（main.js 收 open）；没有就开一个
async function open(d) {
  const wins = await self.clients.matchAll({type: 'window', includeUncontrolled: true});
  const w = wins.find(c => new URL(c.url).pathname === '/');
  if (w) {
    if (d.id) w.postMessage({type: 'open', id: d.id});
    try { await w.focus(); } catch { /* 有的浏览器不让切 */ }
    return;
  }
  await self.clients.openWindow(d.id ? `/#/task/${encodeURIComponent(d.id)}` : '/');
}
