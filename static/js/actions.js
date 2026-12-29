// 所有改动都走这里：先改本地、立刻重画（乐观），再以服务端回的为准；失败就退回去并提示。
// 同一条任务（同一个清单、设置）的请求排队发（queue），免得后发先至把新值盖成旧值。
import {api} from './api.js';
import {confirmDlg, menu, pickDlg, toast} from './popover.js';
import {S, canPostpone, defaultList, dropList, dropTask, isOverdue, listById, postponeMovesDue, postponed, putList, putTask,
  setting, today, urgent} from './state.js';
import {WD, addDays, newId, weekday} from './util.js';
import {relDay, lunarTag} from './cal.js';

let redraw = () => {};
export const setRedraw = fn => { redraw = fn; };

const queues = new Map();
let edits = 0;  // 本地改动的流水号：每改一次 +1，整份重拉靠它认出拉回来的是不是改之前的（fetchFresh）
function enqueue(key, job) {
  edits++;
  const prev = queues.get(key) || Promise.resolve();
  const next = prev.catch(() => {}).then(job);
  queues.set(key, next);
  next.finally(() => { if (queues.get(key) === next) queues.delete(key); });
  return next;
}

// 改一样东西（task:<id> / list:<id> / settings）前记一笔，回 latest()：回来时还是不是最近一次改它。
// 不是（连点两下，后面那个还在路上 / 已经删了）就别拿这次回来的往本地写——那是上一步的样子，
// 盖上去画面先退回上一步、等下一个回来再跳过去（勾上马上取消就来回翻两遍）。步骤只改自己那一步，不记
const marks = new Map();
let markSeq = 0;
function mark(key) {
  const n = ++markSeq;
  marks.set(key, n);
  return () => marks.get(key) === n;
}

// 等手上的请求都回来（等的时候又加进来的也等）
export async function idle() {
  while (queues.size) await Promise.all([...queues.values()].map(p => p.catch(() => {})));
}

// 整份重拉（main.js 的 reload）：先等手上的改动都存好再拉；拉的路上又改了东西，拉回来的就是改之前的，作废重拉。
// 2026-11-30 iPhone Chrome：切回页面（离上次拉过了 30 秒）马上勾一条，服务器已经按勾之前读好整份，
// 拿它一盖，刚勾掉的那条冒回来、等勾选请求回来再消失（列表一闪一跳）；勾选请求先回来的话，就一直显示没勾。
// 老在改、三回都没拉成就算了（回 null），下回切回来再拉
export async function fetchFresh(get, tries = 3) {
  for (let i = 0; i < tries; i++) {
    await idle();
    const n = edits;
    const data = await get();
    if (n === edits) return data;
  }
  return null;
}

const fail = e => toast(e.message || String(e), {err: true});
const nowSec = () => Math.floor(Date.now() / 1000);

// ---------- 任务 ----------
export async function createTask(fields) {
  const id = newId();
  const listId = fields.list_id || defaultList().id;
  let minPos = 0;
  for (const t of S.tasks.values()) if (t.list_id === listId) minPos = Math.min(minPos, t.position);
  const importance = fields.importance || 0;
  putTask({id, list_id: listId, title: fields.title, note: '', importance, important: importance > 0,
    my_day: fields.my_day ? today() : null, due: fields.due || null, remind_at: null, reminded: false, repeat: null,
    repeat_text: '', completed_at: null, position: minPos - 1, day_part: null, created_at: nowSec(), updated_at: nowSec(), steps: []});
  redraw();
  const latest = mark(`task:${id}`);
  return enqueue(id, async () => {
    try {
      const t = await api('POST', '/api/tasks', {id, ...fields, list_id: listId});
      if (latest()) putTask(t);
    } catch (e) {
      dropTask(id);
      fail(e);
    }
    redraw();
  });
}

function localPatch(t, f) {
  const out = {...t};
  for (const [k, v] of Object.entries(f)) {
    if (k === 'completed') out.completed_at = v ? nowSec() : null;
    else if (k === 'my_day') out.my_day = v ? today() : null;
    else if (k === 'postpone') Object.assign(out, postponed(out, f.postpone_to));
    else if (k === 'importance') { out.importance = v; out.important = v > 0; }
    else if (k !== 'repeat' && k !== 'postpone_to' && k !== 'due') out[k] = v;  // 重复 / 截止日期要等服务端排
  }
  return out;
}

export function patchTask(id, fields) {
  const before = S.tasks.get(id);
  if (!before) return Promise.resolve(null);
  putTask(localPatch(before, fields));
  redraw();
  const latest = mark(`task:${id}`);
  return enqueue(id, async () => {
    try {
      const r = await api('PATCH', `/api/tasks/${id}`, fields);
      if (latest()) putTask(r.task);
      if (r.created) putTask(r.created);
      if (r.removed) dropTask(r.removed);  // 取消完成：服务端收回了原样的下一次
      redraw();
      return r;
    } catch (e) {
      if (S.tasks.has(id)) putTask(before);
      redraw();
      fail(e);
      return null;
    }
  });
}

// 勾完成「叮」一声（2026-11-20 用户要的：不然感觉不到点了），设置里能关。Web Audio 现合成：不用下载音频文件，
// 也不会把正在放的音乐停掉；手机开着静音时不响。iOS 只让在点击的那一下里建 / 唤醒 AudioContext，
// 所以要在点击事件里同步调（toggleDone 在 await 之前调）
let audio = null;
function ding() {
  if (!setting('sound', true)) return;
  try {
    const AC = window.AudioContext || window.webkitAudioContext;
    if (!AC) return;
    audio = audio || new AC();
    if (audio.state !== 'running') Promise.resolve(audio.resume()).catch(() => {});
    const t0 = audio.currentTime + 0.01;
    // 基音 + 一个不成整数倍的高泛音（小铃铛的味道），高的散得快
    for (const [freq, peak, len] of [[1318.5, 0.25, 0.8], [3640, 0.07, 0.25]]) {
      const osc = audio.createOscillator();
      const amp = audio.createGain();
      osc.frequency.value = freq;
      amp.gain.setValueAtTime(0.0001, t0);
      amp.gain.exponentialRampToValueAtTime(peak, t0 + 0.006);
      amp.gain.exponentialRampToValueAtTime(0.0001, t0 + len);
      osc.connect(amp);
      amp.connect(audio.destination);
      osc.start(t0);
      osc.stop(t0 + len + 0.02);
    }
  } catch { /* 放不出来就算了，不耽误勾选 */ }
}

export async function toggleDone(id) {
  const t = S.tasks.get(id);
  if (!t) return;
  if (!t.completed_at) ding();
  const r = await patchTask(id, {completed: !t.completed_at});
  if (r && r.created) {
    const d = r.created.due;
    toast(`下一次：${relDay(d, today())}（${lunarTag(d).text}）`);
  }
}

// 批量完成（2026-11-28 用户要的）：标题按钮弹勾选框（默认不勾：完成不像推迟，误勾了要一条条找回来），只完成勾上的。
// 重复任务照单条一样，服务端清掉本条的重复、生成下一次
export async function completeMany(ids) {
  const open = list => list.filter(id => { const t = S.tasks.get(id); return t && !t.completed_at; });
  ids = open(ids);
  if (!ids.length) return;
  ids = await pickDlg('批量完成', ids.map(id => {
    const t = S.tasks.get(id), l = listById(t.list_id);
    const sub = [l ? (l.is_default ? '任务' : l.name) : '', t.due ? `${relDay(t.due, today())}到期` : '', t.repeat_text || ''];
    return {id, label: t.title, sub: sub.filter(Boolean).join(' · '), urgent: urgent(t)};
  }), {ok: n => (n ? `完成 ${n} 条` : '完成'), checked: false});
  if (!ids || !(ids = open(ids)).length) return;
  ding();
  const rs = (await Promise.all(ids.map(id => patchTask(id, {completed: true})))).filter(Boolean);
  if (!rs.length) return;
  const next = rs.filter(r => r.created);
  toast(`已完成 ${rs.length} 条${next.length ? `，${next.length} 条重复任务排了下一次` : ''}`);
}

// ---------- 推迟到明天 / 今天 ----------
// to：tomorrow = 推迟到明天（今天或更早的）；today = 逾期的推迟到今天（2026-11-26）
const postponable = (ids, to) => ids.filter(id => {
  const t = S.tasks.get(id);
  return t && (to === 'today' ? isOverdue(t) : canPostpone(t));
});
const dayTag = to => { const d = to === 'today' ? today() : addDays(today(), 1); return `周${WD[weekday(d)]} · ${lunarTag(d).text}`; };
const dayName = to => (to === 'today' ? '今天' : '明天');

// 一条或好几条。mode：keep = 重复日期不变（只挪这一次）/ shift = 按推迟的日期重算以后的重复。
// 规则在服务端（store.py 的 _postpone、repeat.py 的 rebase），这里先挪走再以回来的为准
export async function postpone(ids, mode = 'keep', to = 'tomorrow') {
  ids = postponable(ids, to);
  if (!ids.length) return;
  const body = to === 'today' ? {postpone: mode, postpone_to: 'today'} : {postpone: mode};
  const rs = (await Promise.all(ids.map(id => patchTask(id, body)))).filter(Boolean);
  if (!rs.length) return;
  let msg = `${rs.length > 1 ? `${rs.length} 条` : ''}已推迟到${dayName(to)}（${dayTag(to)}）`;
  if (rs.length === 1 && mode === 'shift' && rs[0].task.repeat_text) msg += `，以后${rs[0].task.repeat_text}`;
  toast(msg);
}

// 先问再推（详情、长按菜单、「我的一天」一键全推都走这里）。要挪截止日期的重复任务，两种排法
// （重复日期不变 / 按推迟的日期重算）排出来不一样才问：每天这类一样的直接推。排成什么样只在服务端算（/api/postpone/preview）。
// bulk = 「我的一天」标题按钮：先挑推哪几条（2026-11-26 用户要的；2026-11-28 改默认不勾）；逾期的推到今天不问：用户要的就是一键
export async function askPostpone(anchor, ids, {bulk = false, to = 'tomorrow'} = {}) {
  ids = postponable(ids, to);
  if (!ids.length) return;
  if (bulk && to !== 'today') {
    ids = await pickDlg(`推迟到明天（${dayTag(to)}）`, ids.map(id => {
      const t = S.tasks.get(id), l = listById(t.list_id);
      const sub = [l ? (l.is_default ? '任务' : l.name) : '', t.due ? `${relDay(t.due, today())}到期` : '', t.repeat_text || ''];
      return {id, label: t.title, sub: sub.filter(Boolean).join(' · '), urgent: urgent(t)};  // 必须今天做的标红：推之前看一眼
    }), {ok: n => (n ? `推迟 ${n} 条` : '推迟'), checked: false});
    if (!ids || !(ids = postponable(ids, to)).length) return;
  }
  const rep = ids.filter(id => { const t = S.tasks.get(id); return t.repeat && (to === 'today' || postponeMovesDue(t)); });
  let diff = [];
  if (rep.length) {
    try {
      const p = await api('POST', '/api/postpone/preview', to === 'today' ? {ids: rep, to} : {ids: rep});
      diff = rep.filter(id => p.tasks[id] && p.tasks[id].shift && S.tasks.has(id))
        .map(id => ({title: S.tasks.get(id).title, ...p.tasks[id]}));
    } catch (e) {
      fail(e);
      return;
    }
  }
  if (!diff.length) return postpone(ids, 'keep', to);
  const next = o => (o.next.length ? `下次 ${relDay(o.next[0], today())}` : '以后没有了');
  let keepSub, shiftSub;
  if (diff.length === 1) {
    const x = diff[0];
    const who = bulk ? `${x.title}：` : '';
    keepSub = `${who}${x.keep.repeat_text}，${next(x.keep)}`;
    shiftSub = `${who}${x.shift.repeat_text !== x.keep.repeat_text ? `改成${x.shift.repeat_text}，` : ''}${next(x.shift)}`;
  } else {
    const who = diff.slice(0, 2).map(x => x.title).join('、') + (diff.length > 2 ? ` 等 ${diff.length} 条` : '');
    keepSub = `${who}：以后照旧`;
    shiftSub = `${who}：以后从${dayName(to)}起算`;
  }
  const head = bulk ? (to === 'today' ? `逾期的 ${ids.length} 条` : `${ids.length} 条`) : '';
  menu(anchor && anchor.isConnected ? anchor : null, `${head}推迟到${dayName(to)}（${dayTag(to)}）`, [
    {label: '重复日期不变', sub: keepSub, icon: 'later', onClick: () => postpone(ids, 'keep', to)},
    {label: '按推迟的日期重算', sub: shiftSub, icon: 'repeat', onClick: () => postpone(ids, 'shift', to)},
  ]);
}

export async function deleteTask(id) {
  const t = S.tasks.get(id);
  if (!t) return false;
  if (!await confirmDlg(`删除「${t.title}」？`, '删掉就找不回来了。')) return false;
  const cur = S.tasks.get(id) || t;
  dropTask(id);
  redraw();
  mark(`task:${id}`);  // 还在路上的修改回来，别把删掉的放回去
  return enqueue(id, async () => {
    try {
      await api('DELETE', `/api/tasks/${id}`);
      return true;
    } catch (e) {
      putTask(cur);
      redraw();
      fail(e);
      return false;
    }
  });
}

// ---------- 步骤 ----------
function withSteps(taskId, fn) {
  const t = S.tasks.get(taskId);
  if (!t) return null;
  const before = t;
  putTask({...t, steps: fn([...t.steps])});
  redraw();
  return before;
}

export function addStep(taskId, title) {
  const id = newId();
  const before = withSteps(taskId, steps => [...steps, {id, title, done: false, position: 1e9}]);
  if (!before) return null;
  return enqueue(taskId, async () => {
    try {
      const s = await api('POST', `/api/tasks/${taskId}/steps`, {id, title});
      const t = S.tasks.get(taskId);
      if (t) putTask({...t, steps: t.steps.map(x => (x.id === id ? s : x))});
    } catch (e) {
      const t = S.tasks.get(taskId);
      if (t) putTask({...t, steps: t.steps.filter(x => x.id !== id)});
      fail(e);
    }
    redraw();
  });
}

export function patchStep(taskId, stepId, fields) {
  const before = withSteps(taskId, steps => steps.map(s => (s.id === stepId ? {...s, ...fields} : s)));
  if (!before) return null;
  return enqueue(taskId, async () => {
    try {
      const s = await api('PATCH', `/api/steps/${stepId}`, fields);
      const t = S.tasks.get(taskId);
      if (t) putTask({...t, steps: t.steps.map(x => (x.id === stepId ? s : x))});
    } catch (e) {
      putTask(before);
      fail(e);
    }
    redraw();
  });
}

export function deleteStep(taskId, stepId) {
  const before = withSteps(taskId, steps => steps.filter(s => s.id !== stepId));
  if (!before) return null;
  return enqueue(taskId, async () => {
    try {
      await api('DELETE', `/api/steps/${stepId}`);
    } catch (e) {
      putTask(before);
      fail(e);
      redraw();
    }
  });
}

// ---------- 清单 ----------
// 清单、设置也走 enqueue：整份重拉要等它们存好、认得出拉的路上改过（fetchFresh）
export function createList(name) {
  const id = newId();
  return enqueue(`list:${id}`, async () => {
    try {
      const l = await api('POST', '/api/lists', {id, name, color: 'blue'});
      putList(l);
      redraw();
      return l;
    } catch (e) {
      fail(e);
      return null;
    }
  });
}

export function patchList(id, fields) {
  const before = listById(id);
  if (!before) return Promise.resolve();
  putList({...before, ...fields});
  redraw();
  const latest = mark(`list:${id}`);
  return enqueue(`list:${id}`, async () => {
    try {
      const l = await api('PATCH', `/api/lists/${id}`, fields);
      if (latest()) putList(l);
    } catch (e) {
      putList(before);
      fail(e);
    }
    redraw();
  });
}

export async function deleteList(id) {
  const l = listById(id);
  if (!l) return false;
  const n = [...S.tasks.values()].filter(t => t.list_id === id).length;
  if (!await confirmDlg(`删除清单「${l.name}」？`, n ? `里面的 ${n} 条任务会一起删掉，找不回来。` : '')) return false;
  return enqueue(`list:${id}`, async () => {
    try {
      await api('DELETE', `/api/lists/${id}`);
      dropList(id);
      redraw();
      return true;
    } catch (e) {
      fail(e);
      return false;
    }
  });
}

// ---------- 拖动排序 ----------
// 「我的一天」（myday）：先照拖完的样子临时编号，再换成服务端回的（它连看不见的排过的任务一起重编，见 store.py 的
// _reorder_myday），没存上就退回去。同一种排序排队发；连着拖两下，只认最后一下回来的，免得画面先跳回前一下的样子
const setEach = (field, m) => Object.entries(m).forEach(([id, v]) => { const t = S.tasks.get(id); if (t) t[field] = v; });
const reorderSeq = {};
// parts = {id: day_part}：「我的一天」里拖到了别的时段。跟顺序一个请求存：拆成改任务 + 排序两个，哪个先回来不一定，
// 改任务的回包带着拖之前的 myday_pos，画面会先跳回去；手机切走时还可能只存上一半
export function reorder(kind, ids, parent, parts = null) {
  const apply = (items) => ids.forEach((id, i) => { const x = items(id); if (x) x.position = i + 1; });
  let undo = null;
  if (kind === 'tasks') apply(id => S.tasks.get(id));
  else if (kind === 'lists') apply(id => listById(id));
  else if (kind === 'myday') {
    const get = (id, field) => (S.tasks.get(id) || {})[field];
    const before = Object.fromEntries(ids.map(id => [id, get(id, 'myday_pos')]));
    const was = Object.entries(parts || {}).map(([id, v]) => [id, v, get(id, 'day_part')]);
    undo = latest => {
      if (latest) setEach('myday_pos', before);
      // 顺序后一下的请求里有整份，时段只有这个请求带着：没存上就退，后来又改过的不动
      setEach('day_part', Object.fromEntries(was.filter(([id, v]) => get(id, 'day_part') === v).map(([id, , old]) => [id, old])));
    };
    setEach('myday_pos', Object.fromEntries(ids.map((id, i) => [id, i + 1])));
    setEach('day_part', parts || {});
  } else if (kind === 'steps') {
    const t = S.tasks.get(parent);
    if (t) {
      const byId = new Map(t.steps.map(s => [s.id, s]));
      putTask({...t, steps: ids.map((id, i) => ({...byId.get(id), position: i + 1})).filter(s => s.id)});
    }
  }
  redraw();
  const n = reorderSeq[kind] = (reorderSeq[kind] || 0) + 1;
  return enqueue(`reorder:${kind}`, async () => {
    try {
      const r = await api('POST', '/api/reorder', {kind, ids, parent, ...(parts && {day_part: parts})});
      if (r.myday_pos && n === reorderSeq[kind]) {
        setEach('myday_pos', r.myday_pos);
        setEach('day_part', parts || {});  // 拖之前刚点的星标之类这时候才回来的话，带的是旧时段：再套一遍
        redraw();
      }
    } catch (e) {
      if (undo) { undo(n === reorderSeq[kind]); redraw(); }
      fail(e);
    }
  });
}

// ---------- 设置 ----------
export function setSettings(changes) {
  const before = S.settings;
  S.settings = {...S.settings, ...changes};
  redraw();
  const latest = mark('settings');
  return enqueue('settings', async () => {
    try {
      const s = await api('PATCH', '/api/settings', changes);
      if (latest()) S.settings = s;
    } catch (e) {
      S.settings = before;
      fail(e);
    }
    redraw();
  });
}
