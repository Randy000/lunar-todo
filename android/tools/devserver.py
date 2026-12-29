"""给 app 的测试 / 模拟器起一个真后端：临时数据目录、假机器人（验证码从 GET /__dev/code 拿）。永远不碰正式站和真 Telegram。

用法（仓库根目录）：.venv/bin/python android/tools/devserver.py [端口，默认 5093] [--seed]
  --seed  给 999999999 塞一套像样的数据（截图、手动试用）
模拟器里连 http://10.0.2.2:<端口>（app 的 debug / smoke 版默认就是 5093）。能登录的两个号：999999999、111111111。
"""

import atexit
import json
import os
import shutil
import signal
import sys
import tempfile
from pathlib import Path

args = [a for a in sys.argv[1:] if not a.startswith("--")]
port = int(args[0]) if args else 5093
tmp = Path(tempfile.mkdtemp(prefix="todo-dev-"))
atexit.register(shutil.rmtree, tmp, True)
signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
(tmp / "allowed.json").write_text(json.dumps({"version": 1, "accounts": {"999999999": "", "111111111": ""}}))
os.environ.update({
    "ADMIN_CHAT_IDS": "999999999", "JWT_SECRET": "d" * 48, "COOKIE_SECURE": "0", "TODO_DATA_DIR": str(tmp / "data"),
    "ALLOWED_ACCOUNTS_FILE": str(tmp / "allowed.json"), "TODO_BOT_TOKEN": "0:dev",
})
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from flask import jsonify, request  # noqa: E402

import app as todo  # noqa: E402


class FakeBot:
    last = ""

    def send_message(self, chat_id, text, buttons=None):
        FakeBot.last = text.split("：")[1][:6]
        print(f"[验证码] {chat_id}: {FakeBot.last}", flush=True)
        return {"message_id": 1}

    def get_me(self, http_timeout=None):
        return {"username": "todo_dev_bot"}


todo._bot = FakeBot()
todo.OTP_RESEND_INTERVAL = 0
todo._PUBLIC_PATHS.add("/__dev/code")


@todo.app.get("/__dev/code")
def dev_code():
    return jsonify({"code": FakeBot.last})


def seed(uid="999999999"):
    import store
    from datetime import date, timedelta

    conn = store.connect(todo.app.config["DB_PATH"])
    store.ensure_user(conn, uid)
    t0 = store.today_for(conn, uid)

    def d(n):
        return (t0 + timedelta(days=n)).isoformat()

    home = store.create_list(conn, uid, {"name": "家里", "color": "green", "icon": "🏠"})["id"]
    work = store.create_list(conn, uid, {"name": "工作", "color": "purple"})["id"]
    shop = store.create_list(conn, uid, {"name": "买菜", "color": "orange", "icon": "🛒"})["id"]

    def add(title, lid=None, steps=(), done=False, **f):
        t = store.create_task(conn, uid, {"title": title, **({"list_id": lid} if lid else {}), **f})
        for s in steps:
            store.create_step(conn, uid, t["id"], {"title": s})
        if done:
            store.update_task(conn, uid, t["id"], {"completed": True})
        return t

    add("给妈妈打电话", home, due=d(0), repeat={"freq": "week", "every": 1, "weekdays": [t0.isoweekday()], "auto": True}, remind_at=f"{d(0)}T21:00")
    add("交房租", due=d(-1), importance=2, note="转给房东，备注写房号")
    add("准备周会材料", work, due=d(0), importance=1, steps=["数据", "三页 PPT", "发给大家"])
    add("烧香", home, repeat={"freq": "lunar_month", "every": 1, "ldays": [1, 15]})
    add("爸爸生日（农历）", home, repeat={"freq": "lunar_year", "every": 1, "lmonth": 12, "lday": 8, "leap": False}, importance=1)
    add("写周报", work, repeat={"freq": "workday"}, due=d(0))
    add("报销出差的票", work, due=d(3))
    add("体检预约", due=d(6), remind_at=f"{d(5)}T09:30")
    add("护照换新", due=d(40))
    for s in ("牛奶", "鸡蛋", "豆腐"):
        add(s, shop)
    add("给绿萝浇水", home, my_day=True)
    add("看完那本书", my_day=True, day_part="evening")
    add("回房东的邮件", my_day=True, remind_at=f"{d(0)}T10:30")
    add("整理照片")
    add("取快递", done=True, due=d(0))
    add("洗车", home, done=True, due=d(-2))
    add("很长的标题看看会不会换行：把阳台上那堆旧纸箱拆开压平，跟着周三的回收车一起处理掉，顺便问一下旧衣服收不收", home, due=d(2))
    conn.close()


if "--seed" in sys.argv:
    with todo.app.app_context():
        seed()


@todo.app.after_request
def _log(response):
    if "--log" in sys.argv:
        print(f"{request.method} {request.full_path} → {response.status_code}", flush=True)
    return response


print(f"todo 开发站 http://127.0.0.1:{port}  数据 {tmp}", flush=True)
todo.app.run(host="127.0.0.1", port=port, debug=False, use_reloader=False, threaded=False)
