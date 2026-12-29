"""机器人：2026-11-20 起只推验证码（验证码是网站 app.py 发的），本进程只回 /start、每天备份。用假 Telegram。"""

from tests import helpers  # noqa: F401  先于 bot / config

import contextlib
import subprocess
import sys
import textwrap
import unittest
from pathlib import Path
from unittest import mock

import access
import bot
import config
import store
from tests.helpers import ALICE, BOB, TMP, FakeBot, set_whitelist, ts

ROOT = Path(__file__).resolve().parents[1]

NOW = ts("2026-11-19 10:00")


def cq(account, data, msg_id=7):
    return {"id": "cb1", "from": {"id": int(account)}, "data": data,
            "message": {"message_id": msg_id, "chat": {"id": int(account)}, "text": "⏰ 旧消息"}}


class Stop(Exception):
    pass


class LoopBot(FakeBot):
    """给 bot.main() 跑一圈：第一次 getUpdates 交出 updates，第二次抛 Stop 跳出死循环。"""

    def __init__(self, updates):
        super().__init__()
        self.updates, self.polls = updates, []

    def delete_webhook(self):
        pass

    def get_updates(self, offset, timeout):
        self.polls.append((offset, timeout))
        if len(self.polls) > 1:
            raise Stop
        return self.updates


class BotTest(unittest.TestCase):
    def setUp(self):
        self.db = TMP / f"bot-{self._testMethodName}.db"
        self.conn = store.connect(self.db)
        store.ensure_user(self.conn, ALICE, NOW)
        self.bot = FakeBot()
        set_whitelist(ALICE)

    def tearDown(self):
        self.conn.close()

    def task(self, **kw):
        kw.setdefault("title", "交电费")
        return store.create_task(self.conn, ALICE, kw, NOW - 7200)  # 08:00 建，09:xx 的提醒还没到

    def test_only_codes(self):
        """到点的提醒、跟进、每日汇总一条都不发；以前提醒上的「完成」按钮点了不管；/start 照回。"""
        store.update_settings(self.conn, ALICE, {"digest_at": "09:30"})
        t = self.task(due="2026-11-19", remind_at="2026-11-19T09:55", follow_up={"every": 30, "times": 2})
        fake = LoopBot([
            {"update_id": 5, "callback_query": cq(ALICE, f"done:{t['id']}")},
            {"update_id": 6, "message": {"chat": {"id": int(ALICE), "type": "private"}, "text": "/start"}},
        ])
        with mock.patch.object(config, "DB_PATH", self.db), mock.patch("tg.Bot", return_value=fake), \
                mock.patch("time.time", return_value=NOW), mock.patch.object(bot, "log"):
            with self.assertRaises(Stop):
                bot.main()
        self.assertEqual([m[1].split("\n")[0] for m in fake.sent], [f"你的 Chat ID：{ALICE}"])
        self.assertEqual((fake.edits, fake.answers), ([], []))
        self.assertIsNone(store.get_task(self.conn, ALICE, t["id"])["completed_at"])
        self.assertEqual(fake.polls, [(None, bot.POLL_MAX), (7, bot.POLL_MAX)])

    def run_loop(self, fake, at, **patches):
        with mock.patch.object(config, "DB_PATH", self.db), mock.patch("tg.Bot", return_value=fake), \
                mock.patch("time.time", return_value=at), mock.patch.object(bot, "log") as log:
            with mock.patch.multiple("webpush", **patches) if patches else contextlib.nullcontext():
                with self.assertRaises(Stop):
                    bot.main()
        return log

    def test_push(self):
        """到点的提醒推到开了提醒的浏览器（不走 Telegram）；长轮询只等到下一次推送（10:10 的跟进）。"""
        store.save_push_sub(self.conn, ALICE, "https://fcm.googleapis.com/fcm/send/x", "k", "a", "Chrome", now=NOW - 3600)
        t = self.task(remind_at="2026-11-19T10:00", follow_up={"every": 10, "times": 1})
        sent = []
        fake = LoopBot([])
        self.run_loop(fake, NOW + 590, send=lambda sub, data, ttl: sent.append((data["id"], data["at"])) or (201, None))
        self.assertEqual(sent, [(t["id"], NOW)])  # 转了两圈，只推一次
        self.assertEqual(fake.sent, [])
        self.assertEqual(fake.polls, [(None, 10), (None, 10)])

    def test_push_error_does_not_stop_bot(self):
        def boom(*a, **kw):
            raise RuntimeError("坏了")
        fake = LoopBot([{"update_id": 6, "message": {"chat": {"id": int(ALICE), "type": "private"}, "text": "/start"}}])
        log = self.run_loop(fake, NOW, tick=boom)
        self.assertEqual(len(fake.sent), 1)  # /start 照回
        self.assertEqual(fake.polls, [(None, bot.POLL_MAX), (7, bot.POLL_MAX)])
        self.assertIn("网页推送出错：RuntimeError: 坏了", [c.args[0] for c in log.call_args_list])

    def test_push_before_deps_installed(self):
        """更新时机器人先起来、网站的 start.sh 还没装好 cryptography：照常回 /start，推送每圈记一笔、下圈再试。"""
        fake = LoopBot([{"update_id": 6, "message": {"chat": {"id": int(ALICE), "type": "private"}, "text": "/start"}}])
        with mock.patch.dict(sys.modules, {"webpush": None}):  # None = import 不进来
            log = self.run_loop(fake, NOW)
        self.assertEqual(len(fake.sent), 1)
        errs = [c.args[0] for c in log.call_args_list if c.args[0].startswith("网页推送出错")]
        self.assertEqual(len(errs), 2, errs)
        self.assertTrue(all("ModuleNotFoundError" in e for e in errs), errs)

    def test_push_after_deps_installed(self):
        """cryptography 装好以后下一圈真推得出去：webpush.py 先 import cryptography 再 import jwt。反过来的话 PyJWT
        在没装好那圈就记住「没有 cryptography」，以后 ES256 一直签不出来（2026-12-18 Neon 审出来的）。
        要个干净的进程（这边 jwt、cryptography 早 import 过了），起子进程照机器人的样子跑两圈。"""
        script = textwrap.dedent("""
            import sys
            from tests import helpers  # noqa: F401
            assert not [m for m in sys.modules if m.partition(".")[0] in ("jwt", "cryptography")]

            class NoCrypto:  # venv 里还没有 cryptography（start.sh 还在装）
                on = True

                def find_spec(self, name, path=None, target=None):
                    if self.on and name.partition(".")[0] == "cryptography":
                        raise ModuleNotFoundError(f"No module named {name!r}", name=name)

            block = NoCrypto()
            sys.meta_path.insert(0, block)
            import bot
            bot.log = print
            assert bot.push(None, 0) is None
            block.on = False  # 装好了：下一圈
            import jwt
            import webpush
            token = webpush.vapid_header("https://fcm.googleapis.com/fcm/send/x").split()[1][2:-1]
            claims = jwt.decode(token, webpush.private_key().public_key(), algorithms=["ES256"],
                                audience="https://fcm.googleapis.com")
            print("签好了", claims["aud"])
        """)
        r = subprocess.run([sys.executable, "-c", script], cwd=ROOT, capture_output=True, text=True, timeout=60)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("网页推送出错：ModuleNotFoundError", r.stdout)
        self.assertIn("签好了 https://fcm.googleapis.com", r.stdout)

    def test_push_skips_removed_user(self):
        """被移出名单的人到点不推（网站对他一律 403，他自己也关不掉），长轮询也不为他早醒。"""
        store.save_push_sub(self.conn, ALICE, "https://fcm.googleapis.com/fcm/send/x", "k", "a", "Chrome", now=NOW - 3600)
        self.task(remind_at="2026-11-19T10:00", follow_up={"every": 10, "times": 1})
        set_whitelist(BOB)
        self.assertFalse(access.allowed(ALICE))
        sent = []
        fake = LoopBot([])
        self.run_loop(fake, NOW + 60, send=lambda sub, data, ttl: sent.append(data["id"]) or (201, None))
        self.assertEqual(sent, [])
        self.assertEqual(fake.polls, [(None, bot.POLL_MAX), (None, bot.POLL_MAX)])

    def test_poll_timeout(self):
        with mock.patch("time.time", return_value=NOW):
            self.assertEqual([bot.poll_timeout(w) for w in (None, NOW + 60, NOW + 5, NOW, NOW - 30)],
                             [bot.POLL_MAX, bot.POLL_MAX, 5, 1, 1])

    def test_start(self):
        bot.on_message(self.bot, {"chat": {"id": int(ALICE), "type": "private"}, "text": "/start"})
        self.assertIn(f"你的 Chat ID：{ALICE}", self.bot.sent[-1][1])
        self.assertNotIn("不在名单", self.bot.sent[-1][1])
        bot.on_message(self.bot, {"chat": {"id": 555555555, "type": "private"}, "text": "/start"})
        self.assertIn("不在名单", self.bot.sent[-1][1])
        bot.on_message(self.bot, {"chat": {"id": int(ALICE), "type": "private"}, "text": "提醒我买菜"})
        self.assertTrue(self.bot.sent[-1][1].startswith("我只负责发登录验证码。"))
        n = len(self.bot.sent)
        bot.on_message(self.bot, {"chat": {"id": -100, "type": "group"}, "text": "/start"})
        self.assertEqual(len(self.bot.sent), n)

    def test_start_without_base_url(self):
        msg = {"chat": {"id": int(ALICE), "type": "private"}, "text": "/start"}
        with mock.patch.object(config, "BASE_URL", ""):
            bot.on_message(self.bot, msg)
            bot.on_message(self.bot, {**msg, "text": "你好"})
        self.assertIn("打开待办网站，填这个号码登录。", self.bot.sent[-2][1])
        self.assertIn("任务在网站里管理。", self.bot.sent[-1][1])

    def test_backup(self):
        self.task()
        old_dir, old_keep = config.BACKUP_DIR, config.BACKUP_KEEP
        config.BACKUP_DIR, config.BACKUP_KEEP = TMP / "bk", 2
        try:
            for day in ("2026-11-17", "2026-11-18", "2026-11-19", "2026-11-19"):
                bot.backup_if_due(self.conn, day)
            self.assertEqual(sorted(p.name for p in config.BACKUP_DIR.iterdir()),
                             ["todo-2026-11-18.db", "todo-2026-11-19.db"])
            copy = store.connect(config.BACKUP_DIR / "todo-2026-11-19.db")
            self.assertEqual(copy.execute("SELECT COUNT(*) FROM tasks").fetchone()[0], 1)
            copy.close()
        finally:
            config.BACKUP_DIR, config.BACKUP_KEEP = old_dir, old_keep


if __name__ == "__main__":
    unittest.main()
