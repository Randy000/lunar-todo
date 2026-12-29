"""农历换算 + 重复规则。断言尽量用库以外的已知事实（中秋、春节、闰月年份、调休安排），不拿库自己验自己。

跑：.venv/bin/python -m unittest discover -s tests -t .
"""

import unittest
from datetime import date, timedelta

import lunarcal
import repeat as rp

D = date.fromisoformat


def placed(rule, base):
    return rp.place(rp.normalize(rule), D(base))


def series(rule, n):
    """从 start 起连着 n 次。"""
    out, d = [], D(rule["start"])
    out.append(d)
    while len(out) < n:
        d = rp.next_after(rule, d)
        out.append(d)
    return [x.isoformat() for x in out]


class LunarCalTest(unittest.TestCase):
    def test_known_dates(self):
        self.assertEqual(lunarcal.to_lunar(D("2026-11-19")), (2026, 10, 11, False))
        self.assertEqual(lunarcal.to_lunar(D("2026-09-25")), (2026, 8, 15, False))   # 2026 中秋
        self.assertEqual(lunarcal.to_lunar(D("2027-02-06")), (2027, 1, 1, False))    # 2027 春节
        self.assertEqual(lunarcal.to_lunar(D("2027-02-05")), (2026, 12, 29, False))  # 除夕是廿九
        self.assertEqual(lunarcal.to_lunar(D("2025-07-25")), (2025, 6, 1, True))     # 闰六月初一
        self.assertEqual(lunarcal.to_lunar(D("2025-06-25")), (2025, 6, 1, False))

    def test_round_trip_every_day_2020_2030(self):
        d = D("2020-01-01")
        while d <= D("2030-12-31"):
            ly, lm, ld, leap = lunarcal.to_lunar(d)
            self.assertEqual(lunarcal.to_solar(ly, lm, ld, leap), d)
            d += timedelta(days=1)

    def test_leap_years(self):
        self.assertEqual(lunarcal.leap_month(2023), 2)
        self.assertEqual(lunarcal.leap_month(2025), 6)
        self.assertEqual(lunarcal.leap_month(2026), 0)
        self.assertEqual(lunarcal.leap_month(2028), 5)
        self.assertEqual(lunarcal.leap_month(2033), 11)

    def test_missing_month_and_day(self):
        with self.assertRaises(ValueError):
            lunarcal.to_solar(2026, 6, 1, leap=True)
        with self.assertRaises(ValueError):
            lunarcal.to_solar(2026, 12, 30)  # 2026 腊月只有 29 天

    def test_terms(self):
        terms = lunarcal.terms_of_year(2025)
        self.assertEqual(terms["冬至"], D("2025-12-21"))
        self.assertEqual(lunarcal.terms_of_year(2026)["清明"], D("2026-04-05"))
        for y in (1901, 2026, 2099):
            ts = lunarcal.terms_of_year(y)
            self.assertEqual([ts[t] for t in lunarcal.TERMS], sorted(ts.values()), y)
        self.assertEqual(lunarcal.term_on(D("2025-12-21")), "冬至")
        self.assertEqual(lunarcal.term_on(D("2025-12-20")), "")

    def test_holidays_2027(self):
        self.assertEqual(lunarcal.holiday(D("2027-01-31")), ("班", "春节"))
        self.assertEqual(lunarcal.holiday(D("2027-02-08"))[0], "休")
        self.assertTrue(lunarcal.is_workday(D("2027-02-14")))   # 周日调休上班
        self.assertFalse(lunarcal.is_workday(D("2027-02-10")))  # 周三放假
        self.assertTrue(lunarcal.is_workday(D("2030-03-04")))   # 没数据的年份按周一到周五
        self.assertFalse(lunarcal.is_workday(D("2030-03-03")))

    def test_names(self):
        self.assertEqual([lunarcal.day_name(x) for x in (1, 10, 11, 20, 21, 30)],
                         ["初一", "初十", "十一", "二十", "廿一", "三十"])
        self.assertEqual(lunarcal.lunar_text((2025, 6, 1, True)), "闰六月初一")
        self.assertEqual(lunarcal.month_name(11), "冬月")


class NormalizeTest(unittest.TestCase):
    def test_rejects(self):
        bad = [
            None, [], {"freq": "hourly"}, {"freq": "day", "every": 0}, {"freq": "day", "every": 100},
            {"freq": "day", "every": True}, {"freq": "day", "every": "2"}, {"freq": "week", "weekdays": []},
            {"freq": "week", "weekdays": [8]}, {"freq": "month", "day": 32}, {"freq": "year", "month": 2, "day": 30},
            {"freq": "lunar_month", "ldays": [31]}, {"freq": "lunar_year", "lmonth": 13, "lday": 1},
            {"freq": "lunar_year", "lmonth": 8, "lday": 15, "leap": 1}, {"freq": "term", "term": "春节"},
        ]
        for raw in bad:
            with self.assertRaises(rp.RuleError, msg=raw):
                rp.normalize(raw)

    def test_cleans(self):
        self.assertEqual(rp.normalize({"freq": "week", "weekdays": [3, 1, 3], "start": "2000-01-01", "x": 1}),
                         {"freq": "week", "every": 1, "weekdays": [1, 3]})
        self.assertEqual(rp.normalize({"freq": "workday", "every": 5}), {"freq": "workday"})
        self.assertEqual(rp.normalize({"freq": "year", "month": 2, "day": 29, "auto": True}),
                         {"freq": "year", "every": 1, "month": 2, "day": 29, "auto": True})


class GregorianTest(unittest.TestCase):
    def test_daily_every_3(self):
        rule, first = placed({"freq": "day", "every": 3}, "2026-11-19")
        self.assertEqual(series(rule, 3), ["2026-11-19", "2026-11-22", "2026-11-25"])
        self.assertEqual(rp.next_after(rule, D("2026-11-23")), D("2026-11-25"))

    def test_weekly(self):
        rule, first = placed({"freq": "week", "weekdays": [1, 3]}, "2026-11-19")  # 周四
        self.assertEqual(series(rule, 4), ["2026-11-23", "2026-11-25", "2026-11-30", "2026-12-02"])

    def test_every_2_weeks_starts_next_monday(self):
        rule, first = placed({"freq": "week", "every": 2, "weekdays": [1]}, "2026-11-18")  # 周三
        self.assertEqual(series(rule, 3), ["2026-11-23", "2026-12-07", "2026-12-21"])

    def test_month_end_clamp(self):
        rule, _ = placed({"freq": "month", "day": 31}, "2026-11-19")
        self.assertEqual(series(rule, 5), ["2026-11-30", "2026-12-31", "2027-01-31", "2027-02-28", "2027-03-31"])

    def test_feb_29(self):
        rule, _ = placed({"freq": "year", "month": 2, "day": 29}, "2026-11-19")
        self.assertEqual(series(rule, 3), ["2027-02-28", "2028-02-29", "2029-02-28"])

    def test_every_2_months_skips(self):
        rule, _ = placed({"freq": "month", "every": 2, "day": 5}, "2026-11-19")
        self.assertEqual(series(rule, 3), ["2026-12-05", "2027-02-05", "2027-04-05"])

    def test_workday_follows_2027_schedule(self):
        rule, first = placed({"freq": "workday"}, "2027-01-30")  # 周六
        self.assertEqual(first, D("2027-01-31"))                 # 周日调休上班
        self.assertEqual(rp.next_after(rule, D("2027-02-04")), D("2027-02-14"))  # 春节放到 13 号，14 号周日上班
        self.assertEqual(rp.next_after(rule, D("2027-09-30")), D("2027-10-08"))
        self.assertEqual(rp.next_after(rule, D("2027-10-08")), D("2027-10-09"))  # 周六调休上班

    def test_end_of_range(self):
        rule, _ = placed({"freq": "year", "month": 12, "day": 31}, "2099-12-01")
        self.assertIsNone(rp.next_after(rule, D("2099-12-31")))
        with self.assertRaises(rp.RuleError):
            placed({"freq": "year", "month": 1, "day": 1}, "2099-06-01")


class RebaseTest(unittest.TestCase):
    """推迟时「按推迟的日期重算」：单落点的挪到新日子，start = 新日子；几个落点的参数不动。"""

    def nxt(self, rule, d):
        r = rp.rebase(rule, D(d))
        self.assertEqual(r["start"], d)
        return r, rp.next_after(r, D(d)).isoformat()

    def test_single_anchor_moves(self):
        r, n = self.nxt(placed({"freq": "week", "weekdays": [4], "auto": True}, "2026-11-19")[0], "2026-11-21")
        self.assertEqual((r["weekdays"], r["auto"], n), ([6], True, "2026-11-28"))       # 每周四 → 每周六
        r, n = self.nxt(placed({"freq": "week", "weekdays": [4]}, "2026-11-19")[0], "2026-11-21")
        self.assertEqual((r["weekdays"], "auto" in r, n), ([6], False, "2026-11-28"))    # 自定义的单落点也挪
        r, n = self.nxt(placed({"freq": "month", "day": 31}, "2026-11-19")[0], "2026-11-21")
        self.assertEqual((r["day"], n), (21, "2026-12-21"))
        r, n = self.nxt(placed({"freq": "lunar_month", "ldays": [15]}, "2026-11-19")[0], "2026-11-21")
        self.assertEqual((r["ldays"], rp.describe(r)), ([13], "每月农历十三"))           # 11-21 是十月十三

    def test_counts_from_new_day(self):
        _r, n = self.nxt(placed({"freq": "day", "every": 3}, "2026-11-01")[0], "2026-11-21")
        self.assertEqual(n, "2026-11-24")                                                # 原来 11-01 起数是 11-22

    def test_many_anchors_keep_params(self):
        r, n = self.nxt(placed({"freq": "week", "weekdays": [1, 3, 5]}, "2026-11-16")[0], "2026-11-21")
        self.assertEqual((r["weekdays"], n), ([1, 3, 5], "2026-11-23"))
        r, n = self.nxt(placed({"freq": "lunar_month", "ldays": [1, 15]}, "2026-11-19")[0], "2026-11-21")
        self.assertEqual((r["ldays"], n), ([1, 15], "2026-11-23"))                        # 十五
        r, n = self.nxt(placed({"freq": "workday"}, "2026-11-19")[0], "2026-11-21")       # 周六
        self.assertEqual((r["freq"], n), ("workday", "2026-11-23"))


class LunarRuleTest(unittest.TestCase):
    def test_chuyi_shiwu(self):
        rule, first = placed({"freq": "lunar_month", "ldays": [1, 15]}, "2026-11-19")  # 十月十一
        self.assertEqual(series(rule, 4), ["2026-11-23", "2026-12-09", "2026-12-23", "2027-01-08"])
        for d in series(rule, 4):
            self.assertIn(lunarcal.to_lunar(D(d))[2], (1, 15))

    def test_small_month_uses_29(self):
        # 2026 腊月只有 29 天：选三十 → 廿九（= 除夕 2027-02-05）；同时选廿九、三十只算一次
        rule, first = placed({"freq": "lunar_month", "ldays": [29, 30]}, "2027-01-20")
        self.assertEqual(first, D("2027-02-05"))
        self.assertEqual(lunarcal.to_lunar(rp.next_after(rule, first))[1:3], (1, 29))

    def test_every_2_lunar_months(self):
        rule, first = placed({"freq": "lunar_month", "every": 2, "ldays": [1]}, "2026-11-19")
        self.assertEqual(series(rule, 2), ["2026-12-09", "2027-02-06"])  # 冬月初一，然后跳过腊月到正月初一

    def test_leap_month_counts_as_month(self):
        rule, first = placed({"freq": "lunar_month", "ldays": [1]}, "2025-07-01")
        self.assertEqual(series(rule, 2), ["2025-07-25", "2025-08-23"])  # 闰六月初一、七月初一
        self.assertEqual(lunarcal.to_lunar(D("2025-08-23"))[1:], (7, 1, False))

    def test_mid_autumn(self):
        rule, first = placed({"freq": "lunar_year", "lmonth": 8, "lday": 15}, "2026-01-10")
        self.assertEqual(first, D("2026-09-25"))
        self.assertEqual(lunarcal.to_lunar(rp.next_after(rule, first))[1:], (8, 15, False))

    def test_chuxi_by_30(self):
        rule, first = placed({"freq": "lunar_year", "lmonth": 12, "lday": 30}, "2026-11-19")
        self.assertEqual(first, D("2027-02-05"))  # 那年腊月只有廿九

    def test_regular_month_never_lands_in_leap(self):
        rule, first = placed({"freq": "lunar_year", "lmonth": 6, "lday": 1}, "2025-07-01")
        self.assertNotEqual(first, D("2025-07-25"))
        self.assertEqual(first, lunarcal.to_solar(2026, 6, 1))

    def test_leap_birthday(self):
        rule, first = placed({"freq": "lunar_year", "lmonth": 6, "lday": 1, "leap": True}, "2025-07-01")
        self.assertEqual(first, D("2025-07-25"))
        nxt = rp.next_after(rule, first)
        self.assertEqual(nxt, lunarcal.to_solar(2026, 6, 1))  # 2026 没有闰六月 → 普通六月

    def test_term(self):
        rule, first = placed({"freq": "term", "term": "冬至"}, "2025-12-01")
        self.assertEqual(first, D("2025-12-21"))
        self.assertEqual(rp.next_after(rule, first), lunarcal.terms_of_year(2026)["冬至"])


class RederiveDescribeTest(unittest.TestCase):
    def test_rederive(self):
        r = rp.rederive({"freq": "month", "every": 1, "day": 19, "auto": True}, D("2026-11-25"))
        self.assertEqual(r["day"], 25)
        r = rp.rederive({"freq": "lunar_year", "every": 1, "lmonth": 1, "lday": 1, "leap": False}, D("2025-07-25"))
        self.assertEqual((r["lmonth"], r["lday"], r["leap"]), (6, 1, True))
        r = rp.rederive({"freq": "term", "every": 1, "term": "清明"}, D("2026-11-19"))
        self.assertEqual(r["term"], "清明")  # 不是节气日：保持原样

    def test_describe(self):
        cases = [
            ({"freq": "day", "every": 1}, "每天"),
            ({"freq": "day", "every": 3}, "每 3 天"),
            ({"freq": "workday"}, "法定工作日"),
            ({"freq": "week", "every": 1, "weekdays": [1, 2, 3, 4, 5]}, "每周一至周五"),
            ({"freq": "week", "every": 2, "weekdays": [1, 3]}, "每 2 周的周一、三"),
            ({"freq": "month", "every": 1, "day": 19}, "每月 19 日"),
            ({"freq": "year", "every": 1, "month": 11, "day": 19}, "每年 11 月 19 日"),
            ({"freq": "lunar_month", "every": 1, "ldays": [1, 15]}, "每月农历初一、十五"),
            ({"freq": "lunar_year", "every": 1, "lmonth": 8, "lday": 15, "leap": False}, "每年农历八月十五"),
            ({"freq": "lunar_year", "every": 1, "lmonth": 4, "lday": 8, "leap": True}, "每年农历闰四月初八"),
            ({"freq": "term", "every": 1, "term": "冬至"}, "每年冬至"),
        ]
        for rule, text in cases:
            self.assertEqual(rp.describe(rule), text)


if __name__ == "__main__":
    unittest.main()
