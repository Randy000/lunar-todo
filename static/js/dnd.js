// 拖动排序：Pointer Events，不用 draggable（iOS / 微信里不触发）。
// 只有把手能拖（touch-action:none 只给把手，别处照常滚动；把手还得有 :active 样式，见 app.css 的 .grip:active）；
// 拖的时候那一行跟着走、落点画一条线，
// 松手才改数据（onDrop(新顺序的 id 数组, {id: 拖的那条, from, to})），并吃掉松手后补发的那一下 click。
// zone：分了组、能拖到别的组去的（「我的一天」的时段），给每组的选择器；空组也能放。from / to = 原来 / 放下的那组（元素）。
// 不给 zone = 只在自己那一串里排
export function sortable(container, {item, handle, onDrop, zone, idOf = el => el.dataset.id}) {
  let suppress = false;
  container.addEventListener('click', e => {
    if (suppress) { e.preventDefault(); e.stopPropagation(); suppress = false; }
  }, true);
  // 手机上按住把手停一下再拖：安卓 Chrome 当成长按，会弹出那一行的菜单盖在上面
  let held = false;
  container.addEventListener('contextmenu', e => {
    if (held) { e.preventDefault(); e.stopPropagation(); }
  }, true);

  container.addEventListener('pointerdown', e => {
    held = false;  // 每次按下重算：拖的那行中途被重画换掉，松手那一下收不到
    const h = e.target.closest(handle);
    if (!h || !container.contains(h) || (e.button !== undefined && e.button !== 0)) return;
    const row = h.closest(item);
    if (!row) return;
    const group = zone && row.closest(zone);
    const from = group || row.parentElement;
    const zones = group ? [...container.querySelectorAll(zone)] : [from];
    const rowsIn = z => [...z.querySelectorAll(item)];
    const before = zones.flatMap(rowsIn);
    if (before.length < 2 && zones.length < 2) return;
    held = e.pointerType !== 'mouse';  // Mac 上 Ctrl + 点 = 右键，也是左键按下，照样要弹
    e.preventDefault();
    const startY = e.clientY;
    let y = startY;
    const scroller = row.closest('.task-area, .nav, .d-scroll') || document.scrollingElement;
    const startScroll = scroller.scrollTop;
    const maxScroll = scroller.scrollHeight - scroller.clientHeight;  // 先记下：拖出底边的那行会把它撑大，越滚越长
    let dragging = false;
    let to = from;
    let index = rowsIn(from).indexOf(row);
    const line = document.createElement('div');
    line.className = 'drop-line';
    try { h.setPointerCapture(e.pointerId); } catch { /* 老浏览器 */ }

    const rect = x => x.getBoundingClientRect();
    const others = z => rowsIn(z).filter(x => x !== row);
    function place() {
      to = zones.filter(z => rect(z).top <= y).pop() || zones[0];
      const os = others(to);
      index = os.filter(x => { const r = rect(x); return r.top + r.height / 2 < y; }).length;
      if (getComputedStyle(to).position === 'static') to.style.position = 'relative';
      if (line.parentElement !== to) to.append(line);
      line.dataset.into = to === from ? '' : to.dataset.name || '';  // 换了组：线上标组名（标题多半被拖着的这行盖住了）
      const y0 = rect(to).top;
      const top = index ? rect(os[index - 1]).bottom - y0 : os.length ? rect(os[0]).top - y0 - 2
        : (to === from ? row.offsetTop : to.offsetHeight) - 2;  // 没有别的行：画在标题下面
      line.style.top = `${top}px`;
    }
    function follow() {
      row.style.transform = `translateY(${y - startY + (scroller.scrollTop - startScroll)}px)`;
      place();
    }
    function move(ev) {
      y = ev.clientY;
      if (!dragging) {
        if (Math.abs(y - startY) < 4) return;
        dragging = true;
        row.classList.add('dragging');
        requestAnimationFrame(t => edge(t, t));
      }
      follow();
    }
    // 拖到上下边上就滚（每秒 600px），手指停着不动也接着滚：要去的那组常在屏幕外面。行被重画换掉了就停，不然停不下来
    function edge(t, last) {
      if (!dragging || !row.isConnected) return;
      const r = rect(scroller), at = scroller.scrollTop, step = Math.min(t - last, 50) * 0.6;
      if (y < r.top + 40) scroller.scrollTop -= step;
      else if (y > r.bottom - 40 && at < maxScroll) scroller.scrollTop = Math.min(at + step, maxScroll);
      if (scroller.scrollTop !== at) follow();
      requestAnimationFrame(n => edge(n, t));
    }
    function end() {
      held = false;
      h.removeEventListener('pointermove', move);
      h.removeEventListener('pointerup', end);
      h.removeEventListener('pointercancel', end);
      if (!dragging) return;
      dragging = false;
      suppress = true;
      setTimeout(() => { suppress = false; }, 0);
      row.classList.remove('dragging');
      row.style.transform = '';
      line.remove();
      const ids = zones.flatMap(z => {
        const a = others(z);
        if (z === to) a.splice(index, 0, row);
        return a.map(idOf);
      });
      if (to !== from || ids.join() !== before.map(idOf).join()) onDrop(ids, {id: idOf(row), from, to});
    }
    h.addEventListener('pointermove', move);
    h.addEventListener('pointerup', end);
    h.addEventListener('pointercancel', end);
  });
}
