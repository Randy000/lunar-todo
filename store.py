"""SQLite 存储：用户、清单、任务、步骤。每条读写都按 owner 过滤 —— 各用各的（2026-11-19 用户定）。

- 网站（gunicorn -w 1）和机器人是两个进程，同开一个库：WAL + busy_timeout；写操作一律包在 tx() 里。
- 时间：created_at / updated_at / completed_at 是 UTC 秒；due / my_day 是「用户时区」的日期；
  remind_at 是用户时区的 YYYY-MM-DDTHH:MM，remind_utc 是它换成的 UTC 秒（机器人按它发提醒）。
- 「我的一天」= my_day 等于用户今天；过了零点自动清空（数据不动，只是日期对不上了）。
  网页另外把截止日到了、没完成的也显示进去（state.js 的 inMyDay，2026-11-20），那一半不写库。
  「推迟到明天」（_postpone）会把 my_day 记成明天的日期：明天它就等于「今天」，自动出现。
- 重复任务（repeat.py）：点完成 → 这一条变成普通的已完成任务（repeat 清掉），另生成下一次（步骤复制、全部未勾）。
  下一次 = 规则里「晚于原截止日、且不早于今天」的第一天：过期很久才勾，也不会生出一串过去的任务。
  取消完成（2026-11-26 用户要的）：生成的下一次（next_id）还没完成、没动过（updated_at = created_at）→ 删掉它，
  规则还给这一条，不会留下一条重复、一条不重复的两份；动过 / 完成了就不收回，这一条照旧是普通任务。
- 跟进提醒（2026-11-20）：提醒发出去以后还没完成，在 remind_at + k × follow_every 分钟（墙上时间）再提醒，
  最多 follow_times 次；勾完成就停。follow_done = 已经过去的几次（发了或错过了），follow_utc = 下一次要发的。
  过去的不补发：提醒发晚了、或者设成过去的时间，只发还没到点的那几次。
  2026-11-20 起机器人不发提醒，reminded / follow_* 没人再置（reminded 只剩「设的时候就过了点」）。
  到点提醒现在是安卓 app 本地响 + 网页推送（2026-12-18，「网页推送」一节）：推到哪次另记在 push_fired，不动这几列。
- 「还没做」分组只在 open_groups() 算（/api/open、每日汇总都用它）；前端 state.js 的 openGroups() 照抄同一套。
- 变更流水（changes 表）：任务的增删改跟改动写在同一个事务里，id 自增 = /api/changes 的游标。
  谁改的记在 via：web（网页）/ api:<令牌名>（智能体）/ bot（Telegram 按钮），由 app.py / bot.py 设 VIA。
- 「我的一天」自己的顺序（myday_pos，2026-11-20）：跟清单里的 position 分开（一天里的任务来自好几个清单）。
  null = 没排过，网页上排在最上面（新的在前）。拖动见 _reorder_myday()；重复任务生成下一次时带上它，每天的固定事项明天还在原位。
- 「我的一天」分时段（day_part，2026-12-16 用户要的 上午 / 中午 / 下午 / 晚上）：这里只存手动放的。null = 没放过，
  网页 / app 按提醒的钟点归（state.js 的 autoPart），没有提醒就在「没安排」；none = 手动放回「没安排」，有提醒也不归。
  跟 myday_pos 一样：重复任务生成下一次时带上它，推迟不动它。
- 重要性（2026-12-02 用户要的「必须今天完成的用红字」）：important 列存档位 0 普通 / 1 重要（星标）/ 2 紧急
  （必须今天完成，网页上没完成时标题标红）。接口回两个字段：importance = 档位，important = 档位 ≥ 1（老字段照旧能读能写，
  写 true 已经是紧急的不降档）。重复任务生成下一次时档位跟着带过去。
"""

import bisect
import contextvars
import hashlib
import json
import re
import secrets
import sqlite3
import time
from contextlib import contextmanager
from datetime import date, datetime, timedelta
from datetime import time as dtime
from zoneinfo import ZoneInfo

import lunarcal
import repeat as rp
from config import DEFAULT_TZ


class NotFound(Exception):
    pass


class Invalid(ValueError):
    pass


class Conflict(Exception):
    pass


TITLE_MAX = 255
NOTE_MAX = 20000
LIST_NAME_MAX = 100
COLORS = ("blue", "purple", "pink", "red", "orange", "green", "teal", "gray")
SORTS = ("", "important", "due", "alpha", "created", "myday")
_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,40}$")
_DT_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$")

MIGRATIONS = [
    """
    CREATE TABLE users (
      id TEXT PRIMARY KEY,
      tz TEXT NOT NULL,
      settings TEXT NOT NULL DEFAULT '{}',
      created_at INTEGER NOT NULL
    );
    CREATE TABLE lists (
      id TEXT PRIMARY KEY,
      owner TEXT NOT NULL REFERENCES users(id),
      name TEXT NOT NULL,
      color TEXT NOT NULL DEFAULT '',
      icon TEXT NOT NULL DEFAULT '',
      is_default INTEGER NOT NULL DEFAULT 0,
      sort TEXT NOT NULL DEFAULT '',
      sort_desc INTEGER NOT NULL DEFAULT 0,
      position REAL NOT NULL DEFAULT 0,
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    );
    CREATE INDEX lists_owner ON lists(owner);
    CREATE TABLE tasks (
      id TEXT PRIMARY KEY,
      owner TEXT NOT NULL REFERENCES users(id),
      list_id TEXT NOT NULL REFERENCES lists(id) ON DELETE CASCADE,
      title TEXT NOT NULL,
      note TEXT NOT NULL DEFAULT '',
      important INTEGER NOT NULL DEFAULT 0,
      my_day TEXT,
      due TEXT,
      remind_at TEXT,
      remind_utc INTEGER,
      reminded INTEGER NOT NULL DEFAULT 0,
      repeat TEXT,
      completed_at INTEGER,
      position REAL NOT NULL DEFAULT 0,
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    );
    CREATE INDEX tasks_owner ON tasks(owner);
    CREATE INDEX tasks_list ON tasks(list_id);
    CREATE INDEX tasks_remind ON tasks(remind_utc) WHERE reminded = 0 AND completed_at IS NULL;
    CREATE TABLE steps (
      id TEXT PRIMARY KEY,
      task_id TEXT NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
      title TEXT NOT NULL,
      done INTEGER NOT NULL DEFAULT 0,
      position REAL NOT NULL DEFAULT 0,
      created_at INTEGER NOT NULL
    );
    CREATE INDEX steps_task ON steps(task_id)
    """,
    # API 令牌（给别的智能体用）：只存 sha256，原文只在生成时回一次
    """
    CREATE TABLE api_tokens (
      id TEXT PRIMARY KEY,
      owner TEXT NOT NULL REFERENCES users(id),
      name TEXT NOT NULL,
      hash TEXT NOT NULL UNIQUE,
      hint TEXT NOT NULL,
      created_at INTEGER NOT NULL,
      last_used_at INTEGER
    );
    CREATE INDEX api_tokens_owner ON api_tokens(owner)
    """,
    # 2026-11-20：跟进提醒（tasks.follow_*，见文件头）、每日汇总上次发到哪天（users.digest_date，用户时区的日期）、
    # 变更流水（changes，id 自增 = 游标；fields 是改了哪些字段的 JSON 数组）
    """
    ALTER TABLE tasks ADD COLUMN follow_every INTEGER;
    ALTER TABLE tasks ADD COLUMN follow_times INTEGER;
    ALTER TABLE tasks ADD COLUMN follow_done INTEGER NOT NULL DEFAULT 0;
    ALTER TABLE tasks ADD COLUMN follow_utc INTEGER;
    CREATE INDEX tasks_follow ON tasks(follow_utc) WHERE follow_utc IS NOT NULL AND completed_at IS NULL;
    ALTER TABLE users ADD COLUMN digest_date TEXT;
    CREATE TABLE changes (
      id INTEGER PRIMARY KEY AUTOINCREMENT,
      owner TEXT NOT NULL,
      at INTEGER NOT NULL,
      via TEXT NOT NULL,
      action TEXT NOT NULL,
      task_id TEXT NOT NULL,
      title TEXT NOT NULL,
      fields TEXT NOT NULL
    );
    CREATE INDEX changes_owner ON changes(owner, id);
    CREATE INDEX changes_at ON changes(at)
    """,
    # 2026-11-20：「我的一天」的自定义顺序（见文件头）。null = 没排过
    """
    ALTER TABLE tasks ADD COLUMN myday_pos INTEGER
    """,
    # 2026-11-26：完成重复任务时生成的下一次是哪条（取消完成时收回它，见文件头）。不对外
    """
    ALTER TABLE tasks ADD COLUMN next_id TEXT
    """,
    # 2026-12-16：「我的一天」里手动放的时段（见文件头）。null = 没放过
    """
    ALTER TABLE tasks ADD COLUMN day_part TEXT
    """,
    # 2026-12-18：网页推送（到点提醒，见「网页推送」一节）。push_subs = 开了提醒的浏览器（endpoint 是推送服务给的地址）；
    # push_fired = 每条任务推到了哪一次（slot 是用户时区的 YYYY-MM-DDTHH:MM，at 是推的时候，UTC 秒）
    """
    CREATE TABLE push_subs (
      id TEXT PRIMARY KEY,
      owner TEXT NOT NULL REFERENCES users(id),
      endpoint TEXT NOT NULL UNIQUE,
      p256dh TEXT NOT NULL,
      auth TEXT NOT NULL,
      label TEXT NOT NULL DEFAULT '',
      created_at INTEGER NOT NULL,
      last_ok_at INTEGER,
      last_error TEXT
    );
    CREATE INDEX push_subs_owner ON push_subs(owner);
    CREATE TABLE push_fired (
      task_id TEXT PRIMARY KEY,
      slot TEXT NOT NULL,
      at INTEGER NOT NULL
    )
    """,
]


# ---------------------------------------------------------------------------
# 连接 / 事务 / 迁移
# ---------------------------------------------------------------------------

def connect(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(path), timeout=10, isolation_level=None)  # 自己管事务
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    conn.execute("PRAGMA busy_timeout=10000")
    migrate(conn)
    return conn


@contextmanager
def tx(conn):
    conn.execute("BEGIN IMMEDIATE")
    try:
        yield
    except BaseException:
        conn.execute("ROLLBACK")
        raise
    conn.execute("COMMIT")


def migrate(conn):
    """PRAGMA user_version 记到第几步。两个进程同时第一次启动：锁内再看一眼版本，不会重复建表。"""
    for i, script in enumerate(MIGRATIONS):
        if conn.execute("PRAGMA user_version").fetchone()[0] > i:
            continue
        with tx(conn):
            if conn.execute("PRAGMA user_version").fetchone()[0] > i:
                continue
            for stmt in script.split(";"):
                if stmt.strip():
                    conn.execute(stmt)
            conn.execute(f"PRAGMA user_version = {i + 1}")


# ---------------------------------------------------------------------------
# 小工具：时间、校验
# ---------------------------------------------------------------------------

def now_ts():
    return int(time.time())


def new_id():
    return secrets.token_urlsafe(12)


def user_tz(conn, uid):
    row = conn.execute("SELECT tz FROM users WHERE id = ?", (uid,)).fetchone()
    return ZoneInfo(row["tz"] if row else DEFAULT_TZ)


def local_now(tz, now=None):
    return datetime.fromtimestamp(now if now is not None else time.time(), tz)


def today_for(conn, uid, now=None):
    return local_now(user_tz(conn, uid), now).date()


def to_utc(local_str, tz):
    return int(datetime.strptime(local_str, "%Y-%m-%dT%H:%M").replace(tzinfo=tz).timestamp())


def _client_id(v):
    if v is None:
        return new_id()
    if not isinstance(v, str) or not _ID_RE.fullmatch(v):
        raise Invalid("id 格式不对")
    return v


def _text(v, what, maxlen):
    """单行文字：换行并成空格、去头尾空白，不许空。"""
    if not isinstance(v, str):
        raise Invalid(f"{what}要是文字")
    v = re.sub(r"\s*[\r\n]+\s*", " ", v).strip()
    if not v:
        raise Invalid(f"{what}不能为空")
    if len(v) > maxlen:
        raise Invalid(f"{what}最长 {maxlen} 个字")
    return v


def _note(v):
    if not isinstance(v, str):
        raise Invalid("备注要是文字")
    if len(v) > NOTE_MAX:
        raise Invalid(f"备注最长 {NOTE_MAX} 个字")
    return v.rstrip()


def _bool(v, what):
    if not isinstance(v, bool):
        raise Invalid(f"{what}要是 true / false")
    return v


IMPORTANCE_MAX = 2  # 0 普通 / 1 重要 / 2 紧急（见文件头）


def _importance(v):
    if isinstance(v, bool) or not isinstance(v, int) or not 0 <= v <= IMPORTANCE_MAX:
        raise Invalid("importance 只能是 0（普通）/ 1（重要）/ 2（紧急）")
    return v


def _date_or_none(v, what="日期"):
    if v is None:
        return None
    try:
        d = date.fromisoformat(v) if isinstance(v, str) and len(v) == 10 else None
    except ValueError:
        d = None
    if d is None:
        raise Invalid(f"{what}格式要是 YYYY-MM-DD")
    if not lunarcal.DATE_MIN <= d <= lunarcal.DATE_MAX:
        raise Invalid(f"{what}只能在 1901～2099 年之间")
    return d.isoformat()


DAY_PARTS = ("morning", "noon", "afternoon", "evening", "none")


def _day_part(v):
    if v is None or (isinstance(v, str) and v in DAY_PARTS):
        return v
    raise Invalid("day_part 只能是 null 或 " + " / ".join(DAY_PARTS))


def _datetime_or_none(v):
    if v is None:
        return None
    if not isinstance(v, str) or not _DT_RE.fullmatch(v):
        raise Invalid("提醒时间格式要是 YYYY-MM-DDTHH:MM")
    try:
        datetime.strptime(v, "%Y-%m-%dT%H:%M")
    except ValueError:
        raise Invalid("提醒时间不对") from None
    _date_or_none(v[:10], "提醒日期")
    return v


def _shift(local_str, days):
    """提醒跟着截止日期挪 days 天，钟点不变。"""
    if not local_str or not days:
        return local_str
    dt = datetime.strptime(local_str, "%Y-%m-%dT%H:%M") + timedelta(days=days)
    return dt.strftime("%Y-%m-%dT%H:%M")


FOLLOW_EVERY_MIN = 10
FOLLOW_EVERY_MAX = 7 * 24 * 60
FOLLOW_TIMES_MAX = 10


def _follow_or_none(v):
    """{"every": 分钟, "times": 次数} → (every, times)；None → (None, None)。别的键（at / next，原样回传的）不管。"""
    if v is None:
        return None, None
    if not isinstance(v, dict):
        raise Invalid('跟进提醒格式要是 {"every": 分钟, "times": 次数}')
    every, times = v.get("every"), v.get("times", 1)
    if isinstance(every, bool) or not isinstance(every, int) or not FOLLOW_EVERY_MIN <= every <= FOLLOW_EVERY_MAX:
        raise Invalid(f"跟进间隔要是 {FOLLOW_EVERY_MIN}～{FOLLOW_EVERY_MAX} 分钟的整数")
    if isinstance(times, bool) or not isinstance(times, int) or not 1 <= times <= FOLLOW_TIMES_MAX:
        raise Invalid(f"跟进次数要是 1～{FOLLOW_TIMES_MAX} 的整数")
    return every, times


def follow_slot(remind_at, every, k):
    """第 k 次跟进的本地时间。按墙上时间加：09:00 隔 690 分钟 = 20:30，换夏令时那天也是 20:30。"""
    dt = datetime.strptime(remind_at, "%Y-%m-%dT%H:%M") + timedelta(minutes=every * k)
    return dt.strftime("%Y-%m-%dT%H:%M")


def arm_follow(remind_at, every, times, tz, now):
    """提醒已经发了（或本来就过了点）：(已经过去的次数, 下一次的 UTC 秒 或 None)。过了点的不补发。"""
    for k in range(1, times + 1):
        utc = to_utc(follow_slot(remind_at, every, k), tz)
        if utc > now:
            return k - 1, utc
    return times, None


# ---------------------------------------------------------------------------
# 行 → JSON
# ---------------------------------------------------------------------------

def _list_dict(r):
    return {"id": r["id"], "name": r["name"], "color": r["color"], "icon": r["icon"],
            "is_default": bool(r["is_default"]), "sort": r["sort"], "sort_desc": bool(r["sort_desc"]),
            "position": r["position"], "created_at": r["created_at"]}


def _step_dict(r):
    return {"id": r["id"], "title": r["title"], "done": bool(r["done"]), "position": r["position"]}


def _follow_dict(r):
    """{every, times, at: 每一次的本地时间, next: 没完成的话下一次会在哪个时间发（null = 不会再发）}"""
    if not r["follow_every"] or not r["remind_at"]:
        return None
    every, times = r["follow_every"], r["follow_times"]
    at = [follow_slot(r["remind_at"], every, k) for k in range(1, times + 1)]
    if r["completed_at"] is not None:
        nxt = None
    elif not r["reminded"]:
        nxt = at[0]  # 提醒还没发：发了以后从第一次跟进算起
    elif r["follow_utc"] is not None and r["follow_done"] < times:
        nxt = at[r["follow_done"]]
    else:
        nxt = None
    return {"every": every, "times": times, "at": at, "next": nxt}


def _task_dict(r, steps):
    rule = json.loads(r["repeat"]) if r["repeat"] else None
    return {"id": r["id"], "list_id": r["list_id"], "title": r["title"], "note": r["note"],
            "important": bool(r["important"]), "importance": r["important"], "my_day": r["my_day"], "due": r["due"],
            "remind_at": r["remind_at"], "reminded": bool(r["reminded"]), "follow_up": _follow_dict(r),
            # 说法只有服务端这一份（repeat.describe），前端直接显示 repeat_text
            "repeat": rule, "repeat_text": rp.describe(rule) if rule else "",
            "completed_at": r["completed_at"], "position": r["position"], "myday_pos": r["myday_pos"],
            "day_part": r["day_part"], "created_at": r["created_at"], "updated_at": r["updated_at"], "steps": steps}


def _steps_of(conn, task_id):
    rows = conn.execute("SELECT * FROM steps WHERE task_id = ? ORDER BY position, created_at", (task_id,))
    return [_step_dict(r) for r in rows]


def get_task(conn, uid, tid):
    r = conn.execute("SELECT * FROM tasks WHERE id = ? AND owner = ?", (tid, uid)).fetchone()
    if r is None:
        raise NotFound("找不到这条任务")
    return _task_dict(r, _steps_of(conn, tid))


def _owned_list(conn, uid, lid):
    if not isinstance(lid, str):
        raise Invalid("清单 id 不对")
    r = conn.execute("SELECT * FROM lists WHERE id = ? AND owner = ?", (lid, uid)).fetchone()
    if r is None:
        raise NotFound("找不到这个清单")
    return r


# ---------------------------------------------------------------------------
# 变更流水：任务的增删改，跟改动写在同一个事务里（写了数据就一定有流水，反过来也是）
# ---------------------------------------------------------------------------

# 谁在改：web / api:<令牌名> / bot。app.py 每个请求设一次，bot.py 处理按钮时设；没设（测试、脚本）是空串。
VIA = contextvars.ContextVar("todo_via", default="")
CHANGES_KEEP_DAYS = 60
CHANGES_PAGE_MAX = 500


@contextmanager
def acting_as(via):
    token = VIA.set(via)
    try:
        yield
    finally:
        VIA.reset(token)


def _log(conn, uid, action, tid, title, fields, now):
    conn.execute("INSERT INTO changes (owner, at, via, action, task_id, title, fields) VALUES (?, ?, ?, ?, ?, ?, ?)",
                 (uid, now, VIA.get(), action, tid, title, json.dumps(sorted(set(fields)))))


def _log_task(conn, uid, action, tid, fields, now):
    title = conn.execute("SELECT title FROM tasks WHERE id = ?", (tid,)).fetchone()[0]
    _log(conn, uid, action, tid, title, fields, now)


def _cursor(conn):
    """流水最新的 id（含已经清掉的）。读快照前先拿它：之后的改动下次 /api/changes 一定拿得到（顶多重复，不会漏）。"""
    row = conn.execute("SELECT seq FROM sqlite_sequence WHERE name = 'changes'").fetchone()
    return row[0] if row else 0


def changes_since(conn, uid, since=None, limit=100):
    """since 之后的流水（按 id 从旧到新，一页最多 limit 条），外加涉及到的任务现在的样子（删了的是 None）。

    gap = since 之后有流水已经被清掉了（超过 CHANGES_KEEP_DAYS 天），或者 since 比库里最新的还大（库退回过备份）：
    调用方该重新读一遍全量（/api/bootstrap 或 /api/open），再从回的 cursor 接着拉。
    """
    if since is not None and (isinstance(since, bool) or not isinstance(since, int) or since < 0):
        raise Invalid("since 要是不小于 0 的整数（上次回的 cursor）")
    if isinstance(limit, bool) or not isinstance(limit, int) or not 1 <= limit <= CHANGES_PAGE_MAX:
        raise Invalid(f"limit 要是 1～{CHANGES_PAGE_MAX} 的整数")
    conn.execute("BEGIN")  # 一个读快照：最新 id 和流水对得上，别人这时候写进来的下次再拿
    try:
        latest = _cursor(conn)
        first = conn.execute("SELECT MIN(id) FROM changes").fetchone()[0]
        first = latest + 1 if first is None else first
        gap = since is not None and (since > latest or since + 1 < first)
        rows = conn.execute("SELECT * FROM changes WHERE owner = ? AND id > ? ORDER BY id LIMIT ?",
                            (uid, since or 0, limit + 1)).fetchall()
        more = len(rows) > limit
        rows = rows[:limit]
        tasks = {}
        for r in rows:
            if r["task_id"] not in tasks:
                try:
                    tasks[r["task_id"]] = get_task(conn, uid, r["task_id"])
                except NotFound:
                    tasks[r["task_id"]] = None
    finally:
        conn.execute("COMMIT")
    return {
        "cursor": rows[-1]["id"] if more else latest,
        "latest": latest,
        "more": more,
        "gap": gap,
        "events": [{"id": r["id"], "at": r["at"], "via": r["via"], "action": r["action"], "task_id": r["task_id"],
                    "title": r["title"], "fields": json.loads(r["fields"])} for r in rows],
        "tasks": tasks,
    }


def prune_changes(conn, now=None, keep_days=CHANGES_KEEP_DAYS):
    with tx(conn):
        conn.execute("DELETE FROM changes WHERE at < ?", ((now or now_ts()) - keep_days * 86400,))


# ---------------------------------------------------------------------------
# 用户 / 首页数据 / 设置
# ---------------------------------------------------------------------------

def ensure_user(conn, uid, now=None):
    """第一次来的人：建用户 + 默认清单「任务」。先只读查一遍，已有的不进写锁。"""
    if conn.execute("SELECT 1 FROM lists WHERE owner = ? AND is_default = 1", (uid,)).fetchone():
        return
    now = now or now_ts()
    with tx(conn):
        conn.execute("INSERT OR IGNORE INTO users (id, tz, created_at) VALUES (?, ?, ?)", (uid, DEFAULT_TZ, now))
        if not conn.execute("SELECT 1 FROM lists WHERE owner = ? AND is_default = 1", (uid,)).fetchone():
            conn.execute("INSERT INTO lists (id, owner, name, is_default, position, created_at, updated_at) "
                         "VALUES (?, ?, '任务', 1, 0, ?, ?)", (new_id(), uid, now, now))


def bootstrap(conn, uid, now=None):
    ensure_user(conn, uid, now)
    cursor = _cursor(conn)  # 先拿游标再读数据：智能体拿它接着 /api/changes，不会漏改动
    user = conn.execute("SELECT * FROM users WHERE id = ?", (uid,)).fetchone()
    lists = [_list_dict(r) for r in conn.execute(
        "SELECT * FROM lists WHERE owner = ? ORDER BY is_default DESC, position, created_at", (uid,))]
    steps = {}
    for r in conn.execute("SELECT s.* FROM steps s JOIN tasks t ON t.id = s.task_id WHERE t.owner = ? "
                          "ORDER BY s.position, s.created_at", (uid,)):
        steps.setdefault(r["task_id"], []).append(_step_dict(r))
    tasks = [_task_dict(r, steps.get(r["id"], [])) for r in conn.execute(
        "SELECT * FROM tasks WHERE owner = ? ORDER BY position, created_at", (uid,))]
    return {
        "me": {"id": uid, "tz": user["tz"], "settings": json.loads(user["settings"] or "{}")},
        "today": local_now(ZoneInfo(user["tz"]), now).date().isoformat(),
        "lists": lists,
        "tasks": tasks,
        "cursor": cursor,
    }


_SMART = ("myday", "important", "planned", "all")
# 标题栏按钮的顺序（2026-11-29 用户要的：想互换推迟和批量完成）：没列到的照默认顺序排在后面，「清单选项」总在最后不参与
HEAD_BTNS = ("postpone-all", "complete-many", "suggest", "sort")
_HHMM_RE = re.compile(r"^([01]\d|2[0-3]):[0-5]\d$")


def _check_setting(key, value):
    if key == "theme":
        ok = value in ("auto", "light", "dark")
    elif key == "digest_at":  # 每日汇总几点发（用户时区的 HH:MM），空串 = 不发
        ok = value == "" or (isinstance(value, str) and bool(_HHMM_RE.fullmatch(value)))
    elif key in ("lunar", "holidays", "new_on_top", "sound"):  # sound：勾完成「叮」一声（网页）
        ok = isinstance(value, bool)
    elif key == "week_start":
        ok = value in (0, 1) and not isinstance(value, bool)
    elif key == "head_order":
        ok = isinstance(value, list) and all(v in HEAD_BTNS for v in value) and len(set(value)) == len(value)
    elif key.startswith("sort.") and key[5:] in _SMART:
        ok = value in SORTS
    elif key.startswith("desc.") and key[5:] in _SMART:
        ok = isinstance(value, bool)
    else:
        raise Invalid(f"不认识的设置：{key}")
    if not ok:
        raise Invalid(f"设置 {key} 的值不对")


def update_settings(conn, uid, data):
    if not isinstance(data, dict) or not data:
        raise Invalid("没有要改的设置")
    for k, v in data.items():
        _check_setting(k, v)
    ensure_user(conn, uid)
    with tx(conn):
        cur = json.loads(conn.execute("SELECT settings FROM users WHERE id = ?", (uid,)).fetchone()[0] or "{}")
        cur.update(data)
        conn.execute("UPDATE users SET settings = ? WHERE id = ?", (json.dumps(cur, ensure_ascii=False), uid))
    return cur


# ---------------------------------------------------------------------------
# API 令牌：Authorization: Bearer td_…，权限 = 令牌主人本人（只到数据接口，见 app.py gate）
# ---------------------------------------------------------------------------

TOKEN_PREFIX = "td_"
TOKEN_NAME_MAX = 50
TOKENS_PER_USER = 20
_TOKEN_TOUCH_EVERY = 300  # last_used_at 最多 5 分钟写一次：智能体每个请求都写库没必要


def _token_hash(raw):
    return hashlib.sha256(raw.encode()).hexdigest()


def _token_dict(r):
    return {"id": r["id"], "name": r["name"], "hint": r["hint"],
            "created_at": r["created_at"], "last_used_at": r["last_used_at"]}


def list_tokens(conn, uid):
    return [_token_dict(r) for r in conn.execute(
        "SELECT * FROM api_tokens WHERE owner = ? ORDER BY created_at, id", (uid,))]


def create_token(conn, uid, data, now=None):
    """回 (令牌信息, 令牌原文)。原文不落库，丢了只能删掉重建。"""
    now = now or now_ts()
    if not isinstance(data, dict):
        raise Invalid("格式不对")
    name = _text(data.get("name"), "名字", TOKEN_NAME_MAX)
    ensure_user(conn, uid)
    raw = TOKEN_PREFIX + secrets.token_urlsafe(32)
    tid = new_id()
    with tx(conn):
        n = conn.execute("SELECT COUNT(*) FROM api_tokens WHERE owner = ?", (uid,)).fetchone()[0]
        if n >= TOKENS_PER_USER:
            raise Invalid(f"最多 {TOKENS_PER_USER} 个令牌，先删掉不用的")
        conn.execute("INSERT INTO api_tokens (id, owner, name, hash, hint, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                     (tid, uid, name, _token_hash(raw), raw[-4:], now))
    r = conn.execute("SELECT * FROM api_tokens WHERE id = ?", (tid,)).fetchone()
    return _token_dict(r), raw


def delete_token(conn, uid, tid):
    with tx(conn):
        if conn.execute("DELETE FROM api_tokens WHERE id = ? AND owner = ?", (tid, uid)).rowcount == 0:
            raise NotFound("找不到这个令牌")


def token_owner(conn, raw, now=None):
    """令牌原文 → (主人的 uid, 令牌名)；不认识回 None。"""
    if not isinstance(raw, str) or not raw.startswith(TOKEN_PREFIX) or len(raw) > 100:
        return None
    r = conn.execute("SELECT id, owner, name, last_used_at FROM api_tokens WHERE hash = ?",
                     (_token_hash(raw),)).fetchone()
    if r is None:
        return None
    now = now or now_ts()
    if r["last_used_at"] is None or now - r["last_used_at"] >= _TOKEN_TOUCH_EVERY:
        with tx(conn):
            conn.execute("UPDATE api_tokens SET last_used_at = ? WHERE id = ?", (now, r["id"]))
    return r["owner"], r["name"]


# ---------------------------------------------------------------------------
# 清单
# ---------------------------------------------------------------------------

def _color(v):
    if v not in ("",) + COLORS:
        raise Invalid("不认识的颜色")
    return v


def _icon(v):
    if not isinstance(v, str) or len(v) > 8 or any(c.isspace() for c in v):
        raise Invalid("图标只能是一个表情")
    return v


def create_list(conn, uid, data, now=None):
    now = now or now_ts()
    lid = _client_id(data.get("id"))
    name = _text(data.get("name"), "清单名", LIST_NAME_MAX)
    color = _color(data.get("color", ""))
    icon = _icon(data.get("icon", ""))
    ensure_user(conn, uid)
    try:
        with tx(conn):
            pos = conn.execute("SELECT COALESCE(MAX(position), 0) + 1 FROM lists WHERE owner = ?", (uid,)).fetchone()[0]
            conn.execute("INSERT INTO lists (id, owner, name, color, icon, position, created_at, updated_at) "
                         "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", (lid, uid, name, color, icon, pos, now, now))
    except sqlite3.IntegrityError:
        raise Conflict("id 已存在") from None
    return _list_dict(_owned_list(conn, uid, lid))


def update_list(conn, uid, lid, data, now=None):
    now = now or now_ts()
    row = _owned_list(conn, uid, lid)
    fields = {}
    if "name" in data:
        if row["is_default"]:
            raise Invalid("「任务」清单不能改名")
        fields["name"] = _text(data["name"], "清单名", LIST_NAME_MAX)
    if "color" in data:
        fields["color"] = _color(data["color"])
    if "icon" in data:
        fields["icon"] = _icon(data["icon"])
    if "sort" in data:
        if data["sort"] not in SORTS:
            raise Invalid("不认识的排序方式")
        fields["sort"] = data["sort"]
    if "sort_desc" in data:
        fields["sort_desc"] = int(_bool(data["sort_desc"], "倒序"))
    if not fields:
        raise Invalid("没有要改的")
    fields["updated_at"] = now
    with tx(conn):
        conn.execute(f"UPDATE lists SET {', '.join(k + ' = ?' for k in fields)} WHERE id = ? AND owner = ?",
                     (*fields.values(), lid, uid))
    return _list_dict(_owned_list(conn, uid, lid))


def delete_list(conn, uid, lid, now=None):
    now = now or now_ts()
    row = _owned_list(conn, uid, lid)
    if row["is_default"]:
        raise Invalid("「任务」清单不能删")
    with tx(conn):
        for t in conn.execute("SELECT id, title FROM tasks WHERE list_id = ? AND owner = ?", (lid, uid)).fetchall():
            _log(conn, uid, "deleted", t["id"], t["title"], [], now)
        conn.execute("DELETE FROM lists WHERE id = ? AND owner = ?", (lid, uid))  # 任务、步骤跟着级联删


# ---------------------------------------------------------------------------
# 任务
# ---------------------------------------------------------------------------

def _top_position(conn, list_id):
    return conn.execute("SELECT COALESCE(MIN(position), 1) - 1 FROM tasks WHERE list_id = ?",
                        (list_id,)).fetchone()[0]


def create_task(conn, uid, data, now=None):
    """新任务放在清单最上面。除了标题，其余字段（截止、提醒、重复……）走 update_task 那一套。"""
    now = now or now_ts()
    if not isinstance(data, dict):
        raise Invalid("格式不对")
    tid = _client_id(data.get("id"))
    title = _text(data.get("title"), "标题", TITLE_MAX)
    ensure_user(conn, uid)
    if data.get("list_id") is None:
        lid = conn.execute("SELECT id FROM lists WHERE owner = ? AND is_default = 1", (uid,)).fetchone()[0]
    else:
        lid = _owned_list(conn, uid, data["list_id"])["id"]
    rest = {k: v for k, v in data.items() if k not in ("id", "title", "list_id")}
    try:
        with tx(conn):
            conn.execute("INSERT INTO tasks (id, owner, list_id, title, position, created_at, updated_at) "
                         "VALUES (?, ?, ?, ?, ?, ?, ?)", (tid, uid, lid, title, _top_position(conn, lid), now, now))
            created_id = _apply(conn, uid, tid, rest, now)["created"] if rest else None
            _log(conn, uid, "created", tid, title, [], now)
            if created_id:
                _log_task(conn, uid, "created", created_id, [], now)
    except sqlite3.IntegrityError:
        raise Conflict("id 已存在") from None
    return get_task(conn, uid, tid)


def update_task(conn, uid, tid, data, now=None):
    """改任务。回 (改完的任务, 完成重复任务时生成的下一次 或 None)。什么都没变就不记流水。"""
    r = patch_task(conn, uid, tid, data, now)
    return r["task"], r["created"]


def patch_task(conn, uid, tid, data, now=None):
    """同 update_task，回 {"task", "created": 生成的下一次 或 None, "removed": 取消完成时收回的下一次的 id 或 None}。"""
    now = now or now_ts()
    if not isinstance(data, dict) or not data:
        raise Invalid("没有要改的")
    with tx(conn):
        res = _apply(conn, uid, tid, data, now)
        if res["removed"]:
            _log(conn, uid, "deleted", res["removed"][0], res["removed"][1], [], now)
        if res["action"]:
            _log(conn, uid, res["action"], tid, res["title"], res["fields"], now)
        if res["created"]:
            _log_task(conn, uid, "created", res["created"], [], now)
    created_id = res["created"]
    return {"task": get_task(conn, uid, tid), "created": get_task(conn, uid, created_id) if created_id else None,
            "removed": res["removed"][0] if res["removed"] else None}


_TASK_KEYS = {"title", "note", "important", "importance", "my_day", "list_id", "due", "remind_at", "repeat", "completed",
              "follow_up", "postpone", "postpone_to", "day_part"}
# 记进流水的列 → 接口里的字段名。reminded / remind_utc / follow_done / follow_utc / position 是内部状态，不记。
# important 列是档位（importance）；星标亮没亮（important）也变了的话另记一笔，见 _apply 末尾
_LOGGED = {"title": "title", "note": "note", "important": "importance", "my_day": "my_day", "list_id": "list_id",
           "due": "due", "remind_at": "remind_at", "repeat": "repeat", "completed_at": "completed",
           "follow_every": "follow_up", "follow_times": "follow_up", "day_part": "day_part"}


def _apply(conn, uid, tid, data, now):
    """在调用方的事务里改一条任务。回 {created: 生成的下一次的 id 或 None, removed: 收回的下一次 (id, 标题) 或 None,
    action / fields: 记流水用, title}。"""
    unknown = set(data) - _TASK_KEYS
    if unknown:
        raise Invalid(f"不认识的字段：{', '.join(sorted(unknown))}")
    row = conn.execute("SELECT * FROM tasks WHERE id = ? AND owner = ?", (tid, uid)).fetchone()
    if row is None:
        raise NotFound("找不到这条任务")
    tz = user_tz(conn, uid)
    today = local_now(tz, now).date()
    f = {}

    if "title" in data:
        f["title"] = _text(data["title"], "标题", TITLE_MAX)
    if "note" in data:
        f["note"] = _note(data["note"])
    if "important" in data and "importance" in data:
        raise Invalid("important 和 importance 只传一个")
    if "importance" in data:
        f["important"] = _importance(data["importance"])
    elif "important" in data:  # 老字段：true = 至少「重要」（已经是紧急的不降档），false = 普通
        f["important"] = max(row["important"], 1) if _bool(data["important"], "重要") else 0
    if "my_day" in data:
        f["my_day"] = today.isoformat() if _bool(data["my_day"], "我的一天") else None
    if "day_part" in data:
        f["day_part"] = _day_part(data["day_part"])
    if "list_id" in data and data["list_id"] != row["list_id"]:
        f["list_id"] = _owned_list(conn, uid, data["list_id"])["id"]
        f["position"] = _top_position(conn, f["list_id"])

    due = row["due"]
    rule = json.loads(row["repeat"]) if row["repeat"] else None
    remind_at = row["remind_at"]

    if "remind_at" in data:
        remind_at = _datetime_or_none(data["remind_at"])
    if "postpone_to" in data and "postpone" not in data:
        raise Invalid("postpone_to 要跟 postpone 一起传")
    if "postpone" in data:
        mode = _postpone_mode(data["postpone"])
        to = _postpone_to(data.get("postpone_to", "tomorrow"))
        clash = [k for k in _NOT_WITH_POSTPONE if k in data]
        if clash:
            raise Invalid(f"postpone 不能跟 {', '.join(clash)} 一起改")
        due, remind_at, rule, f["my_day"] = _postpone(row, rule, mode, today, to)
    if "due" in data:
        due = _date_or_none(data["due"], "截止日期")
        if due is None:
            rule = None  # 没有截止日期就没法重复（跟 Microsoft To Do 一样）
        elif rule and "repeat" not in data:
            d = date.fromisoformat(due)
            rule, _first = rp.place(rp.rederive(rule, d) if rule.get("auto") else rule, d)
    if "repeat" in data:
        if data["repeat"] is None:
            rule = None
        else:
            rule = rp.normalize(data["repeat"])
            base = date.fromisoformat(due) if due else (date.fromisoformat(remind_at[:10]) if remind_at else today)
            rule, first = rp.place(rule, base)
            if due and remind_at and "remind_at" not in data:
                remind_at = _shift(remind_at, (first - date.fromisoformat(due)).days)
            due = first.isoformat()
    f["due"] = due
    f["repeat"] = json.dumps(rule, ensure_ascii=False) if rule else None

    if remind_at != row["remind_at"] or "remind_at" in data:
        f["remind_at"] = remind_at
        f["remind_utc"] = to_utc(remind_at, tz) if remind_at else None
        # 设成过去的时间不补发（跟 To Do 一样）；将来的时间重新挂上
        f["reminded"] = 1 if f["remind_utc"] is not None and f["remind_utc"] <= now else 0

    every, times = row["follow_every"], row["follow_times"]
    if "follow_up" in data:
        every, times = _follow_or_none(data["follow_up"])
        if every and not remind_at:
            raise Invalid("跟进提醒要先设提醒时间")
    if not remind_at:
        every = times = None  # 去掉提醒 = 跟进也去掉（跟去掉截止日期 = 去掉重复一样）
    f["follow_every"], f["follow_times"] = every, times

    created_id = removed = None
    if "completed" in data:
        done = _bool(data["completed"], "完成")
        if done and row["completed_at"] is None:
            f["completed_at"] = now
            if rule and due:
                created_id = _spawn_next(conn, uid, row, f, rule, date.fromisoformat(due), today, now)
                f["repeat"] = None  # 这一条成了普通的已完成任务：规则在下一次身上
                f["next_id"] = created_id
        elif not done and row["completed_at"] is not None:
            f["completed_at"] = None
            f["next_id"] = None
            nxt = row["next_id"] and conn.execute(
                "SELECT id, title, repeat, created_at, updated_at, completed_at FROM tasks WHERE id = ? AND owner = ?",
                (row["next_id"], uid)).fetchone()
            # 下一次还原样（没完成、没改过）→ 收回，规则还给这一条；这次改了重复 / 截止日期就不收回（两条都按新的来）
            if (nxt and nxt["completed_at"] is None and nxt["updated_at"] == nxt["created_at"] and nxt["repeat"]
                    and f["repeat"] is None and not ({"repeat", "due", "postpone"} & set(data))):
                conn.execute("DELETE FROM tasks WHERE id = ?", (nxt["id"],))
                f["repeat"] = nxt["repeat"]
                removed = (nxt["id"], nxt["title"])
            utc = f.get("remind_utc", row["remind_utc"])
            if utc is not None and utc > now:
                f["reminded"] = 0

    if "follow_up" in data or "remind_at" in f or "completed" in data:
        _set_follow_state(f, row, tz, now)

    f["updated_at"] = now
    conn.execute(f"UPDATE tasks SET {', '.join(k + ' = ?' for k in f)} WHERE id = ? AND owner = ?",
                 (*f.values(), tid, uid))

    changed = {_LOGGED[k] for k, v in f.items() if k in _LOGGED and v != row[k]}
    if "important" in f and bool(f["important"]) != bool(row["important"]):
        changed.add("important")
    if created_id or removed:
        changed.discard("repeat")  # 规则在这一条和下一次之间挪来挪去：不算「改了重复」
    action = None
    if "completed" in changed:
        changed.discard("completed")
        action = "completed" if f["completed_at"] is not None else "uncompleted"
    elif changed:
        action = "updated"
    return {"created": created_id, "removed": removed, "action": action, "fields": sorted(changed),
            "title": f.get("title", row["title"])}


_NOT_WITH_POSTPONE = ("my_day", "due", "remind_at", "repeat", "completed")
POSTPONE_MODES = ("keep", "shift")


def _postpone_mode(v):
    """true = keep。keep = 重复日期不变（只挪这一次）；shift = 按推迟的日期重算以后的重复（repeat.rebase）。"""
    if v is True:
        return "keep"
    if isinstance(v, str) and v in POSTPONE_MODES:
        return v
    raise Invalid('postpone 只能是 true / "keep" / "shift"')


def _postpone_to(v):
    if v in ("tomorrow", "today"):
        return v
    raise Invalid('postpone_to 只能是 "tomorrow" / "today"')


def _postpone(row, rule, mode, today, to="tomorrow"):
    """「推迟到明天」（2026-11-20）：今天没空做，挪到明天。回 (due, remind_at, rule, my_day)。
    - 截止日期是今天或更早 → 明天。重复任务两种排法（用户定的）：
        keep  重复日期不变：规则不动，只挪这一次（「每周四」还是每周四，完成后照规则排下一次）
        shift 按推迟的日期重算：规则从明天重新排（「每周四」→「每周六」、「每 3 天」从明天数），见 repeat.rebase
    - 截止日期还没到（或没有）、手动加进了今天的「我的一天」→ my_day 记成明天的日期：明天自动在「我的一天」里，
      截止日期、重复都不动（不凭空加截止日期）
    - 提醒在今天或更早 → 明天同一时间；跟进跟着重算
    to="today"（2026-11-26 用户要的「逾期的一键推迟到今天」）：只收逾期的（截止日期早于今天）→ 今天到期，
    两种排法同上（shift 从今天重新排）；提醒在今天以前 → 今天同一时间（已经过了点的不补发）
    """
    if row["completed_at"] is not None:
        raise Invalid("已经完成了，不用推迟")
    if to == "today":
        t0 = today.isoformat()
        due, remind_at = row["due"], row["remind_at"]
        if not due or due >= t0:
            raise Invalid("没有逾期，不用推迟到今天")
        if rule and mode == "shift":
            rule = rp.rebase(rule, today)
        if remind_at and remind_at[:10] < t0:
            remind_at = t0 + remind_at[10:]
        return t0, remind_at, rule, None  # 今天到期，自己会进「我的一天」
    tomorrow = today + timedelta(days=1)
    t0, t1 = today.isoformat(), tomorrow.isoformat()
    due, remind_at, my_day = row["due"], row["remind_at"], row["my_day"]
    if due and due <= t0:
        due = t1
        my_day = None  # 明天到期，自己会进「我的一天」
        if rule and mode == "shift":
            rule = rp.rebase(rule, tomorrow)
    elif my_day == t0:
        my_day = t1
    else:
        raise Invalid("不是今天的任务，不用推迟")
    if remind_at and remind_at[:10] <= t0:
        remind_at = t1 + remind_at[10:]
    return due, remind_at, rule, my_day


def _postpone_view(rule, target):
    """推迟以后（推到的那天之后）重复的说法和接下来三次。"""
    dates, d = [], target
    while len(dates) < 3:
        d = rp.next_after(rule, d)
        if d is None:
            break
        dates.append(d.isoformat())
    return {"repeat_text": rp.describe(rule), "next": dates}


def postpone_preview(conn, uid, ids, now=None, to="tomorrow"):
    """推迟之前先看看两种排法：{"to": 明天（to="today" 时是今天）, "tasks": {id: {"keep": …, "shift": …}}}。
    keep / shift = {"repeat_text", "next": 推到那天之后的三次}；不是重复任务、或者只挪「我的一天」（截止日期不动）的两个都是 null；
    shift 跟 keep 排出来一样（每天之类）也是 null —— 前端只在 shift 不是 null 时才问选哪种。
    """
    if not isinstance(ids, list) or not ids or len(ids) > 500 or not all(isinstance(x, str) for x in ids):
        raise Invalid("ids 要是任务 id 的列表（1～500 个）")
    to = _postpone_to(to)
    today = today_for(conn, uid, now)
    target = today if to == "today" else today + timedelta(days=1)
    out = {}
    for tid in ids:
        row = conn.execute("SELECT * FROM tasks WHERE id = ? AND owner = ?", (tid, uid)).fetchone()
        if row is None:
            raise NotFound("找不到这条任务")
        rule = json.loads(row["repeat"]) if row["repeat"] else None
        due, _r, shifted, _m = _postpone(row, rule, "shift", today, to)  # 顺带校验：已完成 / 不是今天的照样报错
        if not rule or due == row["due"]:
            out[tid] = {"keep": None, "shift": None}
            continue
        keep, shift = _postpone_view(rule, target), _postpone_view(shifted, target)
        out[tid] = {"keep": keep, "shift": None if shift == keep else shift}
    return {"to": target.isoformat(), "tasks": out}


def _set_follow_state(f, row, tz, now):
    """提醒时间 / 跟进设置 / 完成与否变了以后：重算跟进到了第几次、下一次几点发（写进 f）。"""
    def cur(k):
        return f[k] if k in f else row[k]
    every, reminded = cur("follow_every"), cur("reminded")
    if every and reminded and cur("completed_at") is None:
        f["follow_done"], f["follow_utc"] = arm_follow(cur("remind_at"), every, cur("follow_times"), tz, now)
    else:
        f["follow_utc"] = None
        if not (every and reminded):  # 提醒还没发 / 不跟进了：从头算。完成了：留着跟进过几次
            f["follow_done"] = 0


def _spawn_next(conn, uid, row, f, rule, due, today, now):
    nxt = rp.first_on_or_after(rule, max(due + timedelta(days=1), today))
    if nxt is None:
        return None
    tz = user_tz(conn, uid)
    remind_at = _shift(f.get("remind_at", row["remind_at"]), (nxt - due).days)
    remind_utc = to_utc(remind_at, tz) if remind_at else None
    reminded = 1 if remind_utc is not None and remind_utc <= now else 0
    every = f.get("follow_every", row["follow_every"]) if remind_at else None
    times = f.get("follow_times", row["follow_times"]) if remind_at else None
    follow_done, follow_utc = arm_follow(remind_at, every, times, tz, now) if every and reminded else (0, None)
    my_day = today.isoformat() if (f.get("my_day", row["my_day"]) == today.isoformat() and nxt == today) else None
    nid = new_id()
    conn.execute(
        "INSERT INTO tasks (id, owner, list_id, title, note, important, my_day, due, remind_at, remind_utc, reminded,"
        " follow_every, follow_times, follow_done, follow_utc, repeat, position, myday_pos, day_part, created_at, updated_at)"
        " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (nid, uid, f.get("list_id", row["list_id"]), f.get("title", row["title"]), f.get("note", row["note"]),
         f.get("important", row["important"]), my_day, nxt.isoformat(), remind_at, remind_utc, reminded,
         every, times if every else None, follow_done, follow_utc,
         json.dumps(rule, ensure_ascii=False), f.get("position", row["position"]), row["myday_pos"],
         f.get("day_part", row["day_part"]), now, now))
    for s in conn.execute("SELECT * FROM steps WHERE task_id = ? ORDER BY position", (row["id"],)).fetchall():
        conn.execute("INSERT INTO steps (id, task_id, title, done, position, created_at) VALUES (?, ?, ?, 0, ?, ?)",
                     (new_id(), nid, s["title"], s["position"], now))
    return nid


def delete_task(conn, uid, tid, now=None):
    with tx(conn):
        row = conn.execute("SELECT title FROM tasks WHERE id = ? AND owner = ?", (tid, uid)).fetchone()
        if row is None:
            raise NotFound("找不到这条任务")
        conn.execute("DELETE FROM tasks WHERE id = ? AND owner = ?", (tid, uid))
        _log(conn, uid, "deleted", tid, row["title"], [], now or now_ts())


# ---------------------------------------------------------------------------
# 步骤
# ---------------------------------------------------------------------------

def _owned_step(conn, uid, sid):
    r = conn.execute("SELECT s.* FROM steps s JOIN tasks t ON t.id = s.task_id WHERE s.id = ? AND t.owner = ?",
                     (sid, uid)).fetchone()
    if r is None:
        raise NotFound("找不到这个步骤")
    return r


def create_step(conn, uid, tid, data, now=None):
    now = now or now_ts()
    sid = _client_id(data.get("id"))
    title = _text(data.get("title"), "步骤", TITLE_MAX)
    get_task(conn, uid, tid)
    try:
        with tx(conn):
            pos = conn.execute("SELECT COALESCE(MAX(position), 0) + 1 FROM steps WHERE task_id = ?",
                               (tid,)).fetchone()[0]
            conn.execute("INSERT INTO steps (id, task_id, title, position, created_at) VALUES (?, ?, ?, ?, ?)",
                         (sid, tid, title, pos, now))
            conn.execute("UPDATE tasks SET updated_at = ? WHERE id = ?", (now, tid))
            _log_task(conn, uid, "updated", tid, ["steps"], now)
    except sqlite3.IntegrityError:
        raise Conflict("id 已存在") from None
    return _step_dict(_owned_step(conn, uid, sid))


def update_step(conn, uid, sid, data, now=None):
    now = now or now_ts()
    row = _owned_step(conn, uid, sid)
    fields = {}
    if "title" in data:
        fields["title"] = _text(data["title"], "步骤", TITLE_MAX)
    if "done" in data:
        fields["done"] = int(_bool(data["done"], "完成"))
    if not fields:
        raise Invalid("没有要改的")
    with tx(conn):
        conn.execute(f"UPDATE steps SET {', '.join(k + ' = ?' for k in fields)} WHERE id = ?", (*fields.values(), sid))
        conn.execute("UPDATE tasks SET updated_at = ? WHERE id = ?", (now, row["task_id"]))
        if any(row[k] != v for k, v in fields.items()):
            _log_task(conn, uid, "updated", row["task_id"], ["steps"], now)
    return _step_dict(_owned_step(conn, uid, sid))


def delete_step(conn, uid, sid, now=None):
    now = now or now_ts()
    row = _owned_step(conn, uid, sid)
    with tx(conn):
        conn.execute("DELETE FROM steps WHERE id = ?", (sid,))
        conn.execute("UPDATE tasks SET updated_at = ? WHERE id = ?", (now, row["task_id"]))
        _log_task(conn, uid, "updated", row["task_id"], ["steps"], now)


# ---------------------------------------------------------------------------
# 拖动排序：前端把整组 id 按新顺序发上来，服务端照着编 1..n
# ---------------------------------------------------------------------------

def reorder(conn, uid, kind, ids, parent=None, day_part=None, now=None):
    """kind = myday 回 {"myday_pos": {id: 新值}}（别的排过的任务也顺带重编了，都在里面），其余回 None。
    day_part = {id: 时段}：只给 myday，拖到别的时段时跟顺序一起存（要么都成、要么都不成）。"""
    if not isinstance(ids, list) or not ids or len(ids) > 5000 or not all(isinstance(i, str) for i in ids) \
            or len(set(ids)) != len(ids):
        raise Invalid("顺序列表不对")
    if day_part is not None:
        if kind != "myday":
            raise Invalid("day_part 只能跟 myday 一起传")
        if not isinstance(day_part, dict) or not set(day_part) <= set(ids):
            raise Invalid("day_part 要是 {任务 id: 时段}，id 都得在 ids 里")
    if kind == "myday":
        return _reorder_myday(conn, uid, ids, day_part or {}, now or now_ts())
    if kind == "lists":
        sql = "SELECT id FROM lists WHERE owner = ? AND id IN ({})"
        args = (uid,)
        update = "UPDATE lists SET position = ? WHERE id = ?"
    elif kind == "tasks":
        _owned_list(conn, uid, parent)
        sql = "SELECT id FROM tasks WHERE owner = ? AND list_id = ? AND id IN ({})"
        args = (uid, parent)
        update = "UPDATE tasks SET position = ? WHERE id = ?"
    elif kind == "steps":
        get_task(conn, uid, parent)
        sql = "SELECT s.id FROM steps s JOIN tasks t ON t.id = s.task_id WHERE t.owner = ? AND s.task_id = ? " \
              "AND s.id IN ({})"
        args = (uid, parent)
        update = "UPDATE steps SET position = ? WHERE id = ?"
    else:
        raise Invalid("不认识的排序对象")
    found = {r[0] for r in conn.execute(sql.format(",".join("?" * len(ids))), (*args, *ids))}
    if found != set(ids):
        raise NotFound("有的 id 不在这里")
    with tx(conn):
        for pos, i in enumerate(ids, 1):
            conn.execute(update, (pos, i))


def _reorder_myday(conn, uid, ids, day_part, now):
    """「我的一天」拖完的顺序（网页发的是没完成的那些，不用 parent）。
    连同别的排过、没完成的任务（看不见的：今天勾掉的重复任务生成的明天那条、以前排过的）一起按 _myday_order 重编 1..n。
    day_part：拖到别的时段的那条，同一个事务里改掉（排序不记流水，改时段记）。"""
    with tx(conn):
        marks = ",".join("?" * len(ids))
        cur = {r["id"]: r["myday_pos"] for r in conn.execute(
            f"SELECT id, myday_pos FROM tasks WHERE owner = ? AND id IN ({marks})", (uid, *ids))}
        if len(cur) != len(ids):
            raise NotFound("有的任务不在这里")
        others = conn.execute(
            f"SELECT id, myday_pos, created_at FROM tasks WHERE owner = ? AND completed_at IS NULL "
            f"AND myday_pos IS NOT NULL AND id NOT IN ({marks})", (uid, *ids)).fetchall()
        old = {**cur, **{r["id"]: r["myday_pos"] for r in others}}
        order = _myday_order([(i, cur[i]) for i in ids], [(r["id"], r["myday_pos"], r["created_at"]) for r in others])
        out = {}
        for pos, tid in enumerate(order, 1):
            out[tid] = pos
            if old[tid] != pos:
                conn.execute("UPDATE tasks SET myday_pos = ? WHERE id = ?", (pos, tid))
        for tid, part in day_part.items():
            res = _apply(conn, uid, tid, {"day_part": part}, now)
            if res["action"]:
                _log(conn, uid, res["action"], tid, res["title"], res["fields"], now)
    return {"myday_pos": out}


def _myday_order(new, others):
    """拖完以后谁先谁后（纯函数）。new = [(id, 现在的 myday_pos 或 None)]，按拖完的顺序；
    others = [(id, myday_pos, created_at)]：别的排过、没完成、这次没发上来的。回全部 id 从前到后。

    尽量少动：new 里位置本来就递增的最长一串（最长递增子序列）不动，其余的（拖的那条、没排过的）插进它们之间的空当；
    插在最前 = 排在所有排过的前面，插在最后 = 所有的后面（跟网页「没排过的在最上面」一致）。
    这样看不见的那些跟没动的任务先后不变：今天先勾掉几条重复任务、再拖别的，明天那几条还在原位。
    """
    tails, tail_pos, prev = [], [], {}
    for i, (_, p) in enumerate(new):
        if p is None:
            continue
        k = bisect.bisect_left(tail_pos, p)
        prev[i] = tails[k - 1] if k else None
        if k == len(tails):
            tails.append(i)
            tail_pos.append(p)
        else:
            tails[k], tail_pos[k] = i, p
    at = [None] * len(new)  # 每条排到哪儿（可以是小数，最后统一重编）
    i = tails[-1] if tails else None
    while i is not None:
        at[i] = new[i][1]
        i = prev[i]
    rest = [p for _, p, _ in others]
    i = 0
    while i < len(new):
        if at[i] is not None:
            i += 1
            continue
        j = i
        while j < len(new) and at[j] is None:
            j += 1
        lo = at[i - 1] if i else None
        hi = at[j] if j < len(new) else None
        m = j - i
        if lo is not None and hi is not None:
            at[i:j] = [lo + (hi - lo) * (k + 1) / (m + 1) for k in range(m)]
        elif lo is not None:
            at[i:j] = [max([lo] + rest) + 1 + k for k in range(m)]
        else:
            at[i:j] = [min(([hi] if hi is not None else []) + rest, default=m + 1) - m + k for k in range(m)]
        i = j
    keyed = [(p, 0, k, tid) for k, ((tid, _), p) in enumerate(zip(new, at))]
    keyed += [(p, 1, -created, tid) for tid, p, created in others]  # 跟网页一样：一样大的新建的在前
    return [x[3] for x in sorted(keyed)]


# ---------------------------------------------------------------------------
# 提醒（机器人用）
# ---------------------------------------------------------------------------

def due_reminders(conn, now, limit=50):
    return conn.execute(
        "SELECT t.*, l.name AS list_name, l.is_default AS list_default FROM tasks t JOIN lists l ON l.id = t.list_id "
        "WHERE t.reminded = 0 AND t.completed_at IS NULL AND t.remind_utc IS NOT NULL AND t.remind_utc <= ? "
        "ORDER BY t.remind_utc LIMIT ?", (now, limit)).fetchall()


def due_follow_ups(conn, now, limit=50):
    """到点的跟进提醒（提醒发过了、还没完成）。"""
    return conn.execute(
        "SELECT t.*, l.name AS list_name, l.is_default AS list_default FROM tasks t JOIN lists l ON l.id = t.list_id "
        "WHERE t.completed_at IS NULL AND t.follow_utc IS NOT NULL AND t.follow_utc <= ? "
        "ORDER BY t.follow_utc LIMIT ?", (now, limit)).fetchall()


def next_reminder_utc(conn):
    """下一条要发的（提醒或跟进）是几点：机器人长轮询最多等到那时候。"""
    return conn.execute(
        "SELECT MIN(x) FROM (SELECT MIN(remind_utc) AS x FROM tasks WHERE reminded = 0 AND completed_at IS NULL "
        "AND remind_utc IS NOT NULL UNION ALL SELECT MIN(follow_utc) FROM tasks WHERE follow_utc IS NOT NULL "
        "AND completed_at IS NULL)").fetchone()[0]


def _arm_row(conn, tid, now, sql):
    r = conn.execute("SELECT owner, remind_at, follow_every, follow_times, completed_at FROM tasks WHERE id = ?",
                     (tid,)).fetchone()
    if r is None:
        return
    done, utc = 0, None
    if r["follow_every"] and r["remind_at"] and r["completed_at"] is None:
        done, utc = arm_follow(r["remind_at"], r["follow_every"], r["follow_times"], user_tz(conn, r["owner"]), now)
    conn.execute(sql, (done, utc, tid))


def mark_reminded(conn, tid, now=None):
    """提醒发出去了：挂上第一次跟进（设了的话）。"""
    with tx(conn):
        _arm_row(conn, tid, now or now_ts(), "UPDATE tasks SET reminded = 1, follow_done = ?, follow_utc = ? WHERE id = ?")


def mark_followed(conn, tid, now=None):
    """跟进发出去了：挂上下一次（发晚了错过的几次不补）。"""
    with tx(conn):
        _arm_row(conn, tid, now or now_ts(), "UPDATE tasks SET follow_done = ?, follow_utc = ? WHERE id = ?")


def snooze(conn, uid, tid, local_str, now=None):
    """「稍后提醒」：把提醒改到 local_str（用户时区），重新挂上。"""
    task, _ = update_task(conn, uid, tid, {"remind_at": local_str}, now)
    return task


# ---------------------------------------------------------------------------
# 网页推送（2026-12-18，到点提醒弹在浏览器上；加密、发送在 webpush.py，机器人进程每圈调 webpush.tick）
# 该推哪一次照抄安卓 app 的 core/Remind.kt：两边各响各的，规矩一样。
#   - 一条任务要提醒的时刻 = 提醒本身（reminded = 设的时候就过了点，不算）+ 跟进（follow_up.at；
#     设的时候就过了点的，只算 follow_up.next 起的）。完成了的不推。
#   - 晚了超过 RING_LATE_MAX 的不推（机器人停过，回来别一股脑全推）；只推给那个时刻之前就开了提醒的浏览器。
#   - 每条任务最多推一次（攒了几次只推最近那次），推到哪次记在 push_fired（同 RingLog.fired），
#     ⚠️ 不动 reminded / follow_*：安卓 app 靠 reminded 认「设的时候就过了点」，服务端一改它就不响了。
# ---------------------------------------------------------------------------

RING_LATE_MAX = 24 * 3600
PUSH_SUBS_PER_USER = 20
PUSH_LABEL_MAX = 60


def _push_sub_dict(r):
    return {"id": r["id"], "label": r["label"], "created_at": r["created_at"],
            "last_ok_at": r["last_ok_at"], "last_error": r["last_error"]}


def list_push_subs(conn, uid):
    return [_push_sub_dict(r) for r in conn.execute(
        "SELECT * FROM push_subs WHERE owner = ? ORDER BY created_at, id", (uid,))]


def get_push_sub(conn, uid, sid):
    r = conn.execute("SELECT * FROM push_subs WHERE id = ? AND owner = ?", (sid, uid)).fetchone() \
        if isinstance(sid, str) else None
    if r is None:
        raise NotFound("这个浏览器没开提醒")
    return r


def save_push_sub(conn, uid, endpoint, p256dh, auth, label="", refresh=False, now=None):
    """浏览器报上来的推送订阅（地址、钥匙在 webpush.check_sub 验过）。同一个地址只留一份。
    refresh = 打开网页时补报：只更新这人自己已有的；没有（在别处删了、推送服务说失效了）或是别人的
    （换了人登录：那人的删掉，别把他的提醒推给现在用这个浏览器的人）都回 None，网页那边就当没开。
    新开的从现在算起：以前到点的提醒不补推。"""
    now = now or now_ts()
    label = re.sub(r"\s+", " ", label).strip()[:PUSH_LABEL_MAX] if isinstance(label, str) else ""
    ensure_user(conn, uid, now)
    sid = None
    with tx(conn):
        r = conn.execute("SELECT * FROM push_subs WHERE endpoint = ?", (endpoint,)).fetchone()
        if r is not None and r["owner"] == uid:
            conn.execute("UPDATE push_subs SET p256dh = ?, auth = ?, label = ? WHERE id = ?",
                         (p256dh, auth, label or r["label"], r["id"]))
            sid = r["id"]
        else:
            if r is not None:
                conn.execute("DELETE FROM push_subs WHERE id = ?", (r["id"],))
            if not refresh:
                n = conn.execute("SELECT COUNT(*) FROM push_subs WHERE owner = ?", (uid,)).fetchone()[0]
                if n >= PUSH_SUBS_PER_USER:
                    raise Invalid(f"最多 {PUSH_SUBS_PER_USER} 个浏览器收提醒，先删掉不用的")
                sid = new_id()
                conn.execute("INSERT INTO push_subs (id, owner, endpoint, p256dh, auth, label, created_at) "
                             "VALUES (?, ?, ?, ?, ?, ?, ?)", (sid, uid, endpoint, p256dh, auth, label, now))
    if sid is None:
        return None
    return _push_sub_dict(conn.execute("SELECT * FROM push_subs WHERE id = ?", (sid,)).fetchone())


def delete_push_sub(conn, uid, sid):
    with tx(conn):
        if conn.execute("DELETE FROM push_subs WHERE id = ? AND owner = ?", (sid, uid)).rowcount == 0:
            raise NotFound("这个浏览器没开提醒")


def drop_push_sub(conn, sid):
    """推送服务说这个订阅没了（404 / 410）：浏览器退订了、清了网站数据、太久没上线。"""
    with tx(conn):
        conn.execute("DELETE FROM push_subs WHERE id = ?", (sid,))


def push_result(conn, sid, error, now=None):
    """推完记一笔（设置里给人看）：error 是 None = 推成了。"""
    with tx(conn):
        if error is None:
            conn.execute("UPDATE push_subs SET last_ok_at = ?, last_error = NULL WHERE id = ?", (now or now_ts(), sid))
        else:
            conn.execute("UPDATE push_subs SET last_error = ? WHERE id = ?", (str(error)[:300], sid))


def _rings(r, tz):
    """一条任务要提醒的时刻：[(用户时区时间, UTC 秒, 是不是跟进)]。照抄安卓 core/Remind.kt 的 ringsOf。"""
    if r["remind_at"] is None or r["completed_at"] is not None:
        return []
    fu = _follow_dict(r)
    if fu is None:
        follow = []
    elif not r["reminded"]:
        follow = fu["at"]
    elif fu["next"] is not None:
        follow = [x for x in fu["at"] if x >= fu["next"]]  # 设的时候提醒就过了点：过了的跟进也不补
    else:
        follow = []
    slots = ([] if r["reminded"] else [(r["remind_at"], False)]) + [(x, True) for x in follow]
    return [(s, to_utc(s, tz), f) for s, f in slots]


def _push_owners(conn, allowed=None):
    """开了提醒的人 → 他的订阅（行）。allowed（access.allowed）：只要还在名单里的，移出去的人到点不推、也不叫醒机器人。"""
    out = {}
    for s in conn.execute("SELECT * FROM push_subs ORDER BY created_at, id"):
        out.setdefault(s["owner"], []).append(s)
    return {uid: subs for uid, subs in out.items() if allowed is None or allowed(uid)}


def _remind_rows(conn, uid):
    return conn.execute(
        "SELECT t.*, l.name AS list_name, l.is_default AS list_default FROM tasks t JOIN lists l ON l.id = t.list_id "
        "WHERE t.owner = ? AND t.remind_at IS NOT NULL AND t.completed_at IS NULL", (uid,)).fetchall()


def push_due(conn, now, allowed=None):
    """现在该推的，按时刻排：[{task: 任务行（带 list_name / list_default）, tz, slot, at, follow, subs: [订阅行]}]。"""
    owners = _push_owners(conn, allowed)
    if not owners:
        return []
    fired = {r["task_id"]: r["slot"] for r in conn.execute("SELECT task_id, slot FROM push_fired")}
    out = []
    for uid, subs in owners.items():
        tz = user_tz(conn, uid)
        lo = max(min(s["created_at"] for s in subs), now - RING_LATE_MAX)
        for r in _remind_rows(conn, uid):
            cand = [x for x in _rings(r, tz) if lo < x[1] <= now and x[0] > fired.get(r["id"], "")]
            if cand:
                slot, at, follow = max(cand, key=lambda x: x[1])
                out.append({"task": r, "tz": tz, "slot": slot, "at": at, "follow": follow,
                            "subs": [s for s in subs if s["created_at"] < at]})
    return sorted(out, key=lambda x: x["at"])


def push_next_at(conn, now, allowed=None):
    """以后最早要推的时刻（UTC 秒），没有回 None：机器人长轮询最多等到那时候。"""
    best = None
    for uid in _push_owners(conn, allowed):
        tz = user_tz(conn, uid)
        for r in _remind_rows(conn, uid):
            for _, at, _ in _rings(r, tz):
                if at > now and (best is None or at < best):
                    best = at
    return best


def mark_pushed(conn, task_id, slot, now=None):
    with tx(conn):
        conn.execute("INSERT OR REPLACE INTO push_fired (task_id, slot, at) VALUES (?, ?, ?)",
                     (task_id, slot, now or now_ts()))


def prune_pushed(conn, now=None):
    """太久以前推的不用记了：那一次早出了 RING_LATE_MAX，反正不会再推。⚠️ 别按「完成了 / 删了」清：
    推过 → 完成 → 撤销，会再推一遍（安卓那边踩过）。"""
    with tx(conn):
        conn.execute("DELETE FROM push_fired WHERE at < ?", ((now or now_ts()) - RING_LATE_MAX,))


# ---------------------------------------------------------------------------
# 「还没做」：/api/open、网页「还没做」视图、每日汇总共用这一套分组（前端 state.js 的 openGroups() 照抄）
# ---------------------------------------------------------------------------

OPEN_GROUPS = ("overdue", "today", "no_date", "upcoming", "later")
UPCOMING_DAYS = 7


def _open_key(t):
    """组内顺序（state.js 的 openOrder 照抄）：截止日期早的 → 有提醒的按提醒时间 → 重要性高的 → 先建的。"""
    return (t["due"] or "", t["remind_at"] is None, t["remind_at"] or "", -t["importance"], t["created_at"], t["id"])


def open_groups(conn, uid, now=None):
    """所有没完成的任务按截止日期分组（用户时区的今天）：
    overdue 早于今天 / today 今天 / no_date 没有截止日期 / upcoming 1～7 天后 / later 更远。每条都在且只在一组里。
    每条任务 = bootstrap 里的样子，外加 list_name（清单名）、days（截止日期减今天的天数：-2 = 逾期 2 天，没日期是 null）。
    """
    ensure_user(conn, uid, now)
    cursor = _cursor(conn)
    tz = user_tz(conn, uid)
    local = local_now(tz, now)
    today = local.date()
    names = {r["id"]: r["name"] for r in conn.execute("SELECT id, name FROM lists WHERE owner = ?", (uid,))}
    steps = {}
    for r in conn.execute("SELECT s.* FROM steps s JOIN tasks t ON t.id = s.task_id "
                          "WHERE t.owner = ? AND t.completed_at IS NULL ORDER BY s.position, s.created_at", (uid,)):
        steps.setdefault(r["task_id"], []).append(_step_dict(r))
    groups = {k: [] for k in OPEN_GROUPS}
    for r in conn.execute("SELECT * FROM tasks WHERE owner = ? AND completed_at IS NULL", (uid,)):
        t = _task_dict(r, steps.get(r["id"], []))
        t["list_name"] = names.get(r["list_id"], "")
        if r["due"] is None:
            t["days"], key = None, "no_date"
        else:
            n = (date.fromisoformat(r["due"]) - today).days
            t["days"] = n
            key = "overdue" if n < 0 else "today" if n == 0 else "upcoming" if n <= UPCOMING_DAYS else "later"
        groups[key].append(t)
    for arr in groups.values():
        arr.sort(key=_open_key)
    counts = {k: len(v) for k, v in groups.items()}
    counts["total"] = sum(counts.values())
    return {"today": today.isoformat(), "now": local.strftime("%Y-%m-%dT%H:%M"), "tz": tz.key,
            "counts": counts, "groups": groups, "cursor": cursor}


DIGEST_WINDOW = 3 * 3600  # 过了点 3 小时内还没发（机器人刚重启之类）就补发；再晚就算了，等明天


def digests_due(conn, now):
    """该发每日汇总的人：[(uid, 那人的今天)]。设了 digest_at、今天还没发、现在在 [digest_at, digest_at + 3 小时) 里。"""
    out = []
    for r in conn.execute("SELECT id, tz, settings, digest_date FROM users").fetchall():
        at = json.loads(r["settings"] or "{}").get("digest_at") or ""
        if not _HHMM_RE.fullmatch(at):
            continue
        tz = ZoneInfo(r["tz"])
        day = local_now(tz, now).date()
        if r["digest_date"] == day.isoformat():
            continue
        start = datetime.combine(day, dtime(int(at[:2]), int(at[3:])), tzinfo=tz).timestamp()
        if start <= now < start + DIGEST_WINDOW:
            out.append((r["id"], day))
    return out


def default_list_id(conn, uid):
    row = conn.execute("SELECT id FROM lists WHERE owner = ? AND is_default = 1", (uid,)).fetchone()
    return row[0] if row else None


def mark_digest(conn, uid, day):
    with tx(conn):
        conn.execute("UPDATE users SET digest_date = ? WHERE id = ?", (day.isoformat(), uid))
