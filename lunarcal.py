"""农历 / 节气 / 法定节假日的唯一入口：别的模块不直接 import lunar_python。

- 算法是 6tail 的 lunar_python（版本钉在 requirements.txt）。前端 static/vendor/lunar.js 是同一作者的 JS 版，
  两边逐月、逐节气、逐条节假日比对过（tests/test_lunar_parity.py），换任何一边的版本先跑它。
- 闰月：lunar_python 用负数月份表示闰月，这里一律拆成 (month, leap)。
- 范围：DATE_MIN ～ DATE_MAX。重复规则算出这个范围就当「没有下一次」。
- 慢：Solar.getLunar() 每次约 2 ms（顺带算八字之类），所以这里不逐日换算，
  而是按农历月的「首日 + 天数」表来算；一个农历年的表算一次就缓存住（约 8 ms）。
"""

import bisect
from datetime import date, timedelta
from functools import lru_cache

from lunar_python import LunarYear, Solar
from lunar_python.util import HolidayUtil

DATE_MIN = date(1901, 1, 1)
DATE_MAX = date(2099, 12, 31)

# 公历年内的先后顺序
TERMS = ("小寒", "大寒", "立春", "雨水", "惊蛰", "春分", "清明", "谷雨", "立夏", "小满", "芒种", "夏至",
         "小暑", "大暑", "立秋", "处暑", "白露", "秋分", "寒露", "霜降", "立冬", "小雪", "大雪", "冬至")
# getJieQiTable() 里前后两年的节气用拼音键（DA_XUE = 上一年的大雪，DONG_ZHI = 下一个冬至……）
_TERM_ALIASES = {"DA_XUE": "大雪", "DONG_ZHI": "冬至", "XIAO_HAN": "小寒", "DA_HAN": "大寒",
                 "LI_CHUN": "立春", "YU_SHUI": "雨水", "JING_ZHE": "惊蛰"}

MONTH_NAMES = ("正", "二", "三", "四", "五", "六", "七", "八", "九", "十", "冬", "腊")
_NUM = "一二三四五六七八九十"


def day_name(ld):
    """农历日：初一 … 初十、十一 … 十九、二十、廿一 … 廿九、三十。"""
    if ld <= 10:
        return "初" + _NUM[ld - 1]
    if ld < 20:
        return "十" + _NUM[ld - 11]
    if ld == 20:
        return "二十"
    if ld < 30:
        return "廿" + _NUM[ld - 21]
    return "三十"


def month_name(lm, leap=False):
    return ("闰" if leap else "") + MONTH_NAMES[lm - 1] + "月"


def lunar_text(ld_tuple):
    """(农历年, 月, 日, 闰?) → 「十月十一」「闰六月初一」。"""
    _ly, lm, ld, leap = ld_tuple
    return month_name(lm, leap) + day_name(ld)


def _jd_to_date(jd):
    s = Solar.fromJulianDay(jd)
    return date(s.getYear(), s.getMonth(), s.getDay())


@lru_cache(maxsize=None)
def year_months(ly):
    """农历 ly 年的各月，按先后：((首日, 月, 闰?, 天数), …)。"""
    out = []
    for m in LunarYear.fromYear(ly).getMonths():
        if m.getYear() == ly:
            mm = m.getMonth()
            out.append((_jd_to_date(m.getFirstJulianDay()), abs(mm), mm < 0, m.getDayCount()))
    return tuple(out)


def leap_month(ly):
    """农历 ly 年闰几月，没有闰月回 0。"""
    for _first, lm, leap, _days in year_months(ly):
        if leap:
            return lm
    return 0


def _month(ly, lm, leap):
    for first, m, lp, days in year_months(ly):
        if m == lm and lp == leap:
            return first, days
    raise ValueError(f"农历 {ly} 年没有{month_name(lm, leap)}")


def month_days(ly, lm, leap=False):
    return _month(ly, lm, leap)[1]


def to_solar(ly, lm, ld, leap=False):
    """农历 → 公历 date。日子超出这个月的天数 → ValueError（要「没有三十就用廿九」由调用方先夹）。"""
    first, days = _month(ly, lm, leap)
    if not 1 <= ld <= days:
        raise ValueError(f"农历 {ly} 年{month_name(lm, leap)}只有 {days} 天")
    return first + timedelta(days=ld - 1)


def to_lunar(d):
    """公历 date → (农历年, 月, 日, 闰?)。"""
    # 农历 y 年从公历 y 年 1~2 月开始，所以 d 要么在农历 d.year 年，要么在 d.year - 1 年。
    for ly in (d.year, d.year - 1):
        months = year_months(ly)
        if months and months[0][0] <= d:
            i = bisect.bisect_right([mo[0] for mo in months], d) - 1
            first, lm, leap, days = months[i]
            if d < first + timedelta(days=days):
                return ly, lm, (d - first).days + 1, leap
    raise ValueError(f"{d} 超出农历换算范围")


def months_from(ly, lm, leap):
    """从 (ly, lm, leap) 这个农历月起逐月往后（闰月也算一个月）：yield (农历年, 月, 闰?, 首日, 天数)。"""
    months = year_months(ly)
    i = next(k for k, mo in enumerate(months) if mo[1] == lm and mo[2] == leap)
    y = ly
    while True:
        while i < len(months):
            first, m, lp, days = months[i]
            if first > DATE_MAX:
                return
            yield y, m, lp, first, days
            i += 1
        y += 1
        months, i = year_months(y), 0


@lru_cache(maxsize=None)
def terms_of_year(y):
    """公历 y 年的 24 个节气：{名: date}。"""
    out = {}
    # getJieQiTable() 覆盖上一年大雪到下一年惊蛰，两头各取一张并起来、只留落在 y 年的，不依赖键名的含义。
    for base in ((y, 1, 1), (y, 12, 31)):
        for name, s in Solar.fromYmd(*base).getLunar().getJieQiTable().items():
            d = date(s.getYear(), s.getMonth(), s.getDay())
            if d.year == y:
                out[_TERM_ALIASES.get(name, name)] = d
    if set(out) != set(TERMS):
        raise RuntimeError(f"{y} 年节气不全：{sorted(out)}")
    return out


def term_on(d):
    """d 是节气当天就回节气名，否则回空串。"""
    for name, td in terms_of_year(d.year).items():
        if td == d:
            return name
    return ""


def holiday(d):
    """法定节假日 / 调休：('休' 或 '班', 节日名)；不是调休日、或者是还没公布的年份 → None。"""
    h = HolidayUtil.getHoliday(d.year, d.month, d.day)
    if h is None:
        return None
    return ("班" if h.isWork() else "休", h.getName())


def is_workday(d):
    """法定工作日：有调休数据按数据（休 / 班），没有按周一到周五。"""
    h = holiday(d)
    if h is not None:
        return h[0] == "班"
    return d.weekday() < 5
