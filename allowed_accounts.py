"""
allowed_accounts.py —— 登录白名单（网页可改，改完立刻生效，不用重启）。

名单存 `~/.local/state/<slug>-allowed-accounts.json`（可用环境变量 `ALLOWED_ACCOUNTS_FILE` 整个顶掉）。
写入走 tmp+rename，读取按 mtime 惰性重载。接受三种 JSON 形状，网页写下去的一律是第三种：
    ["111111111", "123456789"]
    {"version": 1, "accounts": ["111111111"]}
    {"version": 1, "accounts": {"111111111": "备注"}}

判定顺序：
    文件存在且非空  → 以文件为准，环境变量那份整个不再参与
    文件没有/空/坏  → 回落到环境变量那份
    两者都空        → 本模块不限制（todo 在 access.py 里收紧成「只放管理员」）

管理员 `ADMIN_ACCOUNTS` 取自环境变量 `ADMIN_CHAT_IDS`（逗号分隔），没有默认值，**改了要重启**。
`is_allowed()` 对管理员恒真，只有管理员能调 `/api/admin/*`；写名单时总把管理员补进文件，`clear()` 例外。

`tg_account` 不一定是纯数字，也可以是 `@username`，所以比较前统一走 `_norm()`（strip、小写、去掉开头的 `@`）。
"""

import json
import os
import re
import sys
import threading
from pathlib import Path

MAX_IDS = 200   # 纯属兜底，这是几个自用小站不是 SaaS
MAX_NOTE = 40   # 备注是标签不是日记

# 账号字符集：数字 Chat ID、@username 都能落进来；顺手挡掉路径分隔符与空白
_ID_RE = re.compile(r"^[A-Za-z0-9_@.\-]{1,64}$")

_lock = threading.Lock()
_index = {"allowed": set(), "restricted": False, "entries": []}
_index_mtime = None  # None = 还没加载过

# init() 之前的安全默认值：没配 = 谁都放行（= 装上这个模块本身不改变任何行为）
APP_SLUG = "app"
ACCOUNTS_FILE = Path.home() / ".local/state/app-allowed-accounts.json"
ENV_NAMES = ()
ADMIN_ACCOUNTS = frozenset()


def _norm(s):
    s = str(s or "").strip()
    if s.startswith("@"):
        s = s[1:]
    return s.lower()


def _clean_note(s):
    return " ".join(str(s or "").split())[:MAX_NOTE].strip()


def _split_env(raw):
    return [x for x in (_norm(p) for p in str(raw or "").replace(";", ",").split(",")) if x]


def init(slug, env_names=(), admin_env="ADMIN_CHAT_IDS", default_admins=()):
    """各站在 import 之后调一次。本站的差异写在那一句里。

    slug        名单文件名前缀（`~/.local/state/<slug>-allowed-accounts.json`）
    env_names   本站原有的环境变量白名单（按顺序取第一个非空的），用作文件缺席时的回落
    """
    global APP_SLUG, ACCOUNTS_FILE, ENV_NAMES, ADMIN_ACCOUNTS, _index_mtime
    APP_SLUG = str(slug)
    ACCOUNTS_FILE = Path(
        os.environ.get("ALLOWED_ACCOUNTS_FILE", Path.home() / f".local/state/{APP_SLUG}-allowed-accounts.json")
    )
    ENV_NAMES = tuple(env_names)
    admins = _split_env(os.environ.get(admin_env, "")) or [_norm(a) for a in default_admins]
    ADMIN_ACCOUNTS = frozenset(a for a in admins if a)
    _index_mtime = None  # 换过路径，缓存作废


def env_accounts():
    """回落名单：按 init 给的顺序取**第一个非空**的环境变量（不是把几个并起来）。"""
    for name in ENV_NAMES:
        got = _split_env(os.environ.get(name, ""))
        if got:
            return got
    return []


# ---------------------------------------------------------------------------
# 文件读写
# ---------------------------------------------------------------------------

def _read_entries():
    """解析成 [(id 原样, 备注)]，保留文件里的顺序。任何解析失败都返回 []（= 回落），不抛异常。"""
    try:
        raw = json.loads(ACCOUNTS_FILE.read_text(encoding="utf-8"))
    except FileNotFoundError:
        return []
    except Exception as exc:
        print(f"[allowed_accounts] 读 {ACCOUNTS_FILE} 失败，回落到环境变量: {exc}", file=sys.stderr)
        return []

    try:
        pairs = []
        if isinstance(raw, list):
            pairs = [(x, "") for x in raw]
        elif isinstance(raw, dict):
            accounts = raw.get("accounts")
            if isinstance(accounts, list):
                pairs = [(x, "") for x in accounts]
            elif isinstance(accounts, dict):
                pairs = list(accounts.items())

        out, seen = [], set()
        for ident, note in pairs:
            if not isinstance(ident, (str, int)):
                continue
            ident = str(ident).strip()
            key = _norm(ident)
            if not key or key in seen:
                continue
            seen.add(key)
            out.append((ident, _clean_note(note if isinstance(note, str) else "")))
            if len(out) >= MAX_IDS:
                break
        return out
    except Exception as exc:
        print(f"[allowed_accounts] {ACCOUNTS_FILE} 形状不对，回落到环境变量: {exc}", file=sys.stderr)
        return []


def _write_entries(entries):
    """整份重写，tmp+rename。⚠️ 失败会 raise —— 名单是**授权**数据，
    「界面说改好了、其实没写进去」比读失败危险得多，路由据此报 503。"""
    ACCOUNTS_FILE.parent.mkdir(parents=True, exist_ok=True)
    payload = {"version": 1, "accounts": {ident: note for ident, note in entries}}
    tmp = ACCOUNTS_FILE.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, ACCOUNTS_FILE)  # rename 原子：读到的要么是旧的整本，要么是新的整本


def _refresh_locked(entries):
    global _index, _index_mtime
    _index = {
        "allowed": {_norm(i) for i, _ in entries},
        "restricted": len(entries) > 0,
        "entries": list(entries),
    }
    try:
        _index_mtime = ACCOUNTS_FILE.stat().st_mtime_ns
    except OSError:
        _index_mtime = 0


def _current():
    """按 mtime 惰性重载 —— 手改文件也立刻生效，不用重启。"""
    global _index, _index_mtime
    try:
        mtime = ACCOUNTS_FILE.stat().st_mtime_ns
    except OSError:
        mtime = 0
    with _lock:
        if _index_mtime != mtime:
            entries = _read_entries()
            _index = {
                "allowed": {_norm(i) for i, _ in entries},
                "restricted": len(entries) > 0,
                "entries": entries,
            }
            _index_mtime = mtime
        return _index


def _ensure_admin(entries):
    have = {_norm(i) for i, _ in entries}
    return [(a, "管理员") for a in sorted(ADMIN_ACCOUNTS) if a not in have] + entries


# ---------------------------------------------------------------------------
# 对外：判权
# ---------------------------------------------------------------------------

def is_admin(tg_account):
    return _norm(tg_account) in ADMIN_ACCOUNTS


def is_allowed(tg_account):
    """文件非空 → 以文件为准；否则回落到环境变量；两者都空 = 不限制。管理员恒真。"""
    if is_admin(tg_account):
        return True
    idx = _current()
    if idx["restricted"]:
        return _norm(tg_account) in idx["allowed"]
    env = env_accounts()
    if env:
        return _norm(tg_account) in env
    return True


# ---------------------------------------------------------------------------
# 对外：管理（/api/admin/accounts，只有管理员进得来）
# ---------------------------------------------------------------------------

def snapshot():
    idx = _current()
    env = env_accounts()
    if idx["restricted"]:
        source = "file"
    elif env:
        source = "env"
    else:
        source = "none"
    return {
        "restricted": source != "none",
        "source": source,          # file = 网页说了算；env = 还在用环境变量那份；none = 不限制
        "exists": ACCOUNTS_FILE.exists(),
        "file": str(ACCOUNTS_FILE),
        "app": APP_SLUG,
        "admins": sorted(ADMIN_ACCOUNTS),
        "env_names": list(ENV_NAMES),
        "env_accounts": env,       # 只读，给页面显示「回落名单长什么样」
        "max": MAX_IDS,
        "accounts": [
            {"id": ident, "note": note, "admin": _norm(ident) in ADMIN_ACCOUNTS}
            for ident, note in idx["entries"]
        ],
    }


def _validate(account):
    account = str(account or "").strip()
    if not account:
        raise ValueError("请填 Telegram Chat ID")
    if not _ID_RE.fullmatch(account):
        raise ValueError("Chat ID 只能是数字、字母、下划线、@ . -，最长 64 位")
    if not _norm(account):
        raise ValueError("请填 Telegram Chat ID")
    return account


def add(account, note=""):
    """加一个账号；已在册的**只改备注**。返回改完之后的 snapshot。

    ⚠️ 文件原本为空时加的第一个账号 = **从这一刻起以文件为准**，环境变量那份不再参与判定。
    界面上会先把这件事说清楚再让人点确认。
    """
    account = _validate(account)
    note = _clean_note(note)
    key = _norm(account)

    with _lock:
        entries = _read_entries()  # 锁内重读：不覆盖别人（或手改）刚写下去的那份
        for i, (ident, _) in enumerate(entries):
            if _norm(ident) == key:
                entries[i] = (ident, note)
                break
        else:
            if len(entries) >= MAX_IDS:
                raise ValueError(f"名单最多 {MAX_IDS} 个账号")
            entries.append((account, note))
        entries = _ensure_admin(entries)
        _write_entries(entries)
        _refresh_locked(entries)
    return snapshot()


def remove(account):
    """移掉一个账号。管理员移不掉（移了也没用，`is_allowed` 对它恒真）。"""
    key = _norm(account)
    if not key:
        raise ValueError("请填 Telegram Chat ID")
    if key in ADMIN_ACCOUNTS:
        raise ValueError("管理员账号不能移除")
    with _lock:
        entries = _read_entries()
        kept = [(i, n) for i, n in entries if _norm(i) != key]
        if len(kept) == len(entries):
            raise ValueError("这个账号不在名单里")
        kept = _ensure_admin(kept)
        _write_entries(kept)
        _refresh_locked(kept)
    return snapshot()


def clear():
    """清空文件名单。⚠️ 清完会**回落到环境变量那份**（如果有），不一定等于「谁都能登录」——
    页面上按 snapshot 的 `source` 如实显示清完之后的实际状态。**不补管理员**，补了就清不空。"""
    with _lock:
        _write_entries([])
        _refresh_locked([])
    return snapshot()
