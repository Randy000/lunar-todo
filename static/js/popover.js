// 弹层：菜单、日历、对话框共用一个。点外面 / Esc 关；手机上贴底变成抽屉。
// 不用 alert / confirm / prompt：会卡住浏览器自动化，样子也不对。
import {$, el, esc, icon, isMobile} from './util.js';

let cur = null;

export function closePop() {
  if (!cur) return;
  const c = cur;
  cur = null;
  c.scrim.remove();
  c.pop.remove();
  if (c.onClose) c.onClose();
  if (c.anchor && c.anchor.isConnected && !isMobile()) c.anchor.focus({preventScroll: true});
}

export const popOpen = () => !!cur;

export function openPop(anchor, content, {modal = false, onClose, cls = ''} = {}) {
  closePop();
  const sheet = isMobile();
  const scrim = el(`<div class="scrim${modal || sheet ? ' dim' : ''}"></div>`);
  const pop = el(`<div class="pop${sheet ? ' sheet' : ''} ${cls}" role="dialog" aria-modal="true"></div>`);
  pop.append(content);
  $('#layer').append(scrim, pop);
  cur = {scrim, pop, anchor, modal, onClose};
  // 按下就关、并吃掉这一下：点外面关菜单时不会顺手点到底下的东西
  scrim.addEventListener('pointerdown', e => { e.preventDefault(); closePop(); });
  placePop();
  const first = pop.querySelector('[autofocus]') || (isMobile() ? null : pop.querySelector('button, input, select, textarea'));
  if (first) first.focus({preventScroll: true});
  return pop;
}

export function placePop() {
  if (!cur || cur.pop.classList.contains('sheet')) return;
  const {pop, anchor, modal} = cur;
  const vw = innerWidth, vh = innerHeight;
  const r = pop.getBoundingClientRect();
  if (modal || !anchor) {
    pop.style.left = `${Math.max(8, (vw - r.width) / 2)}px`;
    pop.style.top = `${Math.max(8, (vh - r.height) / 3)}px`;
    return;
  }
  const a = anchor.getBoundingClientRect();
  const left = Math.max(8, Math.min(a.left, vw - r.width - 8));
  let top = a.bottom + 4;
  if (top + r.height > vh - 8) top = Math.max(8, a.top - r.height - 4);
  pop.style.left = `${left}px`;
  pop.style.top = `${top}px`;
}

addEventListener('keydown', e => {
  if (e.key === 'Escape' && cur) { e.stopPropagation(); closePop(); }
}, true);
addEventListener('resize', () => placePop());

// items: {label, sub（标签下面一行小字）, hint, icon, danger, tick, onClick} 或 'sep'；null / false 跳过
export function menu(anchor, title, items) {
  const box = el('<div class="menu" role="menu"></div>');
  if (title) box.append(el(`<div class="menu-title">${esc(title)}</div>`));
  for (const it of items) {
    if (!it) continue;
    if (it === 'sep') { box.append(el('<div class="menu-sep"></div>')); continue; }
    const b = el(`<button class="menu-item${it.danger ? ' danger' : ''}" type="button" role="menuitem">
      ${it.icon ? icon(it.icon) : ''}<span class="lbl">${esc(it.label)}${it.sub ? `<small>${esc(it.sub)}</small>` : ''}</span>
      ${it.hint ? `<span class="hint">${esc(it.hint)}</span>` : ''}
      ${it.tick ? icon('check', 'ic tick') : ''}</button>`);
    b.addEventListener('click', () => { if (!it.keepOpen) closePop(); it.onClick && it.onClick(); });
    box.append(b);
  }
  return openPop(anchor, box);
}

export function confirmDlg(title, text, {ok = '删除', danger = true} = {}) {
  return new Promise(resolve => {
    let answered = false;
    const box = el(`<div class="dlg"><h3>${esc(title)}</h3>${text ? `<p>${esc(text)}</p>` : ''}
      <div class="dlg-foot"><button class="btn" type="button" data-a="no">取消</button>
      <button class="btn ${danger ? 'danger' : 'primary'}" type="button" data-a="yes" autofocus>${esc(ok)}</button></div></div>`);
    box.addEventListener('click', e => {
      const a = e.target.closest('[data-a]');
      if (!a) return;
      answered = true;
      closePop();
      resolve(a.dataset.a === 'yes');
    });
    openPop(null, box, {modal: true, onClose: () => { if (!answered) resolve(false); }});
  });
}

// 挑几条（2026-11-26：「我的一天」推迟到明天不一定全推；2026-11-28 批量完成、推迟都改默认不勾）。
// items: {id, label, sub, urgent（重要性「紧急」：标题标红）}，checked = 默认勾不勾；回勾上的 id，取消回 null
export function pickDlg(title, items, {ok = n => `确定 ${n} 条`, checked = true} = {}) {
  return new Promise(resolve => {
    let answered = false;
    const box = el(`<div class="dlg pick"><h3>${esc(title)}</h3><div class="pick-list">${items.map(it =>
      `<label class="pick-row${it.urgent ? ' urgent' : ''}"><input type="checkbox" value="${esc(it.id)}"${checked ? ' checked' : ''}><span>${esc(it.label)}${
        it.sub ? `<small>${esc(it.sub)}</small>` : ''}</span></label>`).join('')}</div>
      <div class="dlg-foot"><button class="btn pick-all" type="button" data-a="all"></button><span class="sp"></span>
      <button class="btn" type="button" data-a="no">取消</button>
      <button class="btn primary" type="button" data-a="yes"></button></div></div>`);
    const boxes = [...box.querySelectorAll('input')];
    const yes = box.querySelector('[data-a="yes"]'), all = box.querySelector('[data-a="all"]');
    const sync = () => {
      const n = boxes.filter(b => b.checked).length;
      yes.textContent = ok(n);
      yes.disabled = !n;
      all.textContent = n === boxes.length ? '全不选' : '全选';
    };
    box.addEventListener('change', sync);
    box.addEventListener('click', e => {
      const a = e.target.closest('[data-a]');
      if (!a) return;
      if (a.dataset.a === 'all') {
        const on = boxes.some(b => !b.checked);
        boxes.forEach(b => { b.checked = on; });
        return sync();
      }
      if (a.dataset.a === 'no') return closePop();
      answered = true;
      closePop();
      resolve(boxes.filter(b => b.checked).map(b => b.value));
    });
    sync();
    openPop(null, box, {modal: true, onClose: () => { if (!answered) resolve(null); }});
  });
}

export function promptDlg(title, value = '', {placeholder = '', ok = '保存', maxlength = 100} = {}) {
  return new Promise(resolve => {
    let answered = false;
    const box = el(`<form class="dlg"><h3>${esc(title)}</h3>
      <input class="field" maxlength="${maxlength}" placeholder="${esc(placeholder)}" value="${esc(value)}" autofocus>
      <div class="dlg-foot"><button class="btn" type="button" data-a="no">取消</button>
      <button class="btn primary" type="submit">${esc(ok)}</button></div></form>`);
    const input = box.querySelector('input');
    box.addEventListener('submit', e => {
      e.preventDefault();
      const v = input.value.trim();
      if (!v) { input.focus(); return; }
      answered = true;
      closePop();
      resolve(v);
    });
    box.querySelector('[data-a="no"]').addEventListener('click', () => closePop());
    openPop(null, box, {modal: true, onClose: () => { if (!answered) resolve(null); }});
    input.focus();
    input.select();
  });
}

let toastTimer;
export function toast(msg, {err = false, ms = 2600} = {}) {
  const t = $('#toast');
  t.textContent = msg;
  t.classList.toggle('err', err);
  t.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => t.classList.remove('show'), ms);
}
