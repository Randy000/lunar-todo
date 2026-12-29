"""从后端的 lunarcal.py（lunar_python）生成 app 用的农历表 LunarTable.kt。

用法（仓库根目录）：.venv/bin/python android/tools/gen_lunar.py [--check]
--check 只比对不写：tests/test_android_parity.py 用它，升了 lunar_python 忘了重新生成就过不了。

app 不带农历库，只查表：农历年 → 首日 / 闰月 / 每月大小；公历年 → 24 节气几号；法定节假日逐条。
"""

import sys
from datetime import date, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))

from lunar_python.util import HolidayUtil  # noqa: E402

import lunarcal  # noqa: E402

OUT = ROOT / "android/app/src/main/java/com/randy/todo/core/LunarTable.kt"
LY0, LY1 = 1900, 2099   # 农历年：1901-01-01 在农历 1900 年，2099-12-31 在农历 2099 年
TY0, TY1 = 1901, 2099   # 节气的公历年（lunarcal.DATE_MIN ～ DATE_MAX）
HY0, HY1 = 2001, 2060   # 法定节假日：库里有几年算几年
B36 = "0123456789abcdefghijklmnopqrstuvwxyz"


def months_rows():
    """一年 22 个字：首日 yyyymmdd + 闰几月（十六进制，0 = 没有）+ 13 位大小月（1 = 30 天，0 = 29 天，没有第 13 个月补 -）。"""
    rows, expect = [], None
    for ly in range(LY0, LY1 + 1):
        ms = lunarcal.year_months(ly)
        leap = lunarcal.leap_month(ly)
        order = []
        for m in range(1, 13):
            order.append((m, False))
            if m == leap:
                order.append((m, True))
        assert [(m, lp) for _f, m, lp, _d in ms] == order, ly
        d = ms[0][0]
        assert expect in (None, d), f"{ly} 年跟上一年接不上"
        for first, _m, _lp, days in ms:
            assert first == d and days in (29, 30), (ly, first)
            d += timedelta(days=days)
        expect = d
        bits = "".join("1" if days == 30 else "0" for _f, _m, _lp, days in ms)
        rows.append(f"{ms[0][0]:%Y%m%d}{leap:x}{bits:-<13}")
    return rows


def term_rows():
    """一年 24 个字：第 i 个节气在 i // 2 + 1 月的几号（36 进制一位）。"""
    rows = []
    for y in range(TY0, TY1 + 1):
        t = lunarcal.terms_of_year(y)
        s = ""
        for i, name in enumerate(lunarcal.TERMS):
            assert t[name].month == i // 2 + 1, (y, name)
            s += B36[t[name].day]
        rows.append(s)
    return rows


def holiday_rows():
    """一年一行：yyyy + 每条 6 个字（mmdd + 节日名序号 + 「-」休 /「+」班）。"""
    names, rows = [], []
    for y in range(HY0, HY1 + 1):
        s = ""
        for h in sorted(HolidayUtil.getHolidays(y), key=lambda h: h.getDay()):
            d = date.fromisoformat(h.getDay())
            assert d.year == y
            if h.getName() not in names:
                names.append(h.getName())
            s += f"{d:%m%d}{B36[names.index(h.getName())]}{'+' if h.isWork() else '-'}"
        if s:
            rows.append(f"{y}{s}")
    return names, rows


def chunks(rows, per_line):
    return ["".join(rows[i:i + per_line]) for i in range(0, len(rows), per_line)]


def block(name, lines):
    body = " +\n".join(f'    "{x}"' for x in lines)
    return f"internal const val {name} =\n{body}\n"


def render():
    names, hol = holiday_rows()
    return "\n".join([
        "// 生成的，别手改：.venv/bin/python android/tools/gen_lunar.py（格式写在那个脚本里）。",
        "// 来源是后端的 lunar_python，所以跟服务端排重复用的是同一套数；tests/test_android_parity.py 守着没过期。",
        "package com.randy.todo.core",
        "",
        f"internal const val LUNAR_YEAR0 = {LY0}",
        f"internal const val LUNAR_YEAR1 = {LY1}",
        f"internal const val TERM_YEAR0 = {TY0}",
        f"internal const val TERM_YEAR1 = {TY1}",
        "",
        block("LUNAR_MONTHS", chunks(months_rows(), 5)),
        block("SOLAR_TERMS", chunks(term_rows(), 4)),
        f'internal const val HOLIDAY_NAMES = "{",".join(names)}"',
        "",
        "internal val HOLIDAYS = arrayOf(",
        *[f'    "{r}",' for r in hol],
        ")",
        "",
    ])


if __name__ == "__main__":
    text = render()
    if "--check" in sys.argv[1:]:
        if not OUT.exists() or OUT.read_text(encoding="utf-8") != text:
            sys.exit("LunarTable.kt 过期了：重新跑 android/tools/gen_lunar.py，再出一版 APK")
        print("LunarTable.kt 是最新的")
    else:
        OUT.write_text(text, encoding="utf-8")
        print(f"写好 {OUT.relative_to(ROOT)}（{len(text) // 1024} KB）")
