"""接口：登录门（伪造 / 名单 / 只收 JSON）、验证码流程、越权、白名单管理。"""

from tests import helpers  # noqa: F401  先于 app

import base64
import os
import shutil
import time
import unittest
from datetime import datetime, timedelta
from unittest import mock

import jwt
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

import app as webapp
import tg
import webpush
from tests.helpers import ADMIN, ALICE, BOB, CST, TMP, FakeBot, set_whitelist


def token(account, secret=None, exp=3600):
    now = int(time.time())
    return jwt.encode({"tg": account, "iat": now, "exp": now + exp}, secret or webapp.JWT_SECRET, algorithm="HS256")


class ApiTest(unittest.TestCase):
    def setUp(self):
        webapp.app.config["DB_PATH"] = TMP / f"api-{self._testMethodName}.db"
        webapp.app.config["BOT_TOKEN"] = "123:test"
        self.bot = FakeBot()
        webapp._bot = self.bot
        webapp._bot_username = None
        webapp.otp_store.clear()
        webapp.otp_sent_at.clear()
        set_whitelist(ALICE, BOB)

    def client(self, account=None, secret=None):
        c = webapp.app.test_client()
        if account:
            c.set_cookie(webapp.COOKIE_NAME, token(account, secret))
        return c

    # --- 门 -------------------------------------------------------------
    def test_gate(self):
        anon = self.client()
        self.assertEqual(anon.get("/api/bootstrap").status_code, 401)
        r = anon.get("/")
        self.assertEqual((r.status_code, r.headers["Location"]), (302, "/login.html"))
        self.assertEqual(anon.get("/healthz").status_code, 200)
        self.assertEqual(self.client(ALICE, secret="x" * 48).get("/api/bootstrap").status_code, 401)  # 伪造
        self.assertEqual(self.client("333333333").get("/api/bootstrap").status_code, 403)          # 不在名单
        r = self.client(ALICE).get("/api/bootstrap")
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.headers["Cache-Control"], "no-store")
        self.assertFalse(r.get_json()["me"]["admin"])

    def test_empty_whitelist_only_admin(self):
        set_whitelist()
        self.assertEqual(self.client(ALICE).get("/api/bootstrap").status_code, 403)
        self.assertEqual(self.client(ADMIN).get("/api/bootstrap").status_code, 200)

    def test_removed_from_whitelist_kicked(self):
        c = self.client(BOB)
        self.assertEqual(c.get("/api/bootstrap").status_code, 200)
        set_whitelist(ALICE)
        self.assertEqual(c.get("/api/bootstrap").status_code, 403)

    def test_json_only(self):
        c = self.client(ALICE)
        r = c.post("/api/tasks", data="title=x", content_type="application/x-www-form-urlencoded")
        self.assertEqual(r.status_code, 415)

    def test_deeply_nested_cookie(self):
        """头里嵌套几千层的假 cookie：回 401，不是 500（CVE-2026-102265，pyjwt 2.14.0 修的，别降回去）。"""
        head = b'{"alg":"HS256","x":' + b"[" * 3000 + b"]" * 3000 + b"}"
        c = self.client()
        c.set_cookie(webapp.COOKIE_NAME, base64.urlsafe_b64encode(head).rstrip(b"=").decode() + ".e30.AA")
        self.assertEqual(c.get("/api/bootstrap").status_code, 401)

    # --- 静态文件版本号 ---------------------------------------------------
    def test_versioned_assets(self):
        c = self.client(ALICE)
        r = c.get("/")
        html = r.get_data(as_text=True)
        ver = webapp._asset_state()[0]
        self.assertEqual(r.headers["Cache-Control"], "no-cache")  # index.html 每次核对，才拿得到新版本号
        self.assertNotIn("{{", html)
        self.assertIn(f'<script type="module" src="/v/{ver}/js/main.js">', html)
        self.assertIn(f'<link rel="modulepreload" href="/v/{ver}/js/datepicker.js">', html)
        with c.get(f"/v/{ver}/js/main.js") as r:
            self.assertEqual((r.status_code, r.headers["Cache-Control"]), (200, "private, max-age=31536000, immutable"))
        with c.get("/v/0ld0ld0ld0ld/js/main.js") as r:  # 更新那一刻还开着的旧页面：给现在的文件，但不许缓存
            self.assertEqual((r.status_code, r.headers["Cache-Control"]), (200, "no-cache"))
        r = self.client().get(f"/v/{ver}/js/main.js")
        self.assertEqual((r.status_code, r.headers["Location"]), (302, "/login.html"))  # 照样要登录
        self.assertEqual(c.get(f"/v/{ver}/js/main.js.bak").status_code, 404)

    def test_asset_version_follows_files(self):
        # 改了任何静态文件（服务不重启）都要换号：号不换，浏览器会一直用缓存里的旧文件
        tmp = TMP / "static-copy"
        shutil.copytree(webapp.STATIC_DIR, tmp)
        old, webapp.STATIC_DIR = webapp.STATIC_DIR, tmp
        try:
            v1 = webapp._asset_state()[0]
            (tmp / "js" / "util.js").write_text("// 改过\n", encoding="utf-8")
            v2 = webapp._asset_state()[0]
            self.assertNotEqual(v1, v2)
            self.assertIn(f"/v/{v2}/js/main.js", self.client(ALICE).get("/").get_data(as_text=True))
        finally:
            webapp.STATIC_DIR = old

    # --- 数据 -----------------------------------------------------------
    def test_crud_and_isolation(self):
        a, b = self.client(ALICE), self.client(BOB)
        t = a.post("/api/tasks", json={"title": "买菜"}).get_json()
        self.assertEqual(t["title"], "买菜")
        self.assertEqual(b.patch(f"/api/tasks/{t['id']}", json={"title": "改"}).status_code, 404)
        self.assertEqual(b.delete(f"/api/tasks/{t['id']}").status_code, 404)
        self.assertEqual(b.get("/api/bootstrap").get_json()["tasks"], [])
        r = a.patch(f"/api/tasks/{t['id']}", json={"repeat": {"freq": "lunar_year", "lmonth": 8, "lday": 15}})
        body = r.get_json()
        self.assertEqual(body["task"]["repeat_text"], "每年农历八月十五")
        self.assertIsNone(body["created"])
        self.assertEqual(a.patch(f"/api/tasks/{t['id']}", json={"title": ""}).status_code, 400)
        self.assertEqual(a.patch(f"/api/tasks/{t['id']}", json={"repeat": {"freq": "x"}}).status_code, 400)
        step = a.post(f"/api/tasks/{t['id']}/steps", json={"title": "带袋子"}).get_json()
        self.assertEqual(b.patch(f"/api/steps/{step['id']}", json={"done": True}).status_code, 404)
        self.assertTrue(a.patch(f"/api/steps/{step['id']}", json={"done": True}).get_json()["done"])
        body = a.patch(f"/api/tasks/{t['id']}", json={"completed": True}).get_json()
        self.assertEqual(body["created"]["repeat_text"], "每年农历八月十五")
        self.assertFalse(body["created"]["steps"][0]["done"])
        self.assertEqual(a.delete(f"/api/tasks/{t['id']}").get_json(), {"ok": True})

    def test_lists_and_reorder(self):
        a = self.client(ALICE)
        boot = a.get("/api/bootstrap").get_json()
        lst = a.post("/api/lists", json={"name": "家里", "color": "teal"}).get_json()
        self.assertEqual(a.post("/api/lists", json={"name": "x", "id": lst["id"]}).status_code, 409)
        ids = [boot["lists"][0]["id"], lst["id"]]
        self.assertEqual(a.post("/api/reorder", json={"kind": "lists", "ids": ids[::-1]}).status_code, 200)
        self.assertEqual(a.post("/api/reorder", json={"kind": "tasks", "ids": ["nope1234"], "parent": lst["id"]})
                         .status_code, 404)
        t1, t2 = (a.post("/api/tasks", json={"title": x, "my_day": True}).get_json()["id"] for x in "12")
        r = a.post("/api/reorder", json={"kind": "myday", "ids": [t1, t2]})
        self.assertEqual(r.get_json(), {"ok": True, "myday_pos": {t1: 1, t2: 2}})
        self.assertEqual(a.get(f"/api/tasks/{t2}").get_json()["myday_pos"], 2)
        self.assertEqual(self.client(BOB).post("/api/reorder", json={"kind": "myday", "ids": [t1]}).status_code, 404)
        # 拖到别的时段：顺序、时段一起存
        r = a.post("/api/reorder", json={"kind": "myday", "ids": [t2, t1], "day_part": {t1: "evening"}})
        self.assertEqual(r.get_json(), {"ok": True, "myday_pos": {t2: 1, t1: 2}})
        self.assertEqual(a.get(f"/api/tasks/{t1}").get_json()["day_part"], "evening")
        self.assertEqual(a.patch(f"/api/tasks/{t1}", json={"day_part": None}).get_json()["task"]["day_part"], None)
        self.assertEqual(a.patch(f"/api/tasks/{t1}", json={"day_part": "x"}).status_code, 400)
        self.assertEqual(a.post("/api/reorder", json={"kind": "lists", "ids": ids, "day_part": {}}).status_code, 400)
        self.assertEqual(a.delete(f"/api/lists/{boot['lists'][0]['id']}").status_code, 400)
        self.assertEqual(a.delete(f"/api/lists/{lst['id']}").status_code, 200)

    def test_repeat_preview(self):
        r = self.client(ALICE).post("/api/repeat/preview",
                                    json={"rule": {"freq": "lunar_month", "ldays": [1, 15]}, "base": "2026-11-19"})
        body = r.get_json()
        self.assertEqual(body["dates"], ["2026-11-23", "2026-12-09", "2026-12-23", "2027-01-08", "2027-01-22"])
        self.assertEqual(body["text"], "每月农历初一、十五")

    def test_postpone_preview_and_shift(self):
        a = self.client(ALICE)
        today = datetime.now(CST).date()  # 用户时区默认北京时间
        due = today - timedelta(days=1)
        t = a.post("/api/tasks", json={"title": "对账", "due": due.isoformat(),
                                       "repeat": {"freq": "week", "weekdays": [due.isoweekday()], "auto": True}}).get_json()
        p = a.post("/api/postpone/preview", json={"ids": [t["id"]]}).get_json()
        tomorrow = today + timedelta(days=1)
        self.assertEqual(p["to"], tomorrow.isoformat())
        self.assertEqual(p["tasks"][t["id"]]["shift"]["next"][0], (tomorrow + timedelta(days=7)).isoformat())
        self.assertEqual(a.post("/api/postpone/preview", json={"ids": "x"}).status_code, 400)
        self.assertEqual(self.client(BOB).post("/api/postpone/preview", json={"ids": [t["id"]]}).status_code, 404)
        body = a.patch(f"/api/tasks/{t['id']}", json={"postpone": "shift"}).get_json()
        self.assertEqual((body["task"]["due"], body["task"]["repeat"]["weekdays"]),
                         (tomorrow.isoformat(), [tomorrow.isoweekday()]))
        # 逾期的推迟到今天
        late = a.post("/api/tasks", json={"title": "交电费", "due": due.isoformat()}).get_json()
        p = a.post("/api/postpone/preview", json={"ids": [late["id"]], "to": "today"}).get_json()
        self.assertEqual(p, {"to": today.isoformat(), "tasks": {late["id"]: {"keep": None, "shift": None}}})
        self.assertEqual(a.post("/api/postpone/preview", json={"ids": [late["id"]], "to": "x"}).status_code, 400)
        body = a.patch(f"/api/tasks/{late['id']}", json={"postpone": True, "postpone_to": "today"}).get_json()
        self.assertEqual(body["task"]["due"], today.isoformat())
        self.assertEqual(a.patch(f"/api/tasks/{late['id']}", json={"postpone": True, "postpone_to": "today"}).status_code, 400)

    def test_settings(self):
        a = self.client(ALICE)
        self.assertEqual(a.patch("/api/settings", json={"lunar": False}).get_json(), {"lunar": False})
        self.assertEqual(a.patch("/api/settings", json={"lunar": "no"}).status_code, 400)
        self.assertEqual(a.get("/api/bootstrap").get_json()["me"]["settings"], {"lunar": False})

    # --- 验证码 ---------------------------------------------------------
    def test_otp_flow(self):
        c = self.client()
        self.assertEqual(c.post("/api/auth/send-code", json={"tg_account": "333333333"}).status_code, 403)
        self.assertEqual(c.post("/api/auth/send-code", json={"tg_account": ALICE}).status_code, 200)
        code = self.bot.sent[-1][1].split("：")[1][:6]
        self.assertEqual(c.post("/api/auth/send-code", json={"tg_account": ALICE}).status_code, 429)
        bad = c.post("/api/auth/verify-code", json={"tg_account": ALICE, "code": "000000" if code != "000000" else "1"})
        self.assertEqual(bad.status_code, 401)
        # 猜错一次就作废：原来的码也不能用了
        self.assertEqual(c.post("/api/auth/verify-code", json={"tg_account": ALICE, "code": code}).status_code, 401)
        # 猜错以后也要等满间隔：不然知道号的人能不停地要码、猜码
        for _ in range(3):
            self.assertEqual(c.post("/api/auth/send-code", json={"tg_account": ALICE}).status_code, 429)
            c.post("/api/auth/verify-code", json={"tg_account": ALICE, "code": "1"})
        self.assertEqual(len(self.bot.sent), 1)
        webapp.otp_sent_at[ALICE] -= webapp.OTP_RESEND_INTERVAL
        self.assertEqual(c.post("/api/auth/send-code", json={"tg_account": ALICE}).status_code, 200)
        code = self.bot.sent[-1][1].split("：")[1][:6]
        r = c.post("/api/auth/verify-code", json={"tg_account": ALICE, "code": code})
        self.assertEqual(r.status_code, 200)
        self.assertIn("HttpOnly", r.headers["Set-Cookie"])
        self.assertEqual(c.get("/api/bootstrap").status_code, 200)
        # 登上了就不用等：换台设备能接着登
        self.assertEqual(c.post("/api/auth/send-code", json={"tg_account": ALICE}).status_code, 200)

    def test_otp_others_cannot_void_mine(self):
        """知道我的号的人猜错、再要一个，都动不了我这一页刚要的码；每个码还是只能猜一次。"""
        c = self.client()

        def send(**kw):
            return c.post("/api/auth/send-code", json={"tg_account": ALICE, **kw}).status_code

        def verify(code, **kw):
            return c.post("/api/auth/verify-code", json={"tg_account": ALICE, "code": code, **kw}).status_code

        def sent():
            return self.bot.sent[-1][1].split("：")[1][:6]

        self.assertEqual(send(nonce="mine"), 200)
        mine = sent()
        wrong = "000000" if mine != "000000" else "000001"
        for kw in ({}, {"nonce": ""}, {"nonce": "other"}, {"nonce": ["mine"]}, {"nonce": None}):
            self.assertEqual(verify(wrong, **kw), 401)
            self.assertEqual(verify(mine, **kw), 401, kw)  # 别的页面拿着对的码也不认
        webapp.otp_sent_at[ALICE] -= webapp.OTP_RESEND_INTERVAL
        self.assertEqual(send(nonce="other"), 200)  # 别人又要了一个
        theirs = sent()
        self.assertEqual(verify(mine, nonce="mine"), 200)
        # 自己那一页猜错还是当场作废
        self.assertEqual(verify("１２３４５６", nonce="other"), 401)  # 全角数字算猜错，不是 500
        self.assertEqual(verify(theirs, nonce="other"), 401)

    def test_otp_expired_codes_dropped(self):
        """换着随机串要码，过期的不能越攒越多。"""
        c = self.client()
        for i in range(8):
            self.assertEqual(c.post("/api/auth/send-code", json={"tg_account": ALICE, "nonce": str(i)}).status_code, 200)
            for entry in webapp.otp_store.values():
                entry["expires_at"] -= webapp.OTP_RESEND_INTERVAL
            webapp.otp_sent_at[ALICE] -= webapp.OTP_RESEND_INTERVAL
        self.assertLessEqual(len(webapp.otp_store), webapp.OTP_TTL // webapp.OTP_RESEND_INTERVAL + 1)
        code = self.bot.sent[-1][1].split("：")[1][:6]
        webapp.otp_store[next(reversed(webapp.otp_store))]["expires_at"] = time.time() - 1
        self.assertEqual(c.post("/api/auth/verify-code", json={"tg_account": ALICE, "code": code, "nonce": "7"}).status_code, 401)

    def test_otp_bot_not_started(self):
        self.bot.fail = tg.TgError(403, "Forbidden: bot can't initiate conversation with a user")
        r = self.client().post("/api/auth/send-code", json={"tg_account": ALICE})
        self.assertEqual(r.status_code, 400)
        self.assertIn("@todo_test_bot", r.get_json()["message"])
        self.assertEqual((webapp.otp_store, webapp.otp_sent_at), ({}, {}))  # 没发出去的不占间隔

    def test_bot_name_failure_backs_off(self):
        webapp._bot_name_failed_at = 0.0
        self.bot.get_me_fail = True
        c = self.client()
        for _ in range(5):
            self.assertEqual(c.get("/api/auth/bot").get_json(), {"username": ""})
        self.assertEqual(self.bot.get_me_calls, 1)  # 失败一次就歇 5 分钟，不每个请求都去问
        webapp._bot_name_failed_at = 0.0
        self.bot.get_me_fail = False
        self.assertEqual(c.get("/api/auth/bot").get_json(), {"username": "todo_test_bot"})

    def test_otp_no_bot_token(self):
        webapp.app.config["BOT_TOKEN"] = ""
        self.assertEqual(self.client().post("/api/auth/send-code", json={"tg_account": ALICE}).status_code, 503)

    # --- 白名单管理 -----------------------------------------------------
    def test_admin_accounts(self):
        self.assertEqual(self.client(ALICE).get("/api/admin/accounts").status_code, 403)
        admin = self.client(ADMIN)
        self.assertEqual(admin.get("/api/admin/accounts").status_code, 200)
        self.assertEqual(self.client("444444444").get("/api/bootstrap").status_code, 403)
        admin.post("/api/admin/accounts", json={"id": "444444444", "note": "老婆"})
        self.assertEqual(self.client("444444444").get("/api/bootstrap").status_code, 200)
        self.assertEqual(admin.delete(f"/api/admin/accounts/{ADMIN}").status_code, 400)

    # --- API 令牌（给智能体） --------------------------------------------
    def bearer(self, secret):
        return {"Authorization": f"Bearer {secret}"}

    def test_api_token(self):
        alice = self.client(ALICE)
        r = alice.post("/api/tokens", json={"name": "Claude"})
        self.assertEqual(r.status_code, 200)
        secret, info = r.get_json()["secret"], r.get_json()["token"]
        self.assertTrue(secret.startswith("td_"))
        self.assertEqual((info["name"], info["hint"]), ("Claude", secret[-4:]))
        listed = alice.get("/api/tokens").get_json()["tokens"]
        self.assertEqual([t["id"] for t in listed], [info["id"]])
        self.assertNotIn("secret", listed[0])
        self.assertNotIn(secret, str(listed))

        agent = self.client()
        h = self.bearer(secret)
        r = agent.get("/api/bootstrap", headers=h)
        self.assertEqual((r.status_code, r.get_json()["me"]["id"]), (200, ALICE))
        self.assertIsNotNone(alice.get("/api/tokens").get_json()["tokens"][0]["last_used_at"])
        t = agent.post("/api/tasks", headers=h, json={"title": "智能体加的", "due": "2026-12-01"}).get_json()
        self.assertEqual(agent.get(f"/api/tasks/{t['id']}", headers=h).get_json()["title"], "智能体加的")
        r = agent.patch(f"/api/tasks/{t['id']}", headers=h, json={"completed": True})
        self.assertIsNotNone(r.get_json()["task"]["completed_at"])
        self.assertIn(t["id"], [x["id"] for x in alice.get("/api/bootstrap").get_json()["tasks"]])

        # 只看得到主人自己的
        bob_task = self.client(BOB).post("/api/tasks", json={"title": "bob 的"}).get_json()
        self.assertEqual(agent.get(f"/api/tasks/{bob_task['id']}", headers=h).status_code, 404)
        self.assertEqual(agent.delete(f"/api/tasks/{bob_task['id']}", headers=h).status_code, 404)

        # 令牌进不了：管令牌、白名单、网站更新
        self.assertEqual(agent.get("/api/tokens", headers=h).status_code, 403)
        self.assertEqual(agent.post("/api/tokens", headers=h, json={"name": "x"}).status_code, 403)
        self.assertEqual(agent.delete(f"/api/tokens/{info['id']}", headers=h).status_code, 403)
        # 不是 /api/ 的页面不认令牌
        self.assertEqual(agent.get("/", headers=h).status_code, 302)
        self.assertEqual(agent.get("/api/bootstrap", headers=self.bearer("td_wrong")).status_code, 401)
        self.assertEqual(agent.get("/api/bootstrap", headers=self.bearer("")).status_code, 401)

        # 删了立刻失效；别人删不了
        self.assertEqual(self.client(BOB).delete(f"/api/tokens/{info['id']}").status_code, 404)
        self.assertEqual(alice.delete(f"/api/tokens/{info['id']}").status_code, 200)
        self.assertEqual(agent.get("/api/bootstrap", headers=h).status_code, 401)

    def test_api_token_admin_and_whitelist(self):
        secret = self.client(ADMIN).post("/api/tokens", json={"name": "a"}).get_json()["secret"]
        h = self.bearer(secret)
        self.assertEqual(self.client().get("/api/bootstrap", headers=h).status_code, 200)
        for path in ("/api/admin/accounts", "/api/admin/sync"):
            self.assertEqual(self.client().get(path, headers=h).status_code, 403)
        # 主人被移出名单：令牌跟着失效
        secret = self.client(BOB).post("/api/tokens", json={"name": "b"}).get_json()["secret"]
        self.assertEqual(self.client().get("/api/bootstrap", headers=self.bearer(secret)).status_code, 200)
        set_whitelist(ALICE)
        self.assertEqual(self.client().get("/api/bootstrap", headers=self.bearer(secret)).status_code, 403)

    def test_api_token_limits(self):
        alice = self.client(ALICE)
        self.assertEqual(alice.post("/api/tokens", json={"name": "  "}).status_code, 400)
        for i in range(20):
            self.assertEqual(alice.post("/api/tokens", json={"name": f"t{i}"}).status_code, 200)
        self.assertEqual(alice.post("/api/tokens", json={"name": "多一个"}).status_code, 400)

    def test_api_doc_public(self):
        r = self.client().get("/api.md")
        self.assertEqual(r.status_code, 200)
        self.assertTrue(r.headers["Content-Type"].startswith("text/markdown"))
        self.assertIn("Authorization: Bearer", r.get_data(as_text=True))
        r.close()


    def test_open_and_changes(self):
        alice = self.client(ALICE)
        secret = alice.post("/api/tokens", json={"name": "Claude"}).get_json()["secret"]
        agent, h = self.client(), self.bearer(secret)
        c0 = agent.get("/api/bootstrap", headers=h).get_json()["cursor"]
        t = agent.post("/api/tasks", headers=h, json={"title": "智能体加的"}).get_json()
        self.assertEqual(alice.patch(f"/api/tasks/{t['id']}", json={"important": True}).status_code, 200)
        r = agent.get(f"/api/changes?since={c0}", headers=h).get_json()
        self.assertEqual([(e["action"], e["via"]) for e in r["events"]], [("created", "api:Claude"), ("updated", "web")])
        self.assertTrue(r["tasks"][t["id"]]["important"])
        self.assertEqual(agent.get(f"/api/changes?since={r['cursor']}", headers=h).get_json()["events"], [])
        self.assertEqual(self.client(BOB).get(f"/api/changes?since={c0}").get_json()["events"], [])  # 别人的看不到
        for bad in ("since=abc", "since=-1", "limit=0", "limit=501"):
            self.assertEqual(agent.get(f"/api/changes?{bad}", headers=h).status_code, 400)
        g = agent.get("/api/open", headers=h).get_json()
        self.assertEqual([x["title"] for x in g["groups"]["no_date"]], ["智能体加的"])
        self.assertEqual(g["counts"]["total"], 1)
        self.assertEqual(self.client().get("/api/open").status_code, 401)

    def test_importance(self):
        alice = self.client(ALICE)
        t = alice.post("/api/tasks", json={"title": "交房租", "importance": 2}).get_json()
        self.assertEqual((t["importance"], t["important"]), (2, True))
        r = alice.patch(f"/api/tasks/{t['id']}", json={"importance": 1}).get_json()
        self.assertEqual(r["task"]["importance"], 1)
        for bad in ({"importance": 5}, {"importance": "2"}, {"importance": 2, "important": True}):
            self.assertEqual(alice.patch(f"/api/tasks/{t['id']}", json=bad).status_code, 400, bad)
        self.assertEqual(alice.get("/api/bootstrap").get_json()["tasks"][0]["importance"], 1)

    # --- 网页推送（到点提醒）---------------------------------------------
    def push_sub(self, endpoint="https://fcm.googleapis.com/fcm/send/abc", label="Chrome · Mac"):
        raw = ec.generate_private_key(ec.SECP256R1()).public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)
        return {"endpoint": endpoint, "keys": {"p256dh": webpush.b64u(raw), "auth": webpush.b64u(os.urandom(16))},
                "label": label}

    def test_push_subs(self):
        alice = self.client(ALICE)
        r = alice.get("/api/push").get_json()
        self.assertEqual((len(webpush.unb64u(r["key"])), r["subs"]), (65, []))
        body = self.push_sub()
        s = alice.post("/api/push/subs", json=body).get_json()
        self.assertEqual(s["label"], "Chrome · Mac")
        self.assertEqual(alice.post("/api/push/subs", json={**body, "refresh": True}).get_json()["id"], s["id"])
        self.assertEqual([x["id"] for x in alice.get("/api/push").get_json()["subs"]], [s["id"]])
        for bad in ({**body, "endpoint": "https://127.0.0.1:8768/api/tasks"}, {**body, "endpoint": "http://fcm.googleapis.com/x"},
                    {"endpoint": body["endpoint"]}):
            self.assertEqual(alice.post("/api/push/subs", json=bad).status_code, 400, bad)
        # 打开网页补报：服务端没有的不新建（在别处删了的别加回来）
        other = {**self.push_sub("https://fcm.googleapis.com/fcm/send/zzz"), "refresh": True}
        self.assertEqual(alice.post("/api/push/subs", json=other).get_json(), {"gone": True})
        self.assertEqual(len(alice.get("/api/push").get_json()["subs"]), 1)
        self.assertEqual(self.client(BOB).get("/api/push").get_json()["subs"], [])
        self.assertEqual(self.client(BOB).delete(f"/api/push/subs/{s['id']}").status_code, 404)
        self.assertEqual(alice.delete(f"/api/push/subs/{s['id']}").status_code, 200)
        self.assertEqual(alice.delete(f"/api/push/subs/{s['id']}").status_code, 404)

    def test_push_cookie_only(self):
        alice = self.client(ALICE)
        secret = alice.post("/api/tokens", json={"name": "Claude"}).get_json()["secret"]
        agent, h = self.client(), self.bearer(secret)
        self.assertEqual(agent.get("/api/push", headers=h).status_code, 403)
        self.assertEqual(agent.post("/api/push/subs", headers=h, json=self.push_sub()).status_code, 403)
        self.assertEqual(agent.post("/api/push/test", headers=h, json={"id": "x"}).status_code, 403)
        self.assertEqual(self.client().get("/api/push").status_code, 401)

    def test_push_test(self):
        alice = self.client(ALICE)
        s = alice.post("/api/push/subs", json=self.push_sub()).get_json()
        with mock.patch("webpush.send", return_value=(201, None)) as send:
            self.assertEqual(alice.post("/api/push/test", json={"id": s["id"]}).get_json(), {"ok": True})
        self.assertEqual(send.call_args.kwargs["timeout"], webpush.TEST_TIMEOUT)
        self.assertIsNotNone(alice.get("/api/push").get_json()["subs"][0]["last_ok_at"])
        with mock.patch("webpush.send", return_value=(403, "推送服务回 403：x")):
            r = alice.post("/api/push/test", json={"id": s["id"]})
        self.assertEqual((r.status_code, r.get_json()["error"]), (502, "推送服务回 403：x"))
        self.assertEqual(alice.get("/api/push").get_json()["subs"][0]["last_error"], "推送服务回 403：x")
        self.assertEqual(self.client(BOB).post("/api/push/test", json={"id": s["id"]}).status_code, 404)
        self.assertEqual(alice.post("/api/push/test", json={"id": ["x"]}).status_code, 404)
        with mock.patch("webpush.send", return_value=(410, "推送服务回 410：gone")):
            self.assertEqual(alice.post("/api/push/test", json={"id": s["id"]}).status_code, 410)
        self.assertEqual(alice.get("/api/push").get_json()["subs"], [])

    def test_sw_public(self):
        """sw.js 不用登录（浏览器后台查更新不一定带 cookie），不缓存。"""
        r = self.client().get("/sw.js")
        self.assertEqual(r.status_code, 200)
        self.assertIn("javascript", r.headers["Content-Type"])
        self.assertEqual(r.headers["Cache-Control"], "no-cache")
        r.close()

    def test_api_doc_uses_visited_address(self):
        r = self.client().get("/api.md", base_url="https://friend.example")
        text = r.get_data(as_text=True)
        self.assertIn("地址：`https://friend.example`", text)
        self.assertIn("curl -s https://friend.example/api/bootstrap", text)
        self.assertNotIn("{{base}}", text)
        self.assertNotIn("todo.example.com", text)

    def test_api_doc_says_dont_remind(self):
        """给智能体的说明：提醒归待办自己弹，别再提醒。"""
        r = self.client().get("/api.md")
        text = r.get_data(as_text=True)
        r.close()
        self.assertIn("不要再按 `remind_at` / `follow_up` 给用户发提醒", text)
        self.assertNotIn("由你（智能体）提醒", text)


if __name__ == "__main__":
    unittest.main()
