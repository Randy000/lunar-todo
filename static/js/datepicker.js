// 日历：每格公历日 + 一行小字（节日 > 节气 > 农历日，初一显示月名），角上休 / 班。
// 「农历」模式：农历年 / 月（含闰月）/ 日三个下拉直接选，下面换算成公历。
import {closePop, openPop, placePop} from './popover.js';
import {fullDate, info, lunarMonths, lunarToSolar, dayName, monthName} from './cal.js';
import {WD, addDays, daysInMonth, el, esc, icon, parse, weekday, ymd} from './util.js';
import {setting, today} from './state.js';

export function pickDate(anchor, {value = null, time = null, withTime = false, onSave}) {
  const now = today();
  let sel = value;
  let at = time || '09:00';
  let view = parse(value || now);
  let mode = 'solar';
  const box = el('<div class="dp"></div>');

  function grid() {
    const first = ymd(view.y, view.m, 1);
    const weekStart = setting('week_start', 1); // 1 = 周一开头，0 = 周日开头
    const lead = weekStart === 1 ? weekday(first) : (weekday(first) + 1) % 7;
    const start = addDays(first, -lead);
    const showHol = setting('holidays', true);
    const names = weekStart === 1 ? [...WD] : ['日', ...WD.slice(0, 6)];
    let html = '<div class="dp-week">' + names.map(n => `<span class="${n === '六' || n === '日' ? 'we' : ''}">${n}</span>`).join('') + '</div><div class="dp-grid">';
    for (let i = 0; i < 42; i++) {
      const d = addDays(start, i);
      const x = info(d);
      const p = parse(d);
      const cls = ['dp-cell', p.m !== view.m && 'out', d === now && 'today', d === sel && 'on'].filter(Boolean).join(' ');
      const hol = showHol && x.hol ? `<span class="hol ${x.hol === '休' ? 'off' : 'work'}">${x.hol}</span>` : '';
      html += `<button type="button" class="${cls}" data-d="${d}" aria-label="${esc(fullDate(d) + ' 农历' + x.text)}">
        ${hol}<span class="n">${p.d}</span><span class="l ${x.kind}">${esc(x.label)}</span></button>`;
    }
    return html + '</div>';
  }

  function lunarSelects() {
    const x = info(sel || now);
    const years = [];
    for (let y = x.ly - 3; y <= x.ly + 30; y++) if (y >= 1901 && y <= 2099) years.push(y);
    const months = lunarMonths(x.ly);
    const cur = months.find(mo => mo.m === x.lm && mo.leap === x.leap) || months[0];
    let html = '<div class="dp-lunar"><select data-l="y" aria-label="农历年">';
    html += years.map(y => `<option value="${y}"${y === x.ly ? ' selected' : ''}>${y} 年</option>`).join('');
    html += '</select><select data-l="m" aria-label="农历月">';
    html += months.map(mo => `<option value="${mo.leap ? -mo.m : mo.m}"${mo === cur ? ' selected' : ''}>${monthName(mo.m, mo.leap)}</option>`).join('');
    html += '</select><select data-l="d" aria-label="农历日">';
    for (let d = 1; d <= cur.days; d++) html += `<option value="${d}"${d === x.ld ? ' selected' : ''}>${dayName(d)}</option>`;
    return html + '</select></div>';
  }

  function summary() {
    if (!sel) return '<div class="dp-sum">还没选日期</div>';
    const x = info(sel);
    const extra = [x.fest, x.term, x.hol ? `${x.holName}·${x.hol}` : ''].filter(Boolean).join(' · ');
    return `<div class="dp-sum"><b>${esc(fullDate(sel))}</b><br>农历${esc(x.gz)}年${esc(x.text)}${extra ? ' · ' + esc(extra) : ''}</div>`;
  }

  function render() {
    const f = info(ymd(view.y, view.m, 1));
    const l = info(ymd(view.y, view.m, daysInMonth(view.y, view.m)));
    const lunarRange = f.lm === l.lm && f.leap === l.leap ? monthName(f.lm, f.leap) : `${monthName(f.lm, f.leap)}～${monthName(l.lm, l.leap)}`;
    box.innerHTML = `
      <div class="dp-head">
        <div class="ttl">${view.y}年${view.m}月<small>${esc(f.gz)}${esc(f.zodiac)}年 · ${esc(lunarRange)}</small></div>
        <div class="seg" role="group" aria-label="选法">
          <button type="button" data-mode="solar" class="${mode === 'solar' ? 'on' : ''}">公历</button>
          <button type="button" data-mode="lunar" class="${mode === 'lunar' ? 'on' : ''}">农历</button>
        </div>
        <button type="button" class="icon-btn" data-nav="-1" aria-label="上个月">${icon('back')}</button>
        <button type="button" class="icon-btn" data-nav="1" aria-label="下个月">${icon('chev')}</button>
      </div>
      ${mode === 'lunar' ? lunarSelects() : ''}
      ${grid()}
      ${summary()}
      ${withTime ? `<div class="dp-time"><label for="dp-time">时间</label><input id="dp-time" type="time" value="${esc(at)}" required></div>` : ''}
      <div class="dp-foot">
        <button type="button" class="btn" data-a="today">今天</button>
        <span style="flex:1"></span>
        <button type="button" class="btn" data-a="cancel">取消</button>
        <button type="button" class="btn primary" data-a="save"${sel ? '' : ' disabled'}>保存</button>
      </div>`;
    placePop();
  }

  function choose(d) {
    sel = d;
    const p = parse(d);
    view = {y: p.y, m: p.m};
    render();
  }

  box.addEventListener('click', e => {
    const t = e.target.closest('button');
    if (!t) return;
    if (t.dataset.d) return choose(t.dataset.d);
    if (t.dataset.nav) {
      const n = Number(t.dataset.nav);
      const m0 = view.y * 12 + view.m - 1 + n;
      view = {y: Math.floor(m0 / 12), m: (m0 % 12) + 1};
      if (view.y < 1901 || view.y > 2099) view = parse(sel || now);
      return render();
    }
    if (t.dataset.mode) { mode = t.dataset.mode; if (mode === 'lunar' && !sel) sel = now; return render(); }
    if (t.dataset.a === 'today') return choose(now);
    if (t.dataset.a === 'cancel') return closePop();
    if (t.dataset.a === 'save' && sel) {
      const v = sel, tv = at;
      closePop();
      onSave(v, tv);
    }
  });
  box.addEventListener('change', e => {
    const s = e.target;
    if (s.id === 'dp-time') { at = s.value || at; return; }
    if (!s.dataset.l) return;
    const [ys, ms, ds] = ['y', 'm', 'd'].map(k => box.querySelector(`[data-l="${k}"]`).value);
    const ly = Number(ys);
    const mv = Number(ms);  // 负数 = 闰月
    const months = lunarMonths(ly);
    // 换了年：这一年可能没有那个闰月 → 用同名普通月；没有三十 → 廿九
    const mo = months.find(x => (x.leap ? -x.m : x.m) === mv) || months.find(x => x.m === Math.abs(mv)) || months[0];
    const d = Math.min(Number(ds), mo.days);
    choose(lunarToSolar(ly, mo.m, d, mo.leap));
  });
  box.addEventListener('input', e => { if (e.target.id === 'dp-time') at = e.target.value || at; });

  openPop(anchor, box);
  render();
}
