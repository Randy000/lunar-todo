// 拿网页的真代码（static/js/cal.js、state.js，外加 views.js / main.js 里分组那几段）跑出标准答案，给 app 的 JVM 测试逐条比
// （WebParityTest 测试时现场跑它，仓库里只留一个指纹）。用法（仓库根目录）：
//   node android/tools/web_expect.mjs              印出标准答案（JSON）
//   node android/tools/web_expect.mjs --check      跟指纹比：网页那边改了、app 没跟着改就报错（tests/test_android_parity.py 在 CI 里跑）
//   node android/tools/web_expect.mjs --stamp      app 改好、android/test.sh 过了，更新指纹
//   node android/tools/web_expect.mjs --year 2026  印出那一年逐日的农历原文（哪天对不上好查）
import {createHash} from 'node:crypto';
import {cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {tmpdir} from 'node:os';
import {dirname, join} from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..', '..');
const STAMP = join(ROOT, 'android/tools/web_expect.sha256');

// 网页的 .js 是 ES 模块，但仓库没有 package.json（不打包），老一点的 node 不认 → 抄到临时目录、补一个
const tmp = mkdtempSync(join(tmpdir(), 'todo-web-'));
cpSync(join(ROOT, 'static/js'), join(tmp, 'js'), {recursive: true});
writeFileSync(join(tmp, 'package.json'), '{"type": "module"}');
process.on('exit', () => rmSync(tmp, {recursive: true, force: true}));
Object.assign(globalThis, createRequire(import.meta.url)(join(ROOT, 'static/vendor/lunar.js')));  // 页面上是 <script>，挂在全局
const load = f => import(pathToFileURL(join(tmp, 'js', f)));
const U = await load('util.js');
const C = await load('cal.js');
const ST = await load('state.js');
const {S} = ST;

// ---------- 农历 ----------
function dayLine(s) {
  const x = C.info(s);
  const t = C.lunarTag(s);
  return [s, x.ly, x.lm, x.ld, x.leap ? 1 : 0, x.text, x.fest, x.term, x.label, x.kind, x.hol, x.holName, x.gz, x.zodiac, t.text, t.kind,
    U.weekday(s)].join('|');
}
function* daysOf(y) { for (let d = `${y}-01-01`; d.startsWith(`${y}-`); d = U.addDays(d, 1)) yield d; }
const yearText = y => [...daysOf(y)].map(dayLine).join('\n');

const yi = process.argv.indexOf('--year');
if (yi > 0) {
  console.log(yearText(Number(process.argv[yi + 1])));
  process.exit(0);
}

const lunar = {years: {}, rel: []};
for (let y = 1901; y <= 2099; y++) lunar.years[y] = createHash('sha256').update(yearText(y)).digest('hex').slice(0, 16);
for (const [d, today] of [['2026-12-15', '2026-12-15'], ['2026-12-16', '2026-12-15'], ['2026-12-14', '2026-12-15'], ['2026-12-13', '2026-12-15'],
  ['2026-03-01', '2026-02-27'], ['2027-01-01', '2026-12-31'], ['2027-01-02', '2026-12-31'], ['2025-12-31', '2026-01-02'], ['2028-02-29', '2028-03-05']]) {
  lunar.rel.push([d, today, C.relDay(d, today), C.fullDate(d)]);
}

// ---------- 各视图 ----------
// views.js / main.js 一 import 就要 document，只把用到的那段源码抠出来跑。抠不到就直接报错：说明网页那边改了，这里要跟着改
function grab(file, re) {
  const m = re.exec(readFileSync(join(ROOT, 'static/js', file), 'utf8'));
  if (!m) throw new Error(`${file} 里找不到 ${re}：网页那边改过，这个脚本要跟着改`);
  return m[1];
}
const plannedGroups = new Function('S', 'diffDays', `${grab('views.js', /(function plannedGroups\(open\) \{[\s\S]*?\n\})/)}; return plannedGroups;`)(S, U.diffDays);
const suggestions = new Function('S', 'diffDays', 'isOpen', 'inMyDay', `
  const now = S.today;
  ${grab('main.js', /function suggestions[\s\S]*?(const cand = [\s\S]*?)\n    let html/)}
  return groups;`);

function rng(seed) {  // mulberry32
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
const WORDS = ['买菜', '交房租', '给妈妈打电话', 'Backup NAS', 'apple', 'Banana', '体检', '洗车', '2 号线', '10 分钟拉伸', '看牙', '续签证', '浇花', 'zoo',
  '报税', '换机油', 'Call bank', '理发', '写周报', '订机票'];
const NOTES = ['', '', '', '记得带卡', 'see NAS docs', '电话 12345'];

function dataset(seed) {
  const r = rng(seed);
  const pick = a => a[Math.floor(r() * a.length)];
  const tz = pick(['Asia/Shanghai', 'Asia/Shanghai', 'Europe/London', 'Asia/Kolkata', 'America/New_York']);
  const today = U.addDays('2026-12-15', Math.floor(r() * 400));
  // 「今天」当地中午的时刻：完成时间围着它撒，测「今天勾掉的」按用户时区算
  let noon = Date.parse(`${today}T12:00:00Z`) / 1000;
  while (U.nowParts(tz, new Date(noon * 1000)).time !== '12:00') noon += 1800 * (U.nowParts(tz, new Date(noon * 1000)).time < '12:00' && U.nowParts(tz, new Date(noon * 1000)).date === today ? 1 : -1);
  const settings = {};
  for (const k of ['myday', 'important', 'planned']) {
    if (r() < 0.5) settings[`sort.${k}`] = pick(k === 'myday' ? ['', 'important', 'due', 'alpha', 'created'] : ['due', 'important', 'alpha', 'created']);
    if (r() < 0.3) settings[`desc.${k}`] = r() < 0.5;
  }
  if (r() < 0.4) settings.head_order = pick([['sort', 'suggest'], ['suggest', 'nope', 'complete-many'], []]);
  const lists = [{id: 'list-default', name: '任务', is_default: true, color: 'blue', icon: '', sort: '', sort_desc: false, position: 0, created_at: 1}];
  for (let i = 0; i < 1 + Math.floor(r() * 4); i++) {
    lists.push({id: `list-${i}xxx`, name: `清单${i}`, is_default: false, color: pick(['blue', 'red', 'teal']), icon: pick(['', '🛒']),
      sort: pick(['', '', 'important', 'due', 'myday', 'alpha', 'created']), sort_desc: r() < 0.3, position: Math.floor(r() * 3), created_at: 100 + i});
  }
  const tasks = [];
  const n = Math.floor(r() * 60);
  for (let i = 0; i < n; i++) {
    const day = k => U.addDays(today, Math.floor(r() * k * 2) - k);
    const due = r() < 0.6 ? day(r() < 0.5 ? 3 : 20) : null;
    const importance = r() < 0.6 ? 0 : 1 + Math.floor(r() * 2);
    tasks.push({
      id: `task-${String(seed).padStart(3, '0')}-${String(i).padStart(3, '0')}`, list_id: pick(lists).id, title: pick(WORDS) + (r() < 0.5 ? '' : ` ${Math.floor(r() * 5)}`),
      note: pick(NOTES), importance, important: importance > 0, my_day: r() < 0.35 ? day(2) : null, due,
      day_part: r() < 0.3 ? pick(['morning', 'noon', 'afternoon', 'evening', 'none', '以后新加的']) : null,
      remind_at: r() < 0.3 ? `${day(3)}T${U.pad(Math.floor(r() * 24))}:${pick(['00', '30'])}` : null, reminded: r() < 0.3, follow_up: null,
      repeat: due && r() < 0.2 ? {freq: 'day', every: 1} : null, repeat_text: '', completed_at: r() < 0.3 ? noon + Math.floor((r() - 0.5) * 172800) : null,
      position: Math.floor(r() * 12) - 6, myday_pos: r() < 0.4 ? Math.floor(r() * 8) + 1 : null, created_at: noon - Math.floor(r() * 40) * 3600, updated_at: noon,
      steps: r() < 0.3 ? [{id: `step-${i}-a`, title: pick(WORDS), done: r() < 0.5, position: 1}] : [],
    });
  }
  return {today, data: {me: {id: '999999999', tz, admin: false, settings}, lists, tasks, cursor: seed}};
}

const ids = a => a.map(t => t.id);
const cases = [];
for (let seed = 1; seed <= 60; seed++) {
  const {today, data} = dataset(seed);
  ST.load(structuredClone(data));
  S.today = today;
  const views = {};
  const one = (key, v) => { const {open, done} = ST.viewTasks(v); const s = ST.viewSort(v); views[key] = {open: ids(open), done: ids(done), sort: s.key, desc: !!s.desc}; return open; };
  const myday = one('myday', {kind: 'myday'});
  for (const k of ['open', 'important']) one(k, {kind: k});
  const planned = one('planned', {kind: 'planned'});
  for (const l of data.lists) one(`list:${l.id}`, {kind: 'list', id: l.id});
  const search = {};
  for (const q of ['买', 'NAS', ' bank ', '10', '没有这个词', '  ']) { const {open, done} = ST.viewTasks({kind: 'search', q}); search[q] = [ids(open), ids(done)]; }
  const c = ST.counts();
  const g = ST.openGroups();
  const pred = {};
  for (const t of S.tasks.values()) {
    const flags = [ST.inMyDay(t), ST.pinnedMyDay(t), ST.dueMyDay(t), ST.isOverdue(t), ST.canPostpone(t), ST.postponeMovesDue(t), ST.urgent(t)];
    const p = ['tomorrow', 'today'].map(to => { const x = ST.postponed(t, to); return [x.due, x.my_day, x.remind_at]; });
    pred[t.id] = [flags.map(Number).join(''), ...p, [ST.partOf(t), ...ST.PARTS.map(([k]) => ST.partValue(t, k))]];
  }
  cases.push({today, data, views, search, pred, userLists: ids(ST.userLists()),
    counts: {myday: c.myday, important: c.important, planned: c.planned, open: c.open, overdue: c.overdue,
      lists: Object.fromEntries(data.lists.filter(l => c[l.id]).map(l => [l.id, c[l.id]]))},
    openGroups: [g.overdue, g.today, g.no_date, g.upcoming, g.later].map(ids),
    dayParts: ST.dayParts(myday).map(([k, name, arr]) => [k, name, ids(arr)]),
    plannedGroups: plannedGroups(planned).map(([k, name, arr]) => [k, name, ids(arr)]),
    suggestions: suggestions(S, U.diffDays, ST.isOpen, ST.inMyDay).map(([name, arr]) => [name, ids(arr)])});
}

const text = JSON.stringify({lunar, views: cases});
const digest = createHash('sha256').update(text).digest('hex');
if (process.argv.includes('--stamp')) writeFileSync(STAMP, digest + '\n');
else if (process.argv.includes('--check')) {
  if (readFileSync(STAMP, 'utf8').trim() !== digest) {
    console.error('网页的农历显示 / 筛选排序改过，app 那份（android/app/src/main/java/com/randy/todo/core/ 的 Lunar.kt、Views.kt）要跟着改：'
      + '改好跑 android/test.sh，过了再 node android/tools/web_expect.mjs --stamp');
    process.exitCode = 1;
  }
} else writeFileSync(1, text);  // 管道里一次写完，别用 process.stdout（大了会截断）
