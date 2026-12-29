"""待办：登录网关 + JSON 接口 + 静态页面（一个 Flask，gunicorn -w 1）。

登录：Telegram Chat ID → 机器人发 6 位验证码 → JWT，放 HttpOnly Cookie（4 周）。
跟它们不同的三处：
  - 验证码由本站专用机器人发（TODO_BOT_TOKEN，它只发验证码）；
  - 名单没配时只放管理员（见 access.py）；
  - 给别的智能体用的 API 令牌（Authorization: Bearer td_…，设置里生成）：权限 = 令牌主人，
    只到数据接口，白名单 / 网站更新 / 令牌管理 / 网页推送只认 Cookie。接口说明 static/api.md（/api.md，不用登录）。
到点提醒（2026-12-18 起）：安卓 app 本地响 + 网页推送（webpush.py，机器人进程到点推）；本站和智能体都不发 Telegram 提醒。
-w 1 是硬要求：验证码存在进程内存里，多 worker 会「A 发的码 B 验不了」。
"""

import hashlib
import hmac
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import threading
import time
from datetime import date
from pathlib import Path

import jwt
from flask import Flask, g, jsonify, redirect, request, send_from_directory

import access
import allowed_accounts
import config
import repeat as rp
import store
import tg
import webpush

app = Flask(__name__, static_folder=None)
app.config["DB_PATH"] = config.DB_PATH
app.config["BOT_TOKEN"] = config.BOT_TOKEN

STATIC_DIR = Path(__file__).resolve().parent / "static"
JWT_SECRET = os.environ.get("JWT_SECRET", "")
# 空的 / 太短的密钥 = 谁都能自己签一张 cookie。这种密钥下所有请求回 503（start.sh 会生成 64 字符的）。
JWT_SECRET_OK = len(JWT_SECRET) >= 32
if not JWT_SECRET_OK:
    print("[AUTH] JWT_SECRET 为空或短于 32 个字符，所有请求回 503", file=sys.stderr, flush=True)
JWT_ALGORITHM = "HS256"
JWT_EXPIRES = 28 * 24 * 3600
COOKIE_NAME = "td_auth"
COOKIE_SECURE = os.environ.get("COOKIE_SECURE", "1") != "0"
OTP_TTL = 300
OTP_RESEND_INTERVAL = 60
otp_store = {}  # {(账号, nonce): {code, expires_at}} —— 进程内存，所以 -w 1。nonce 见 _otp_key
# {账号: 上次发码的时间}。重发间隔只看它，跟码分开记：猜错作废的只是码，不然知道别人号的能「要码 → 猜错 → 马上再要」，没完没了地猜、刷屏
otp_sent_at = {}

# /sw.js：推送用的 service worker，浏览器后台查更新时不一定带 cookie，里面也没有要藏的
_PUBLIC_PATHS = {"/login.html", "/logout", "/healthz", "/api/auth/send-code", "/api/auth/verify-code",
                 "/api/auth/bot", "/manifest.webmanifest", "/api.md", "/sw.js"}
_PUBLIC_PREFIXES = ("/icons/",)  # 主屏幕图标：浏览器取 manifest / 图标时不带 cookie
# API 令牌进不去的：管白名单、网站更新、拿令牌再生令牌、网页推送（开提醒的是浏览器，智能体用不着）
_TOKEN_DENIED = ("/api/admin/", "/api/tokens", "/api/push")

_bot = None
_bot_username = None


def bot():
    global _bot
    if _bot is None:
        _bot = tg.Bot(app.config["BOT_TOKEN"])
    return _bot


def db():
    if "db" not in g:
        g.db = store.connect(app.config["DB_PATH"])
    return g.db


@app.teardown_appcontext
def _close_db(_exc):
    conn = g.pop("db", None)
    if conn is not None:
        conn.close()


def _auth_account():
    token = request.cookies.get(COOKIE_NAME)
    if not token:
        return None
    try:
        payload = jwt.decode(token, JWT_SECRET, algorithms=[JWT_ALGORITHM])
    except jwt.InvalidTokenError:
        return None
    return str(payload.get("tg", "")) or None


def _bearer():
    h = request.headers.get("Authorization", "")
    return h[7:].strip() if h[:7].lower() == "bearer " else None


@app.before_request
def gate():
    store.VIA.set("")  # 变更流水里记「谁改的」：每个请求从头设，不沿用上一个请求的
    if not JWT_SECRET_OK:
        return jsonify({"error": "服务配置有误（JWT 密钥为空或太短），暂停服务"}), 503
    path = request.path
    if path in _PUBLIC_PATHS or path.startswith(_PUBLIC_PREFIXES):
        return None
    account = _auth_account()
    via = "web"
    if account is None and path.startswith("/api/") and (raw := _bearer()) is not None:
        found = store.token_owner(db(), raw)
        if found is None:
            return jsonify({"error": "API 令牌不对或已删除"}), 401
        if path.startswith(_TOKEN_DENIED):
            return jsonify({"error": "API 令牌不能用这个接口"}), 403
        account, via = found[0], f"api:{found[1]}"
    if account is None:
        if path.startswith("/api/"):
            return jsonify({"error": "未登录"}), 401
        return redirect("/login.html", code=302)
    # 每次请求都复查名单：被移出名单的人，手上那张 4 周的 cookie 立刻失效
    if not access.allowed(account):
        if path.startswith("/api/"):
            return jsonify({"error": "账号已被停用"}), 403
        response = redirect("/login.html", code=302)
        response.delete_cookie(COOKIE_NAME, path="/")
        return response
    g.account = account
    g.uid = access.norm(account)
    store.VIA.set(via)
    if path.startswith("/api/") and request.method in ("POST", "PATCH", "PUT") and not request.is_json:
        return jsonify({"error": "只收 JSON"}), 415
    return None


@app.teardown_request
def _clear_via(_exc):
    store.VIA.set("")


@app.after_request
def cache_headers(response):
    # 接口一律不落盘；页面和静态文件允许缓存但每次回源核对（改了代码刷新就拿到新的）
    if request.path.startswith("/api/") or request.path in ("/login.html", "/logout"):
        response.headers["Cache-Control"] = "no-store"
    else:
        response.headers.setdefault("Cache-Control", "no-cache")
    return response


for _exc, _status in ((store.NotFound, 404), (store.Invalid, 400), (rp.RuleError, 400), (store.Conflict, 409)):
    app.register_error_handler(_exc, lambda e, s=_status: (jsonify({"error": str(e)}), s))


def _body():
    data = request.get_json(silent=True)
    return data if isinstance(data, dict) else {}


# ---------------------------------------------------------------------------
# 登录
# ---------------------------------------------------------------------------

_bot_name_failed_at = 0.0


def _bot_name():
    """机器人的 @用户名（登录页提示「先给它发 /start」）；取不到就空串。

    这个接口不用登录：取失败后 5 分钟内不再问 Telegram、超时只给 5 秒 —— 只有一个 worker，
    不然有人狂刷登录页、碰上 Telegram 不通，每个请求都卡 15 秒，整站跟着卡死。
    """
    global _bot_username, _bot_name_failed_at
    if _bot_username is None and app.config["BOT_TOKEN"] and time.time() - _bot_name_failed_at > 300:
        try:
            _bot_username = bot().get_me(http_timeout=5).get("username", "")
        except tg.TgError:
            _bot_name_failed_at = time.time()
            return ""
    return _bot_username or ""


@app.get("/api/auth/bot")
def auth_bot():
    return jsonify({"username": _bot_name()})


def _otp_key(account, data):
    """码按「谁要的」分开记：登录页 / app 自己生成一个随机串 nonce，要码、验码都带上。知道号的人没有它，猜错、再要一个
    都动不了本人刚要的码。没带的（安卓 app 1.5 及以前）都算空串：照旧能登，也照旧谁都能猜掉。"""
    nonce = data.get("nonce")
    return account, nonce[:64] if isinstance(nonce, str) else ""


@app.post("/api/auth/send-code")
def send_code():
    data = _body()
    account = data.get("tg_account").strip() if isinstance(data.get("tg_account"), str) else ""
    if not account:
        return jsonify({"success": False, "message": "请输入 Chat ID"}), 400
    if not app.config["BOT_TOKEN"]:
        return jsonify({"success": False, "message": "机器人还没配置好，暂时登录不了"}), 503
    if not access.allowed(account):
        return jsonify({"success": False, "message": "无法发送"}), 403

    now = time.time()
    sent_at = otp_sent_at.get(account)
    if sent_at and now - sent_at < OTP_RESEND_INTERVAL:
        remaining = int(OTP_RESEND_INTERVAL - (now - sent_at))
        return jsonify({"success": False, "message": f"请 {remaining} 秒后再试"}), 429

    code = f"{secrets.randbelow(1000000):06d}"
    for old in [k for k, v in otp_store.items() if now > v["expires_at"]]:  # 换着 nonce 要、又不来验的，别越攒越多
        otp_store.pop(old, None)
    key = _otp_key(account, data)
    otp_store[key] = {"code": code, "expires_at": now + OTP_TTL}
    otp_sent_at[account] = now
    try:
        bot().send_message(account, f"待办登录验证码：{code}，5 分钟内有效。")
    except tg.TgError as exc:
        otp_store.pop(key, None)
        otp_sent_at.pop(account, None)  # 没发出去的不算，修好了马上能再试
        if exc.code in (400, 403):  # 没给机器人发过 /start、号码填错
            name = _bot_name()
            who = f" @{name} " if name else "本站机器人"
            return jsonify({"success": False, "message": f"机器人发不过去：先在 Telegram 里给{who}发一次 /start，"
                                                        "再确认 Chat ID 没填错"}), 400
        print(f"[AUTH] 发验证码失败：{exc}", file=sys.stderr, flush=True)
        return jsonify({"success": False, "message": "发送失败，稍后再试"}), 502
    return jsonify({"success": True, "message": "验证码已发送"})


@app.post("/api/auth/verify-code")
def verify_code():
    data = _body()
    account = data.get("tg_account").strip() if isinstance(data.get("tg_account"), str) else ""
    code = data.get("code").strip() if isinstance(data.get("code"), str) else ""
    now = time.time()
    if not access.allowed(account):
        return jsonify({"success": False, "message": "验证码错误或已过期"}), 401
    entry = otp_store.pop(_otp_key(account, data), None)  # 一次尝试就作废：猜错要等满重发间隔再要一个，挡住爆破
    # 先 encode：全角数字这种不是 ASCII 的，compare_digest 直接比会抛错（500）
    if (not entry or now > entry["expires_at"]
            or not hmac.compare_digest(entry["code"].encode(), code.encode(errors="replace"))):
        return jsonify({"success": False, "message": "验证码错误或已过期"}), 401
    otp_sent_at.pop(account, None)  # 登上了就不用等，换台设备能接着登
    token = jwt.encode({"tg": account, "iat": int(now), "exp": int(now) + JWT_EXPIRES}, JWT_SECRET,
                       algorithm=JWT_ALGORITHM)
    response = jsonify({"success": True})
    response.set_cookie(COOKIE_NAME, token, max_age=JWT_EXPIRES, httponly=True, secure=COOKIE_SECURE,
                        samesite="Lax", path="/")
    return response


@app.get("/logout")
def logout():
    response = redirect("/login.html", code=302)
    response.delete_cookie(COOKIE_NAME, path="/")
    return response


@app.get("/healthz")
def healthz():
    return jsonify({"ok": True})


# ---------------------------------------------------------------------------
# 数据接口
# ---------------------------------------------------------------------------

@app.get("/api/bootstrap")
def api_bootstrap():
    data = store.bootstrap(db(), g.uid)
    data["me"]["admin"] = access.is_admin(g.account)
    return jsonify(data)


@app.get("/api/open")
def api_open():
    """还没做：逾期 / 今天 / 无日期 / 7 天内 / 更远，服务端按用户时区分好组（智能体做总结只转述这个）。"""
    return jsonify(store.open_groups(db(), g.uid))


def _int_arg(name, default):
    raw = request.args.get(name)
    if raw is None or raw == "":
        return default
    try:
        return int(raw)
    except ValueError:
        raise store.Invalid(f"{name} 要是整数") from None


@app.get("/api/changes")
def api_changes():
    """变更流水：?since=<上次回的 cursor>&limit=100。"""
    return jsonify(store.changes_since(db(), g.uid, _int_arg("since", None), _int_arg("limit", 100)))


@app.post("/api/lists")
def api_create_list():
    return jsonify(store.create_list(db(), g.uid, _body()))


@app.patch("/api/lists/<lid>")
def api_update_list(lid):
    return jsonify(store.update_list(db(), g.uid, lid, _body()))


@app.delete("/api/lists/<lid>")
def api_delete_list(lid):
    store.delete_list(db(), g.uid, lid)
    return jsonify({"ok": True})


@app.post("/api/tasks")
def api_create_task():
    return jsonify(store.create_task(db(), g.uid, _body()))


@app.patch("/api/tasks/<tid>")
def api_update_task(tid):
    return jsonify(store.patch_task(db(), g.uid, tid, _body()))


@app.post("/api/postpone/preview")
def api_postpone_preview():
    """推迟到明天 / 今天之前：重复任务两种排法（keep 重复日期不变 / shift 按推迟的日期重算）以后几次落在哪。"""
    b = _body()
    return jsonify(store.postpone_preview(db(), g.uid, b.get("ids"), to=b.get("to", "tomorrow")))


@app.get("/api/tasks/<tid>")
def api_get_task(tid):
    return jsonify(store.get_task(db(), g.uid, tid))


@app.delete("/api/tasks/<tid>")
def api_delete_task(tid):
    store.delete_task(db(), g.uid, tid)
    return jsonify({"ok": True})


@app.post("/api/tasks/<tid>/steps")
def api_create_step(tid):
    return jsonify(store.create_step(db(), g.uid, tid, _body()))


@app.patch("/api/steps/<sid>")
def api_update_step(sid):
    return jsonify(store.update_step(db(), g.uid, sid, _body()))


@app.delete("/api/steps/<sid>")
def api_delete_step(sid):
    store.delete_step(db(), g.uid, sid)
    return jsonify({"ok": True})


@app.post("/api/reorder")
def api_reorder():
    data = _body()
    out = store.reorder(db(), g.uid, data.get("kind"), data.get("ids"), data.get("parent"), data.get("day_part"))
    return jsonify({"ok": True, **(out or {})})


@app.patch("/api/settings")
def api_settings():
    return jsonify(store.update_settings(db(), g.uid, _body()))


@app.post("/api/repeat/preview")
def api_repeat_preview():
    """自定义重复的对话框里预览：这条规则从 base 起的头几次。规则只在服务端算，前端不抄一份。"""
    data = _body()
    rule = rp.normalize(data.get("rule"))
    base = data.get("base")
    try:
        base = date.fromisoformat(base) if isinstance(base, str) else store.today_for(db(), g.uid)
    except ValueError:
        raise store.Invalid("base 格式要是 YYYY-MM-DD") from None
    rule, d = rp.place(rule, base)
    dates = [d]
    while len(dates) < 5:
        d = rp.next_after(rule, d)
        if d is None:
            break
        dates.append(d)
    return jsonify({"text": rp.describe(rule), "dates": [x.isoformat() for x in dates]})


# ---------------------------------------------------------------------------
# API 令牌（只认 Cookie：gate 里 _TOKEN_DENIED 挡掉了令牌本身）
# ---------------------------------------------------------------------------

@app.get("/api/tokens")
def api_list_tokens():
    return jsonify({"tokens": store.list_tokens(db(), g.uid)})


@app.post("/api/tokens")
def api_create_token():
    info, raw = store.create_token(db(), g.uid, _body())
    return jsonify({"token": info, "secret": raw})


@app.delete("/api/tokens/<tid>")
def api_delete_token(tid):
    store.delete_token(db(), g.uid, tid)
    return jsonify({"ok": True})


# ---------------------------------------------------------------------------
# 网页推送（到点提醒，2026-12-18）：只认 Cookie（gate 里 _TOKEN_DENIED 挡掉了令牌）。到点推送是机器人进程的事
# ---------------------------------------------------------------------------

@app.get("/api/push")
def api_push():
    """订阅要用的公钥 + 这人哪几个浏览器开了提醒。"""
    return jsonify({"key": webpush.public_key(), "subs": store.list_push_subs(db(), g.uid)})


@app.post("/api/push/subs")
def api_push_subscribe():
    """{endpoint, keys: {p256dh, auth}, label, refresh}：开提醒。refresh = 打开网页时补报：服务端没有就不新建，
    回 {"gone": true}（不回 404：这是常有的事，浏览器会在控制台记一条红的）。"""
    data = _body()
    endpoint, p256dh, auth = webpush.check_sub(data)
    sub = store.save_push_sub(db(), g.uid, endpoint, p256dh, auth, data.get("label"), refresh=data.get("refresh") is True)
    return jsonify(sub if sub is not None else {"gone": True})


@app.delete("/api/push/subs/<sid>")
def api_push_unsubscribe(sid):
    store.delete_push_sub(db(), g.uid, sid)
    return jsonify({"ok": True})


@app.post("/api/push/test")
def api_push_test():
    """设置里「试一条」：当场推给这个浏览器（最多等 TEST_TIMEOUT 秒），推送服务怎么回的原样告诉人。"""
    sub = store.get_push_sub(db(), g.uid, _body().get("id"))
    status, error = webpush.send(sub, {"title": "试一条", "body": "到点提醒就长这样"}, ttl=60,
                                 timeout=webpush.TEST_TIMEOUT)
    if status in (404, 410):
        store.drop_push_sub(db(), sub["id"])
        return jsonify({"error": "这个浏览器的订阅已经失效了：再点「开提醒」"}), 410  # 网页那边跟着当关了
    store.push_result(db(), sub["id"], error)
    if error:
        return jsonify({"error": error}), 502
    return jsonify({"ok": True})


# ---------------------------------------------------------------------------
# 白名单（只有管理员）
# ---------------------------------------------------------------------------

def _require_admin():
    if not access.is_admin(getattr(g, "account", "")):
        return jsonify({"error": "无权访问"}), 403
    return None


@app.route("/api/admin/accounts", methods=["GET", "POST"])
def api_admin_accounts():
    denied = _require_admin()
    if denied:
        return denied
    if request.method == "GET":
        return jsonify(allowed_accounts.snapshot())
    data = _body()
    try:
        return jsonify(allowed_accounts.add(data.get("id", ""), data.get("note", "")))
    except ValueError as exc:
        return jsonify({"error": str(exc)}), 400
    except OSError as exc:
        return jsonify({"error": f"名单保存失败: {exc}"}), 503


@app.delete("/api/admin/accounts/<account>")
def api_admin_accounts_delete(account):
    denied = _require_admin()
    if denied:
        return denied
    try:
        return jsonify(allowed_accounts.remove(account))
    except ValueError as exc:
        return jsonify({"error": str(exc)}), 400
    except OSError as exc:
        return jsonify({"error": f"名单保存失败: {exc}"}), 503


# ---------------------------------------------------------------------------
# 从 GitHub 同步上线（2026-11-20 加）—— 白名单页「网站更新」卡，只有管理员
# ---------------------------------------------------------------------------
# 干活的是服务器上的 ~/bin/todo-sync（不在仓库里；服务器只有只读 deploy key）：fetch GitHub main → 服务器上有被直接
# 改过的文件就整个拒绝 → .py 先编译检查 → .env / .jwt_secret / 数据库不碰 → 按改到的文件重启 todo / todo-bot →
# 探活不通自动退回上一版。这里只做「网页上点一下 = SSH 里敲一遍」，三条别动：
#   · 用 systemd-run --user 另起一个临时单元去跑，**不能是本进程的子进程**：本服务一重启，systemd 会把它 cgroup
#     里的进程全杀掉 —— 同步跑到一半（还没探活、没法退回）就没了。
#   · 单元名固定 = 锁：上一次没跑完，同名单元起不来（409）。RuntimeMaxSec 兜住卡死的 git fetch，不然锁永远不放。
#   · 输出和退出码落 SYNC_DIR，页面轮询 GET 拿；重启那几秒接口不通（nginx 502），页面接着等，不算失败。
# start.sh 把整份 .env（机器人 token）和 JWT_SECRET 读进了 os.environ：给 systemd-run 的环境只能白名单挑。
SYNC_UNIT = "todo-websync"
SYNC_DIR = Path(os.environ.get("TODO_SYNC_DIR", Path.home() / ".local/state/todo-websync"))
SYNC_MAX_SEC = 900
SYNC_LOG_TAIL = 64 * 1024
_SYNC_ARGS = {"check": ["--check"], "sync": []}
# 临时单元里跑的就是这一句：$1 = todo-sync，$2 输出，$3 退出码（先写 .tmp 再改名：页面读到的要么没有、要么是整数）
_SYNC_WRAPPER = 'bin="$1"; log="$2"; rc="$3"; shift 3; "$bin" "$@" >"$log" 2>&1; echo $? >"$rc.tmp"; mv -f "$rc.tmp" "$rc"'
_ANSI_RE = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")
_sync_lock = threading.Lock()


def _sync_files():
    return SYNC_DIR / "last.json", SYNC_DIR / "last.log", SYNC_DIR / "last.rc"


def _sync_bin():
    """服务器上那支 todo-sync（TODO_SYNC_BIN 可指定）；找不到回 None。每次现找：装在后头也不用重启。"""
    explicit = os.environ.get("TODO_SYNC_BIN")
    if explicit:
        return explicit if os.path.isfile(explicit) and os.access(explicit, os.X_OK) else None
    home = Path.home()
    for cand in (home / "bin/todo-sync", home / ".local/bin/todo-sync", Path("/usr/local/bin/todo-sync")):
        if cand.is_file() and os.access(cand, os.X_OK):
            return str(cand)
    return shutil.which("todo-sync")


def _sync_client_env():
    """systemd-run / systemctl 客户端的环境：只给连 user manager 要的几样，本进程的密钥一样都不往外带。"""
    env = {
        "PATH": os.environ.get("PATH") or "/usr/bin:/bin",
        "HOME": str(Path.home()),
        "LANG": "C.UTF-8",
        "XDG_RUNTIME_DIR": os.environ.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}",
    }
    if os.environ.get("DBUS_SESSION_BUS_ADDRESS"):
        env["DBUS_SESSION_BUS_ADDRESS"] = os.environ["DBUS_SESSION_BUS_ADDRESS"]
    return env


def _sync_unit_active():
    """临时单元还在不在跑：True / False；问不到（没有 systemctl、连不上 user manager）回 None。"""
    ctl = shutil.which("systemctl")
    if not ctl:
        return None
    try:
        out = subprocess.run([ctl, "--user", "is-active", SYNC_UNIT + ".service"],
                             capture_output=True, text=True, timeout=5, env=_sync_client_env())
    except (OSError, subprocess.SubprocessError):
        return None
    state = out.stdout.strip()
    if state in ("active", "activating", "deactivating", "reloading"):
        return True
    if state in ("inactive", "failed"):
        return False
    return None


def _sync_write_meta(meta):
    meta_p = _sync_files()[0]
    tmp = meta_p.with_name(meta_p.name + ".tmp")
    tmp.write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp, meta_p)


def _sync_status():
    """state：never 没点过 / running 在跑 / done 跑完了（rc = 退出码）/ error 没起来 / lost 单元没了却没留下退出码。"""
    meta_p, log_p, rc_p = _sync_files()
    out = {"available": bool(_sync_bin()), "state": "never"}
    try:
        meta = json.loads(meta_p.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return out
    if not isinstance(meta, dict):
        return out
    out.update({k: meta.get(k) for k in ("mode", "by", "started", "error")})
    try:
        raw = log_p.read_bytes()
    except OSError:
        raw = b""
    text = raw[-SYNC_LOG_TAIL:].decode("utf-8", "replace")
    out["truncated"] = len(raw) > SYNC_LOG_TAIL
    if out["truncated"] and "\n" in text:
        text = text.split("\n", 1)[1]  # 从整行开始，别以半个字 / 半行开头
    out["log"] = _ANSI_RE.sub("", text)
    if meta.get("error"):
        out["state"] = "error"
        return out
    try:
        out["rc"] = int(rc_p.read_text(encoding="utf-8").strip())
        out["finished"] = rc_p.stat().st_mtime
        out["state"] = "done"
        return out
    except (OSError, ValueError):
        pass
    try:
        age = time.time() - float(meta.get("started") or 0)
    except (TypeError, ValueError):
        age = float("inf")
    active = _sync_unit_active()
    # 刚起的前几秒单元可能还没登记上；问不到 systemd 的时候，没过 RuntimeMaxSec 就当还在跑
    running = active or age < 5 or (active is None and age < SYNC_MAX_SEC)
    out["state"] = "running" if running else "lost"
    return out


@app.route("/api/admin/sync", methods=["GET", "POST"])
def api_admin_sync():
    """GET 上一次（或正在跑的）同步：状态 + 输出；POST {mode: "check" | "sync"} 起一次。"""
    denied = _require_admin()
    if denied:
        return denied
    if request.method == "GET":
        return jsonify(_sync_status())

    # 只收 JSON 门口（gate）已经拦过：跨站表单带不了 application/json
    data = _body()
    mode = data.get("mode")
    # 先判类型：mode 是列表 / 对象的话，拿去 `in dict` 会抛 unhashable → 500
    if not isinstance(mode, str) or mode not in _SYNC_ARGS:
        return jsonify({"error": "mode 只能是 check 或 sync"}), 400
    sync_bin = _sync_bin()
    if not sync_bin:
        return jsonify({"error": "服务器上没找到 todo-sync"}), 503
    runner = shutil.which("systemd-run")
    if not runner:
        return jsonify({"error": "这台机器上没有 systemd-run（网页同步只能在服务器上用）"}), 503

    with _sync_lock:
        if _sync_status()["state"] == "running" or _sync_unit_active():
            return jsonify({**_sync_status(), "error": "上一次同步还没跑完"}), 409
        meta_p, log_p, rc_p = _sync_files()
        meta = {"mode": mode, "by": g.account, "started": time.time()}
        try:
            SYNC_DIR.mkdir(parents=True, exist_ok=True)
            rc_p.unlink(missing_ok=True)
            log_p.write_bytes(b"")  # 先清掉上一次的输出，免得页面头一次轮询看到旧的
            _sync_write_meta(meta)
        except OSError as exc:
            return jsonify({"error": f"写不了同步记录：{exc}"}), 503

        home = str(Path.home())
        cmd = [
            runner, "--user", f"--unit={SYNC_UNIT}", "--collect", "--quiet",
            "--description=todo GitHub sync (admin page)",
            f"--property=RuntimeMaxSec={SYNC_MAX_SEC}",
            # 跟 SSH 登录进去敲的时候一样能找到 ~/bin、~/.local/bin 里的东西；输出是中文，要 UTF-8
            f"--setenv=PATH={home}/bin:{home}/.local/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "--setenv=LANG=C.UTF-8",
            "/bin/sh", "-c", _SYNC_WRAPPER, SYNC_UNIT, sync_bin, str(log_p), str(rc_p), *_SYNC_ARGS[mode],
        ]
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=30, env=_sync_client_env())
            why = "" if proc.returncode == 0 else ((proc.stderr or proc.stdout).strip() or f"systemd-run 退出码 {proc.returncode}")
        except (OSError, subprocess.SubprocessError) as exc:
            why = str(exc) or type(exc).__name__
        if why:
            # 「Unit … already exists」/「was already loaded」：上面刚问过还不在跑，是跟别处点的撞上了
            busy = "already" in why
            meta["error"] = "上一次同步还没跑完" if busy else why[-500:]
            try:
                _sync_write_meta(meta)
            except OSError:
                pass
            print(f"[SYNC] {g.account} 点了 {mode}，没起来：{why[-500:]}", file=sys.stderr, flush=True)
            if busy:
                return jsonify({**_sync_status(), "error": meta["error"]}), 409
            return jsonify({**_sync_status(), "error": "同步没起来：" + meta["error"]}), 503
        print(f"[SYNC] {g.account} 从网页起了一次 {mode}（{sync_bin}）", file=sys.stderr, flush=True)
    return jsonify(_sync_status()), 202


# ---------------------------------------------------------------------------
# 页面
# ---------------------------------------------------------------------------

# 静态文件走 /v/<版本号>/…，一年不过期：刷新时不再一个个回源核对。访问端到服务器一次往返约 0.3 秒，
# 原来刷新要排 5 轮（16 个请求，14 个 304），现在只剩 index.html + /api/bootstrap。
# 版本号 = static/ 下全部文件内容的哈希：改了任何一个就换号、整套重新拉；index.html 自己每次核对（no-cache）。
# 模块里 import './x.js' 是相对路径，自动带上同一个 /v/<版本号>/，JS 文件不用管版本号。
ASSET_MAX_AGE = 365 * 24 * 3600
_assets = (None, "", "")  # (文件签名, 版本号, 填好的 index.html)


def _asset_state():
    """(版本号, index.html)。按 (路径, mtime, 大小) 判断要不要重算：只改了静态文件、服务没重启也换号。"""
    global _assets
    files = sorted(p for p in STATIC_DIR.rglob("*") if p.is_file())
    sig = tuple((str(p), st.st_mtime_ns, st.st_size) for p in files for st in (p.stat(),))
    if sig != _assets[0]:
        h = hashlib.sha256()
        for p in files:
            h.update(f"{p.relative_to(STATIC_DIR).as_posix()}\0{hashlib.sha256(p.read_bytes()).hexdigest()}\n".encode())
        ver = h.hexdigest()[:12]
        # 模块全部预载：不用等 main.js → detail.js → datepicker.js 一层层发现，首次打开一轮拉齐
        preload = "\n".join(f'<link rel="modulepreload" href="/v/{ver}/js/{p.name}">'
                            for p in sorted((STATIC_DIR / "js").glob("*.js")))
        html = (STATIC_DIR / "index.html").read_text(encoding="utf-8")
        _assets = (sig, ver, html.replace("{{preload}}", preload).replace("{{v}}", ver))
    return _assets[1], _assets[2]


@app.get("/")
def index():
    return app.response_class(_asset_state()[1], mimetype="text/html")


@app.get("/v/<ver>/<path:filename>")
def versioned_file(ver, filename):
    """号对得上：一年不过期。对不上（更新那一刻还开着的旧页面）：照样给现在的文件，但不许缓存，免得旧号下存了新内容。"""
    if ".bak" in filename:
        return jsonify({"error": "Not Found"}), 404
    response = send_from_directory(STATIC_DIR, filename)
    if ver == _asset_state()[0]:
        response.headers["Cache-Control"] = f"private, max-age={ASSET_MAX_AGE}, immutable"
    return response


@app.get("/api.md")
def api_doc():
    # 网址按访问时用的填：别人部署的站，说明书里不能是我们的地址（智能体照着它发令牌）。
    # 不用 config.BASE_URL：它可能没配。
    text = (STATIC_DIR / "api.md").read_text(encoding="utf-8").replace("{{base}}", request.host_url.rstrip("/"))
    return app.response_class(text, content_type="text/markdown; charset=utf-8")


@app.get("/<path:filename>")
def static_file(filename):
    if ".bak" in filename:
        return jsonify({"error": "Not Found"}), 404
    return send_from_directory(STATIC_DIR, filename)
