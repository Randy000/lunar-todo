// 内存里的一份数据（GET /api/bootstrap 整份拿下来），外加各视图的筛选 / 排序 / 计数。
import {addDays, diffDays, nowParts} from './util.js';

export const S = {
  me: null,          // {id, tz, admin, settings}
  settings: {},
  lists: [],
  tasks: new Map(),  // id → task（含 steps）
  today: '',
  loadedAt: 0,
};

export function load(data) {
  S.me = data.me;
  S.settings = data.me.settings || {};
  S.lists = data.lists;
  S.tasks = new Map(data.tasks.map(t => [t.id, t]));
  S.loadedAt = Date.now();
  S.today = today();
}

export const tz = () => (S.me && S.me.tz) || 'Asia/Shanghai';
export const today = () => nowParts(tz()).date;
export const setting = (k, dflt) => (k in S.settings ? S.settings[k] : dflt);

export const listById = id => S.lists.find(l => l.id === id);
export const defaultList = () => S.lists.find(l => l.is_default);
export const userLists = () => S.lists.filter(l => !l.is_default)
  .sort((a, b) => a.position - b.position || a.created_at - b.created_at);

export function putTask(t) { S.tasks.set(t.id, t); }
export function dropTask(id) { S.tasks.delete(id); }
export function putList(l) {
  const i = S.lists.findIndex(x => x.id === l.id);
  if (i >= 0) S.lists[i] = l; else S.lists.push(l);
}
export function dropList(id) {
  S.lists = S.lists.filter(l => l.id !== id);
  for (const [k, t] of S.tasks) if (t.list_id === id) S.tasks.delete(k);
}

export const isOpen = t => !t.completed_at;
// 重要性（2026-12-02 用户要的「必须今天完成的用红字」）：0 普通 / 1 重要（星标）/ 2 紧急（没完成时标题标红）。
// 服务端 important 列存的就是档位，接口另回 important = 档位 ≥ 1；前端只看 importance
export const LEVELS = [[0, '普通'], [1, '重要'], [2, '紧急']];
export const urgent = t => t.importance >= 2 && isOpen(t);
// 「我的一天」= 手动加的（my_day 是今天）+ 截止日到了的（今天到期 / 逾期、还没完成；今天勾掉的留在「已完成」里）。
// 自动这一半是 2026-11-20 用户要的：到期不用每天手动加。只在前端算，库里 my_day 不动
export const pinnedMyDay = t => t.my_day === S.today;
const doneToday = t => !!t.completed_at && nowParts(tz(), new Date(t.completed_at * 1000)).date === S.today;
export const dueMyDay = t => !!t.due && t.due <= S.today && (isOpen(t) || doneToday(t));
export const inMyDay = t => pinnedMyDay(t) || dueMyDay(t);

// 「我的一天」分时段（2026-12-16 用户要的）：手动放过的（day_part）为准；没放过的，提醒在今天或更早的按钟点归，
// 没提醒、提醒在以后某天的（提前加进今天的）在「没安排」。自动那一半只在前端算，库里只存手动放的。
// app 的 Views.kt 照抄这几个，改一边要改另一边（分界也写在 static/api.md 里）
export const PARTS = [['', '没安排'], ['morning', '上午'], ['noon', '中午'], ['afternoon', '下午'], ['evening', '晚上']];
export function autoPart(t) {
  if (!t.remind_at || t.remind_at.slice(0, 10) > S.today) return '';
  const tm = t.remind_at.slice(11);
  return tm < '11:00' ? 'morning' : tm < '13:00' ? 'noon' : tm < '18:00' ? 'afternoon' : 'evening';
}
const partNo = t => Math.max(0, PARTS.findIndex(p => p[0] === (t.day_part || autoPart(t))));  // none、不认识的 = 没安排
export const partOf = t => PARTS[partNo(t)][0];
// 放到某个时段，day_part 存什么：本来就会自动归到那儿的存 null（跟着提醒走），放回「没安排」存 none
export const partValue = (t, part) => (part === autoPart(t) ? null : part || 'none');
// open = viewTasks 给的没完成的：四个时段都在（空的也能拖进去），「没安排」有任务才有
export const dayParts = open => PARTS.map(([k, name]) => [k, name, open.filter(t => partOf(t) === k)]).filter(g => g[0] || g[2].length);

// 「推迟到明天」（2026-11-20）：照抄 store.py 的 _postpone()（服务端是准，这里只为乐观更新、决定显不显按钮）。
// 截止日期今天或更早 → 明天（重复任务可选两种排法，见 actions.js 的 askPostpone）；否则手动加进今天「我的一天」的 → my_day 记明天。
// 提醒在今天或更早 → 明天同一时间。按「重算」排的新规则等服务端回来
export const postponeMovesDue = t => !!t.due && t.due <= S.today;
export const canPostpone = t => isOpen(t) && (postponeMovesDue(t) || t.my_day === S.today);
// 「推迟到今天」（2026-11-26）：只给逾期的，截止日期 → 今天，以前的提醒 → 今天同一时间（过了点的服务端记成已提醒）
export const isOverdue = t => isOpen(t) && !!t.due && t.due < S.today;
export function postponed(t, to = 'tomorrow') {
  const out = {...t};
  if (to === 'today') {
    out.due = S.today; out.my_day = null;
    if (t.remind_at && t.remind_at.slice(0, 10) < S.today) out.remind_at = S.today + t.remind_at.slice(10);
    return out;
  }
  const t1 = addDays(S.today, 1);
  if (postponeMovesDue(t)) { out.due = t1; out.my_day = null; } else out.my_day = t1;
  if (t.remind_at && t.remind_at.slice(0, 10) <= S.today) { out.remind_at = t1 + t.remind_at.slice(10); out.reminded = false; }
  return out;
}

export const SMART = {
  myday: {name: '我的一天', icon: 'sun', color: 'blue'},
  open: {name: '还没做', icon: 'alert', color: 'orange'},
  important: {name: '重要', icon: 'star', color: 'pink'},
  planned: {name: '计划内', icon: 'cal', color: 'teal'},
};

// 「还没做」：照抄 store.py 的 open_groups() / _open_key()（服务端是准，/api/open、每日汇总用那一份）。
// 只比日期：截止早于今天 = 逾期，等于今天 = 今天，没有 = 无日期，1～7 天后 = 7 天内，再远 = 更远。改一边要改另一边。
const cmp = (x, y) => (x < y ? -1 : x > y ? 1 : 0);  // 跟 Python 一样按码位比，不用 localeCompare
export function openOrder(a, b) {
  return cmp(a.due || '', b.due || '') || (!a.remind_at - !b.remind_at) || cmp(a.remind_at || '', b.remind_at || '')
    || (b.importance - a.importance) || (a.created_at - b.created_at) || cmp(a.id, b.id);
}
export function openGroups() {
  const g = {overdue: [], today: [], no_date: [], upcoming: [], later: []};
  for (const t of S.tasks.values()) {
    if (t.completed_at) continue;
    if (!t.due) { g.no_date.push(t); continue; }
    const n = diffDays(S.today, t.due);
    g[n < 0 ? 'overdue' : n === 0 ? 'today' : n <= 7 ? 'upcoming' : 'later'].push(t);
  }
  for (const k of Object.keys(g)) g[k].sort(openOrder);
  return g;
}

const byPos = (a, b) => a.position - b.position || b.created_at - a.created_at;
// 「我的一天」的自定义顺序（2026-11-20）用 myday_pos，不用清单里的 position（一天里的任务来自好几个清单）：
// 没排过的（null：新加的、刚到期的）在最上面、新的在前（同一秒建的看清单里的位置，新的在上），排过的照 myday_pos。
// 编号只在服务端编（store.py 的 _reorder_myday）
const unranked = t => t.myday_pos == null;
const byMyDay = (a, b) => (unranked(b) - unranked(a)) || (a.myday_pos || 0) - (b.myday_pos || 0)
  || b.created_at - a.created_at || a.position - b.position;
const SORTERS = {
  '': byPos,
  important: (a, b) => (b.importance - a.importance) || byPos(a, b),
  due: (a, b) => ((a.due ? 0 : 1) - (b.due ? 0 : 1)) || (a.due || '').localeCompare(b.due || '') || byPos(a, b),
  alpha: (a, b) => a.title.localeCompare(b.title, 'zh-Hans-CN') || byPos(a, b),
  created: (a, b) => b.created_at - a.created_at,
  myday: (a, b) => (pinnedMyDay(b) - pinnedMyDay(a)) || byPos(a, b),
};
export const SORT_NAMES = {'': '自定义顺序', important: '重要性', due: '截止日期', myday: '已添加到「我的一天」',
  alpha: '按字母', created: '创建时间'};

export function sortTasks(arr, key = '', desc = false) {
  const out = [...arr].sort(SORTERS[key] || byPos);
  return desc ? out.reverse() : out;
}

// 智能清单的排序存在用户设置里（sort.myday …），自建清单的存在清单上。key '' = 自定义顺序（能拖）：自建清单、「我的一天」才有
export function viewSort(view) {
  if (view.kind === 'open') return {key: '', desc: false};  // 顺序固定（跟 /api/open 一样），不给排序
  if (view.kind === 'list') {
    const l = listById(view.id);
    return {key: l ? l.sort : '', desc: l ? l.sort_desc : false};
  }
  const dflt = view.kind === 'planned' ? 'due' : view.kind === 'myday' ? '' : 'created';
  return {key: setting(`sort.${view.kind}`, dflt), desc: setting(`desc.${view.kind}`, false)};
}

function matches(t, q) {
  if (t.title.toLowerCase().includes(q) || t.note.toLowerCase().includes(q)) return true;
  return t.steps.some(s => s.title.toLowerCase().includes(q));
}

// 一个视图里有哪些任务：open = 没完成的，done = 完成的（只有我的一天 / 清单 / 搜索显示已完成）
export function viewTasks(view) {
  const all = [...S.tasks.values()];
  let open = [], done = [];
  if (view.kind === 'myday') {
    const mine = all.filter(inMyDay);
    open = mine.filter(isOpen); done = mine.filter(t => !isOpen(t));
  } else if (view.kind === 'important') {
    open = all.filter(t => t.importance && isOpen(t));
  } else if (view.kind === 'planned') {
    open = all.filter(t => t.due && isOpen(t));
  } else if (view.kind === 'open') {
    open = all.filter(isOpen).sort(openOrder);
    return {open, done};
  } else if (view.kind === 'list') {
    const mine = all.filter(t => t.list_id === view.id);
    open = mine.filter(isOpen); done = mine.filter(t => !isOpen(t));
  } else if (view.kind === 'search') {
    const q = view.q.trim().toLowerCase();
    if (q) {
      const hit = all.filter(t => matches(t, q));
      open = hit.filter(isOpen); done = hit.filter(t => !isOpen(t));
    }
  }
  const {key, desc} = viewSort(view);
  open = !key && view.kind === 'myday' ? open.sort(byMyDay) : sortTasks(open, key, desc);
  if (view.kind === 'myday') open.sort((a, b) => partNo(a) - partNo(b));  // 先按时段，组内还是上面排好的
  return {open, done: done.sort((a, b) => b.completed_at - a.completed_at)};
}

// open = 逾期 + 今天到期（侧栏「还没做」的数），overdue = 其中逾期的（有就标红）
export function counts() {
  const c = {myday: 0, important: 0, planned: 0, open: 0, overdue: 0};
  for (const t of S.tasks.values()) {
    if (!isOpen(t)) continue;
    if (inMyDay(t)) c.myday++;
    if (t.importance) c.important++;
    if (t.due) {
      c.planned++;
      if (t.due <= S.today) c.open++;
      if (t.due < S.today) c.overdue++;
    }
    c[t.list_id] = (c[t.list_id] || 0) + 1;
  }
  return c;
}
