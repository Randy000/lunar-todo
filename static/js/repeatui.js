// 重复：快捷菜单 + 自定义对话框。规则只拼出来交给服务端，「下一次是哪天」一律问服务端（/api/repeat/preview）。
import {api} from './api.js';
import {closePop, menu, openPop} from './popover.js';
import {MONTHS, TERMS, dayName, info, lunarTag, relDay} from './cal.js';
import {WD, debounce, el, esc, parse, weekday} from './util.js';
import {today} from './state.js';

// onSet(rule 或 null)
export function repeatMenu(anchor, task, onSet) {
  const base = task.due || today();
  const x = info(base);
  const {m, d} = parse(base);
  const wd = weekday(base) + 1;
  const pick = rule => () => onSet(rule);
  menu(anchor, '重复', [
    {label: '每天', icon: 'repeat', onClick: pick({freq: 'day'})},
    {label: '工作日', hint: '按法定节假日调休', icon: 'repeat', onClick: pick({freq: 'workday'})},
    {label: '每周', hint: `周${WD[wd - 1]}`, icon: 'repeat', onClick: pick({freq: 'week', weekdays: [wd], auto: true})},
    {label: '每月', hint: `${d} 日`, icon: 'repeat', onClick: pick({freq: 'month', day: d, auto: true})},
    {label: '每年', hint: `${m}月${d}日`, icon: 'repeat', onClick: pick({freq: 'year', month: m, day: d, auto: true})},
    'sep',
    {label: '每月（农历）', hint: dayName(x.ld), icon: 'moon', onClick: pick({freq: 'lunar_month', ldays: [x.ld], auto: true})},
    {label: '每年（农历）', hint: x.text, icon: 'moon',
      onClick: pick({freq: 'lunar_year', lmonth: x.lm, lday: x.ld, leap: x.leap, auto: true})},
    {label: '农历初一、十五', icon: 'moon', onClick: pick({freq: 'lunar_month', ldays: [1, 15]})},
    x.term ? {label: '每年（节气）', hint: x.term, icon: 'moon', onClick: pick({freq: 'term', term: x.term, auto: true})} : null,
    'sep',
    {label: '自定义…', icon: 'gear', onClick: () => customRepeat(task, onSet)},
    task.repeat ? {label: '不重复', icon: 'x', danger: true, onClick: pick(null)} : null,
  ]);
}

function initState(task) {
  const base = task.due || today();
  const x = info(base);
  const {m, d} = parse(base);
  const st = {tab: 'solar', every: 1, unit: 'week', lunit: 'month', weekdays: [weekday(base) + 1], day: d, month: m,
    ldays: [x.ld], lmonth: x.lm, lday: x.ld, leap: x.leap, term: x.term || '冬至'};
  const r = task.repeat;
  if (!r) return st;
  st.every = r.every || 1;
  if (['day', 'week', 'month', 'year'].includes(r.freq)) {
    st.tab = 'solar'; st.unit = r.freq;
    if (r.weekdays) st.weekdays = [...r.weekdays];
    if (r.day) st.day = r.day;
    if (r.month) st.month = r.month;
  } else if (r.freq === 'lunar_month') {
    st.tab = 'lunar'; st.lunit = 'month'; st.ldays = [...r.ldays];
  } else if (r.freq === 'lunar_year') {
    st.tab = 'lunar'; st.lunit = 'year'; st.lmonth = r.lmonth; st.lday = r.lday; st.leap = r.leap;
  } else if (r.freq === 'term') {
    st.tab = 'term'; st.term = r.term;
  } else if (r.freq === 'workday') {
    st.tab = 'workday';
  }
  return st;
}

function toRule(st) {
  const every = Math.max(1, Math.min(99, Math.floor(Number(st.every)) || 1));
  if (st.tab === 'workday') return {freq: 'workday'};
  if (st.tab === 'term') return {freq: 'term', every, term: st.term};
  if (st.tab === 'lunar') {
    return st.lunit === 'month'
      ? {freq: 'lunar_month', every, ldays: [...st.ldays].sort((a, b) => a - b)}
      : {freq: 'lunar_year', every, lmonth: st.lmonth, lday: st.lday, leap: st.leap};
  }
  if (st.unit === 'day') return {freq: 'day', every};
  if (st.unit === 'week') return {freq: 'week', every, weekdays: [...st.weekdays].sort((a, b) => a - b)};
  if (st.unit === 'month') return {freq: 'month', every, day: st.day};
  return {freq: 'year', every, month: st.month, day: st.day};
}

const opt = (v, label, cur) => `<option value="${v}"${v === cur ? ' selected' : ''}>${esc(label)}</option>`;
const range = (a, b) => Array.from({length: b - a + 1}, (_, i) => a + i);

export function customRepeat(task, onSet) {
  const st = initState(task);
  const box = el('<div class="dlg rp-dlg"></div>');
  const base = task.due || today();

  function body() {
    const every = `<input type="number" min="1" max="99" value="${esc(st.every)}" data-k="every" aria-label="间隔">`;
    if (st.tab === 'solar') {
      let extra = '';
      if (st.unit === 'week') {
        extra = '<div class="chips">' + range(1, 7).map(w =>
          `<button type="button" class="chip${st.weekdays.includes(w) ? ' on' : ''}" data-wd="${w}">周${WD[w - 1]}</button>`).join('') + '</div>';
      } else if (st.unit === 'month') {
        extra = `<div class="rp-line">在 <select data-k="day">${range(1, 31).map(d => opt(d, `${d} 日`, st.day)).join('')}</select>
          <span class="rp-note">（没有这一天的月份用月底）</span></div>`;
      } else if (st.unit === 'year') {
        extra = `<div class="rp-line">在 <select data-k="month">${range(1, 12).map(m => opt(m, `${m} 月`, st.month)).join('')}</select>
          <select data-k="day">${range(1, 31).map(d => opt(d, `${d} 日`, st.day)).join('')}</select></div>`;
      }
      return `<div class="rp-line">每 ${every} <select data-k="unit">${opt('day', '天', st.unit)}${opt('week', '周', st.unit)}${opt('month', '个月', st.unit)}${opt('year', '年', st.unit)}</select></div>${extra}`;
    }
    if (st.tab === 'lunar') {
      let extra;
      if (st.lunit === 'month') {
        extra = '<div class="chips days">' + range(1, 30).map(d =>
          `<button type="button" class="chip${st.ldays.includes(d) ? ' on' : ''}" data-ld="${d}">${dayName(d)}</button>`).join('') +
          '</div><div class="rp-note">闰月也算一个月；小月没有三十，就用廿九。</div>';
      } else {
        extra = `<div class="rp-line">在 <select data-k="lmonth">${range(1, 12).map(m => opt(m, MONTHS[m - 1] + '月', st.lmonth)).join('')}</select>
          <select data-k="lday">${range(1, 30).map(d => opt(d, dayName(d), st.lday)).join('')}</select>
          <label><input type="checkbox" data-k="leap"${st.leap ? ' checked' : ''}> 闰月</label></div>
          <div class="rp-note">选了闰月：那年有这个闰月就用闰月，没有就用同名的普通月。小月没有三十，就用廿九。</div>`;
      }
      return `<div class="rp-line">每 ${every} <select data-k="lunit">${opt('month', '个农历月', st.lunit)}${opt('year', '年（农历）', st.lunit)}</select></div>${extra}`;
    }
    if (st.tab === 'term') {
      return `<div class="rp-line">每 ${every} 年的</div><div class="chips">` + TERMS.map(t =>
        `<button type="button" class="chip${st.term === t ? ' on' : ''}" data-term="${t}">${t}</button>`).join('') + '</div>';
    }
    return '<div class="rp-note">按国家公布的法定节假日和调休排：放假跳过、调休的周末照样上班。还没公布的年份按周一到周五。</div>';
  }

  function render() {
    const tabs = [['solar', '公历'], ['lunar', '农历'], ['term', '节气'], ['workday', '工作日']];
    box.innerHTML = `<h3>自定义重复</h3><div class="rp">
      <div class="seg" role="group">${tabs.map(([k, n]) => `<button type="button" data-tab="${k}" class="${st.tab === k ? 'on' : ''}">${n}</button>`).join('')}</div>
      ${body()}
      <div class="rp-preview" aria-live="polite">…</div></div>
      <div class="dlg-foot"><button type="button" class="btn" data-a="cancel">取消</button>
      <button type="button" class="btn primary" data-a="save">保存</button></div>`;
    preview();
  }

  const preview = debounce(async () => {
    const out = box.querySelector('.rp-preview');
    const save = box.querySelector('[data-a="save"]');
    if (!out) return;
    try {
      const r = await api('POST', '/api/repeat/preview', {rule: toRule(st), base});
      const now = today();
      out.classList.remove('err');
      out.innerHTML = `<b>${esc(r.text)}</b><br>接下来：` + r.dates.map(d => esc(`${relDay(d, now)}（${lunarTag(d).text}）`)).join('、');
      save.disabled = false;
    } catch (e) {
      out.classList.add('err');
      out.textContent = e.message;
      save.disabled = true;
    }
  }, 200);

  box.addEventListener('click', e => {
    const b = e.target.closest('button');
    if (!b) return;
    if (b.dataset.tab) { st.tab = b.dataset.tab; return render(); }
    if (b.dataset.wd) { toggle(st.weekdays, Number(b.dataset.wd)); return render(); }
    if (b.dataset.ld) { toggle(st.ldays, Number(b.dataset.ld)); return render(); }
    if (b.dataset.term) { st.term = b.dataset.term; return render(); }
    if (b.dataset.a === 'cancel') return closePop();
    if (b.dataset.a === 'save') { const rule = toRule(st); closePop(); onSet(rule); }
  });
  box.addEventListener('change', e => {
    const k = e.target.dataset.k;
    if (!k) return;
    if (k === 'leap') st.leap = e.target.checked;
    else if (k === 'unit' || k === 'lunit') st[k] = e.target.value;
    else st[k] = Number(e.target.value);
    if (k === 'every') return preview();
    render();
  });
  box.addEventListener('input', e => { if (e.target.dataset.k === 'every') { st.every = e.target.value; preview(); } });

  openPop(null, box, {modal: true});
  render();
}

function toggle(arr, v) {
  const i = arr.indexOf(v);
  if (i >= 0) arr.splice(i, 1); else arr.push(v);
}
