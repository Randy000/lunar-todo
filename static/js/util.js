// 小工具。日期一律是 'YYYY-MM-DD' 字符串，按「用户时区」解释（不用浏览器时区：设备和人可能不在一个时区）。

export const $ = (sel, root = document) => root.querySelector(sel);
export const $$ = (sel, root = document) => [...root.querySelectorAll(sel)];
export const WD = '一二三四五六日';

const ESC = {'&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'};
export const esc = s => String(s ?? '').replace(/[&<>"']/g, c => ESC[c]);

export function el(html) {
  const t = document.createElement('template');
  t.innerHTML = html.trim();
  return t.content.firstElementChild;
}

export const icon = (name, cls = 'ic') => `<svg class="${cls}" aria-hidden="true"><use href="#i-${name}"/></svg>`;

// 16 位 URL 安全随机 id（服务端认 [A-Za-z0-9_-]{8,40}）
export function newId() {
  const a = new Uint8Array(12);
  crypto.getRandomValues(a);
  return btoa(String.fromCharCode(...a)).replace(/\+/g, '-').replace(/\//g, '_');
}

export const pad = n => String(n).padStart(2, '0');
export const ymd = (y, m, d) => `${y}-${pad(m)}-${pad(d)}`;
export function parse(s) {
  const [y, m, d] = s.split('-').map(Number);
  return {y, m, d};
}
const utc = s => { const {y, m, d} = parse(s); return Date.UTC(y, m - 1, d); };
export function addDays(s, n) {
  const t = new Date(utc(s) + n * 86400000);
  return ymd(t.getUTCFullYear(), t.getUTCMonth() + 1, t.getUTCDate());
}
export const weekday = s => (new Date(utc(s)).getUTCDay() + 6) % 7;      // 0 = 周一
export const diffDays = (a, b) => Math.round((utc(b) - utc(a)) / 86400000); // b - a
export const daysInMonth = (y, m) => new Date(Date.UTC(y, m, 0)).getUTCDate();

// 用户时区的「现在」（传 at = 某个时刻就换算那个时刻）。格式器按时区缓存：「我的一天」筛选要逐条换算完成时间
const FMT = new Map();
export function nowParts(tz, at = new Date()) {
  if (!FMT.has(tz)) FMT.set(tz, new Intl.DateTimeFormat('en-CA', {
    timeZone: tz, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  }));
  const p = Object.fromEntries(FMT.get(tz).formatToParts(at).map(x => [x.type, x.value]));
  return {date: `${p.year}-${p.month}-${p.day}`, time: `${p.hour}:${p.minute}`, hour: Number(p.hour)};
}

// flush()：有攒着没发的就立刻发（不带参数 = 用最后一次的参数）；cancel()：扔掉攒着的
export function debounce(fn, ms) {
  let t = null, last = null;
  const run = () => { const a = last; last = null; t = null; if (a) fn(...a); };
  const wrapped = (...args) => { last = args; clearTimeout(t); t = setTimeout(run, ms); };
  wrapped.flush = (...args) => { if (args.length) last = args; clearTimeout(t); run(); };
  wrapped.cancel = () => { clearTimeout(t); t = null; last = null; };
  return wrapped;
}

export const isMobile = () => matchMedia('(max-width: 760px)').matches;
