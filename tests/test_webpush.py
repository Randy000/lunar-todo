"""网页推送（webpush.py + store 的「网页推送」一节）：加密核对 RFC 8291、VAPID 签名、订阅校验、该推哪一次（照安卓 RemindTest）。"""

from tests import helpers  # noqa: F401  先于 config / store

import json
import os
import stat
import struct
import tempfile
import time
import unittest
from datetime import date
from pathlib import Path
from unittest import mock
from urllib.parse import urlsplit

import jwt
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from urllib3.util import parse_url

import config
import store
import webpush
from tests.helpers import ALICE, BOB, TMP, ts

FCM = "https://fcm.googleapis.com/fcm/send/abc123:APA91b"


def receiver():
    """假浏览器：(私钥, p256dh, auth)。"""
    k = ec.generate_private_key(ec.SECP256R1())
    raw = k.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    return k, webpush.b64u(raw), webpush.b64u(os.urandom(16))


def decrypt(body, ua_private, auth):
    """浏览器那边怎么解（RFC 8291 / 8188），用来核对推出去的东西。"""
    salt, rs, idlen = body[:16], struct.unpack(">I", body[16:20])[0], body[20]
    as_public = body[21:21 + idlen]
    ct = body[21 + idlen:]
    assert rs == 4096 and len(ct) <= rs
    ua_public = ua_private.public_key().public_bytes(serialization.Encoding.X962,
                                                     serialization.PublicFormat.UncompressedPoint)
    ecdh = ua_private.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), as_public))
    hk = lambda salt_, ikm, info, n: HKDF(hashes.SHA256(), n, salt_, info).derive(ikm)  # noqa: E731
    ikm = hk(webpush.unb64u(auth), ecdh, b"WebPush: info\x00" + ua_public + as_public, 32)
    plain = AESGCM(hk(salt, ikm, b"Content-Encoding: aes128gcm\x00", 16)).decrypt(
        hk(salt, ikm, b"Content-Encoding: nonce\x00", 12), ct, None)
    assert plain.endswith(b"\x02")
    return plain[:-1]


class CryptoTest(unittest.TestCase):
    def test_rfc8291_appendix_a(self):
        """RFC 8291 第 5 节 / 附录 A 的例子，逐字节一样。"""
        sender = ec.derive_private_key(int.from_bytes(webpush.unb64u("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"), "big"),
                                       ec.SECP256R1())
        out = webpush.encrypt(b"When I grow up, I want to be a watermelon",
                              "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4",
                              "BTBZMqHH6r4Tts7J_aSIgg", sender=sender, salt=webpush.unb64u("DGv6ra1nlYgDCS1FRnbzlw"))
        self.assertEqual(webpush.b64u(out),
                         "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml"
                         "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT"
                         "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN")

    def test_round_trip(self):
        k, p256dh, auth = receiver()
        msg = json.dumps({"title": "交电费 ✓", "body": "今天截止"}, ensure_ascii=False).encode()
        a, b = webpush.encrypt(msg, p256dh, auth), webpush.encrypt(msg, p256dh, auth)
        self.assertNotEqual(a, b)  # 每条现生成临时钥匙和 salt
        self.assertEqual(decrypt(a, k, auth), msg)
        self.assertEqual(decrypt(b, k, auth), msg)

    def test_vapid(self):
        h = webpush.vapid_header(FCM, now=1797296400)
        t, k = h.removeprefix("vapid t=").split(", k=")
        self.assertEqual(k, webpush.public_key())
        pub = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), webpush.unb64u(k))
        claims = jwt.decode(t, pub, algorithms=["ES256"], audience="https://fcm.googleapis.com",
                            options={"verify_exp": False})
        self.assertEqual(claims, {"aud": "https://fcm.googleapis.com", "exp": 1797296400 + 12 * 3600,
                                  "sub": config.VAPID_SUB})
        self.assertEqual(jwt.get_unverified_header(t), {"alg": "ES256", "typ": "JWT"})

    def test_key_file(self):
        d = Path(tempfile.mkdtemp(dir=TMP))
        k1 = webpush._load_or_create(d / "vapid.pem")
        self.assertEqual(stat.S_IMODE((d / "vapid.pem").stat().st_mode), 0o600)
        k2 = webpush._load_or_create(d / "vapid.pem")
        self.assertEqual(webpush._raw_public(k1), webpush._raw_public(k2))
        self.assertEqual([p.name for p in d.iterdir()], ["vapid.pem"])  # 没留下 .tmp

    def test_key_file_race(self):
        """网站和机器人同时头一次用：后到的用先到的那份。"""
        d = Path(tempfile.mkdtemp(dir=TMP))
        first = webpush._load_or_create(d / "first.pem")
        real_link = os.link

        def other_process_won(src, dst):
            Path(dst).write_bytes((d / "first.pem").read_bytes())
            return real_link(src, dst)

        with mock.patch("os.link", other_process_won):
            got = webpush._load_or_create(d / "vapid.pem")
        self.assertEqual(webpush._raw_public(got), webpush._raw_public(first))
        self.assertEqual(sorted(p.name for p in d.iterdir()), ["first.pem", "vapid.pem"])


class CheckSubTest(unittest.TestCase):
    def setUp(self):
        _, self.p256dh, self.auth = receiver()

    def sub(self, endpoint=FCM, **keys):
        return {"endpoint": endpoint, "keys": {"p256dh": self.p256dh, "auth": self.auth, **keys}}

    def test_known_services(self):
        for ep in (FCM, "https://updates.push.services.mozilla.com/wpush/v2/gAAAA",
                   "https://web.push.apple.com/QGuQyavXutnMWS", "https://wns2-par02p.notify.windows.com/w/?token=BQYA",
                   "https://fcm.googleapis.com:443/fcm/send/x"):
            self.assertEqual(webpush.check_sub(self.sub(ep)), (ep, self.p256dh, self.auth))
            # 放进来的地址，真发的时候（requests → urllib3）连的就是这边认的那台
            self.assertEqual(parse_url(ep).host, urlsplit(ep).hostname)
        self.assertEqual(webpush.check_sub(self.sub(p256dh=self.p256dh + "=", auth=self.auth + "=="))[1:],
                         (self.p256dh, self.auth))

    def test_rejects(self):
        bad_point = webpush.b64u(b"\x04" + b"\x01" * 64)
        for data in (None, [], {}, {"endpoint": FCM}, self.sub("http://fcm.googleapis.com/fcm/send/x"),
                     self.sub("https://127.0.0.1/x"), self.sub("https://evil.example/x"),
                     self.sub("https://fcm.googleapis.com.evil.example/x"), self.sub("https://evilgoogleapis.com/x"),
                     self.sub("https://fcm.googleapis.com:8443/x"), self.sub("https://u:p@fcm.googleapis.com/x"),
                     self.sub("https://fcm.googleapis.com:99999/x"), self.sub(FCM + "x" * 2100), self.sub(""),
                     # 反斜杠：urlsplit 看是 googleapis.com，requests 连的是前面那台（2026-12-18 Neon 审出来）
                     self.sub("https://evil.example\\.googleapis.com/x"), self.sub("https://127.0.0.1\\.googleapis.com/x"),
                     self.sub("https://fcm.googleapis.com/fcm\\send/x"), self.sub("https://fcm.googleapis.com/fcm send/x"),
                     self.sub("https://fcm.googleapis.com/fcm/send/中"), self.sub("https://evil.example%5c.googleapis.com/x"),
                     self.sub(p256dh=bad_point), self.sub(p256dh=self.p256dh[:-4]), self.sub(p256dh="a+b/"),
                     self.sub(auth=webpush.b64u(b"x" * 15)), self.sub(auth=None), self.sub(p256dh=123)):
            with self.subTest(data=str(data)[:80]), self.assertRaises(store.Invalid):
                webpush.check_sub(data)


class PayloadTest(unittest.TestCase):
    def test_rel_day(self):
        today = date(2026, 12, 18)
        self.assertEqual([webpush.rel_day(date(2026, 12, d), today) for d in (17, 18, 19, 20)],
                         ["昨天", "今天", "明天", "12月20日 周日"])
        self.assertEqual(webpush.rel_day(date(2027, 1, 3), today), "2027年1月3日")


class PushBase(unittest.TestCase):
    """库里一个 ALICE，08:00 开了提醒的浏览器（订阅不真推，tick 用假的 post）。"""

    def setUp(self):
        self.conn = store.connect(TMP / f"push-{type(self).__name__}-{self._testMethodName}.db")
        store.ensure_user(self.conn, ALICE, ts("2026-12-15 07:00"))
        self.key, self.p256dh, self.auth = receiver()
        self.sub = self.subscribe(ALICE, FCM, ts("2026-12-15 08:00"))

    def tearDown(self):
        self.conn.close()

    def subscribe(self, uid, endpoint, at, label="Chrome · Mac"):
        return store.save_push_sub(self.conn, uid, endpoint, self.p256dh, self.auth, label, now=at)

    def task(self, remind, made="2026-12-15 08:30", uid=ALICE, **kw):
        kw.setdefault("title", "交电费")
        return store.create_task(self.conn, uid, {"remind_at": remind, **kw}, ts(made))

    def due(self, now):
        return [(r["task"]["title"], r["slot"], r["follow"]) for r in store.push_due(self.conn, ts(now))]

    def push(self, title, slot, at):
        tid = next(r["id"] for r in self.conn.execute("SELECT id FROM tasks WHERE title = ?", (title,)))
        store.mark_pushed(self.conn, tid, slot, ts(at))


class DueTest(PushBase):
    """该推哪一次：跟安卓 app 的 RemindTest 一条条对着写。"""

    def test_once_at_the_minute(self):
        self.task("2026-12-15T09:00")
        self.assertEqual(store.push_due(self.conn, ts("2026-12-15 09:00") - 1), [])
        self.assertEqual(self.due("2026-12-15 09:00"), [("交电费", "2026-12-15T09:00", False)])
        self.push("交电费", "2026-12-15T09:00", "2026-12-15 09:00")
        self.assertEqual(self.due("2026-12-15 09:01"), [])

    def test_later_time_pushes_again(self):
        """「10 分钟后」：改了时间就再推。"""
        t = self.task("2026-12-15T09:00")
        self.push("交电费", "2026-12-15T09:00", "2026-12-15 09:00")
        store.patch_task(self.conn, ALICE, t["id"], {"remind_at": "2026-12-15T09:10"}, ts("2026-12-15 09:01"))
        self.assertEqual(self.due("2026-12-15 09:10"), [("交电费", "2026-12-15T09:10", False)])

    def test_skips_done_old_and_already_past(self):
        done = self.task("2026-12-15T09:00", title="完成了")
        store.patch_task(self.conn, ALICE, done["id"], {"completed": True}, ts("2026-12-15 08:40"))
        self.task(None, title="没提醒")
        self.task("2026-12-15T09:00", made="2026-12-15 09:30", title="设的时候就过了点")
        self.task("2026-12-15T07:59", made="2026-12-15 07:30", title="开提醒以前的")
        self.assertEqual(self.due("2026-12-15 12:00"), [])

    def test_late_at_most_a_day(self):
        """机器人停了两天：24 小时以前的不补。"""
        self.task("2026-12-15T09:00", title="前天")
        self.task("2026-12-16T15:00", title="昨天下午")
        self.assertEqual(self.due("2026-12-17 10:00"), [("昨天下午", "2026-12-16T15:00", False)])

    def test_follow_ups_latest_only(self):
        """跟进：攒了几次只推最近的那次。"""
        self.task("2026-12-15T09:00", follow_up={"every": 60, "times": 2})
        self.assertEqual(self.due("2026-12-15 10:30"), [("交电费", "2026-12-15T10:00", True)])
        self.assertEqual(store.push_next_at(self.conn, ts("2026-12-15 10:30")), ts("2026-12-15 11:00"))
        self.push("交电费", "2026-12-15T10:00", "2026-12-15 10:30")
        self.assertEqual(self.due("2026-12-15 11:00"), [("交电费", "2026-12-15T11:00", True)])
        self.push("交电费", "2026-12-15T11:00", "2026-12-15 11:00")
        self.assertIsNone(store.push_next_at(self.conn, ts("2026-12-15 11:00")))

    def test_next_at_nearest(self):
        for title, at in (("a", "2026-12-20T09:00"), ("b", "2026-12-16T09:00"), ("c", "2026-12-14T09:00")):
            self.task(at, made="2026-12-13 08:00", title=title)
        self.assertEqual(store.push_next_at(self.conn, ts("2026-12-15 08:00")), ts("2026-12-16 09:00"))

    def test_account_zone(self):
        """服务器时区是伦敦，账号时区是上海：按账号的时区推（同安卓 usesAccountZone）。"""
        self.task("2026-12-15T09:00")
        self.assertEqual(store.push_next_at(self.conn, 0), 1797296400)

    def test_undo_does_not_push_again(self):
        """推过 → 完成 → 撤销：别再推一遍。满一天的才清掉，那时候反正也不补了。"""
        t = self.task("2026-12-15T09:00")
        self.push("交电费", "2026-12-15T09:00", "2026-12-15 09:00")
        store.patch_task(self.conn, ALICE, t["id"], {"completed": True}, ts("2026-12-15 09:02"))
        store.patch_task(self.conn, ALICE, t["id"], {"completed": False}, ts("2026-12-15 09:04"))
        self.assertEqual(self.due("2026-12-15 09:05"), [])
        for later in ("2026-12-16 08:59", "2026-12-16 09:00", "2026-12-16 09:01"):
            store.prune_pushed(self.conn, ts(later))
            self.assertEqual(self.due(later), [], later)

    def test_past_follow_ups_stay_quiet(self):
        """设的时候提醒就过了点：过了的跟进也不补，从服务端算的 next 那次推起。"""
        self.task("2026-12-15T09:00", made="2026-12-15 10:15", follow_up={"every": 30, "times": 3})
        self.assertEqual(self.due("2026-12-15 10:15"), [])
        self.assertEqual(self.due("2026-12-15 10:30"), [("交电费", "2026-12-15T10:30", True)])
        self.assertEqual(store.push_next_at(self.conn, ts("2026-12-15 10:15")), ts("2026-12-15 10:30"))
        self.task("2026-12-15T09:00", made="2026-12-15 11:00", follow_up={"every": 30, "times": 3}, title="都过了")
        self.assertEqual([x for x in self.due("2026-12-15 11:00") if x[0] == "都过了"], [])

    def test_only_owners_with_browsers(self):
        """没开提醒的人不推；推给的是任务主人自己的、那个时刻以前就开了的浏览器。"""
        store.ensure_user(self.conn, BOB, ts("2026-12-15 07:00"))
        self.task("2026-12-15T09:00", uid=BOB, title="Bob 的")
        self.task("2026-12-15T09:00", title="Alice 的")
        late = self.subscribe(ALICE, FCM + "2", ts("2026-12-15 09:30"), label="后开的")
        rings = store.push_due(self.conn, ts("2026-12-15 10:00"))
        self.assertEqual([(r["task"]["title"], [s["id"] for s in r["subs"]]) for r in rings], [("Alice 的", [self.sub["id"]])])
        self.assertNotEqual(late["id"], self.sub["id"])
        bob = self.subscribe(BOB, "https://updates.push.services.mozilla.com/wpush/v2/b", ts("2026-12-15 08:00"))
        rings = store.push_due(self.conn, ts("2026-12-15 10:00"))
        self.assertEqual(sorted((r["task"]["title"], tuple(s["id"] for s in r["subs"])) for r in rings),
                         [("Alice 的", (self.sub["id"],)), ("Bob 的", (bob["id"],))])

    def test_reminded_untouched(self):
        """⚠️ 推送不动 reminded / follow_*：安卓 app 靠 reminded 认「设的时候就过了点」。"""
        t = self.task("2026-12-15T09:00", follow_up={"every": 60, "times": 1})
        webpush.tick(self.conn, ts("2026-12-15 09:00"), post=lambda *a: (201, None))
        after = store.get_task(self.conn, ALICE, t["id"])
        self.assertEqual((after["reminded"], after["follow_up"], after["updated_at"]),
                         (t["reminded"], t["follow_up"], t["updated_at"]))
        self.assertEqual(store.changes_since(self.conn, ALICE, None, 100)["events"][-1]["action"], "created")


class SubsTest(PushBase):
    def test_save_list_delete(self):
        self.assertEqual(store.list_push_subs(self.conn, ALICE), [self.sub])
        again = store.save_push_sub(self.conn, ALICE, FCM, self.p256dh, self.auth, "  Chrome\n· Mac 新 ", now=ts("2026-12-16 08:00"))
        self.assertEqual((again["id"], again["created_at"], again["label"]), (self.sub["id"], self.sub["created_at"], "Chrome · Mac 新"))
        refreshed = store.save_push_sub(self.conn, ALICE, FCM, self.p256dh, self.auth, "", refresh=True)
        self.assertEqual((refreshed["id"], refreshed["label"]), (self.sub["id"], "Chrome · Mac 新"))  # 空的不覆盖
        with self.assertRaises(store.NotFound):
            store.delete_push_sub(self.conn, BOB, self.sub["id"])
        store.delete_push_sub(self.conn, ALICE, self.sub["id"])
        self.assertEqual(store.list_push_subs(self.conn, ALICE), [])
        with self.assertRaises(store.NotFound):
            store.delete_push_sub(self.conn, ALICE, self.sub["id"])

    def test_refresh_does_not_bring_back(self):
        """在别处删了：打开网页补报时不加回来。"""
        store.delete_push_sub(self.conn, ALICE, self.sub["id"])
        self.assertIsNone(store.save_push_sub(self.conn, ALICE, FCM, self.p256dh, self.auth, "x", refresh=True))
        self.assertEqual(store.list_push_subs(self.conn, ALICE), [])

    def test_other_person_logs_in(self):
        """换了人登录：上一个人那份删掉（他的提醒别推到这里）；新的人自己开，从开的时候算起。"""
        store.ensure_user(self.conn, BOB)
        self.assertIsNone(store.save_push_sub(self.conn, BOB, FCM, self.p256dh, self.auth, "x", refresh=True))
        self.assertEqual(store.list_push_subs(self.conn, ALICE), [])
        self.assertEqual(store.list_push_subs(self.conn, BOB), [])
        bob = store.save_push_sub(self.conn, BOB, FCM, self.p256dh, self.auth, "x", now=ts("2026-12-16 08:00"))
        self.assertEqual(bob["created_at"], ts("2026-12-16 08:00"))
        self.assertEqual([s["id"] for s in store.list_push_subs(self.conn, BOB)], [bob["id"]])

    def test_limit(self):
        for i in range(store.PUSH_SUBS_PER_USER - 1):
            self.subscribe(ALICE, f"{FCM}-{i}", ts("2026-12-15 08:00"))
        with self.assertRaises(store.Invalid):
            self.subscribe(ALICE, f"{FCM}-x", ts("2026-12-15 08:00"))
        self.subscribe(ALICE, FCM, ts("2026-12-15 08:00"))  # 已有的照样能补报

    def test_result(self):
        store.push_result(self.conn, self.sub["id"], "推送服务回 403：x", ts("2026-12-15 09:00"))
        s = store.list_push_subs(self.conn, ALICE)[0]
        self.assertEqual((s["last_ok_at"], s["last_error"]), (None, "推送服务回 403：x"))
        store.push_result(self.conn, self.sub["id"], None, ts("2026-12-15 09:01"))
        s = store.list_push_subs(self.conn, ALICE)[0]
        self.assertEqual((s["last_ok_at"], s["last_error"]), (ts("2026-12-15 09:01"), None))


class Resp:
    def __init__(self, status, text=""):
        self.status_code, self.text = status, text


class SendTest(PushBase):
    def test_send(self):
        sub = store.get_push_sub(self.conn, ALICE, self.sub["id"])
        with mock.patch("requests.post", return_value=Resp(201)) as post:
            self.assertEqual(webpush.send(sub, {"title": "试一条"}, ttl=60), (201, None))
        (url,), kw = post.call_args
        self.assertEqual(url, FCM)
        self.assertFalse(kw["allow_redirects"])
        h = kw["headers"]
        self.assertEqual((h["TTL"], h["Urgency"], h["Content-Encoding"]), ("60", "high", "aes128gcm"))
        self.assertTrue(h["Authorization"].startswith("vapid t="))
        self.assertEqual(json.loads(decrypt(kw["data"], self.key, self.auth)), {"title": "试一条"})

    def test_errors(self):
        sub = store.get_push_sub(self.conn, ALICE, self.sub["id"])
        with mock.patch("requests.post", return_value=Resp(410, "push subscription has\n unsubscribed")):
            self.assertEqual(webpush.send(sub, {}, ttl=60), (410, "推送服务回 410：push subscription has unsubscribed"))
        import requests
        with mock.patch("requests.post", side_effect=requests.ConnectionError("x")):
            self.assertEqual(webpush.send(sub, {}, ttl=60), (0, "连不上推送服务（ConnectionError）"))


class TickTest(PushBase):
    def setUp(self):
        super().setUp()
        self.sent, self.logs = [], []
        self.answer = (201, None)

    def post(self, sub, data, ttl):
        self.sent.append((sub["id"], data, ttl))
        return self.answer

    def tick(self, now):
        return webpush.tick(self.conn, ts(now), post=self.post, log=self.logs.append)

    def test_push_and_next(self):
        store.ensure_user(self.conn, ALICE)
        lid = store.create_list(self.conn, ALICE, {"name": "家里"}, ts("2026-12-15 08:00"))["id"]
        self.task("2026-12-15T09:00", list_id=lid, due="2026-12-15", importance=2,
                  repeat={"freq": "week", "weekdays": [2]}, follow_up={"every": 30, "times": 1})
        self.assertEqual(self.tick("2026-12-15 08:59"), ts("2026-12-15 09:00"))
        self.assertEqual(self.sent, [])
        self.assertEqual(self.tick("2026-12-15 09:00"), ts("2026-12-15 09:30"))
        (sid, data, ttl), = self.sent
        tid = data.pop("id")
        self.assertEqual((sid, ttl), (self.sub["id"], 24 * 3600))
        self.assertEqual(data, {"title": "紧急：交电费", "body": "今天截止 · 家里 · 每周二",
                                "at": ts("2026-12-15 09:00"), "tz": "Asia/Shanghai"})
        self.assertEqual(self.tick("2026-12-15 09:00"), ts("2026-12-15 09:30"))  # 推过的不再推
        self.assertEqual(len(self.sent), 1)
        self.assertIsNone(self.tick("2026-12-15 09:40"))  # 晚了 10 分钟的跟进照推，TTL 跟着少
        self.assertEqual((self.sent[-1][1]["body"], self.sent[-1][1]["id"], self.sent[-1][2]),
                         ("跟进 · 今天截止 · 家里 · 每周二", tid, 24 * 3600 - 600))
        self.assertEqual(store.list_push_subs(self.conn, ALICE)[0]["last_ok_at"], ts("2026-12-15 09:40"))

    def test_removed_from_whitelist(self):
        """被移出名单的人：到点不推，也不叫醒机器人（下一次推送只算还在名单里的）；放回名单接着推。"""
        self.subscribe(BOB, FCM + "bob", ts("2026-12-15 08:00"))
        self.task("2026-12-15T09:00")
        self.task("2026-12-15T09:10", uid=BOB, title="鲍勃的")
        only_alice = lambda uid: uid == ALICE  # noqa: E731
        self.assertEqual(webpush.tick(self.conn, ts("2026-12-15 08:59"), post=self.post, allowed=only_alice),
                         ts("2026-12-15 09:00"))
        self.assertIsNone(webpush.tick(self.conn, ts("2026-12-15 09:10"), post=self.post, allowed=only_alice))
        self.assertEqual([d["title"] for _, d, _ in self.sent], ["交电费"])
        webpush.tick(self.conn, ts("2026-12-15 09:11"), post=self.post)
        self.assertEqual([d["title"] for _, d, _ in self.sent], ["交电费", "鲍勃的"])

    def test_default_list_and_long_title(self):
        self.task("2026-12-15T09:00", title="长" * 200)
        self.tick("2026-12-15 09:00")
        data = self.sent[0][1]
        self.assertEqual((len(data["title"]), data["title"][-1], data["body"]), (webpush.TITLE_MAX, "…", "任务"))

    def test_gone_and_error(self):
        other = self.subscribe(ALICE, FCM + "2", ts("2026-12-15 08:01"))  # 晚一分钟开：推的顺序定下来
        self.task("2026-12-15T09:00")
        answers = iter([(410, "推送服务回 410：gone"), (403, "推送服务回 403：bad jwt")])
        self.answer = None
        with mock.patch.object(self, "post", lambda sub, data, ttl: next(answers)):
            self.tick("2026-12-15 09:00")
        left = store.list_push_subs(self.conn, ALICE)
        self.assertEqual([(s["id"], s["last_error"]) for s in left], [(other["id"], "推送服务回 403：bad jwt")])
        self.assertEqual(self.due("2026-12-15 09:01"), [])  # 推失败也算推过：不每圈重来

    def test_one_bad_task_does_not_block(self):
        self.task("2026-12-15T09:00", title="坏的")
        self.task("2026-12-15T09:00", title="好的")
        calls = []

        def post(sub, data, ttl):
            calls.append(data["title"])
            if data["title"] == "坏的":
                raise RuntimeError("boom")
            return 201, None

        logs = []
        webpush.tick(self.conn, ts("2026-12-15 09:00"), post=post, log=logs.append)
        self.assertEqual(sorted(calls), ["坏的", "好的"])
        self.assertEqual(len(logs), 1)
        self.assertNotIn("坏的", logs[0])  # 日志不写任务标题
        self.assertEqual(self.due("2026-12-15 09:01"), [])

    def test_log_has_no_titles(self):
        self.task("2026-12-15T09:00", title="看牙医")
        self.answer = (403, "推送服务回 403：x")
        logs = []
        webpush.tick(self.conn, ts("2026-12-15 09:00"), post=self.post, log=logs.append)
        self.assertTrue(logs and all("看牙医" not in x for x in logs))


if __name__ == "__main__":
    unittest.main()
