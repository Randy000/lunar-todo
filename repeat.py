"""重复规则：公历（天 / 周 / 月 / 年）、法定工作日、农历（月 / 年）、节气。

规则是 JSON 对象，存在 tasks.repeat：
  {"freq": "day",         "every": N}
  {"freq": "week",        "every": N, "weekdays": [1..7]}            ISO：1 = 周一
  {"freq": "month",       "every": N, "day": 1..31}                   没有这一天的月份用月底
  {"freq": "year",        "every": N, "month": 1..12, "day": 1..31}   2 月 29 日平年用 28 日
  {"freq": "workday"}                                                  法定工作日（按调休）
  {"freq": "lunar_month", "every": N, "ldays": [1..30]}               闰月也算一个月
  {"freq": "lunar_year",  "every": N, "lmonth": 1..12, "lday": 1..30, "leap": bool}
  {"freq": "term",        "every": N, "term": "冬至"}
服务端另管两个键：
  start  第一次的日期（YYYY-MM-DD）。规则只认 >= start 的日子，every > 1 从它数「每 N 个」。
  auto   true = 规则是从截止日期推出来的（菜单里的「每月」「农历每年」之类）：改截止日期，参数跟着重推。
         自定义出来的规则没有 auto，改截止日期不动参数。

农历约定（2026-11-19 定，跟通行做法）：
  - 按闰月定的「每年农历」：那年有这个闰月就用闰月，没有就用同名的普通月；按普通月定的只用普通月。
  - 这个月没有三十（小月）就用廿九；「农历每月」同时选了廿九和三十，小月里只算一次。
"""

import calendar
from datetime import date, timedelta

import lunarcal

FREQS = ("day", "week", "month", "year", "workday", "lunar_month", "lunar_year", "term")
MAX_EVERY = 99
ONE = timedelta(days=1)
_WEEKDAY = "一二三四五六日"


class RuleError(ValueError):
    """规则本身不对（前端照原文显示给人看）。"""


def _int(v, lo, hi, what):
    if isinstance(v, bool) or not isinstance(v, int) or not lo <= v <= hi:
        raise RuleError(f"{what}要是 {lo}～{hi} 的整数")
    return v


def _ints(v, lo, hi, what):
    if not isinstance(v, list) or not v:
        raise RuleError(f"{what}至少选一个")
    return sorted({_int(x, lo, hi, what) for x in v})


def normalize(raw):
    """校验前端送来的规则，回一份干净的（不带 start：start 由 place() 定）。"""
    if not isinstance(raw, dict):
        raise RuleError("重复规则格式不对")
    freq = raw.get("freq")
    if freq not in FREQS:
        raise RuleError("不认识的重复方式")
    rule = {"freq": freq}
    if freq != "workday":
        rule["every"] = _int(raw.get("every", 1), 1, MAX_EVERY, "间隔")
    if freq == "week":
        rule["weekdays"] = _ints(raw.get("weekdays"), 1, 7, "星期")
    elif freq == "month":
        rule["day"] = _int(raw.get("day"), 1, 31, "日期")
    elif freq == "year":
        month = _int(raw.get("month"), 1, 12, "月份")
        day = _int(raw.get("day"), 1, 31, "日期")
        if day > calendar.monthrange(2024, month)[1]:  # 2024 是闰年：2 月 29 日算合法
            raise RuleError(f"{month} 月没有 {day} 日")
        rule["month"], rule["day"] = month, day
    elif freq == "lunar_month":
        rule["ldays"] = _ints(raw.get("ldays"), 1, 30, "农历日")
    elif freq == "lunar_year":
        rule["lmonth"] = _int(raw.get("lmonth"), 1, 12, "农历月份")
        rule["lday"] = _int(raw.get("lday"), 1, 30, "农历日期")
        leap = raw.get("leap", False)
        if not isinstance(leap, bool):
            raise RuleError("闰月标记要是 true / false")
        rule["leap"] = leap
    elif freq == "term":
        if raw.get("term") not in lunarcal.TERMS:
            raise RuleError("不认识的节气")
        rule["term"] = raw["term"]
    if raw.get("auto") is True:
        rule["auto"] = True
    return rule


# ---------------------------------------------------------------------------
# 找下一次
# ---------------------------------------------------------------------------

def _align(k, n):
    """k 往上取到 n 的倍数。"""
    return k if k % n == 0 else k + n - k % n


def _days_in(y, m):
    return calendar.monthrange(y, m)[1]


def _find_day(rule, start, lo):
    return start + timedelta(days=_align((lo - start).days, rule["every"]))


def _find_workday(_rule, _start, lo):
    d = lo
    for _ in range(400):  # 最长的假期也就九天，400 天是兜底
        if lunarcal.is_workday(d):
            return d
        d += ONE
    return None


def _find_week(rule, start, lo):
    n = rule["every"]
    monday0 = start - timedelta(days=start.weekday())
    k = _align((lo - monday0).days // 7, n)
    while True:
        monday = monday0 + timedelta(weeks=k)
        for wd in rule["weekdays"]:
            d = monday + timedelta(days=wd - 1)
            if d >= lo:
                return d
        k += n


def _find_month(rule, start, lo):
    n, day = rule["every"], rule["day"]
    base = start.year * 12 + start.month - 1
    k = _align(lo.year * 12 + lo.month - 1 - base, n)
    while True:
        y, m0 = divmod(base + k, 12)
        if y > lunarcal.DATE_MAX.year:
            return None
        d = date(y, m0 + 1, min(day, _days_in(y, m0 + 1)))
        if d >= lo:
            return d
        k += n


def _find_year(rule, start, lo):
    n = rule["every"]
    k = _align(lo.year - start.year, n)
    while start.year + k <= lunarcal.DATE_MAX.year:
        y = start.year + k
        d = date(y, rule["month"], min(rule["day"], _days_in(y, rule["month"])))
        if d >= lo:
            return d
        k += n
    return None


def _find_term(rule, start, lo):
    n = rule["every"]
    k = _align(lo.year - start.year, n)
    while start.year + k <= lunarcal.DATE_MAX.year:
        d = lunarcal.terms_of_year(start.year + k)[rule["term"]]
        if d >= lo:
            return d
        k += n
    return None


def lunar_year_date(ly, lm, ld, leap):
    """农历 ly 年里这条「每年农历」落在哪天：闰月没有就用普通月，没有三十就用廿九。"""
    use_leap = leap and lunarcal.leap_month(ly) == lm
    days = lunarcal.month_days(ly, lm, use_leap)
    return lunarcal.to_solar(ly, lm, min(ld, days), use_leap)


def _find_lunar_year(rule, start, lo):
    n = rule["every"]
    ly0 = lunarcal.to_lunar(start)[0]
    # lo 所在农历年以前的日子都早于 lo，从那一年数起
    k = _align(max(0, lunarcal.to_lunar(lo)[0] - ly0), n)
    while ly0 + k <= lunarcal.DATE_MAX.year:
        d = lunar_year_date(ly0 + k, rule["lmonth"], rule["lday"], rule["leap"])
        if d >= lo:
            return d
        k += n
    return None


def _find_lunar_month(rule, start, lo):
    n = rule["every"]
    # 每 1 个月不用对齐，直接从 lo 那个月找；每 N 个月要从 start 那个月数
    ly, lm, _ld, leap = lunarcal.to_lunar(start if n > 1 else lo)
    for j, (_y, _m, _lp, first, days) in enumerate(lunarcal.months_from(ly, lm, leap)):
        if j % n:
            continue
        for ld in sorted({min(x, days) for x in rule["ldays"]}):
            d = first + timedelta(days=ld - 1)
            if d >= lo:
                return d
    return None


_FINDERS = {
    "day": _find_day, "week": _find_week, "month": _find_month, "year": _find_year,
    "workday": _find_workday, "lunar_month": _find_lunar_month, "lunar_year": _find_lunar_year,
    "term": _find_term,
}


def next_after(rule, after):
    """规则在 after 之后（不含 after）的第一次；排到 DATE_MAX 以外就回 None。"""
    start = date.fromisoformat(rule["start"])
    lo = max(after + ONE, start)
    if lo > lunarcal.DATE_MAX:
        return None
    d = _FINDERS[rule["freq"]](rule, start, lo)
    return d if d is not None and d <= lunarcal.DATE_MAX else None


def first_on_or_after(rule, d):
    return next_after(rule, d - ONE)


def place(rule, base):
    """把规则从 base 这天放下去：start = base 当天或之后的第一次。回 (带 start 的规则, 第一次)。

    第一次按「每 1 个」找（每 2 周的周一，从周三开始 → 下周一，不是下下周一），之后才从它数「每 N 个」。
    """
    probe = dict(rule, start=base.isoformat())
    if "every" in probe:
        probe["every"] = 1
    first = first_on_or_after(probe, base)
    if first is None:
        raise RuleError("这条规则在 2099 年以前一次都排不上")
    return dict(rule, start=first.isoformat()), first


def rederive(rule, d):
    """auto 规则跟着新的截止日期 d 重推参数（「每月 19 日」改到 25 日 → 「每月 25 日」）。"""
    r = dict(rule)
    freq = r["freq"]
    if freq == "week":
        r["weekdays"] = [d.isoweekday()]
    elif freq == "month":
        r["day"] = d.day
    elif freq == "year":
        r["month"], r["day"] = d.month, d.day
    elif freq == "lunar_month":
        r["ldays"] = [lunarcal.to_lunar(d)[2]]
    elif freq == "lunar_year":
        _ly, r["lmonth"], r["lday"], r["leap"] = lunarcal.to_lunar(d)
    elif freq == "term":
        term = lunarcal.term_on(d)
        if term:
            r["term"] = term
    return r


def rebase(rule, d):
    """「推迟」时选「按推迟的日期重算」（2026-11-20 用户要的）：以后的重复从 d 这天重新排。

    - 只有一个落点的（每周四、每月 19 日、每年 3 月 5 日、农历每月十五、每年农历八月十五），
      不管是不是 auto，落点挪到 d：「每周四」推到周六 → 「每周六」
    - start = d：「每 N 天 / 周 / 月 / 年」从 d 这一期重新数（每 3 天：d 之后 3 天是下一次）
    - 几个落点的（每周一三五、农历初一十五）、法定工作日、节气：落点不动（挪哪一个都说不清），只重新数
    """
    many = (rule["freq"] == "week" and len(rule["weekdays"]) > 1) or \
           (rule["freq"] == "lunar_month" and len(rule["ldays"]) > 1)
    r = dict(rule) if many or rule["freq"] in ("day", "workday", "term") else rederive(rule, d)
    r["start"] = d.isoformat()
    return r


def describe(rule):
    """给人看的一句话。只有这一份：任务 JSON 带 repeat_text，前端和机器人都直接用它。"""
    freq, n = rule["freq"], rule.get("every", 1)
    if freq == "day":
        return "每天" if n == 1 else f"每 {n} 天"
    if freq == "workday":
        return "法定工作日"
    if freq == "week":
        wds = rule["weekdays"]
        days = "一至周五" if wds == [1, 2, 3, 4, 5] else "、".join(_WEEKDAY[w - 1] for w in wds)
        return f"每周{days}" if n == 1 else f"每 {n} 周的周{days}"
    if freq == "month":
        return f"每月 {rule['day']} 日" if n == 1 else f"每 {n} 个月的 {rule['day']} 日"
    if freq == "year":
        md = f"{rule['month']} 月 {rule['day']} 日"
        return f"每年 {md}" if n == 1 else f"每 {n} 年的 {md}"
    if freq == "lunar_month":
        days = "、".join(lunarcal.day_name(x) for x in rule["ldays"])
        return f"每月农历{days}" if n == 1 else f"每 {n} 个农历月的{days}"
    if freq == "lunar_year":
        md = lunarcal.month_name(rule["lmonth"], rule["leap"]) + lunarcal.day_name(rule["lday"])
        return f"每年农历{md}" if n == 1 else f"每 {n} 年农历{md}"
    if freq == "term":
        return f"每年{rule['term']}" if n == 1 else f"每 {n} 年{rule['term']}"
    return "重复"
