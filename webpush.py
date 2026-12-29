"""网页推送（Web Push）：到点提醒弹在浏览器上。

2026-12-18 用户定：智能体不再提醒，到点提醒靠安卓 app（手机本地响）+ 网页（这里）。
- 谁推：机器人进程（bot.py）每圈调 tick()。该推哪条、哪一次在 store.push_due（照抄安卓 app 的规矩）。
- 加密 RFC 8291（aes128gcm），身份 VAPID（RFC 8292，ES256 签的 JWT）。只用 cryptography + PyJWT，
  没用 pywebpush（要拖进 aiohttp 一大串）。tests/test_webpush.py 拿 RFC 8291 附录 A 的数逐字节核对。
- VAPID 钥匙：config.VAPID_KEY（数据目录里），第一次用时生成（0600），网站、机器人两个进程读同一份。
  ⚠️ 丢了 / 换了 = 所有浏览器的订阅作废（推送服务回 403），网页打开时发现钥匙对不上会自己重订。
- 推送地址只认几家推送服务（PUSH_HOSTS）：服务器会往订阅里的地址发 POST，不能让人填内网地址。
- 推过去的（sw.js 读）：{title, body, id, at（提醒时刻 UTC 秒）, tz}；id 空 = 设置里的「试一条」。
"""

import base64
import json
import os
import re
import struct
import threading
import time
from datetime import date
from pathlib import Path
from urllib.parse import urlsplit

# ⚠️ cryptography 必须在 jwt 前面 import。机器人比 start.sh 先起来、cryptography 还没装时，import 停在这里，jwt 还没进
# sys.modules；先 import jwt 的话 PyJWT 当场记住「没有 cryptography」（ES256 不能用），装好以后 bot.push 下一圈 import
# 进来的还是那份，每次到点都签不出来、算推过了，直到机器人重启（2026-12-18 Neon 审出来，tests/test_bot.py 有一条测它）
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
import jwt
import requests

import config
import repeat as rp
import store

# Chrome / 新 Edge / 安卓（FCM）、Firefox、Safari 和 iPhone 主屏幕上的网页、Windows 上的老 Edge（WNS）
PUSH_HOSTS = ("googleapis.com", "push.services.mozilla.com", "push.apple.com", "notify.windows.com")
ENDPOINT_MAX = 2048
RECORD_SIZE = 4096
TITLE_MAX = 120      # 通知标题截到这么长：一条推送整个不能过 4 KB
JWT_TTL = 12 * 3600  # VAPID 的 exp 最多 24 小时
TIMEOUT = 10         # 秒：机器人那边一次推送最多等多久
TEST_TIMEOUT = 5     # 网页上点「试一条」：网站只有一个 worker，别卡太久

_B64U_RE = re.compile(r"^[A-Za-z0-9_-]+={0,2}$")
# 推送地址只许可见 ASCII、不许反斜杠：urlsplit 不把「\」当主机名的结尾，requests（urllib3）当，
# https://evil.example\.googleapis.com/ 这边看是 googleapis.com，真发出去连的是 evil.example
_ENDPOINT_RE = re.compile(r"[!-\[\]-~]+")
_HOST_RE = re.compile(r"[a-z0-9-]+(?:\.[a-z0-9-]+)+")


def b64u(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode()


def unb64u(s):
    if not isinstance(s, str) or not _B64U_RE.fullmatch(s):
        raise ValueError("不是 base64url")
    s = s.rstrip("=")
    return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))


# ---------------------------------------------------------------------------
# VAPID 钥匙
# ---------------------------------------------------------------------------

_key = None
_key_lock = threading.Lock()


def private_key():
    global _key
    if _key is None:
        with _key_lock:
            if _key is None:
                _key = _load_or_create(Path(config.VAPID_KEY))
    return _key


def _load_or_create(path):
    try:
        return serialization.load_pem_private_key(path.read_bytes(), None)
    except FileNotFoundError:
        pass
    path.parent.mkdir(parents=True, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    pem = key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
    tmp = path.with_name(f"{path.name}.{os.getpid()}.tmp")
    with os.fdopen(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "wb") as f:
        f.write(pem)
    try:
        os.link(tmp, path)  # 写完整了才露面；网站和机器人同时头一次用：后到的那个用先到的那份
    except FileExistsError:
        key = serialization.load_pem_private_key(path.read_bytes(), None)
    finally:
        tmp.unlink(missing_ok=True)
    return key


def _raw_public(key):
    return key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)


def public_key():
    """给浏览器订阅用的 applicationServerKey（base64url，65 字节的未压缩点）。"""
    return b64u(_raw_public(private_key()))


def vapid_header(endpoint, now=None):
    host = urlsplit(endpoint).hostname
    claims = {"aud": f"https://{host}", "exp": int(now or time.time()) + JWT_TTL, "sub": config.VAPID_SUB}
    return f"vapid t={jwt.encode(claims, private_key(), algorithm='ES256')}, k={public_key()}"


# ---------------------------------------------------------------------------
# 订阅、加密、发送
# ---------------------------------------------------------------------------

def check_sub(data):
    """浏览器 PushSubscription.toJSON() 那样的 {endpoint, keys: {p256dh, auth}} → (endpoint, p256dh, auth)。"""
    if not isinstance(data, dict):
        raise store.Invalid("格式不对")
    endpoint = data.get("endpoint")
    keys = data.get("keys") if isinstance(data.get("keys"), dict) else {}
    if not isinstance(endpoint, str) or len(endpoint) > ENDPOINT_MAX or not _ENDPOINT_RE.fullmatch(endpoint):
        raise store.Invalid("推送地址不对")
    try:
        u = urlsplit(endpoint)
        port = u.port
    except ValueError:
        raise store.Invalid("推送地址不对") from None
    host = (u.hostname or "").lower()
    if (u.scheme != "https" or u.username is not None or u.password is not None or port not in (None, 443)
            or not _HOST_RE.fullmatch(host) or not any(host == h or host.endswith("." + h) for h in PUSH_HOSTS)):
        raise store.Invalid(f"不认识这个推送服务（{host or '没有主机名'}），换 Chrome / Edge / Firefox / Safari 试试")
    try:
        raw = unb64u(keys.get("p256dh"))
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), raw)  # 不在 P-256 上的点直接拒（RFC 8291 第 7 节）
        if len(raw) != 65 or len(unb64u(keys.get("auth"))) != 16:
            raise ValueError
    except ValueError:
        raise store.Invalid("推送订阅的钥匙不对") from None
    return endpoint, keys["p256dh"].rstrip("="), keys["auth"].rstrip("=")


def _hkdf(salt, ikm, info, length):
    return HKDF(hashes.SHA256(), length, salt, info).derive(ikm)


def encrypt(plaintext, p256dh, auth, sender=None, salt=None):
    """RFC 8291：一条记录、不加填充。sender（临时钥匙）/ salt 只给测试用来核对 RFC 附录 A，平时每条现生成。"""
    ua_public, auth_secret = unb64u(p256dh), unb64u(auth)
    sender = sender or ec.generate_private_key(ec.SECP256R1())
    as_public = _raw_public(sender)
    ecdh = sender.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), ua_public))
    ikm = _hkdf(auth_secret, ecdh, b"WebPush: info\x00" + ua_public + as_public, 32)
    salt = salt or os.urandom(16)
    cek = _hkdf(salt, ikm, b"Content-Encoding: aes128gcm\x00", 16)
    nonce = _hkdf(salt, ikm, b"Content-Encoding: nonce\x00", 12)
    body = AESGCM(cek).encrypt(nonce, plaintext + b"\x02", None)  # 0x02 = 最后一条记录
    return salt + struct.pack(">IB", RECORD_SIZE, len(as_public)) + as_public + body


def send(sub, payload, ttl, timeout=TIMEOUT):
    """推一条（sub 要有 endpoint / p256dh / auth）。回 (HTTP 状态码, 出错说明 或 None)；连不上状态码是 0。
    404 / 410 = 这个订阅没了，调用的那边删掉它。"""
    body = encrypt(json.dumps(payload, ensure_ascii=False).encode(), sub["p256dh"], sub["auth"])
    headers = {"TTL": str(int(ttl)), "Urgency": "high", "Content-Encoding": "aes128gcm",
               "Content-Type": "application/octet-stream", "Authorization": vapid_header(sub["endpoint"])}
    try:
        r = requests.post(sub["endpoint"], data=body, headers=headers, timeout=timeout, allow_redirects=False)
    except requests.RequestException as exc:
        return 0, f"连不上推送服务（{type(exc).__name__}）"
    if 200 <= r.status_code < 300:
        return r.status_code, None
    return r.status_code, f"推送服务回 {r.status_code}：{' '.join((r.text or '').split())[:150]}"


# ---------------------------------------------------------------------------
# 到点推（机器人进程）
# ---------------------------------------------------------------------------

WD = "一二三四五六日"


def rel_day(d, today):
    """「今天」「明天」「12月20日 周日」「2027年1月3日」：照抄安卓 core/Dates.kt 的 relDay。"""
    n = (d - today).days
    if n in (-1, 0, 1):
        return ("昨天", "今天", "明天")[n + 1]
    if d.year != today.year:
        return f"{d.year}年{d.month}月{d.day}日"
    return f"{d.month}月{d.day}日 周{WD[d.weekday()]}"


def payload(ring, today):
    """通知长什么样，照安卓 app：标题（紧急的前面加「紧急：」），下面一行「跟进 · 今天截止 · 清单 · 每周三」。"""
    r = ring["task"]
    title = ("紧急：" if r["important"] >= 2 else "") + r["title"]
    if len(title) > TITLE_MAX:
        title = title[:TITLE_MAX - 1] + "…"
    rule = json.loads(r["repeat"]) if r["repeat"] else None
    parts = ["跟进" if ring["follow"] else "",
             f"{rel_day(date.fromisoformat(r['due']), today)}截止" if r["due"] else "",
             "任务" if r["list_default"] else r["list_name"],
             rp.describe(rule) if rule else ""]
    return {"title": title, "body": " · ".join(p for p in parts if p), "id": r["id"], "at": ring["at"],
            "tz": ring["tz"].key}


def tick(conn, now=None, post=None, log=None, allowed=None):
    """推现在该推的；回以后最早要推的时刻（UTC 秒，没有 = None）。post 默认 send；log 不写任务标题（系统日志）。
    allowed（机器人传 access.allowed）：被移出名单的人不推，跟每日汇总当年一样（网站对他一律 403，他也关不掉）。"""
    now = now or int(time.time())
    post = post or send
    for ring in store.push_due(conn, now, allowed):
        try:
            data = payload(ring, store.local_now(ring["tz"], now).date())
            ttl = max(60, store.RING_LATE_MAX - (now - ring["at"]))  # 推送服务替离线的浏览器留多久：过了就不响了
            for sub in ring["subs"]:
                status, error = post(sub, data, ttl)
                if status in (404, 410):
                    store.drop_push_sub(conn, sub["id"])
                else:
                    store.push_result(conn, sub["id"], error, now)
                if log and (error or status in (404, 410)):
                    log(f"推送 {sub['id']}：{error or f'订阅没了（{status}），删掉'}")
        except Exception as exc:  # noqa: BLE001  一条出错别卡住别的：记下、算推过了，不然每圈都重来
            if log:
                log(f"推送任务 {ring['task']['id']} 出错：{type(exc).__name__}: {exc}")
        store.mark_pushed(conn, ring["task"]["id"], ring["slot"], now)
    return store.push_next_at(conn, now, allowed)
