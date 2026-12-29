"""白名单页「网站更新」卡的接口 /api/admin/sync —— Flask test client + tests/sync_fakes.py 的替身，状态全在临时目录，
不起真的同步。登录态是 td_auth Cookie、密钥在 JWT_SECRET / TODO_BOT_TOKEN。

盯：只有管理员、写请求只收 JSON、mode 怪形状不 500、用 systemd-run 另起单元跑、输出和退出码落盘、同一时间只跑一次、
起不来 / 跑丢了都说得出来、输出里的 ANSI 颜色剥掉、不把本进程的密钥带给子进程。
"""

from tests import helpers  # noqa: F401  先于 app

import json
import os
import shutil
import tempfile
import time
import unittest
from pathlib import Path

import app as webapp
from tests import sync_fakes
from tests.helpers import ADMIN, ALICE, TMP, set_whitelist
from tests.test_api import token


class AdminSyncTest(unittest.TestCase):
    def setUp(self):
        webapp.app.config["DB_PATH"] = TMP / f"sync-{self._testMethodName}.db"
        set_whitelist(ALICE)
        self.tmp = Path(tempfile.mkdtemp(prefix="todo-sync-"))
        self.fake = sync_fakes.install(self.tmp / "bin")
        self._saved_dir = webapp.SYNC_DIR
        self._saved_env = {k: os.environ.get(k) for k in ("PATH", "TODO_SYNC_BIN")}
        webapp.SYNC_DIR = self.tmp / "sync"
        os.environ["TODO_SYNC_BIN"] = str(self.fake / "todo-sync")
        os.environ["PATH"] = str(self.fake) + os.pathsep + (self._saved_env["PATH"] or "/usr/bin:/bin")

    def tearDown(self):
        # 后台还在跑的替身先等它退，不然删目录时它还在写
        for pidf in (self.fake / "units").glob("*.pid"):
            try:
                pid = int(pidf.read_text())
                for _ in range(50):
                    os.kill(pid, 0)
                    time.sleep(0.1)
            except (OSError, ValueError):
                pass
        webapp.SYNC_DIR = self._saved_dir
        for k, v in self._saved_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        shutil.rmtree(self.tmp, ignore_errors=True)

    # --- 工具 -----------------------------------------------------------
    def req(self, method, url="/api/admin/sync", acc=ADMIN, secret=None, **kw):
        c = webapp.app.test_client()
        if acc:
            c.set_cookie(webapp.COOKIE_NAME, token(acc, secret))
        r = c.open(url, method=method, **kw)
        try:
            body = r.get_json(silent=True)
        except Exception:
            body = None
        return r.status_code, body

    def ctl(self, name, value=None):
        """替身的开关文件：value=None 删掉。"""
        p = self.fake / name
        if value is None:
            p.unlink(missing_ok=True)
        else:
            p.write_text(str(value), "utf-8")

    def calls(self):
        p = self.fake / "systemd-run.calls"
        return [json.loads(x) for x in p.read_text("utf-8").splitlines()] if p.exists() else []

    def wait_done(self, timeout=15):
        end = time.time() + timeout
        while time.time() < end:
            _, b = self.req("GET")
            if b and b.get("state") != "running":
                return b
            time.sleep(0.1)
        return self.req("GET")[1]

    def files(self):
        d = webapp.SYNC_DIR
        return d / "last.json", d / "last.log", d / "last.rc"

    # --- 1 门 -----------------------------------------------------------
    def test_gate(self):
        self.assertEqual(self.req("GET", acc=None)[0], 401)
        self.assertEqual(self.req("GET", secret="别的密钥" + "y" * 40)[0], 401)
        self.assertEqual(self.req("GET", acc=ALICE)[0], 403)                          # 名单里的非管理员
        self.assertEqual(self.req("POST", acc=ALICE, json={"mode": "check"})[0], 403)
        st, b = self.req("GET", acc="333333333")
        self.assertEqual((st, b["error"]), (403, "账号已被停用"))                       # 名单复查照旧
        st, b = self.req("GET")
        self.assertEqual((st, b["state"], b["available"]), (200, "never", True))
        self.assertEqual(self.req("POST", data="mode=sync", content_type="application/x-www-form-urlencoded")[0], 415)
        self.assertEqual(self.req("POST", data='{"mode":"sync"}', content_type="text/plain")[0], 415)
        for body in ({"mode": "rm -rf"}, {"mode": ""}, {}, ["sync"], {"mode": ["sync"]}, {"mode": {"a": 1}},
                     {"mode": 1}, "sync"):
            self.assertEqual(self.req("POST", json=body)[0], 400, f"mode 不对要 400 不是 500：{body!r}")
        self.assertEqual(self.req("POST", data="{坏 json", content_type="application/json")[0], 400)
        self.assertEqual(self.calls(), [], "上面这些一次 systemd-run 都没起")

    def test_missing_tools(self):
        os.environ["TODO_SYNC_BIN"] = str(self.tmp / "nope" / "todo-sync")
        self.assertIs(self.req("GET")[1]["available"], False)
        st, b = self.req("POST", json={"mode": "check"})
        self.assertEqual(st, 503)
        self.assertIn("todo-sync", b["error"])
        os.environ["TODO_SYNC_BIN"] = str(self.tmp)  # 是个目录：不算
        self.assertIs(self.req("GET")[1]["available"], False)
        os.environ["TODO_SYNC_BIN"] = str(self.fake / "todo-sync")
        os.environ["PATH"] = str(self.tmp / "empty-bin")
        st, b = self.req("POST", json={"mode": "check"})
        self.assertEqual(st, 503)
        self.assertIn("systemd-run", b["error"])
        self.assertEqual(self.calls(), [])

    # --- 2 只检查，不改 ---------------------------------------------------
    def test_check(self):
        self.ctl("sync.sleep", "0.6")
        st, b = self.req("POST", json={"mode": "check"})
        self.assertEqual((st, b["state"], b["mode"], b["by"]), (202, "running", "check", ADMIN))
        self.assertLess(abs(b["started"] - time.time()), 5)
        c = self.calls()[-1]
        a = c["args"]
        self.assertEqual(a[0], "--user")
        for x in ("--unit=todo-websync", "--collect", "--quiet", "--property=RuntimeMaxSec=900", "--setenv=LANG=C.UTF-8"):
            self.assertIn(x, a)
        home = str(Path.home())
        self.assertEqual([x for x in a if x.startswith("--setenv=PATH=")],
                         [f"--setenv=PATH={home}/bin:{home}/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"])
        i = a.index("/bin/sh")
        self.assertEqual((a[i + 1], a[i + 3], a[i + 4]), ("-c", "todo-websync", str(self.fake / "todo-sync")))
        self.assertEqual(a[-1], "--check")
        leaked = [k for k in ("JWT_SECRET", "TODO_BOT_TOKEN", "ALLOWED_ACCOUNTS_FILE", "TODO_DATA_DIR") if k in c["env"]]
        self.assertEqual(leaked, [], "systemd-run 客户端拿不到本进程的密钥")
        self.assertIn("XDG_RUNTIME_DIR", c["env"])
        st, b2 = self.req("POST", json={"mode": "sync"})
        self.assertEqual((st, b2["state"], b2["mode"], b2["error"]), (409, "running", "check", "上一次同步还没跑完"))
        self.assertEqual(len(self.calls()), 1, "409 那次没去起第二个单元")
        b = self.wait_done()
        self.assertEqual((b["state"], b["rc"]), ("done", 0))
        self.assertIn("参数：[--check]", b["log"])
        self.assertIn("替身跑完了", b["log"])
        self.assertIn("上色的一行", b["log"])
        self.assertNotIn("\x1b", b["log"])
        self.assertIn("JWT_SECRET=没带过来", b["log"])
        self.assertIn("TODO_BOT_TOKEN=没带过来", b["log"])
        self.assertIn("LANG=C.UTF-8", b["log"])
        self.assertIn("PATH 里有 ~/bin", b["log"])
        self.assertGreaterEqual(b["finished"], b["started"])

    # --- 3 同步 ---------------------------------------------------------
    def test_sync(self):
        self.req("POST", json={"mode": "check"})
        self.wait_done()
        st, b = self.req("POST", json={"mode": "sync"})
        self.assertEqual((st, b["mode"]), (202, "sync"))
        self.assertEqual(self.calls()[-1]["args"][-1], str(webapp.SYNC_DIR / "last.rc"), "同步不带参数（拉 main）")
        self.assertNotIn("--check", b["log"] or "", "上一次（检查）的输出清掉了")
        b = self.wait_done()
        self.assertEqual((b["state"], b["rc"]), ("done", 0))
        self.assertIn("参数：[]", b["log"])

        self.ctl("sync.rc", "2")
        self.ctl("sync.out", "❌ 没有同步：服务器上这些文件被直接改过、GitHub 新版里没有（同步会把改动盖掉）：\n  app.py\n")
        self.req("POST", json={"mode": "sync"})
        b = self.wait_done()
        self.assertEqual((b["state"], b["rc"]), ("done", 2))
        self.assertIn("被直接改过", b["log"])

    # --- 4 起不来 / 撞车 / 跑丢了 -------------------------------------------
    def test_failures(self):
        self.ctl("systemd-run.fail", "Failed to connect to bus: No medium found\n")
        st, b = self.req("POST", json={"mode": "check"})
        self.assertEqual((st, b["error"]), (503, "同步没起来：Failed to connect to bus: No medium found"))
        b = self.req("GET")[1]
        self.assertEqual(b["state"], "error")
        self.assertIn("bus", b["error"])
        self.ctl("systemd-run.fail", "Failed to start transient service unit: Unit todo-websync.service already exists.\n")
        st, b = self.req("POST", json={"mode": "check"})
        self.assertEqual((st, b["error"]), (409, "上一次同步还没跑完"))
        self.ctl("systemd-run.fail", None)

        meta_p, log_p, rc_p = self.files()
        rc_p.unlink(missing_ok=True)
        meta = {"mode": "sync", "by": ADMIN}
        meta_p.write_text(json.dumps({**meta, "started": time.time() - 1200}), "utf-8")
        log_p.write_text("拉下来了\n重启到一半\n", "utf-8")
        b = self.req("GET")[1]
        self.assertEqual(b["state"], "lost", "单元没了、没留退出码、20 分钟前起的")
        self.assertIn("重启到一半", b["log"])
        meta_p.write_text(json.dumps({**meta, "started": time.time() - 2}), "utf-8")
        self.assertEqual(self.req("GET")[1]["state"], "running", "刚起两秒、单元还没登记上 → 当它在跑")
        meta_p.write_text(json.dumps({**meta, "started": time.time() - 60}), "utf-8")
        self.assertEqual(self.req("GET")[1]["state"], "lost")
        meta_p.write_text(json.dumps({**meta, "started": "昨天"}), "utf-8")
        st, b = self.req("GET")
        self.assertEqual((st, b["state"]), (200, "lost"))
        self.assertEqual(self.req("POST", json={"mode": "check"})[0], 202, "跑丢了之后还能再点")
        self.assertEqual(self.wait_done()["state"], "done")

        meta_p.write_text("{坏的", "utf-8")
        self.assertEqual(self.req("GET")[1]["state"], "never")
        meta_p.write_text("[1, 2]", "utf-8")
        self.assertEqual(self.req("GET")[1]["state"], "never")
        rc_p.write_text("0\n", "utf-8")
        meta_p.write_text(json.dumps({**meta, "started": time.time() - 5}), "utf-8")
        log_p.write_bytes(("行" * 30000 + "\n末尾那一行\n").encode("utf-8"))
        b = self.req("GET")[1]
        self.assertIs(b["truncated"], True)
        self.assertLessEqual(len(b["log"].encode("utf-8")), webapp.SYNC_LOG_TAIL)
        self.assertEqual(b["log"], "末尾那一行\n", "只回最后 64KB，从整行开始")

    # --- 5 老规矩没被带坏 ----------------------------------------------------
    def test_page_and_secrets(self):
        c = webapp.app.test_client()
        c.set_cookie(webapp.COOKIE_NAME, token(ADMIN))
        r = c.get("/admin.html")
        self.assertEqual(r.status_code, 200)
        self.assertIn("同步 GitHub 最新版".encode(), r.data)
        self.assertNotIn(b"confirm(", r.data, "不用 confirm()")
        for path in ("/.env", "/.jwt_secret", "/app.py", "/start.sh"):
            self.assertEqual(c.get(path).status_code, 404, path)


if __name__ == "__main__":
    unittest.main()
