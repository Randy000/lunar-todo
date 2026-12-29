// 到点提醒（网页推送，2026-12-18）：这个浏览器开没开、开 / 关、试一条。服务端到点推，/sw.js 弹通知。
// - iPhone / iPad：要先「添加到主屏幕」、从主屏幕打开才有推送（iOS 16.4 起），开之前那里还要再登录一次。
// - 开要在点按里调 enable()：iOS 只认用户点出来的通知权限请求，所以 requestPermission 是头一个调用。
// - 这个浏览器的订阅在服务端的 id 记在 localStorage（td_push）：详情里「到点在这个浏览器上弹」、设置里标「这个浏览器」靠它。
// 订阅不是任务数据，不进 bootstrap，也不走 actions.js 的 enqueue()（跟 API 令牌一样直接调接口）。
import {api} from './api.js';

const KEY = 'td_push';
const UA = navigator.userAgent;

export const pushId = () => localStorage.getItem(KEY);
export const isIOS = () => /iPhone|iPad|iPod/.test(UA) || (/Macintosh/.test(UA) && navigator.maxTouchPoints > 1);
export const isAndroid = () => /Android/.test(UA);
const standalone = () => matchMedia('(display-mode: standalone)').matches || navigator.standalone === true;
const supported = () => window.isSecureContext && 'serviceWorker' in navigator && 'PushManager' in window && 'Notification' in window;

// 'on' 开着 / 'off' 没开 / 'denied' 通知被浏览器拦了 / 'ios' iPhone 要先装到主屏幕 / 'no' 这个浏览器不支持
export function status() {
  if (!supported()) return isIOS() && !standalone() ? 'ios' : 'no';
  if (Notification.permission === 'denied') return 'denied';
  return pushId() && Notification.permission === 'granted' ? 'on' : 'off';
}

// 设置里列出来认得出是哪个：「Chrome · Mac」「iPhone 主屏幕」
function label() {
  if (isIOS() && standalone()) return `${/iPad|Macintosh/.test(UA) ? 'iPad' : 'iPhone'} 主屏幕`;
  const b = /Edg\//.test(UA) ? 'Edge' : /Firefox\//.test(UA) ? 'Firefox' : /Chrome\/|CriOS/.test(UA) ? 'Chrome'
    : /Safari\//.test(UA) ? 'Safari' : '浏览器';
  const os = isIOS() ? (/iPad|Macintosh/.test(UA) ? 'iPad' : 'iPhone') : isAndroid() ? '安卓' : /Mac OS X/.test(UA) ? 'Mac'
    : /Windows/.test(UA) ? 'Windows' : /CrOS/.test(UA) ? 'ChromeOS' : /Linux/.test(UA) ? 'Linux' : '';
  return os ? `${b} · ${os}` : b;
}

const keyBytes = k => Uint8Array.from(atob(k.replace(/-/g, '+').replace(/_/g, '/')), c => c.charCodeAt(0));
function sameKey(buf, k) {
  if (!buf) return false;
  const a = new Uint8Array(buf), b = keyBytes(k);
  return a.length === b.length && a.every((x, i) => x === b[i]);
}

const register = () => navigator.serviceWorker.register('/sw.js', {scope: '/'});  // 注册过的 = 顺便查 sw.js 有没有更新

// 回 null = 补报时服务端说没有了（gone）
async function report(sub, refresh = false) {
  const r = await api('POST', '/api/push/subs', {...sub.toJSON(), label: label(), refresh});
  const old = pushId();
  if (r.gone) { localStorage.removeItem(KEY); return null; }
  localStorage.setItem(KEY, r.id);
  if (old && old !== r.id) api('DELETE', `/api/push/subs/${encodeURIComponent(old)}`).catch(() => {});
  return r;
}

// 换了钥匙（服务器的 vapid.pem 丢了重建）的旧订阅推不过来：退掉重订
async function subscribe(reg, key) {
  let sub = await reg.pushManager.getSubscription();
  if (sub && !sameKey(sub.options.applicationServerKey, key)) { await sub.unsubscribe(); sub = null; }
  return sub || reg.pushManager.subscribe({userVisibleOnly: true, applicationServerKey: keyBytes(key)});
}

// 点「开提醒」：通知权限 → 注册 sw.js → 订阅 → 报给服务端。不成就抛带中文说明的 Error
export async function enable() {
  const perm = Notification.requestPermission();  // 先调它：iOS 只认点按当场发出的请求
  const regP = register(), keyP = api('GET', '/api/push');
  regP.catch(() => {}); keyP.catch(() => {});
  const p = await perm;
  if (p !== 'granted') throw new Error(p === 'denied' ? '通知被浏览器拦了，到网站设置里允许通知' : '没给通知权限');
  const [reg, {key}] = await Promise.all([regP, keyP]);
  await navigator.serviceWorker.ready;
  let sub;
  try {
    sub = await subscribe(reg, key);
  } catch (err) {
    throw new Error(`浏览器没订上推送（${err.name || err.message}）`);
  }
  return report(sub);
}

// 浏览器这边退订（不问服务端）：以后推送服务对这个地址回 410，服务端那份下回推的时候自己删掉
export async function unsubscribe() {
  localStorage.removeItem(KEY);
  try {
    const reg = await navigator.serviceWorker.getRegistration('/');
    const sub = reg && await reg.pushManager.getSubscription();
    if (sub) await sub.unsubscribe();
  } catch { /* 浏览器这边退不掉也没事：服务端删了就不推了 */ }
}

// 点「关掉提醒」：服务端删掉，浏览器这边退订。服务端删不掉（断网）抛出去，id 留着下回再删
export async function disable() {
  const id = pushId();
  if (id) {
    try { await api('DELETE', `/api/push/subs/${encodeURIComponent(id)}`); } catch (err) { if (err.status !== 404) throw err; }
  }
  await unsubscribe();
}

// 退出登录：服务端删、浏览器退订一起做，不抛。服务端删不掉（登录过期、断网、慢）也照样退订——
// 不退订的话推送服务照收，退出以后这个浏览器还弹这人的提醒
export function logout() {
  const id = pushId();
  return Promise.allSettled([id && api('DELETE', `/api/push/subs/${encodeURIComponent(id)}`), unsubscribe()]);
}

// 打开网页时：开着的就再报一次（顺便查 sw.js 更新、钥匙换了就重订）。服务端说没有（在别处删了、推送服务说失效了、
// 换了人登录）就当关了：退订，别把删掉的又加回去
export async function refresh() {
  if (!supported() || Notification.permission !== 'granted') {
    if (pushId() && supported() && Notification.permission === 'denied') localStorage.removeItem(KEY);
    return;
  }
  const reg = await navigator.serviceWorker.getRegistration('/');
  const sub = reg && await reg.pushManager.getSubscription();
  if (!sub) { localStorage.removeItem(KEY); return; }
  reg.update().catch(() => {});
  const {key} = await api('GET', '/api/push');
  if (!sameKey(sub.options.applicationServerKey, key)) return report(await subscribe(reg, key));
  if (!await report(sub, true)) await sub.unsubscribe().catch(() => {});
}

// 设置里「试一条」：当场推给这个浏览器
export const test = () => api('POST', '/api/push/test', {id: pushId()});
export const list = () => api('GET', '/api/push');
export const remove = id => api('DELETE', `/api/push/subs/${encodeURIComponent(id)}`);
