"""存储层：固定「现在」，重复任务 / 提醒 / 越权这些结果才确定。"""

from tests import helpers  # noqa: F401  先于 store / config

import sqlite3
import unittest
from datetime import date

import lunarcal
import store
from tests.helpers import ALICE, BOB, TMP, ts

NOW = ts("2026-11-19 10:00")  # 农历十月十一


class StoreTest(unittest.TestCase):
    def setUp(self):
        self.path = TMP / f"store-{self._testMethodName}.db"
        self.conn = store.connect(self.path)
        store.ensure_user(self.conn, ALICE, NOW)

    def tearDown(self):
        self.conn.close()

    def task(self, **kw):
        kw.setdefault("title", "测试")
        return store.create_task(self.conn, ALICE, kw, NOW)

    def patch(self, tid, now=NOW, **kw):
        return store.update_task(self.conn, ALICE, tid, kw, now)

    def test_default_list_once(self):
        store.ensure_user(self.conn, ALICE, NOW)
        lists = store.bootstrap(self.conn, ALICE, NOW)["lists"]
        self.assertEqual([(x["name"], x["is_default"]) for x in lists], [("任务", True)])

    def test_new_task_on_top_and_my_day(self):
        a = self.task(title="a")
        b = self.task(title="b", my_day=True, important=True)
        self.assertLess(b["position"], a["position"])
        self.assertEqual(b["my_day"], "2026-11-19")
        self.assertTrue(b["important"])

    def test_title_cleanup_and_validation(self):
        t = self.task(title="  买\n菜  ")
        self.assertEqual(t["title"], "买 菜")
        for bad in ("", "   ", 5, "x" * 256):
            with self.assertRaises(store.Invalid):
                self.task(title=bad)
        with self.assertRaises(store.Invalid):
            self.patch(t["id"], foo=1)

    def test_repeat_without_due_starts_on_first_match(self):
        t = self.task()
        t, _ = self.patch(t["id"], repeat={"freq": "lunar_month", "ldays": [1, 15]})
        self.assertEqual(t["due"], "2026-11-23")  # 十月十五
        self.assertEqual(t["repeat"]["start"], "2026-11-23")
        self.assertEqual(t["repeat_text"], "每月农历初一、十五")

    def test_complete_spawns_next_with_steps_and_reminder(self):
        t = self.task(due="2026-11-23", remind_at="2026-11-22T20:00")
        store.create_step(self.conn, ALICE, t["id"], {"title": "买香"}, NOW)
        s2 = store.create_step(self.conn, ALICE, t["id"], {"title": "拜神"}, NOW)
        store.update_step(self.conn, ALICE, s2["id"], {"done": True}, NOW)
        t, _ = self.patch(t["id"], repeat={"freq": "lunar_month", "ldays": [1, 15]})
        done, nxt = self.patch(t["id"], now=ts("2026-11-23 08:00"), completed=True)
        self.assertIsNotNone(done["completed_at"])
        self.assertIsNone(done["repeat"])
        self.assertEqual(nxt["due"], "2026-12-09")              # 冬月初一
        self.assertEqual(nxt["remind_at"], "2026-12-08T20:00")  # 照旧提前一天晚上八点
        self.assertFalse(nxt["reminded"])
        self.assertEqual([(s["title"], s["done"]) for s in nxt["steps"]], [("买香", False), ("拜神", False)])
        # 下一次改过了：取消完成不收回它，这一条成普通任务，再勾也不会再生一条
        self.patch(nxt["id"], now=ts("2026-11-23 08:01"), title="拜神")
        self.patch(done["id"], completed=False)
        self.assertEqual(store.get_task(self.conn, ALICE, nxt["id"])["title"], "拜神")
        _, again = self.patch(done["id"], completed=True)
        self.assertIsNone(again)

    def test_uncomplete_takes_back_untouched_next(self):
        # 2026-11-26 用户报：勾了每天的任务又取消、再推迟到明天 → 明天两条，一条重复一条不重复
        t = self.task(due="2026-11-19", remind_at="2026-11-19T09:00", repeat={"freq": "day"})
        c0 = store.changes_since(self.conn, ALICE)["cursor"]
        _, nxt = self.patch(t["id"], completed=True)
        r = store.patch_task(self.conn, ALICE, t["id"], {"completed": False}, NOW)
        self.assertEqual(r["removed"], nxt["id"])
        self.assertIsNone(r["task"]["completed_at"])
        self.assertEqual(r["task"]["repeat_text"], "每天")
        with self.assertRaises(store.NotFound):
            store.get_task(self.conn, ALICE, nxt["id"])
        t2, _ = self.patch(t["id"], postpone=True)
        rows = self.conn.execute("SELECT due, repeat IS NOT NULL FROM tasks WHERE owner = ?", (ALICE,)).fetchall()
        self.assertEqual([tuple(x) for x in rows], [("2026-11-20", 1)])
        ev = store.changes_since(self.conn, ALICE, c0)["events"]
        self.assertEqual([(e["action"], e["task_id"], e["fields"]) for e in ev][:4], [
            ("completed", t["id"], []), ("created", nxt["id"], []),
            ("deleted", nxt["id"], []), ("uncompleted", t["id"], [])])
        # 再勾：照常生成下一次
        _, again = self.patch(t2["id"], completed=True)
        self.assertEqual(again["due"], "2026-11-21")

    def test_uncomplete_keeps_next_once_done(self):
        t = self.task(due="2026-11-19", repeat={"freq": "day"})
        _, nxt = self.patch(t["id"], completed=True)
        self.patch(nxt["id"], completed=True)
        r = store.patch_task(self.conn, ALICE, t["id"], {"completed": False}, NOW)
        self.assertIsNone(r["removed"])
        self.assertIsNone(r["task"]["repeat"])

    def test_overdue_completion_skips_past(self):
        t = self.task(due="2026-09-25", repeat={"freq": "lunar_year", "lmonth": 8, "lday": 15, "auto": True})
        self.assertEqual(t["due"], "2026-09-25")
        _, nxt = self.patch(t["id"], completed=True)
        self.assertEqual(nxt["due"], "2027-09-15")  # 2027 中秋；不会生出已经过去的日子
        self.assertEqual(lunarcal.to_lunar(date(2027, 9, 15))[1:3], (8, 15))

    def test_daily_done_late_gives_today(self):
        t = self.task(due="2026-11-17", repeat={"freq": "day"})
        _, nxt = self.patch(t["id"], completed=True)
        self.assertEqual(nxt["due"], "2026-11-19")

    def test_setting_repeat_moves_due_and_reminder(self):
        t = self.task(due="2026-11-19", remind_at="2026-11-19T09:00")  # 周四
        t, _ = self.patch(t["id"], repeat={"freq": "week", "weekdays": [1]})
        self.assertEqual((t["due"], t["remind_at"]), ("2026-11-23", "2026-11-23T09:00"))

    def test_auto_rule_follows_due_change(self):
        t = self.task(due="2026-11-19", repeat={"freq": "month", "day": 19, "auto": True})
        t, _ = self.patch(t["id"], due="2026-11-25")
        self.assertEqual((t["due"], t["repeat"]["day"], t["repeat"]["start"]), ("2026-11-25", 25, "2026-11-25"))
        custom = self.task(due="2026-11-23", repeat={"freq": "lunar_month", "ldays": [1, 15]})
        custom, _ = self.patch(custom["id"], due="2026-11-25")
        self.assertEqual((custom["due"], custom["repeat"]["ldays"]), ("2026-11-25", [1, 15]))

    def test_postpone_keeps_rule_moves_reminder(self):
        # 每周四、昨天到期（逾期）、提醒昨天 21:00 → 明天（周五），规则还是每周四，提醒明天 21:00 重新挂上
        t = self.task(due="2026-11-12", repeat={"freq": "week", "weekdays": [4], "auto": True},
                      remind_at="2026-11-12T21:00", my_day=True)
        t, _ = self.patch(t["id"], postpone=True)
        self.assertEqual((t["due"], t["remind_at"], t["my_day"]), ("2026-11-20", "2026-11-20T21:00", None))
        self.assertEqual(t["repeat"]["weekdays"], [4])
        self.assertFalse(t["reminded"])
        self.assertEqual(store.next_reminder_utc(self.conn), ts("2026-11-20 21:00"))
        done, nxt = self.patch(t["id"], now=ts("2026-11-20 20:00"), completed=True)
        self.assertEqual(nxt["due"], "2026-11-26")  # 完成后照规则排：下周四

    def test_postpone_shift_rebases_rule(self):
        # 按推迟的日期重算：每周四昨天到期 → 明天（周五），以后每周五；完成后下一次是下周五
        t = self.task(due="2026-11-12", repeat={"freq": "week", "weekdays": [4], "auto": True}, remind_at="2026-11-12T21:00")
        t, _ = self.patch(t["id"], postpone="shift")
        self.assertEqual((t["due"], t["remind_at"], t["repeat_text"]), ("2026-11-20", "2026-11-20T21:00", "每周五"))
        _done, nxt = self.patch(t["id"], now=ts("2026-11-20 20:00"), completed=True)
        self.assertEqual(nxt["due"], "2026-11-27")
        flds = [c["fields"] for c in store.changes_since(self.conn, ALICE, 0)["events"] if c["action"] == "updated"]
        self.assertIn("repeat", flds[0])
        # 只挪「我的一天」的（截止日期没到）：选哪种都不动重复
        later = self.task(due="2026-11-26", repeat={"freq": "week", "weekdays": [4]}, my_day=True)
        later, _ = self.patch(later["id"], postpone="shift")
        self.assertEqual((later["due"], later["repeat"]["start"], later["my_day"]), ("2026-11-26", "2026-11-26", "2026-11-20"))
        for bad in ("later", 1, None, {}):
            with self.assertRaises(store.Invalid):
                self.patch(later["id"], postpone=bad)

    def test_postpone_preview(self):
        weekly = self.task(due="2026-11-12", repeat={"freq": "week", "weekdays": [4], "auto": True})
        daily = self.task(due="2026-11-19", repeat={"freq": "day", "auto": True})
        plain = self.task(due="2026-11-19")
        pinned = self.task(due="2026-11-26", repeat={"freq": "week", "weekdays": [4]}, my_day=True)
        p = store.postpone_preview(self.conn, ALICE, [weekly["id"], daily["id"], plain["id"], pinned["id"]], NOW)
        self.assertEqual(p["to"], "2026-11-20")
        w = p["tasks"][weekly["id"]]
        self.assertEqual(w["keep"], {"repeat_text": "每周四", "next": ["2026-11-26", "2026-12-03", "2026-12-10"]})
        self.assertEqual(w["shift"], {"repeat_text": "每周五", "next": ["2026-11-27", "2026-12-04", "2026-12-11"]})
        self.assertEqual(p["tasks"][daily["id"]]["keep"]["next"], ["2026-11-21", "2026-11-22", "2026-11-23"])
        self.assertIsNone(p["tasks"][daily["id"]]["shift"])  # 每天：两种一样，不用问
        for x in (plain, pinned):
            self.assertEqual(p["tasks"][x["id"]], {"keep": None, "shift": None})
        self.assertEqual(store.get_task(self.conn, ALICE, weekly["id"])["due"], "2026-11-12")  # 只是看看，没改
        with self.assertRaises(store.NotFound):
            store.postpone_preview(self.conn, BOB, [weekly["id"]], NOW)
        future = self.task(due="2026-11-25")
        for ids in ([future["id"]], [], "x", [1]):
            with self.assertRaises(store.Invalid):
                store.postpone_preview(self.conn, ALICE, ids, NOW)

    def test_postpone_my_day_without_due(self):
        t = self.task(my_day=True, remind_at="2026-11-25T09:00")
        t, _ = self.patch(t["id"], postpone=True)
        self.assertEqual((t["due"], t["my_day"], t["remind_at"]), (None, "2026-11-20", "2026-11-25T09:00"))
        upcoming = self.task(my_day=True, due="2026-11-25")
        upcoming, _ = self.patch(upcoming["id"], postpone=True)
        self.assertEqual((upcoming["due"], upcoming["my_day"]), ("2026-11-25", "2026-11-20"))

    def test_postpone_rejects(self):
        later = self.task(due="2026-11-25")
        done = self.task(due="2026-11-19")
        self.patch(done["id"], completed=True)
        today = self.task(due="2026-11-19")
        for tid, kw in ((later["id"], {"postpone": True}), (done["id"], {"postpone": True}),
                        (today["id"], {"postpone": True, "due": "2026-11-21"}), (today["id"], {"postpone": False})):
            with self.assertRaises(store.Invalid):
                self.patch(tid, **kw)

    def test_postpone_to_today(self):
        # 逾期的推迟到今天（今天 2026-11-19 周四）：每周二 + 提醒 11-17 21:00 → 今天到期、提醒今天 21:00，规则照旧
        t = self.task(due="2026-11-17", repeat={"freq": "week", "weekdays": [2], "auto": True},
                      remind_at="2026-11-17T21:00", my_day=True)
        t, _ = self.patch(t["id"], postpone="keep", postpone_to="today")
        self.assertEqual((t["due"], t["remind_at"], t["my_day"], t["repeat_text"]),
                         ("2026-11-19", "2026-11-19T21:00", None, "每周二"))
        self.assertFalse(t["reminded"])
        _done, nxt = self.patch(t["id"], completed=True)
        self.assertEqual(nxt["due"], "2026-11-24")
        # shift：从今天重新排 → 每周四；提醒已经过了点的挪到今天也不补发
        s = self.task(due="2026-11-17", repeat={"freq": "week", "weekdays": [2], "auto": True}, remind_at="2026-11-17T01:00")
        p = store.postpone_preview(self.conn, ALICE, [s["id"]], NOW, to="today")
        self.assertEqual(p["to"], "2026-11-19")
        self.assertEqual(p["tasks"][s["id"]]["keep"]["next"][0], "2026-11-24")
        self.assertEqual(p["tasks"][s["id"]]["shift"], {"repeat_text": "每周四", "next": ["2026-11-26", "2026-12-03", "2026-12-10"]})
        s, _ = self.patch(s["id"], postpone="shift", postpone_to="today")
        self.assertEqual((s["due"], s["remind_at"], s["repeat_text"]), ("2026-11-19", "2026-11-19T01:00", "每周四"))
        self.assertTrue(s["reminded"])
        # 今天到期 / 没日期 / 以后的 / 已完成的不收；postpone_to 不能单独传、只认 today / tomorrow
        due_today = self.task(due="2026-11-19")
        pinned = self.task(my_day=True)
        later = self.task(due="2026-11-25")
        done = self.task(due="2026-11-10")
        self.patch(done["id"], completed=True)
        for x in (due_today, pinned, later, done):
            with self.assertRaises(store.Invalid):
                self.patch(x["id"], postpone=True, postpone_to="today")
        late = self.task(due="2026-11-10")
        for kw in ({"postpone_to": "today"}, {"postpone": True, "postpone_to": "later"}):
            with self.assertRaises(store.Invalid):
                self.patch(late["id"], **kw)
        with self.assertRaises(store.Invalid):
            store.postpone_preview(self.conn, ALICE, [due_today["id"]], NOW, to="today")

    def test_clearing_due_clears_repeat(self):
        t = self.task(due="2026-11-19", repeat={"freq": "day"})
        t, _ = self.patch(t["id"], due=None)
        self.assertIsNone(t["repeat"])
        self.assertEqual(t["repeat_text"], "")

    def test_reminder_flags(self):
        t = self.task(remind_at="2026-11-19T09:00")  # 已经过了
        self.assertTrue(t["reminded"])
        t, _ = self.patch(t["id"], remind_at="2026-11-19T11:00")
        self.assertFalse(t["reminded"])
        row = self.conn.execute("SELECT remind_utc FROM tasks WHERE id = ?", (t["id"],)).fetchone()
        self.assertEqual(row[0], ts("2026-11-19 11:00"))
        self.assertEqual(store.next_reminder_utc(self.conn), ts("2026-11-19 11:00"))
        self.assertEqual(len(store.due_reminders(self.conn, ts("2026-11-19 11:00"))), 1)
        self.patch(t["id"], completed=True)
        self.assertEqual(store.due_reminders(self.conn, ts("2026-11-19 11:00")), [])

    def test_isolation(self):
        t = self.task()
        store.ensure_user(self.conn, BOB, NOW)
        with self.assertRaises(store.NotFound):
            store.update_task(self.conn, BOB, t["id"], {"title": "x"}, NOW)
        with self.assertRaises(store.NotFound):
            store.delete_task(self.conn, BOB, t["id"])
        with self.assertRaises(store.NotFound):
            store.create_step(self.conn, BOB, t["id"], {"title": "x"}, NOW)
        alice_list = store.bootstrap(self.conn, ALICE, NOW)["lists"][0]["id"]
        with self.assertRaises(store.NotFound):
            store.create_task(self.conn, BOB, {"title": "x", "list_id": alice_list}, NOW)
        with self.assertRaises(store.NotFound):
            store.reorder(self.conn, BOB, "tasks", [t["id"]], alice_list)
        self.assertEqual(store.bootstrap(self.conn, BOB, NOW)["tasks"], [])

    def test_lists(self):
        lst = store.create_list(self.conn, ALICE, {"name": "工作", "color": "green", "icon": "💼"}, NOW)
        t = self.task(list_id=lst["id"])
        default = store.bootstrap(self.conn, ALICE, NOW)["lists"][0]
        with self.assertRaises(store.Invalid):
            store.update_list(self.conn, ALICE, default["id"], {"name": "改名"}, NOW)
        with self.assertRaises(store.Invalid):
            store.delete_list(self.conn, ALICE, default["id"])
        with self.assertRaises(store.Invalid):
            store.create_list(self.conn, ALICE, {"name": "x", "color": "neon"}, NOW)
        store.delete_list(self.conn, ALICE, lst["id"])
        with self.assertRaises(store.NotFound):
            store.get_task(self.conn, ALICE, t["id"])  # 跟着清单删了

    def test_move_and_reorder(self):
        lst = store.create_list(self.conn, ALICE, {"name": "工作"}, NOW)
        a, b, c = self.task(title="a"), self.task(title="b"), self.task(title="c")
        default_id = a["list_id"]
        store.reorder(self.conn, ALICE, "tasks", [a["id"], b["id"], c["id"]], default_id)
        tasks = {t["id"]: t["position"] for t in store.bootstrap(self.conn, ALICE, NOW)["tasks"]}
        self.assertLess(tasks[a["id"]], tasks[b["id"]])
        moved, _ = self.patch(c["id"], list_id=lst["id"])
        self.assertEqual(moved["list_id"], lst["id"])
        with self.assertRaises(store.NotFound):
            store.reorder(self.conn, ALICE, "tasks", [a["id"], c["id"]], default_id)  # c 已经不在这个清单

    def test_myday_order(self):
        """「我的一天」自己的顺序：不动清单里的 position；重复任务的下一次带着它；
        今天先勾掉几条、再拖别的，看不见的（明天那几条）跟没挪的先后不变。"""
        ids = {k: self.task(title=k, due="2026-11-19", repeat={"freq": "day"})["id"] for k in "abcde"}
        self.assertIsNone(store.get_task(self.conn, ALICE, ids["a"])["myday_pos"])
        list_pos = {t["id"]: t["position"] for t in store.bootstrap(self.conn, ALICE, NOW)["tasks"]}
        r = store.reorder(self.conn, ALICE, "myday", [ids[k] for k in "abcde"])
        self.assertEqual(r["myday_pos"], {ids[k]: n for n, k in enumerate("abcde", 1)})
        self.assertEqual({t["id"]: t["position"] for t in store.bootstrap(self.conn, ALICE, NOW)["tasks"]}, list_pos)

        _, a2 = self.patch(ids["a"], completed=True)
        _, b2 = self.patch(ids["b"], completed=True)
        self.assertEqual((a2["due"], a2["myday_pos"], b2["myday_pos"]), ("2026-11-20", 1, 2))
        ids.update(a2=a2["id"], b2=b2["id"], x=self.task(title="x", my_day=True)["id"])

        def order():
            name = {v: k for k, v in ids.items()}
            pos = {t["id"]: t["myday_pos"] for t in store.bootstrap(self.conn, ALICE, NOW)["tasks"]
                   if t["completed_at"] is None and t["myday_pos"] is not None}
            return [name[i] for i in sorted(pos, key=pos.get)]

        store.reorder(self.conn, ALICE, "myday", [ids[k] for k in ("c", "d", "e", "x")])  # 没排过的 x 拖到最后
        self.assertEqual(order(), ["a2", "b2", "c", "d", "e", "x"])
        store.reorder(self.conn, ALICE, "myday", [ids[k] for k in ("e", "c", "d", "x")])  # e 拖到最上
        self.assertEqual(order(), ["e", "a2", "b2", "c", "d", "x"])
        store.reorder(self.conn, ALICE, "myday", [ids[k] for k in ("c", "x", "d", "e")])  # x 拖到 c、d 之间
        self.assertEqual(order(), ["a2", "b2", "c", "x", "d", "e"])
        _, e2 = self.patch(ids["e"], completed=True)
        ids["e2"] = e2["id"]
        self.assertEqual(order(), ["a2", "b2", "c", "x", "d", "e2"])

        self.assertEqual(store._myday_order([("y", None), ("x", None)], []), ["y", "x"])  # 头一回排
        self.assertEqual(store._myday_order([("q", 2), ("p", 2)], []), ["q", "p"])  # 一样大的：照发上来的顺序
        with self.assertRaises(store.NotFound):
            store.reorder(self.conn, BOB, "myday", [ids["c"]])
        with self.assertRaises(store.Invalid):
            store.reorder(self.conn, ALICE, "myday", [ids["c"], ids["c"]])

    def test_day_part(self):
        """「我的一天」的时段：只存手动放的（按提醒自动归在前端算）；重复任务的下一次带着，推迟不动它。"""
        self.assertIsNone(self.task()["day_part"])
        self.assertEqual(self.task(title="晚上看书", day_part="evening")["day_part"], "evening")
        t = self.task(due="2026-11-19", remind_at="2026-11-19T15:00", repeat={"freq": "day"})
        since = store.changes_since(self.conn, ALICE)["cursor"]
        for part in (*store.DAY_PARTS, None):
            t, _ = self.patch(t["id"], day_part=part)
            self.assertEqual(t["day_part"], part)
        self.patch(t["id"], day_part=None)  # 没变：不记流水
        events = store.changes_since(self.conn, ALICE, since)["events"]
        self.assertEqual([(e["action"], e["fields"]) for e in events], [("updated", ["day_part"])] * 6)
        for bad in ("night", "", 1, True, ["noon"]):
            with self.assertRaises(store.Invalid):
                self.patch(t["id"], day_part=bad)

        t, _ = self.patch(t["id"], day_part="noon")
        t, _ = self.patch(t["id"], postpone=True)
        self.assertEqual((t["due"], t["day_part"]), ("2026-11-20", "noon"))
        _, nxt = self.patch(t["id"], completed=True)
        self.assertEqual((nxt["due"], nxt["day_part"]), ("2026-11-21", "noon"))
        _, nxt = self.patch(nxt["id"], day_part="evening", completed=True)  # 一起改的也带过去
        self.assertEqual(nxt["day_part"], "evening")

    def test_myday_reorder_with_day_part(self):
        """拖到别的时段：顺序和时段在一个事务里，要么都成、要么都不成。"""
        a, b, c = (self.task(title=k, my_day=True)["id"] for k in "abc")

        def now():
            return {t["title"]: (t["myday_pos"], t["day_part"]) for t in store.bootstrap(self.conn, ALICE, NOW)["tasks"]}

        since = store.changes_since(self.conn, ALICE)["cursor"]
        r = store.reorder(self.conn, ALICE, "myday", [b, c, a], day_part={a: "evening"}, now=NOW)
        self.assertEqual(r, {"myday_pos": {b: 1, c: 2, a: 3}})
        self.assertEqual(now(), {"a": (3, "evening"), "b": (1, None), "c": (2, None)})
        # 顺序没变、只换了时段（从一组的最后拖到下一组的最前）也要存
        store.reorder(self.conn, ALICE, "myday", [b, c, a], day_part={c: "noon"}, now=NOW)
        self.assertEqual(now()["c"], (2, "noon"))
        events = store.changes_since(self.conn, ALICE, since)["events"]
        self.assertEqual([(e["title"], e["fields"]) for e in events], [("a", ["day_part"]), ("c", ["day_part"])])  # 排序不记，时段记

        before = now()
        for exc, kind, ids, part in ((store.Invalid, "myday", [c, b, a], {b: "night"}), (store.Invalid, "myday", [c, b], {a: "noon"}),
                                     (store.Invalid, "myday", [c, b, a], [b]), (store.Invalid, "lists", [c, b, a], {b: "noon"}),
                                     (store.NotFound, "myday", [c, b, "nope1234"], {b: "noon"})):
            with self.assertRaises(exc):
                store.reorder(self.conn, ALICE, kind, ids, day_part=part, now=NOW)
        with self.assertRaises(store.NotFound):
            store.reorder(self.conn, BOB, "myday", [c, b, a], day_part={b: "noon"}, now=NOW)
        self.assertEqual(now(), before)

    def test_settings(self):
        self.assertEqual(store.update_settings(self.conn, ALICE, {"theme": "dark", "sort.myday": "due"}),
                         {"theme": "dark", "sort.myday": "due"})
        self.assertIs(store.update_settings(self.conn, ALICE, {"sound": False})["sound"], False)
        self.assertEqual(store.update_settings(self.conn, ALICE, {"head_order": ["complete-many", "postpone-all"]})
                         ["head_order"], ["complete-many", "postpone-all"])
        for bad in ({"theme": "pink"}, {"hack": 1}, {"week_start": True}, {"sound": 1}, {},
                    {"head_order": "sort"}, {"head_order": ["sort", "sort"]}, {"head_order": ["list-menu"]}):
            with self.assertRaises(store.Invalid):
                store.update_settings(self.conn, ALICE, bad)

    def test_two_connections_migrate_once(self):
        other = store.connect(self.path)
        self.assertEqual(other.execute("PRAGMA user_version").fetchone()[0], len(store.MIGRATIONS))
        other.close()

    def test_foreign_keys_on(self):
        with self.assertRaises(sqlite3.IntegrityError):
            with store.tx(self.conn):
                self.conn.execute("INSERT INTO steps (id, task_id, title, created_at) VALUES ('s1234567', 'nope', 'x', 0)")


    # --- 跟进提醒（2026-11-20） -------------------------------------------
    def test_follow_up_arm_advance_stop(self):
        t = self.task(remind_at="2026-11-19T10:30", follow_up={"every": 60, "times": 2})
        self.assertEqual(t["follow_up"], {"every": 60, "times": 2, "at": ["2026-11-19T11:30", "2026-11-19T12:30"],
                                          "next": "2026-11-19T11:30"})
        self.assertEqual(store.due_follow_ups(self.conn, ts("2026-11-19 11:31")), [])  # 提醒还没发：不跟进
        store.mark_reminded(self.conn, t["id"], ts("2026-11-19 10:30"))
        self.assertEqual(store.next_reminder_utc(self.conn), ts("2026-11-19 11:30"))
        self.assertEqual([r["id"] for r in store.due_follow_ups(self.conn, ts("2026-11-19 11:30"))], [t["id"]])
        store.mark_followed(self.conn, t["id"], ts("2026-11-19 11:30"))
        self.assertEqual(store.get_task(self.conn, ALICE, t["id"])["follow_up"]["next"], "2026-11-19T12:30")
        self.patch(t["id"], now=ts("2026-11-19 12:00"), completed=True)  # 勾完成就停
        self.assertEqual(store.due_follow_ups(self.conn, ts("2026-11-19 13:00")), [])
        self.assertIsNone(store.get_task(self.conn, ALICE, t["id"])["follow_up"]["next"])
        self.assertIsNone(store.next_reminder_utc(self.conn))

    def test_follow_up_no_backfill_and_rules(self):
        # 提醒时间已经过了：提醒不补发，跟进只挂还没到点的（08:45、09:30 过了，下一次 10:15）
        t = self.task(remind_at="2026-11-19T08:00", follow_up={"every": 45, "times": 4})
        self.assertEqual(t["follow_up"]["next"], "2026-11-19T10:15")
        self.assertEqual(store.next_reminder_utc(self.conn), ts("2026-11-19 10:15"))
        same, _ = self.patch(t["id"], follow_up=t["follow_up"])  # 读回来的原样传回去也行
        self.assertEqual(same["follow_up"], t["follow_up"])
        gone, _ = self.patch(t["id"], remind_at=None)  # 去掉提醒 = 跟进也去掉
        self.assertIsNone(gone["follow_up"])
        self.assertIsNone(store.next_reminder_utc(self.conn))
        for bad in ({"every": 30}, ):
            with self.assertRaises(store.Invalid):  # 没有提醒时间
                self.patch(t["id"], follow_up=bad)
        for bad in ({"every": 5}, {"every": 30, "times": 11}, {"every": True}, {"times": 2}, 30):
            with self.assertRaises(store.Invalid):
                self.task(remind_at="2026-11-19T12:00", follow_up=bad)

    def test_follow_up_carries_to_next_repeat(self):
        t = self.task(due="2026-11-19", remind_at="2026-11-19T09:00", repeat={"freq": "day"},
                      follow_up={"every": 30, "times": 2})
        _, nxt = self.patch(t["id"], completed=True)
        self.assertEqual((nxt["due"], nxt["remind_at"]), ("2026-11-20", "2026-11-20T09:00"))
        self.assertEqual(nxt["follow_up"], {"every": 30, "times": 2, "at": ["2026-11-20T09:30", "2026-11-20T10:00"],
                                            "next": "2026-11-20T09:30"})

    # --- 变更流水 ----------------------------------------------------------
    def test_changes_log(self):
        store.ensure_user(self.conn, BOB, NOW)
        c0 = store.bootstrap(self.conn, ALICE, NOW)["cursor"]
        with store.acting_as("api:Claude"):
            t = self.task(title="交房租", due="2026-11-25")
        self.patch(t["id"], important=True, note="")   # note 本来就是空的：只记重要性（档位 + 星标）
        self.patch(t["id"], important=True)            # 什么都没变：不记
        self.patch(t["id"], completed=True)
        store.create_step(self.conn, ALICE, t["id"], {"title": "转账"}, NOW)
        store.delete_task(self.conn, ALICE, t["id"], NOW)
        store.create_task(self.conn, BOB, {"title": "bob 的"}, NOW)  # 别人的不出现
        ch = store.changes_since(self.conn, ALICE, c0)
        self.assertEqual([(e["action"], e["fields"], e["via"], e["title"]) for e in ch["events"]], [
            ("created", [], "api:Claude", "交房租"), ("updated", ["importance", "important"], "", "交房租"),
            ("completed", [], "", "交房租"), ("updated", ["steps"], "", "交房租"), ("deleted", [], "", "交房租")])
        self.assertEqual(ch["tasks"], {t["id"]: None})
        self.assertFalse(ch["more"] or ch["gap"])
        self.assertEqual(store.changes_since(self.conn, ALICE, ch["cursor"])["events"], [])

    # --- 重要性：0 普通 / 1 重要 / 2 紧急（2026-12-02） ----------------------
    def test_importance_levels(self):
        t = self.task(title="交房租", importance=2)
        self.assertEqual((t["importance"], t["important"]), (2, True))
        t, _ = self.patch(t["id"], important=True)   # 老字段写 true：已经是紧急的不降档
        self.assertEqual(t["importance"], 2)
        t, _ = self.patch(t["id"], important=False)  # false = 普通，紧急一起去掉
        self.assertEqual((t["importance"], t["important"]), (0, False))
        t, _ = self.patch(t["id"], important=True)
        self.assertEqual((t["importance"], t["important"]), (1, True))
        self.assertEqual(self.task(title="星标", important=True)["importance"], 1)
        for bad in (3, -1, True, "2", 1.0, None):
            with self.assertRaises(store.Invalid):
                self.patch(t["id"], importance=bad)
        with self.assertRaises(store.Invalid):
            self.patch(t["id"], important=True, importance=2)
        self.assertEqual(store.get_task(self.conn, ALICE, t["id"])["importance"], 1)

    def test_importance_changes_and_repeat(self):
        t = self.task(title="吃药", due="2026-11-19", repeat={"freq": "day"})
        c0 = store.changes_since(self.conn, ALICE)["cursor"]
        self.patch(t["id"], importance=1)  # 星标亮了：两个字段都变
        self.patch(t["id"], importance=2)  # 还是亮的：只有档位变
        self.patch(t["id"], importance=2)  # 没变：不记
        _, nxt = self.patch(t["id"], completed=True)
        self.assertEqual((nxt["importance"], nxt["due"]), (2, "2026-11-20"))  # 下一次照样紧急
        self.patch(nxt["id"], importance=0)
        ev = store.changes_since(self.conn, ALICE, c0)["events"]
        self.assertEqual([(e["action"], e["fields"]) for e in ev], [
            ("updated", ["importance", "important"]), ("updated", ["importance"]),
            ("completed", []), ("created", []), ("updated", ["importance", "important"])])

    def test_open_groups_order_by_importance(self):
        for title, lv in (("普通", 0), ("重要", 1), ("紧急", 2)):
            self.task(title=title, due="2026-11-19", importance=lv)
        self.task(title="有提醒", due="2026-11-19", remind_at="2026-11-19T20:00")  # 有提醒的还是在前
        g = store.open_groups(self.conn, ALICE, NOW)
        self.assertEqual([t["title"] for t in g["groups"]["today"]], ["有提醒", "紧急", "重要", "普通"])

    def test_changes_repeat_and_list_delete(self):
        lst = store.create_list(self.conn, ALICE, {"name": "家里"}, NOW)
        t = self.task(title="交电费", list_id=lst["id"], due="2026-11-19", repeat={"freq": "month", "day": 19})
        c0 = store.changes_since(self.conn, ALICE)["cursor"]
        _, nxt = self.patch(t["id"], completed=True)  # 这一条完成（不算改了重复）+ 下一次新建
        store.delete_list(self.conn, ALICE, lst["id"], NOW)
        ev = store.changes_since(self.conn, ALICE, c0)["events"]
        self.assertEqual([(e["action"], e["task_id"], e["fields"]) for e in ev], [
            ("completed", t["id"], []), ("created", nxt["id"], []),
            ("deleted", t["id"], []), ("deleted", nxt["id"], [])])

    def test_changes_paging_and_gap(self):
        for i in range(3):
            self.task(title=f"t{i}")
        p1 = store.changes_since(self.conn, ALICE, 0, limit=2)
        self.assertEqual((len(p1["events"]), p1["more"]), (2, True))
        p2 = store.changes_since(self.conn, ALICE, p1["cursor"], limit=2)
        self.assertEqual(([e["title"] for e in p2["events"]], p2["more"]), (["t2"], False))
        store.prune_changes(self.conn, NOW + 61 * 86400)  # 流水只留 60 天
        self.assertTrue(store.changes_since(self.conn, ALICE, 0)["gap"])            # 要的那段清掉了
        self.assertFalse(store.changes_since(self.conn, ALICE, p2["cursor"])["gap"])
        self.assertTrue(store.changes_since(self.conn, ALICE, p2["cursor"] + 5)["gap"])  # 比最新的还大：库退回过
        for bad in ({"since": -1}, {"since": "3"}, {"limit": 0}, {"limit": 501}):
            with self.assertRaises(store.Invalid):
                store.changes_since(self.conn, ALICE, **bad)

    # --- 还没做 / 每日汇总 ------------------------------------------------
    def test_open_groups(self):
        self.task(title="逾期", due="2026-11-17")
        self.task(title="今天晚", due="2026-11-19", remind_at="2026-11-19T20:00")
        self.task(title="今天早", due="2026-11-19", remind_at="2026-11-19T12:00")
        self.task(title="今天没提醒", due="2026-11-19", important=True)
        self.task(title="没日期")
        self.task(title="7 天内", due="2026-11-26")
        self.task(title="更远", due="2026-11-27")
        done = self.task(title="做完了", due="2026-11-18")
        self.patch(done["id"], completed=True)
        g = store.open_groups(self.conn, ALICE, NOW)
        self.assertEqual({k: [t["title"] for t in v] for k, v in g["groups"].items()}, {
            "overdue": ["逾期"], "today": ["今天早", "今天晚", "今天没提醒"], "no_date": ["没日期"],
            "upcoming": ["7 天内"], "later": ["更远"]})
        self.assertEqual(g["counts"], {"overdue": 1, "today": 3, "no_date": 1, "upcoming": 1, "later": 1, "total": 7})
        self.assertEqual((g["today"], g["now"], g["tz"]), ("2026-11-19", "2026-11-19T10:00", "Asia/Shanghai"))
        late = g["groups"]["overdue"][0]
        self.assertEqual((late["days"], late["list_name"]), (-2, "任务"))
        self.assertIsNone(g["groups"]["no_date"][0]["days"])

    def test_digests_due(self):
        store.update_settings(self.conn, ALICE, {"digest_at": "08:30"})
        self.assertEqual(store.digests_due(self.conn, ts("2026-11-19 08:29")), [])
        self.assertEqual(store.digests_due(self.conn, ts("2026-11-19 08:30")), [(ALICE, date(2026, 11, 19))])
        self.assertEqual(store.digests_due(self.conn, ts("2026-11-19 11:30")), [])  # 过了点 3 小时：不补，等明天
        store.mark_digest(self.conn, ALICE, date(2026, 11, 19))
        self.assertEqual(store.digests_due(self.conn, ts("2026-11-19 09:00")), [])  # 一天一份
        self.assertEqual(store.digests_due(self.conn, ts("2026-11-20 08:31")), [(ALICE, date(2026, 11, 20))])
        for bad in ("8:30", "24:00", 830):
            with self.assertRaises(store.Invalid):
                store.update_settings(self.conn, ALICE, {"digest_at": bad})
        store.update_settings(self.conn, ALICE, {"digest_at": ""})
        self.assertEqual(store.digests_due(self.conn, ts("2026-11-21 08:31")), [])


if __name__ == "__main__":
    unittest.main()
