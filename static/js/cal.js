// 农历显示：只用来「看」。排重复、算下一次一律由服务端算（repeat.py），这里不抄一份规则。
// lunar.js（6tail）挂在全局：Solar / Lunar / LunarYear / HolidayUtil。
import {WD, diffDays, parse, weekday, ymd} from './util.js';

export const MONTHS = ['正', '二', '三', '四', '五', '六', '七', '八', '九', '十', '冬', '腊'];
export const TERMS = ['小寒', '大寒', '立春', '雨水', '惊蛰', '春分', '清明', '谷雨', '立夏', '小满', '芒种', '夏至',
  '小暑', '大暑', '立秋', '处暑', '白露', '秋分', '寒露', '霜降', '立冬', '小雪', '大雪', '冬至'];
const NUM = '一二三四五六七八九十';
export function dayName(d) {
  if (d <= 10) return '初' + NUM[d - 1];
  if (d < 20) return '十' + NUM[d - 11];
  if (d === 20) return '二十';
  if (d < 30) return '廿' + NUM[d - 21];
  return '三十';
}
export const monthName = (m, leap) => (leap ? '闰' : '') + MONTHS[m - 1] + '月';

// 公历节日只挑这几个显示（lunar.js 还带情人节、愚人节之类）
const SOLAR_FEST = {'元旦节': '元旦', '妇女节': '妇女节', '劳动节': '劳动节', '青年节': '青年节', '儿童节': '儿童节',
  '建党节': '建党节', '建军节': '建军节', '教师节': '教师节', '国庆节': '国庆'};
const shortFest = f => (f.length > 2 && f.endsWith('节') ? f.slice(0, -1) : f);

const cache = new Map();
export function info(s) {
  let r = cache.get(s);
  if (r) return r;
  const {y, m, d} = parse(s);
  const solar = Solar.fromYmd(y, m, d);
  const lunar = solar.getLunar();
  const lm = lunar.getMonth();
  const ld = lunar.getDay();
  const leap = lm < 0;
  const mName = monthName(Math.abs(lm), leap);
  const dName = dayName(ld);
  const lf = lunar.getFestivals()[0];
  const sf = solar.getFestivals().find(f => SOLAR_FEST[f]);
  const fest = lf ? shortFest(lf) : (sf ? SOLAR_FEST[sf] : '');
  const term = lunar.getJieQi() || '';
  const hol = HolidayUtil.getHoliday(y, m, d);
  r = {
    ly: lunar.getYear(), lm: Math.abs(lm), ld, leap,
    text: mName + dName,                              // 十月十二 / 闰六月初一
    fest, term,
    label: fest || term || (ld === 1 ? mName : dName),   // 日历格子里那一行小字
    kind: fest ? 'fest' : term ? 'term' : (ld === 1 ? 'month' : ''),
    hol: hol ? (hol.isWork() ? '班' : '休') : '',
    holName: hol ? hol.getName() : '',
    gz: lunar.getYearInGanZhi(), zodiac: lunar.getYearShengXiao(),
  };
  cache.set(s, r);
  return r;
}

// 农历某年的各月（含闰月）：[{m, leap, days}]
export function lunarMonths(ly) {
  return LunarYear.fromYear(ly).getMonths().filter(x => x.getYear() === ly)
    .map(x => ({m: Math.abs(x.getMonth()), leap: x.getMonth() < 0, days: x.getDayCount()}));
}
export function lunarToSolar(ly, m, d, leap) {
  const s = Lunar.fromYmd(ly, leap ? -m : m, d).getSolar();
  return ymd(s.getYear(), s.getMonth(), s.getDay());
}

// 「今天」「明天」「昨天」「周五」（一周内）「11月20日 周五」「2027年2月6日」
export function relDay(s, today) {
  const n = diffDays(today, s);
  if (n === 0) return '今天';
  if (n === 1) return '明天';
  if (n === -1) return '昨天';
  const {y, m, d} = parse(s);
  if (y !== parse(today).y) return `${y}年${m}月${d}日`;
  return `${m}月${d}日 周${WD[weekday(s)]}`;
}

// 任务行上日期后面那截农历：节日 / 节气优先，否则「十月十二」
export function lunarTag(s) {
  const x = info(s);
  return {text: x.fest || x.term || x.text, kind: x.kind === 'month' ? '' : x.kind};
}

export function fullDate(s) {
  const {y, m, d} = parse(s);
  return `${y}年${m}月${d}日 周${WD[weekday(s)]}`;
}
