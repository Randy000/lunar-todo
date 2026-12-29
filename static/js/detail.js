// 详情面板。按区块更新：正在输入的那一块（标题 / 步骤 / 备注）不重画，免得光标跳、字被盖掉。
import {S, LEVELS, PARTS, autoPart, canPostpone, dueMyDay, inMyDay, isOpen, isOverdue, partOf, partValue, today, urgent, userLists, defaultList,
  setting} from './state.js';
import {starBtn} from './views.js';
import {addStep, askPostpone, deleteStep, deleteTask, patchStep, patchTask, reorder, toggleDone} from './actions.js';
import {menu} from './popover.js';
import {pickDate} from './datepicker.js';
import {repeatMenu} from './repeatui.js';
import {info, lunarTag, relDay} from './cal.js';
import {WD, $, addDays, debounce, diffDays, esc, icon, nowParts, weekday} from './util.js';
import {sortable} from './dnd.js';
import {status as pushStatus} from './push.js';

let shownId = null;
let onClose = () => {};
const box = () => $('#detail');
const editing = sec => { const a = document.activeElement; return !!(a && sec && sec.contains(a) && /^(INPUT|TEXTAREA)$/.test(a.tagName)); };

export function initDetail({close}) {
  onClose = close;
  const d = box();
  d.addEventListener('click', onClick);
  d.addEventListener('keydown', onKey);
  d.addEventListener('input', onInput);
  d.addEventListener('change', onChange);
  d.addEventListener('focusout', onBlur);
  sortable(d, {item: '.step', handle: '.grip', onDrop: ids => reorder('steps', ids, shownId)});
}

export function renderDetail(id) {
  const d = box();
  const t = id && S.tasks.get(id);
  if (!t) {
    saveTitle.cancel(); saveNote.cancel();
    d.hidden = true;
    d.innerHTML = '';
    shownId = null;
    return;
  }
  d.hidden = false;
  if (shownId !== id) {
    saveTitle.flush(); saveNote.flush();  // 换任务前把上一条没发出去的标题 / 备注发掉（参数里带着旧 id）
    shownId = id;
    d.dataset.color = (S.lists.find(l => l.id === t.list_id) || {}).color || '';
    d.innerHTML = `
      <div class="d-top"><button class="icon-btn" type="button" data-a="close" aria-label="返回">${icon('back')}</button>
        <span id="d-top-list"></span></div>
      <div class="d-scroll">
        <div class="d-card" id="d-head"></div>
        <div class="d-card" id="d-rows"></div>
        <div class="d-card" id="d-list"></div>
        <div class="d-card"><textarea class="d-note" id="d-note" placeholder="添加备注" maxlength="20000"></textarea></div>
      </div>
      <div class="d-foot" id="d-foot"></div>`;
  }
  const list = S.lists.find(l => l.id === t.list_id) || {};
  d.dataset.color = list.color || '';
  $('#d-top-list').textContent = list.is_default ? '任务' : (list.name || '');
  fillHead(t);
  fillRows(t);
  fillList(t);
  const note = $('#d-note');
  if (!editing(note.parentElement) && note.value !== t.note) note.value = t.note;
  $('#d-foot').innerHTML = `
    <button class="icon-btn" type="button" data-a="close" aria-label="关闭详情">${icon('x')}</button>
    <span class="grow">${t.completed_at ? '完成于 ' + esc(stamp(t.completed_at)) : '创建于 ' + esc(stamp(t.created_at))}</span>
    <button class="icon-btn" type="button" data-a="delete" aria-label="删除任务" title="删除">${icon('trash')}</button>`;
}

function stamp(sec) {
  const p = new Intl.DateTimeFormat('en-CA', {timeZone: S.me.tz, year: 'numeric', month: '2-digit', day: '2-digit'})
    .format(new Date(sec * 1000));
  return relDay(p, today());
}

function fillHead(t) {
  const sec = $('#d-head');
  const titleBox = sec.querySelector('.d-title');
  const keepTitle = titleBox && document.activeElement === titleBox;
  // 只看步骤列表本身：「添加步骤」那个框单独放、不重画，连着加好几步时焦点一直在它上面
  const stepsEditing = editing(sec.querySelector('.steps-list'));
  if (!sec.firstChild) {
    sec.innerHTML = `<div class="d-title-row"></div><div class="steps"><div class="steps-list"></div>
      <div class="step-add">${icon('plus')}<input id="d-step-add" maxlength="255" enterkeyhint="done" aria-label="添加步骤"></div></div>`;
  }
  const row = sec.querySelector('.d-title-row');
  if (!keepTitle) {
    row.innerHTML = `
      <button class="check${t.completed_at ? ' on' : ''}" type="button" data-a="toggle" role="checkbox" aria-checked="${!!t.completed_at}"
        aria-label="${t.completed_at ? '标记为未完成' : '标记为已完成'}">${icon('check')}</button>
      <textarea class="d-title" rows="1" maxlength="255" aria-label="标题">${esc(t.title)}</textarea>
      ${starBtn(t, 'data-a')}`;
    grow(row.querySelector('.d-title'));
  } else {
    row.querySelector('.check').classList.toggle('on', !!t.completed_at);
    const star = row.querySelector('.star');
    if (star.dataset.lv !== String(t.importance || 0)) star.outerHTML = starBtn(t, 'data-a');
  }
  sec.classList.toggle('done-title', !!t.completed_at);
  sec.classList.toggle('urgent-title', urgent(t));
  const steps = [...t.steps].sort((a, b) => a.position - b.position);
  sec.querySelector('#d-step-add').placeholder = steps.length ? '下一步' : '添加步骤';
  if (stepsEditing) return;
  sec.querySelector('.steps-list').innerHTML = steps.map(s => `
    <div class="step${s.done ? ' done' : ''}" data-id="${esc(s.id)}">
      ${steps.length > 1 ? `<span class="grip" aria-hidden="true">${icon('grip')}</span>` : ''}
      <button class="check${s.done ? ' on' : ''}" type="button" data-a="step-toggle" role="checkbox" aria-checked="${s.done}"
        aria-label="完成这一步">${icon('check')}</button>
      <input value="${esc(s.title)}" maxlength="255" data-a="step-title" aria-label="步骤">
      <button class="x" type="button" data-a="step-del" aria-label="删除这一步">${icon('x')}</button>
    </div>`).join('');
}

function fillRows(t) {
  const now = today();
  const x = t.due ? info(t.due) : null;
  const late = t.due && !t.completed_at && diffDays(now, t.due) < 0;
  const inDay = t.my_day === now;
  const autoDay = !inDay && dueMyDay(t);  // 截止日到了自动在里面：没有可加 / 可移出的
  let remind = '';
  if (t.remind_at) {
    const [d, tm] = t.remind_at.split('T');
    // 到点提醒（2026-12-18 起）：安卓 app 本地响 + 开了提醒的浏览器（网页推送），智能体不再提醒。
    // reminded 只剩「设的时候就过了点」，过没过点按用户时区的时间看
    const n = nowParts(S.me.tz);
    const past = t.reminded || t.remind_at <= `${n.date}T${n.time}`;
    const where = pushStatus() === 'on' ? '到点在这个浏览器上提醒' : '这个浏览器没开到点提醒';
    remind = `<b>在 ${esc(relDay(d, now))} ${esc(tm)} 提醒</b><small>${past ? '已过提醒时间' : where}</small>`;
  }
  const lunarOn = setting('lunar', true);
  let dueLbl = '';
  if (t.due) {
    const head = relDay(t.due, now);  // 「今天」「11月20日 周五」「2028年10月3日」
    const small = [head.includes('周') ? '' : `周${WD[weekday(t.due)]}`, lunarOn ? `农历${x.text}` : '', x.fest, x.term]
      .filter(Boolean).join(' · ');
    dueLbl = `<b>${esc(head)}截止</b>${small ? `<small>${esc(small)}</small>` : ''}`;
  }
  $('#d-rows').innerHTML = `
    ${autoDay ? row('myday-auto', 'sun', '<b>在「我的一天」里</b><small>截止日到了，自动显示</small>', false)
    : row('myday', 'sun', inDay ? '<b>已添加到「我的一天」</b>' : '添加到「我的一天」', inDay)}
    ${isOverdue(t) ? row('postpone-today', 'later', `推迟到今天<small>${esc(postponeHint(0))}</small>`, false) : ''}
    ${canPostpone(t) ? row('postpone', 'later', `推迟到明天<small>${esc(postponeHint())}</small>`, false) : ''}
    ${row('remind', 'bell', remind || '提醒我', !!t.remind_at)}
    ${row('due', 'cal', dueLbl || '添加截止日期', !!t.due, late)}
    ${row('repeat', 'repeat', t.repeat ? `<b>${esc(t.repeat_text)}</b>` : '重复', !!t.repeat)}
    ${levelRow(t)}
    ${isOpen(t) && inMyDay(t) ? partRow(t) : ''}`;
}

// 重要性三档直接点（2026-12-02）：放在最后一行，原来那几行的位置不动
function levelRow(t) {
  const lv = t.importance || 0;
  return `<div class="d-row d-level${lv ? ' set' : ''}${lv >= 2 ? ' late' : ''}">${icon(lv ? 'star-f' : 'star')}
    <span class="lbl">重要性</span><span class="seg" role="group" aria-label="重要性">${LEVELS.map(([v, name]) =>
      `<button type="button" data-a="level" data-v="${v}" class="${v === lv ? 'on' : ''}${v >= 2 ? ' lv2' : ''}"
        aria-pressed="${v === lv}">${name}</button>`).join('')}</span></div>`;
}

// 「我的一天」的时段（2026-12-16），也放最后：直接点，点亮着的那个 = 放回「没安排」
function partRow(t) {
  const cur = partOf(t);
  return `<div class="d-row d-level d-part${cur ? ' set' : ''}">${icon('clock')}
    <span class="lbl">时段${!t.day_part && autoPart(t) ? '<small>按提醒</small>' : ''}</span>
    <span class="seg" role="group" aria-label="时段">${PARTS.slice(1).map(([k, name]) =>
      `<button type="button" data-a="part" data-v="${k}" class="${k === cur ? 'on' : ''}" aria-pressed="${k === cur}">${name}</button>`).join('')}</span></div>`;
}

function postponeHint(n = 1) {
  const t1 = addDays(today(), n);
  return `周${WD[weekday(t1)]} · ${lunarTag(t1).text}`;  // 重复任务点了再问怎么排
}

function row(key, ic, label, set, late = false) {
  return `<div class="d-row${set ? ' set' : ''}${late ? ' late' : ''}" role="button" tabindex="0" data-a="${key}">
    ${icon(ic)}<span class="lbl">${label}</span>
    ${set ? `<button class="x" type="button" data-a="${key}-clear" aria-label="清除">${icon('x')}</button>` : ''}</div>`;
}

function fillList(t) {
  const sec = $('#d-list');
  const lists = [defaultList(), ...userLists()].filter(Boolean);
  sec.innerHTML = `<label class="d-select-row">${icon('list')}<select id="d-move" aria-label="所在清单">
    ${lists.map(l => `<option value="${esc(l.id)}"${l.id === t.list_id ? ' selected' : ''}>${esc(l.is_default ? '任务' : l.name)}</option>`).join('')}
    </select></label>`;
}

function grow(ta) {
  ta.style.height = 'auto';
  ta.style.height = `${ta.scrollHeight}px`;
}

// ---------- 保存（标题、备注打字时攒一下再发） ----------
const saveTitle = debounce((id, v) => {
  const t = S.tasks.get(id);
  const title = v.replace(/\s*\n\s*/g, ' ').trim();
  if (t && title && title !== t.title) patchTask(id, {title});
}, 700);
const saveNote = debounce((id, v) => {
  const t = S.tasks.get(id);
  if (t && v !== t.note) patchTask(id, {note: v});
}, 800);

function onInput(e) {
  const el = e.target;
  if (el.classList.contains('d-title')) { grow(el); saveTitle(shownId, el.value); }
  else if (el.id === 'd-note') saveNote(shownId, el.value);
}

function onBlur(e) {
  const el = e.target;
  if (el.classList.contains('d-title')) {
    const t = S.tasks.get(shownId);
    if (!el.value.trim() && t) { el.value = t.title; grow(el); saveTitle.cancel(); }
    else saveTitle.flush(shownId, el.value);
  } else if (el.id === 'd-note') saveNote.flush(shownId, el.value);
  else if (el.dataset.a === 'step-title') {
    const stepId = el.closest('.step').dataset.id;
    const t = S.tasks.get(shownId);
    const s = t && t.steps.find(x => x.id === stepId);
    const v = el.value.trim();
    if (s && v && v !== s.title) patchStep(shownId, stepId, {title: v});
    else if (s && !v) el.value = s.title;
  }
}

function onKey(e) {
  const el = e.target;
  if (e.key === 'Enter' && !e.isComposing) {
    if (el.classList.contains('d-title')) { e.preventDefault(); el.blur(); return; }
    if (el.id === 'd-step-add') {
      e.preventDefault();
      const v = el.value.trim();
      if (v) { el.value = ''; addStep(shownId, v); }
      return;
    }
    if (el.dataset.a === 'step-title') { e.preventDefault(); el.blur(); return; }
    if (el.classList.contains('d-row')) { e.preventDefault(); el.click(); }
  }
}

function onChange(e) {
  if (e.target.id === 'd-move') patchTask(shownId, {list_id: e.target.value});
}

async function onClick(e) {
  const b = e.target.closest('[data-a]');
  if (!b || !shownId) return;
  const id = shownId;
  const t = S.tasks.get(id);
  if (!t) return;
  const a = b.dataset.a;
  if (a === 'step-title') return;
  e.stopPropagation();
  if (a === 'close') return onClose();
  if (a === 'toggle') return toggleDone(id);
  if (a === 'star') return patchTask(id, {importance: t.importance ? 0 : 1});
  if (a === 'level') {
    const v = Number(b.dataset.v);
    return v !== (t.importance || 0) && patchTask(id, {importance: v});
  }
  if (a === 'part') return patchTask(id, {day_part: partValue(t, b.dataset.v === partOf(t) ? '' : b.dataset.v)});
  if (a === 'delete') { if (await deleteTask(id)) onClose(); return; }
  if (a === 'step-toggle') {
    const sid = b.closest('.step').dataset.id;
    const s = t.steps.find(x => x.id === sid);
    return s && patchStep(id, sid, {done: !s.done});
  }
  if (a === 'step-del') return deleteStep(id, b.closest('.step').dataset.id);
  if (a === 'myday') return patchTask(id, {my_day: t.my_day !== today()});
  if (a === 'myday-clear') return patchTask(id, {my_day: false});
  if (a === 'postpone') return askPostpone(b, [id]);
  if (a === 'postpone-today') return askPostpone(b, [id], {to: 'today'});
  if (a === 'remind-clear') return patchTask(id, {remind_at: null});
  if (a === 'due-clear') return patchTask(id, {due: null});
  if (a === 'repeat-clear') return patchTask(id, {repeat: null});
  if (a === 'remind') return remindMenu(b, t);
  if (a === 'due') return dueMenu(b, t);
  if (a === 'repeat') return repeatMenu(b, t, rule => patchTask(id, {repeat: rule}));
}

function nextMonday(d) { return addDays(d, 7 - weekday(d)); }

function remindMenu(anchor, t) {
  const now = nowParts(S.me.tz);
  const d = today();
  const later = now.hour + 3 <= 22 ? `${String(now.hour + 3).padStart(2, '0')}:00` : null;
  const set = v => patchTask(t.id, {remind_at: v});
  menu(anchor, '提醒', [
    later ? {label: '今天晚些时候', hint: later, icon: 'bell', onClick: () => set(`${d}T${later}`)} : null,
    {label: '明天', hint: `周${WD[weekday(addDays(d, 1))]} 09:00`, icon: 'bell', onClick: () => set(`${addDays(d, 1)}T09:00`)},
    {label: '下周', hint: '周一 09:00', icon: 'bell', onClick: () => set(`${nextMonday(d)}T09:00`)},
    'sep',
    {label: '选择日期和时间', icon: 'cal', onClick: () => {
      const [dv, tv] = t.remind_at ? t.remind_at.split('T') : [t.due || d, '09:00'];
      pickDate(anchor, {value: dv, time: tv, withTime: true, onSave: (v, tm) => set(`${v}T${tm}`)});
    }},
  ]);
}

function dueMenu(anchor, t) {
  const d = today();
  const set = v => patchTask(t.id, {due: v});
  const lt = v => lunarTag(v).text;
  menu(anchor, '截止日期', [
    {label: '今天', hint: `周${WD[weekday(d)]} · ${lt(d)}`, icon: 'cal', onClick: () => set(d)},
    {label: '明天', hint: `周${WD[weekday(addDays(d, 1))]} · ${lt(addDays(d, 1))}`, icon: 'cal', onClick: () => set(addDays(d, 1))},
    {label: '下周', hint: `周一 · ${lt(nextMonday(d))}`, icon: 'cal', onClick: () => set(nextMonday(d))},
    'sep',
    {label: '选择日期（可按农历选）', icon: 'cal', onClick: () => pickDate(anchor, {value: t.due, onSave: v => set(v)})},
  ]);
}
