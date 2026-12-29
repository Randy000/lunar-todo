// 入口：路由（hash）、事件委托、重画、跟服务端同步。
//   #/myday  #/important  #/planned  #/list/<id>  #/search/<词>  #/（手机上 = 清单首页）
//   后面带 ?t=<任务 id> = 打开详情；#/task/<id>（机器人提醒里的「打开」）= 跳到那条任务所在清单并打开
import {api, bootstrap} from './api.js';
import {PARTS, S, SMART, SORT_NAMES, canPostpone, defaultList, inMyDay, isOpen, isOverdue, listById, load, partOf, partValue, setting, today,
  urgent, viewSort, viewTasks} from './state.js';
import {HEAD_BTNS, headOrder, renderHead, renderSidebar, renderTasks, setDoneOpen, viewHash, viewMeta, viewKey} from './views.js';
import {initDetail, renderDetail} from './detail.js';
import {askPostpone, completeMany, createList, createTask, deleteList, deleteTask, fetchFresh, patchList, patchTask, reorder,
  setRedraw, setSettings, toggleDone}
  from './actions.js';
import {closePop, confirmDlg, menu, openPop, promptDlg, toast} from './popover.js';
import {sortable} from './dnd.js';
import * as push from './push.js';
import {$, diffDays, el, esc, icon, isMobile} from './util.js';
import {lunarTag, relDay} from './cal.js';

let view = {kind: 'myday'};
let selected = null;
let lastNonSearch = '#/myday';

// ---------- 路由 ----------
function parseHash() {
  const raw = location.hash.replace(/^#/, '') || '/';
  const qi = raw.indexOf('?');
  const path = qi >= 0 ? raw.slice(0, qi) : raw;
  const t = new URLSearchParams(qi >= 0 ? raw.slice(qi + 1) : '').get('t');
  const parts = path.split('/').filter(Boolean);
  const dec = s => { try { return decodeURIComponent(s); } catch { return s; } };
  const k = parts[0] || 'home';
  if (k === 'task') return {kind: 'task', id: dec(parts[1] || '')};
  if (k === 'list') return {kind: 'list', id: dec(parts[1] || ''), t};
  if (k === 'search') return {kind: 'search', q: dec(parts.slice(1).join('/')), t};
  if (SMART[k]) return {kind: k, t};
  return {kind: 'home', t};
}

function go(hash, replace = false) {
  if (location.hash === hash) return route();
  if (replace) { history.replaceState(null, '', hash); route(); } else location.hash = hash;
}

function route() {
  const r = parseHash();
  if (r.kind === 'task') {
    const t = S.tasks.get(r.id);
    if (!t) toast('这条任务已经不在了');
    return go(t ? `#/list/${t.list_id}?t=${t.id}` : '#/myday', true);
  }
  if (r.kind === 'list' && !listById(r.id)) return go('#/myday', true);
  if (r.kind === 'home') {
    if (!isMobile()) return go('#/myday', true);
    selected = null;
  } else {
    view = r.kind === 'list' ? {kind: 'list', id: r.id} : r.kind === 'search' ? {kind: 'search', q: r.q} : {kind: r.kind};
    selected = r.t && S.tasks.has(r.t) ? r.t : null;
  }
  if (view.kind !== 'search') lastNonSearch = viewHash(view);
  document.body.className = r.kind === 'home' ? 'm-home' : selected ? 'm-detail' : 'm-list';
  const si = $('#search');
  if (document.activeElement !== si) si.value = view.kind === 'search' ? view.q : '';
  closePop();
  renderNow();
}

const baseHash = () => viewHash(view);
const openTask = id => go(`${baseHash()}?t=${encodeURIComponent(id)}`);
const closeTask = () => go(baseHash());

// ---------- 画 ----------
function applyTheme() {
  const th = setting('theme', 'auto');
  if (th === 'auto') delete document.documentElement.dataset.theme;
  else document.documentElement.dataset.theme = th;
}

function renderNow() {
  if (selected && !S.tasks.has(selected)) {
    selected = null;
    history.replaceState(null, '', baseHash());
    if (document.body.className === 'm-detail') document.body.className = 'm-list';
  }
  applyTheme();
  renderSidebar(view);
  renderHead(view);
  renderTasks(view, selected);
  renderDetail(selected);
  document.title = `${viewMeta(view).name} · 待办`;
}

// 改动多的时候一帧只画一次；也让焦点先落到新输入框，详情面板才知道哪一块正在打字、别去重画它
let frame = 0;
function redraw() {
  if (frame) return;
  frame = requestAnimationFrame(() => { frame = 0; renderNow(); });
}

// ---------- 同步 ----------
// 拉的路上本地又改了（切回页面马上勾一条），拉回来的那份作废重拉，见 actions.js 的 fetchFresh。
// 正在拉：回那一次，等得到它拉完。after = 要一份这之后才开始拉的（sw.js 刚在服务端改过、刚推来没见过的任务）：
// 路上那次拉完再拉一回。点通知时页面可能正好在拉（切回前台的 focus / visibilitychange 起的那次）
let reloading = null, again = false;
function reload(after = false) {
  if (reloading) {
    if (after) again = true;
    return reloading;
  }
  reloading = (async () => {
    try {
      do {
        again = false;
        const data = await fetchFresh(() => api('GET', '/api/bootstrap'));
        if (data) { load(data); redraw(); }
      } while (again);
    } catch { /* 网络抖一下：下回再拉 */ } finally {
      reloading = null;
    }
  })();
  return reloading;
}

function maybeReload(maxAge) {
  if (document.visibilityState === 'visible' && Date.now() - S.loadedAt > maxAge) reload();
}

// ---------- 菜单 ----------
function sortMenu(anchor) {
  const {key, desc} = viewSort(view);
  let keys;
  if (view.kind === 'list') keys = ['', 'important', 'due', 'myday', 'alpha', 'created'];
  else if (view.kind === 'myday') keys = ['', 'important', 'due', 'alpha', 'created'];
  else if (view.kind === 'planned') keys = ['due', 'important', 'alpha', 'created'];
  else keys = ['created', 'important', 'due', 'alpha'];
  const set = (k, d) => {
    if (view.kind === 'list') patchList(view.id, {sort: k, sort_desc: d});
    else setSettings({[`sort.${view.kind}`]: k, [`desc.${view.kind}`]: d});
  };
  menu(anchor, '排序', [
    ...keys.map(k => ({label: SORT_NAMES[k], tick: k === key, onClick: () => set(k, false)})),
    key ? 'sep' : null,
    key ? {label: desc ? '改成正序' : '改成倒序', icon: 'sort', onClick: () => set(key, !desc)} : null,
  ]);
}

const COLORS = ['blue', 'purple', 'pink', 'red', 'orange', 'green', 'teal', 'gray'];

function colorPicker(anchor, l) {
  const box = el(`<div><div class="menu-title">主题颜色</div><div class="swatches">${COLORS.map(c =>
    `<button type="button" class="swatch${(l.color || 'blue') === c ? ' on' : ''}" data-color="${c}" aria-label="${c}"></button>`).join('')}</div></div>`);
  box.addEventListener('click', e => {
    const b = e.target.closest('[data-color]');
    if (!b || !b.classList.contains('swatch')) return;
    closePop();
    patchList(l.id, {color: b.dataset.color});
  });
  openPop(anchor, box);
}

function listMenu(anchor) {
  const l = listById(view.id);
  if (!l) return;
  menu(anchor, l.is_default ? '任务' : l.name, [
    l.is_default ? null : {label: '重命名', icon: 'note', onClick: async () => {
      const v = await promptDlg('重命名清单', l.name);
      if (v) patchList(l.id, {name: v});
    }},
    {label: '主题颜色', icon: 'gear', onClick: () => colorPicker(anchor, l)},
    l.is_default ? null : {label: l.icon ? '换个图标' : '设个图标', hint: l.icon || '', icon: 'list', onClick: async () => {
      const v = await promptDlg('清单图标（一个表情，比如 🛒）', l.icon, {maxlength: 8});
      if (v) patchList(l.id, {icon: v});
    }},
    l.is_default || !l.icon ? null : {label: '去掉图标', icon: 'x', onClick: () => patchList(l.id, {icon: ''})},
    l.is_default ? null : 'sep',
    l.is_default ? null : {label: '删除清单', icon: 'trash', danger: true, onClick: async () => {
      if (await deleteList(l.id)) go('#/myday', true);
    }},
  ]);
}

// 长按（手机）/ 右键（电脑）任务行：常用的几样不用先打开详情
function taskMenu(anchor, t) {
  const pinned = t.my_day === today();
  menu(anchor, t.title, [
    isOverdue(t) ? {label: '推迟到今天', icon: 'later', onClick: () => askPostpone(anchor, [t.id], {to: 'today'})} : null,
    canPostpone(t) ? {label: '推迟到明天', icon: 'later', onClick: () => askPostpone(anchor, [t.id])} : null,
    isOpen(t) ? {label: pinned ? '从「我的一天」移除' : '添加到「我的一天」', icon: 'sun',
      onClick: () => patchTask(t.id, {my_day: !pinned})} : null,
    isOpen(t) && inMyDay(t) ? {label: '安排时段', hint: PARTS.find(p => p[0] === partOf(t))[1], icon: 'clock', onClick: () => partMenu(anchor, t)} : null,
    {label: t.importance ? '取消重要' : '标为重要', icon: 'star', onClick: () => patchTask(t.id, {importance: t.importance ? 0 : 1})},
    // 取消紧急 = 退回「重要」（星标还亮着，要普通再点一下星标）
    {label: t.importance >= 2 ? '取消紧急' : '标为紧急（标题标红）', icon: 'alert',
      onClick: () => patchTask(t.id, {importance: t.importance >= 2 ? 1 : 2})},
    {label: t.completed_at ? '标记为未完成' : '标记为已完成', icon: 'check', onClick: () => toggleDone(t.id)},
    'sep',
    {label: '删除任务', icon: 'trash', danger: true, onClick: () => deleteTask(t.id)},
  ]);
}

// 放到「我的一天」的哪个时段（拖过去也一样）
function partMenu(anchor, t) {
  const it = ([k, name]) => ({label: name, tick: k === partOf(t), onClick: () => k !== partOf(t) && patchTask(t.id, {day_part: partValue(t, k)})});
  menu(anchor, `安排时段：${t.title}`, [...PARTS.slice(1).map(it), 'sep', it(PARTS[0])]);
}

// 「我的一天」里还没做的（能推迟的）挑几条挪到明天（默认不勾）：晚上收尾用。有重复任务就顺便问怎么排
function postponeAll(anchor) {
  return askPostpone(anchor, viewTasks(view).open.filter(canPostpone).map(t => t.id), {bulk: true});
}

function suggestions(anchor) {
  const box = el('<div class="sugg"></div>');
  function render() {
    const now = S.today;
    const cand = [...S.tasks.values()].filter(t => isOpen(t) && !inMyDay(t));
    const groups = [
      // 逾期 / 今天到期的已经自动在「我的一天」里，不用建议
      ['以前加进「我的一天」、还没做完的', cand.filter(t => t.my_day && t.my_day < now)],
      ['三天内到期', cand.filter(t => t.due && t.due > now && diffDays(now, t.due) <= 3)],
    ].filter(g => g[1].length);
    let html = '<div class="menu-title">建议加到「我的一天」</div>';
    if (!groups.length) html += '<div class="empty" style="padding:24px 12px">暂时没有建议</div>';
    for (const [name, arr] of groups) {
      html += `<div class="group-head">${esc(name)}<small>${arr.length}</small></div>`;
      for (const t of arr) {
        const l = listById(t.list_id);
        const due = t.due ? ` · ${relDay(t.due, now)}（${lunarTag(t.due).text}）` : '';
        html += `<div class="task${urgent(t) ? ' urgent' : ''}" style="cursor:default"><div class="t-main"><div class="t-title">${esc(t.title)}</div>
          <div class="t-meta"><span>${esc(l ? (l.is_default ? '任务' : l.name) : '')}${esc(due)}</span></div></div>
          <button class="add-sugg" type="button" data-add="${esc(t.id)}" aria-label="加到我的一天">${icon('plus')}</button></div>`;
      }
    }
    box.innerHTML = html;
  }
  box.addEventListener('click', e => {
    const b = e.target.closest('[data-add]');
    if (!b) return;
    patchTask(b.dataset.add, {my_day: true});
    render();
  });
  render();
  openPop(anchor, box);
}

function settingsDlg(anchor) {
  const box = el('<div class="dlg settings"></div>');
  const seg = (key, dflt, opts) => `<span class="seg">${opts.map(([v, n]) =>
    `<button type="button" data-k="${key}" data-v='${JSON.stringify(v)}' class="${setting(key, dflt) === v ? 'on' : ''}">${n}</button>`).join('')}</span>`;
  function render() {
    const digest = setting('digest_at', '');
    box.innerHTML = `<h3>设置</h3>
      <label class="toggle-row"><span>显示农历<small>任务日期后面带农历；日历每格显示农历日、节气、节日</small></span>
        <input type="checkbox" data-k="lunar"${setting('lunar', true) ? ' checked' : ''}></label>
      <label class="toggle-row"><span>显示休 / 班<small>日历上标出法定假日和调休上班</small></span>
        <input type="checkbox" data-k="holidays"${setting('holidays', true) ? ' checked' : ''}></label>
      <label class="toggle-row"><span>完成时「叮」一声<small>勾掉任务时响一下；手机开着静音时不响</small></span>
        <input type="checkbox" data-k="sound"${setting('sound', true) ? ' checked' : ''}></label>
      <div class="toggle-row"><span>每日汇总<small>每天到点由 Telegram 机器人发一份「逾期 + 今天到期」</small></span>
        <input type="time" class="time-in" data-digest="at" value="${esc(digest || '08:30')}"${digest ? '' : ' disabled'} aria-label="几点发">
        <input type="checkbox" data-digest="on"${digest ? ' checked' : ''} aria-label="每日汇总"></div>
      <div class="toggle-row"><span>每周从</span>${seg('week_start', 1, [[1, '周一'], [0, '周日']])}</div>
      <div class="toggle-row"><span>外观</span>${seg('theme', 'auto', [['auto', '跟系统'], ['light', '浅色'], ['dark', '深色']])}</div>
      <div class="toggle-row"><span>标题栏图标顺序<small>从左到右；当前清单用不上的不显示</small></span></div>
      ${headOrder().map((k, i, a) => `<div class="order-row">${icon(HEAD_BTNS[k].icon)}<span>${esc(HEAD_BTNS[k].label)}</span>
        <button class="icon-btn left" type="button" data-move="${k}" data-d="-1" aria-label="往左挪"${i ? '' : ' disabled'}>${icon('chev')}</button>
        <button class="icon-btn right" type="button" data-move="${k}" data-d="1" aria-label="往右挪"${i < a.length - 1 ? '' : ' disabled'}>${icon('chev')}</button></div>`).join('')}
      <div class="menu-sep"></div>
      <button class="menu-item" type="button" data-a="push">${icon('bell')}<span class="lbl">到点提醒<small>${esc(PUSH_HINT[push.status()])}</small></span></button>
      <button class="menu-item" type="button" data-a="tokens">${icon('gear')}<span class="lbl">API 令牌（给智能体用）</span></button>
      ${S.me.admin ? `<a class="menu-item" href="/admin.html">${icon('gear')}<span class="lbl">谁能登录（白名单）</span></a>` : ''}
      <a class="menu-item" href="/logout" data-a="logout">${icon('back')}<span class="lbl">退出登录</span></a>
      <p style="margin:10px 12px 0;font-size:12px">Chat ID ${esc(S.me.id)} · 时区 ${esc(S.me.tz)}</p>`;
  }
  box.addEventListener('change', e => {
    if (e.target.dataset.digest) {
      // 不整块重画：时间框正在改的时候重画会把焦点弄丢
      const on = box.querySelector('[data-digest="on"]').checked;
      const at = box.querySelector('[data-digest="at"]');
      at.disabled = !on;
      if (on && !at.value) return;  // 时间框清空了：等填好再存
      setSettings({digest_at: on ? at.value : ''});
      return;
    }
    const k = e.target.dataset.k;
    if (k) setSettings({[k]: e.target.checked}).then(render);
  });
  box.addEventListener('click', e => {
    if (e.target.closest('[data-a="tokens"]')) return tokensDlg();
    if (e.target.closest('[data-a="push"]')) return pushDlg();
    if (e.target.closest('[data-a="logout"]') && push.pushId()) {
      // 退出登录 = 这个浏览器不再收这人的提醒（最多等 3 秒；服务端没删成也照样退订、退出：那份下回推不过去会自己清掉）
      e.preventDefault();
      Promise.race([push.logout(), new Promise(r => setTimeout(r, 3000))])
        .then(() => { location.href = '/logout'; });
      return;
    }
    const mv = e.target.closest('button[data-move]');
    if (mv) {
      const order = headOrder();
      const i = order.indexOf(mv.dataset.move);
      const j = i + Number(mv.dataset.d);
      if (j < 0 || j >= order.length) return;
      [order[i], order[j]] = [order[j], order[i]];
      const done = setSettings({head_order: order});  // 先乐观改了 S.settings，标题栏跟着重画
      render();
      done.then(render);  // 没存上会退回去
      return;
    }
    const b = e.target.closest('button[data-k]');
    if (b) setSettings({[b.dataset.k]: JSON.parse(b.dataset.v)}).then(render);
  });
  render();
  openPop(anchor, box);
}

// 到点提醒（网页推送，2026-12-18）：这个浏览器开 / 关 / 试一条，列出收提醒的浏览器。规矩见 push.js 文件头
const PUSH_HINT = {on: '这个浏览器：开着', off: '这个浏览器：没开', denied: '这个浏览器：通知被拦了',
  ios: 'iPhone 要先添加到主屏幕', no: '这个浏览器收不了推送'};
const PUSH_TEXT = {
  on: '开着：设了提醒时间的任务，到点在这个浏览器上弹通知，网页关着也弹（电脑上浏览器得开着）。',
  off: '开了以后，设了提醒时间的任务，到点在这个浏览器上弹通知，网页关着也弹（电脑上浏览器得开着）。',
  denied: '通知被浏览器拦了：点地址栏左边的图标 → 网站设置 → 通知 → 允许，再回来开。',
  ios: 'iPhone / iPad 上要先装到主屏幕：在 Safari 里打开本站 → 分享 → 添加到主屏幕；从主屏幕上的「待办」打开、登录，再来这里开（要 iOS 16.4 以上）。',
  no: '这个浏览器收不了网页推送，换 Chrome / Edge / Firefox / Safari 试试。',
};

async function pushDlg() {
  let subs;
  try {
    subs = (await push.list()).subs;
  } catch (err) {
    toast(err.message, {err: true});
    return;
  }
  const st = push.status(), mine = push.pushId();
  const day = ts => new Intl.DateTimeFormat('zh-CN', {timeZone: S.me.tz, month: 'numeric', day: 'numeric'})
    .format(new Date(ts * 1000));
  const box = el(`<div class="dlg push"><h3>到点提醒</h3>
    <p>${esc(PUSH_TEXT[st])}</p>
    ${st !== 'on' && push.isAndroid() ? '<p>安卓手机用待办 app 的提醒就行，这里再开会响两遍。</p>' : ''}
    ${subs.length ? '<div class="push-head">收提醒的浏览器</div>' : ''}
    ${subs.map(s => `<div class="token-row"><span class="lbl">${esc(s.label || '浏览器')}${s.id === mine ? '（这个浏览器）' : ''}
      <small>${day(s.created_at)} 开 · ${s.last_ok_at ? `${day(s.last_ok_at)} 推成过` : '还没推过'}</small>
      ${s.last_error ? `<small class="err">${esc(s.last_error)}</small>` : ''}</span>
      <button class="icon-btn" type="button" data-del="${esc(s.id)}" aria-label="不再推给 ${esc(s.label)}" title="不再推给它">${icon('trash')}</button>
      </div>`).join('')}
    <div class="dlg-foot"><button class="btn" type="button" data-a="close">关闭</button>
      ${st === 'on' ? '<button class="btn" type="button" data-a="off">关掉提醒</button><button class="btn primary" type="button" data-a="test">试一条</button>' : ''}
      ${st === 'off' ? '<button class="btn primary" type="button" data-a="on">开提醒</button>' : ''}</div></div>`);
  const busy = on => box.querySelectorAll('.dlg-foot .btn, [data-del]').forEach(b => { b.disabled = on; });
  box.addEventListener('click', async e => {
    const a = e.target.closest('[data-a]'), del = e.target.closest('[data-del]');
    if (a && a.dataset.a === 'close') return closePop();
    if (a && a.dataset.a === 'on') {
      const p = push.enable();  // 别在前面 await：iOS 只认点按当场发出的通知权限请求
      busy(true);
      try { await p; toast('开好了，点「试一条」看看'); } catch (err) { toast(err.message, {err: true}); }
      redraw();
      return pushDlg();
    }
    if (a && a.dataset.a === 'test') {
      busy(true);
      try {
        await push.test();
        toast('推过去了，等几秒看通知');
      } catch (err) {
        toast(err.message, {err: true, ms: 5000});
        // 服务端已经没有这个浏览器了（推送服务说订阅失效 / 在别处删了）：这边也当关了，详情、对话框跟着改
        if (err.status === 404 || err.status === 410) { await push.unsubscribe(); redraw(); }
      }
      return pushDlg();
    }
    if ((a && a.dataset.a === 'off') || (del && del.dataset.del === mine)) {
      busy(true);
      try { await push.disable(); toast('这个浏览器不再收提醒'); } catch (err) { toast(err.message, {err: true}); }
      redraw();
      return pushDlg();
    }
    if (del) {
      const s = subs.find(x => x.id === del.dataset.del);
      if (!await confirmDlg(`不再推给「${s ? s.label || '浏览器' : ''}」？`, '那个浏览器以后要收，在它上面重新开。', {ok: '不再推'})) return pushDlg();
      try { await push.remove(del.dataset.del); } catch (err) { if (err.status !== 404) toast(err.message, {err: true}); }
      return pushDlg();
    }
  });
  openPop(null, box, {modal: true});
}

// API 令牌：生成 / 删除。新令牌原文只在生成后这一次显示（服务端只存 hash）。
// 起名、确认删除会换掉当前弹层，所以每一步做完都重新打开这个对话框。
// 新令牌下面附一段「复制给智能体的话」：地址、令牌、请求头、先读 /api.md。
function agentPrompt(name, secret) {
  const base = location.origin;
  return [
    `待办接口（${name}）`,
    `地址：${base}`,
    `令牌：${secret}`,
    '用法：每个请求加请求头 Authorization: Bearer <令牌>；POST / PATCH 发 JSON（Content-Type: application/json）',
    `先读说明书：GET ${base}/api.md（不用带令牌），照说明调接口。`,
    '令牌别放在网址上，也别转给别人。',
  ].join('\n');
}

async function tokensDlg(fresh = null) {
  const secret = fresh && fresh.secret;
  let tokens;
  try {
    tokens = (await api('GET', '/api/tokens')).tokens;
  } catch (err) {
    toast(err.message, {err: true});
    return;
  }
  const day = ts => new Intl.DateTimeFormat('zh-CN', {timeZone: S.me.tz, month: 'numeric', day: 'numeric'})
    .format(new Date(ts * 1000));
  const box = el(`<div class="dlg tokens"><h3>API 令牌</h3>
    <p>给别的智能体用：请求头带 <code>Authorization: Bearer 令牌</code>，能做的事跟你本人一样（白名单除外）。
      接口说明：<a href="/api.md" target="_blank" rel="noopener">/api.md</a></p>
    ${secret ? `<div class="token-new"><p>新令牌只显示这一次，现在复制保存：</p>
      <div class="token-copy"><input class="field" readonly value="${esc(secret)}">
      <button class="btn primary" type="button" data-a="copy">复制</button></div>
      <p>或者把下面这段话整段发给智能体：</p>
      <textarea class="field token-prompt" readonly rows="6">${esc(agentPrompt(fresh.name, secret))}</textarea>
      <div class="token-prompt-foot"><button class="btn primary" type="button" data-a="copy-prompt">复制给智能体</button></div></div>` : ''}
    ${tokens.map(t => `<div class="token-row"><span class="lbl">${esc(t.name)}
      <small>…${esc(t.hint)} · ${day(t.created_at)} 生成 · ${t.last_used_at ? `${day(t.last_used_at)} 用过` : '还没用过'}</small></span>
      <button class="icon-btn" type="button" data-del="${esc(t.id)}" aria-label="删除 ${esc(t.name)}" title="删除">${icon('trash')}</button>
      </div>`).join('') || '<p>还没有令牌。</p>'}
    <div class="dlg-foot"><button class="btn" type="button" data-a="close">关闭</button>
      <button class="btn primary" type="button" data-a="new">生成新令牌</button></div></div>`);
  box.addEventListener('click', async e => {
    const a = e.target.closest('[data-a]');
    const del = e.target.closest('[data-del]');
    if (a && a.dataset.a === 'close') return closePop();
    if (a && (a.dataset.a === 'copy' || a.dataset.a === 'copy-prompt')) {
      const input = box.querySelector(a.dataset.a === 'copy' ? '.token-copy input' : '.token-prompt');
      input.select();
      try { await navigator.clipboard.writeText(input.value); toast(a.dataset.a === 'copy' ? '已复制' : '复制好了，发给智能体吧'); }
      catch { toast('没复制上，已经选中了，手动复制', {err: true}); }
      return;
    }
    if (a && a.dataset.a === 'new') {
      const name = await promptDlg('生成 API 令牌', '', {placeholder: '给谁用，比如：Claude、家里的 NAS', ok: '生成', maxlength: 50});
      if (!name) return tokensDlg();
      try {
        const r = await api('POST', '/api/tokens', {name});
        return tokensDlg({secret: r.secret, name: r.token.name});
      } catch (err) {
        toast(err.message, {err: true});
        return tokensDlg();
      }
    }
    if (del) {
      const t = tokens.find(x => x.id === del.dataset.del);
      const ok = await confirmDlg(`删除令牌「${t ? t.name : ''}」？`, '用它的智能体马上就连不上了。');
      if (ok) {
        try { await api('DELETE', `/api/tokens/${encodeURIComponent(del.dataset.del)}`); }
        catch (err) { toast(err.message, {err: true}); }
      }
      return tokensDlg();
    }
  });
  openPop(null, box, {modal: true});
}

// ---------- 事件 ----------
function bind() {
  $('#add-form').addEventListener('submit', e => {
    e.preventDefault();
    const input = $('#add-input');
    const title = input.value.replace(/\s+/g, ' ').trim();
    if (!title) return;
    input.value = '';
    const f = {title};
    if (view.kind === 'list') f.list_id = view.id;
    else if (view.kind === 'myday') f.my_day = true;
    else if (view.kind === 'important') f.importance = 1;
    else if (view.kind === 'planned' || view.kind === 'open') f.due = today();
    createTask(f);
  });

  $('#task-area').addEventListener('click', e => {
    const b = e.target.closest('[data-act]');
    if (!b) return;
    const row = b.closest('.task');
    const id = row && row.dataset.id;
    const act = b.dataset.act;
    if (act === 'toggle') return toggleDone(id);
    if (act === 'star') { const t = S.tasks.get(id); return t && patchTask(id, {importance: t.importance ? 0 : 1}); }
    if (act === 'overdue-today') return askPostpone(b, viewTasks(view).open.filter(isOverdue).map(t => t.id), {bulk: true, to: 'today'});
    if (act === 'done-toggle') { setDoneOpen(view, b.getAttribute('aria-expanded') !== 'true'); return renderNow(); }
    if (act === 'open') return id === selected ? closeTask() : openTask(id);
  });

  $('#task-area').addEventListener('contextmenu', e => {
    const row = e.target.closest('.task[data-id]');
    const t = row && S.tasks.get(row.dataset.id);
    if (!t) return;
    e.preventDefault();
    taskMenu(row, t);
  });

  $('#main-head').addEventListener('click', e => {
    const b = e.target.closest('[data-act]');
    if (!b) return;
    const act = b.dataset.act;
    if (act === 'home') return go(view.kind === 'search' ? lastNonSearch : '#/');
    if (act === 'sort') return sortMenu(b);
    if (act === 'list-menu') return listMenu(b);
    if (act === 'suggest') return suggestions(b);
    if (act === 'postpone-all') return postponeAll(b);
    if (act === 'complete-many') return completeMany(viewTasks(view).open.map(t => t.id));
  });

  const onSearch = q => {
    if (!q.trim()) return go(lastNonSearch, true);
    const h = `#/search/${encodeURIComponent(q)}`;
    if (view.kind === 'search') go(h, true); else go(h);
  };
  $('#search').addEventListener('input', e => onSearch(e.target.value));
  $('#search').addEventListener('focus', () => {
    if (isMobile() && view.kind !== 'search') {
      go('#/search/');
      setTimeout(() => { const h = $('#head-search'); if (h) h.focus(); }, 0);
    }
  });
  $('#main-head').addEventListener('input', e => {
    if (e.target.id !== 'head-search') return;
    const q = e.target.value;
    history.replaceState(null, '', `#/search/${encodeURIComponent(q)}`);
    view = {kind: 'search', q};
    renderTasks(view, selected);
  });

  $('#new-list').addEventListener('click', async () => {
    const name = await promptDlg('新建清单', '', {placeholder: '清单名，比如：买菜、工作'});
    if (!name) return;
    const l = await createList(name);
    if (l) go(`#/list/${l.id}`);
  });
  $('#me-btn').addEventListener('click', e => settingsDlg(e.currentTarget));

  addEventListener('keydown', e => {
    if (e.key === 'Escape' && selected && !document.querySelector('.pop')) closeTask();
  });
  addEventListener('hashchange', route);
  // sw.js 发来的：点了通知（打开那条，没见过的先重拉）、通知上点了「完成」「10 分钟后」（重拉）
  if ('serviceWorker' in navigator) navigator.serviceWorker.addEventListener('message', async e => {
    const m = e.data || {};
    if (m.type === 'changed') return reload(true);
    if (m.type !== 'open' || !m.id) return;
    if (!S.tasks.has(m.id)) await reload(true);
    go(`#/task/${encodeURIComponent(m.id)}`);
  });
  addEventListener('focus', () => maybeReload(30000));
  document.addEventListener('visibilitychange', () => maybeReload(30000));
  setInterval(() => {
    const t = today();
    if (t !== S.today) { S.today = t; redraw(); }   // 过了零点：「我的一天」清空、相对日期重算
    maybeReload(5 * 60000);
  }, 60000);

  sortable($('#task-area'), {item: '.task', handle: '.grip', zone: '.part', onDrop: (ids, {id, from, to}) => {
    if (view.kind !== 'myday') return reorder('tasks', ids, view.id);
    const t = S.tasks.get(id);
    return reorder('myday', ids, null, t && to !== from ? {[id]: partValue(t, to.dataset.part)} : null);
  }});
  sortable($('#nav'), {item: '.nav-item[data-id]', handle: '.grip', onDrop: ids => reorder('lists', ids)});
}

async function init() {
  setRedraw(redraw);
  initDetail({close: closeTask});
  bind();
  try {
    load(await bootstrap());
  } catch (e) {
    $('#loading').textContent = `打不开：${e.message}`;
    return;
  }
  $('#loading').remove();
  $('#app').hidden = false;
  $('#me-sub').textContent = `Chat ID ${S.me.id}`;
  route();
  push.refresh().catch(() => {}).then(redraw);  // 开着到点提醒的：再报一次订阅（详情里「到点在这个浏览器上提醒」跟着它）
}

init();

// 给测试 / 调试用：看当前状态
window.__todo = {S, get view() { return view; }, get selected() { return selected; }, defaultList, viewKey};
