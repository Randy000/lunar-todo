// 画侧栏、标题、任务列表（只拼 HTML；事件在 main.js 里委托）。
import {S, SMART, canPostpone, counts, dayParts, defaultList, listById, pinnedMyDay, openGroups, setting, urgent, userLists, viewSort,
  viewTasks} from './state.js';
import {WD, diffDays, esc, icon, parse, weekday} from './util.js';
import {info, lunarTag, relDay} from './cal.js';

// 跟上回画的一模一样就不换节点：勾完一条，接口回来、整份重拉多半跟先画的一样，
// 白换一遍手指底下的节点，正按着的勾选、正拖着的把手就断了
const painted = new WeakMap();
function paint(el, html) {
  if (painted.get(el) === html) return;
  painted.set(el, html);
  el.innerHTML = html;
}

export function viewKey(view) {
  return view.kind === 'list' ? `list:${view.id}` : view.kind;
}

export function viewHash(view) {
  if (view.kind === 'list') return `#/list/${view.id}`;
  if (view.kind === 'search') return `#/search/${encodeURIComponent(view.q)}`;
  return `#/${view.kind}`;
}

export function viewMeta(view) {
  if (SMART[view.kind]) return SMART[view.kind];
  if (view.kind === 'search') return {name: view.q ? `搜索「${view.q}」` : '搜索', icon: 'search', color: 'blue'};
  const l = listById(view.id);
  if (!l) return {name: '清单', icon: 'list', color: 'blue'};
  return {name: l.name, icon: l.is_default ? 'home' : 'list', color: l.color || 'blue', emoji: l.icon, list: l};
}

// ---------- 侧栏 ----------
export function renderSidebar(view) {
  const c = counts();
  const on = v => (view.kind === v.kind && (v.kind !== 'list' || view.id === v.id) ? ' on' : '');
  const row = (v, name, ic, color, n, emoji = '', grip = false, late = false) => `
    <a class="nav-item${on(v)}" href="${viewHash(v)}" data-color="${esc(color)}"${v.kind === 'list' ? ` data-id="${esc(v.id)}"` : ''}>
      ${grip ? `<span class="grip" aria-hidden="true">${icon('grip')}</span>` : ''}
      ${emoji ? `<span class="nav-emoji">${esc(emoji)}</span>` : icon(ic)}
      <span class="name">${esc(name)}</span><span class="count${late ? ' late' : ''}">${n || ''}</span></a>`;
  const def = defaultList();
  let html = '';
  for (const k of ['myday', 'open', 'important', 'planned']) {
    html += row({kind: k}, SMART[k].name, SMART[k].icon, SMART[k].color, c[k], '', false, k === 'open' && c.overdue > 0);
  }
  if (def) html += row({kind: 'list', id: def.id}, '任务', 'home', def.color || 'blue', c[def.id]);
  const lists = userLists();
  if (lists.length) {
    html += '<div class="nav-sep"></div><div class="nav-lists">';
    for (const l of lists) html += row({kind: 'list', id: l.id}, l.name, 'list', l.color || 'blue', c[l.id], l.icon, true);
    html += '</div>';
  }
  paint(document.getElementById('nav'), html);
}

// ---------- 标题 ----------
// 标题栏按钮（「清单选项」不在里面：总在最后）。顺序用户能在设置里调（head_order，2026-11-29），没列到的照这里的顺序跟在后面
export const HEAD_BTNS = {
  'complete-many': {icon: 'checks', label: '批量完成'},
  'postpone-all': {icon: 'later', label: '推迟到明天（挑几条）'},
  suggest: {icon: 'bulb', label: '建议'},
  sort: {icon: 'sort', label: '排序'},
};
export function headOrder() {
  const saved = setting('head_order', []).filter(k => k in HEAD_BTNS);
  return [...saved, ...Object.keys(HEAD_BTNS).filter(k => !saved.includes(k))];
}

export function renderHead(view) {
  // 手机上搜索框在标题区：正在打字就别整块重画（会把输入框换掉、键盘收起）
  if (view.kind === 'search' && document.activeElement && document.activeElement.id === 'head-search') return;
  const m = viewMeta(view);
  const has = {
    'postpone-all': view.kind === 'myday' && viewTasks(view).open.some(canPostpone),
    'complete-many': viewTasks(view).open.length >= 2,
    suggest: view.kind === 'myday',
    sort: view.kind !== 'search' && view.kind !== 'open',
  };
  const actions = headOrder().filter(k => has[k]).map(k =>
    `<button class="icon-btn" type="button" data-act="${k}" aria-label="${HEAD_BTNS[k].label}" title="${HEAD_BTNS[k].label}">${icon(HEAD_BTNS[k].icon)}</button>`);
  if (view.kind === 'list') actions.push(`<button class="icon-btn" type="button" data-act="list-menu" aria-label="清单选项" title="清单选项">${icon('more')}</button>`);
  let sub = '';
  if (view.kind === 'myday') {
    const t = S.today;
    const x = info(t);
    const {m: mm, d} = parse(t);
    const bits = [`<span>${mm}月${d}日 星期${WD[weekday(t)]}</span>`, `<span>农历${esc(x.gz)}${esc(x.zodiac)}年${esc(x.text)}</span>`];
    if (x.fest) bits.push(`<span class="fest">${esc(x.fest)}</span>`);
    if (x.term) bits.push(`<span class="term">${esc(x.term)}</span>`);
    if (x.hol) bits.push(`<span class="${x.hol === '休' ? 'fest' : ''}">${esc(x.holName)}${x.hol === '休' ? '放假' : '调休上班'}</span>`);
    sub = `<div class="head-sub">${bits.join('')}</div>`;
  }
  const {key, desc} = viewSort(view);
  const sortNote = view.kind !== 'search' && key && !(view.kind === 'planned' && key === 'due')
    && !(view.kind === 'important' && key === 'created')
    ? `<div class="head-sub"><span>按${esc(SORT_LABEL[key] || key)}${desc ? '（倒序）' : ''}排</span></div>` : '';
  paint(document.getElementById('main-head'), `
    <button class="icon-btn head-back" type="button" data-act="home" aria-label="返回清单">${icon('back')}</button>
    <div class="head-titles"><h1 class="head-title">${m.emoji ? esc(m.emoji) + ' ' : ''}${esc(m.name)}</h1>${sub}${sortNote}
      ${view.kind === 'search' ? `<input id="head-search" class="head-search" type="search" value="${esc(view.q)}" placeholder="搜索任务、步骤、备注" enterkeyhint="search" aria-label="搜索">` : ''}</div>
    <div class="head-actions">${actions.join('')}</div>`);
  document.getElementById('main').dataset.color = m.color;
  document.getElementById('add-form').hidden = view.kind === 'search';
}

const SORT_LABEL = {important: '重要性', due: '截止日期', myday: '「我的一天」', alpha: '字母', created: '创建时间'};

// ---------- 任务行 ----------
function remindLabel(t) {
  const [d, tm] = t.remind_at.split('T');
  return diffDays(S.today, d) === 0 ? tm : `${relDay(d, S.today)} ${tm}`;
}

// 星标：重要性 ≥ 1 实心，紧急（2）红色。点它只在普通 ↔ 重要之间切（紧急的点了 = 普通）。列表行、详情共用，attr 是 data-act / data-a
export function starBtn(t, attr) {
  const lv = t.importance || 0;
  return `<button class="star${lv ? ' on' : ''}${lv >= 2 ? ' urgent' : ''}" type="button" ${attr}="star" data-lv="${lv}"
    aria-pressed="${lv > 0}" aria-label="${lv ? '取消重要' : '标为重要'}">${icon(lv ? 'star-f' : 'star')}</button>`;
}

export function taskRow(t, {view, selected, grip}) {
  const meta = [];
  const lunarOn = setting('lunar', true);
  if (view.kind !== 'list') {
    const l = listById(t.list_id);
    if (l) meta.push(`<span>${esc(l.is_default ? '任务' : l.name)}</span>`);
  }
  if (view.kind !== 'myday' && pinnedMyDay(t)) meta.push(`<span>${icon('sun')}我的一天</span>`);
  if (t.steps.length) meta.push(`<span>${t.steps.filter(s => s.done).length} / ${t.steps.length}</span>`);
  if (t.due) {
    const n = diffDays(S.today, t.due);
    const cls = t.completed_at ? '' : n < 0 ? 'late' : n === 0 ? 'soon' : '';
    let txt = relDay(t.due, S.today);
    if (lunarOn) {
      const lt = lunarTag(t.due);
      txt += ` · <span class="lunar ${lt.kind}">${esc(lt.text)}</span>`;
    }
    meta.push(`<span class="${cls}">${icon('cal')}${txt}</span>`);
  }
  if (t.remind_at && !t.completed_at && !t.reminded) meta.push(`<span>${icon('bell')}${esc(remindLabel(t))}</span>`);
  if (t.repeat) meta.push(`<span title="${esc(t.repeat_text)}">${icon('repeat')}${esc(t.repeat_text)}</span>`);
  if (t.note.trim()) meta.push(`<span>${icon('note')}备注</span>`);
  return `
    <div class="task${t.completed_at ? ' done' : ''}${urgent(t) ? ' urgent' : ''}${selected ? ' sel' : ''}" data-id="${esc(t.id)}" data-act="open" data-color="${esc((listById(t.list_id) || {}).color || '')}">
      ${grip ? `<span class="grip" aria-hidden="true" title="拖动排序">${icon('grip')}</span>` : ''}
      <button class="check${t.completed_at ? ' on' : ''}" type="button" data-act="toggle" role="checkbox"
        aria-checked="${t.completed_at ? 'true' : 'false'}" aria-label="${t.completed_at ? '标记为未完成' : '标记为已完成'}">${icon('check')}</button>
      <div class="t-main"><div class="t-title">${esc(t.title)}</div>${meta.length ? `<div class="t-meta">${meta.join('')}</div>` : ''}</div>
      ${starBtn(t, 'data-act')}
    </div>`;
}

// ---------- 列表 ----------
function doneOpen(view) {
  try { return localStorage.getItem(`todo.done.${viewKey(view)}`) === '1'; } catch { return false; }
}
export function setDoneOpen(view, open) {
  try { localStorage.setItem(`todo.done.${viewKey(view)}`, open ? '1' : '0'); } catch { /* 隐私模式 */ }
}

const EMPTY = {
  myday: ['专注于今天', '点右上角的灯泡看看建议，或者直接在上面添加。'],
  important: ['还没有重要任务', '给任务点上星标，就会出现在这里。'],
  planned: ['没有计划内的任务', '有截止日期的任务会出现在这里。'],
  list: ['还没有任务', '在上面添加第一条。'],
};

// 逾期那组标题右边：一键全推到今天（2026-11-26 用户要的）。main.js 的 overdue-today
const TODAY_BTN = '<button class="group-act" type="button" data-act="overdue-today">推迟到今天</button>';

function plannedGroups(open) {
  const g = [['late', '已过期', []], ['today', '今天', []], ['tomorrow', '明天', []], ['week', '7 天内', []], ['later', '以后', []]];
  const at = k => g.find(x => x[0] === k)[2];
  for (const t of open) {
    const n = diffDays(S.today, t.due);
    at(n < 0 ? 'late' : n === 0 ? 'today' : n === 1 ? 'tomorrow' : n <= 7 ? 'week' : 'later').push(t);
  }
  return g.filter(x => x[2].length);
}

export function renderTasks(view, selectedId) {
  const area = document.getElementById('task-area');
  const {open, done} = viewTasks(view);
  const manual = (view.kind === 'list' || view.kind === 'myday') && !viewSort(view).key;
  const rows = (arr, grip = false) => arr.map(t => taskRow(t, {view, selected: t.id === selectedId, grip})).join('');
  let html = '';
  if (view.kind === 'planned') {
    for (const [k, name, arr] of plannedGroups(open)) {
      let small = '';
      if (k === 'today') small = info(S.today).text;
      else if (k === 'tomorrow') small = info(arr[0].due).text;
      html += `<div class="group-head${k === 'late' ? ' overdue' : ''}">${name}${small ? ` <small>${esc(small)}</small>` : ''}<small>${arr.length}</small>${k === 'late' ? TODAY_BTN : ''}</div>`;
      html += `<div class="rows">${rows(arr)}</div>`;
    }
  } else if (view.kind === 'open') {
    // 逾期 / 今天 / 无日期 三组常驻（空的写「没有」），7 天内有才显示，更远的只给条数。分组跟 /api/open 一样
    const g = openGroups();
    const group = (k, name, arr, keep) => {
      if (!arr.length && !keep) return '';
      const small = k === 'today' ? ` <small>${esc(info(S.today).text)}</small>` : '';
      return `<div class="group-head${k === 'overdue' && arr.length ? ' overdue' : ''}" data-group="${k}">${name}${small}<small>${arr.length}</small>${k === 'overdue' && arr.length ? TODAY_BTN : ''}</div>`
        + (arr.length ? `<div class="rows">${rows(arr)}</div>` : '<div class="group-empty">没有</div>');
    };
    html += group('overdue', '逾期', g.overdue, true) + group('today', '今天', g.today, true)
      + group('no_date', '无日期', g.no_date, true) + group('upcoming', '7 天内', g.upcoming, false);
    if (g.later.length) html += `<a class="more-line" href="#/planned">更远还有 ${g.later.length} 条，在「计划内」</a>`;
  } else if (view.kind === 'search') {
    if (!view.q.trim()) html = '<div class="empty"><b>搜索</b>任务标题、步骤、备注都会搜。</div>';
    const byList = new Map();
    for (const t of [...open, ...done]) {
      if (!byList.has(t.list_id)) byList.set(t.list_id, []);
      byList.get(t.list_id).push(t);
    }
    for (const [lid, arr] of byList) {
      const l = listById(lid);
      html += `<div class="group-head">${esc(l ? (l.is_default ? '任务' : l.name) : '')}<small>${arr.length}</small></div><div class="rows">${rows(arr)}</div>`;
    }
    if (view.q.trim() && !byList.size) html = `<div class="empty"><b>没找到「${esc(view.q)}」</b>换个词试试。</div>`;
  } else if (view.kind === 'myday') {
    // 上午 / 中午 / 下午 / 晚上四组常驻（空的只留组名，不写条数），空的也能拖进去（dnd.js 的 zone）；「没安排」在最上面，没有就不显示
    for (const [k, name, arr] of open.length ? dayParts(open) : []) {
      html += `<section class="part${arr.length ? '' : ' bare'}" data-part="${k}" data-name="${name}"><div class="group-head">${name}${arr.length ? `<small>${arr.length}</small>` : ''}</div>`
        + `<div class="rows" data-sort="${manual ? 'manual' : ''}">${rows(arr, manual)}</div></section>`;
    }
  } else {
    html += `<div class="rows" data-sort="${manual ? 'manual' : ''}">${rows(open, manual)}</div>`;
  }
  if (done.length && view.kind !== 'search') {
    const o = doneOpen(view);
    html += `<button class="group-head${o ? ' open' : ''}" type="button" data-act="done-toggle" aria-expanded="${o}">${icon('chev')}已完成<small>${done.length}</small></button>`;
    if (o) html += `<div class="rows">${rows(done)}</div>`;
  }
  if (!open.length && !done.length && view.kind !== 'search' && view.kind !== 'open') {
    const [b, s] = EMPTY[view.kind] || EMPTY.list;
    html = `<div class="empty"><b>${b}</b>${s}</div>`;
  }
  paint(area, html);
}
