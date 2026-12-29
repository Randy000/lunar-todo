// 把前端 static/vendor/lunar.js 算出来的农历月表、节气、节假日印成 JSON，给 test_lunar_parity.py 跟 lunar_python 比。
// 逐月比（月份、闰月、首日、天数）就等于逐日比：农历日 = 首日起数第几天。
const path = require('path');
const L = require(path.join(__dirname, '..', 'static', 'vendor', 'lunar.js'));

const ALIAS = {DA_XUE: '大雪', DONG_ZHI: '冬至', XIAO_HAN: '小寒', DA_HAN: '大寒',
               LI_CHUN: '立春', YU_SHUI: '雨水', JING_ZHE: '惊蛰'};
const out = {months: [], terms: {}, holidays: []};

for (let y = 1900; y <= 2100; y++) {
  for (const m of L.LunarYear.fromYear(y).getMonths()) {
    if (m.getYear() !== y) continue;
    out.months.push([y, m.getMonth(), L.Solar.fromJulianDay(m.getFirstJulianDay()).toYmd(), m.getDayCount()]);
  }
}
for (let y = 1901; y <= 2099; y++) {
  const t = {};
  for (const [mm, dd] of [[1, 1], [12, 31]]) {
    const table = L.Solar.fromYmd(y, mm, dd).getLunar().getJieQiTable();
    for (const name of Object.keys(table)) {
      const s = table[name];
      if (s.getYear() === y) t[ALIAS[name] || name] = s.toYmd();
    }
  }
  out.terms[y] = t;
}
for (let y = 2001; y <= 2030; y++) {
  for (const h of L.HolidayUtil.getHolidays(y)) out.holidays.push([h.getDay(), h.getName(), h.isWork(), h.getTarget()]);
}
process.stdout.write(JSON.stringify(out));
