"""机器人进程（todo-bot.service）：回 /start（告诉对方 Chat ID）、每天备份一次库 + 清旧流水、到点发网页推送。

2026-11-20 用户定：这个机器人只推登录验证码（网站 app.py 直接调 Telegram 发，不经过本进程）。
到点提醒、跟进提醒、每日汇总都不在 Telegram 上发，以前提醒消息上的按钮也不管（getUpdates 只收 message）。
2026-12-18 起到点提醒推到开了提醒的浏览器（webpush.py，Web Push，不经过 Telegram），本进程停了就不推。

一个循环：备份 + 清旧流水（每天一次）→ 网页推送 → getUpdates 长轮询（最多 20 s，下一次推送更早就等到那时）→ 处理收到的消息。
这个机器人只有本进程在收消息（getUpdates 只能有一个人收）；网站那边只用它发验证码，不收。
"""

import importlib
import os
import sqlite3
import sys
import time
from datetime import datetime
from zoneinfo import ZoneInfo

import access
import config
import store
import tg

POLL_MAX = 20


def log(msg):
    print(time.strftime("%Y-%m-%d %H:%M:%S ") + msg, flush=True)


def on_message(bot, msg):
    chat = msg.get("chat") or {}
    if chat.get("type") != "private":
        return
    cid = str(chat.get("id"))
    text = (msg.get("text") or "").strip()
    if text.startswith("/start"):
        site = f" {config.BASE_URL} " if config.BASE_URL else "待办网站"
        reply = f"你的 Chat ID：{cid}\n打开{site}，填这个号码登录。"
        if not access.allowed(cid):
            reply += "\n（你还不在名单里：把上面的号码发给管理员）"
    else:
        site = f" {config.BASE_URL} " if config.BASE_URL else "网站"
        reply = f"我只负责发登录验证码。任务在{site}里管理。"
    bot.send_message(cid, reply)


def handle_update(bot, update):
    if "message" in update:  # 只管消息；别的（以前提醒上的按钮等）不管
        on_message(bot, update["message"])


def backup_if_due(conn, today_str):
    """每天一份：backups/todo-YYYY-MM-DD.db，留最近 BACKUP_KEEP 份。"""
    dest = config.BACKUP_DIR / f"todo-{today_str}.db"
    if dest.exists():
        return
    config.BACKUP_DIR.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".tmp")
    out = sqlite3.connect(str(tmp))
    try:
        conn.backup(out)
    finally:
        out.close()
    os.replace(tmp, dest)
    for old in sorted(config.BACKUP_DIR.glob("todo-*.db"))[:-config.BACKUP_KEEP]:
        old.unlink()
    log(f"备份 {dest.name}")


def push(conn, now):
    """到点的网页推送。出什么错都只记一笔，不拖垮收消息、备份。回以后最早要推的时刻（UTC 秒，没有 = None）。
    webpush 到这里才 import：它要 cryptography，只有网站的 start.sh 装依赖。更新时机器人先起来、那边还没装完，
    这里记一笔，下一轮（最多 20 秒）再试，别让机器人起不来。"""
    try:
        import webpush
        return webpush.tick(conn, now, log=log, allowed=access.allowed)
    except Exception as exc:  # noqa: BLE001
        if isinstance(exc, ImportError):
            importlib.invalidate_caches()  # 装好以后下一轮找得到
        log(f"网页推送出错：{type(exc).__name__}: {exc}")
        return None


def poll_timeout(wake):
    """长轮询等多久：下一次推送在 POLL_MAX 秒以内就只等到那时（至少 1 秒）。"""
    if wake is None:
        return POLL_MAX
    return max(1, min(POLL_MAX, wake - int(time.time())))


def main():
    if not config.BOT_TOKEN:
        print("TODO_BOT_TOKEN 没设（.env），机器人起不来", file=sys.stderr, flush=True)
        sys.exit(2)
    bot = tg.Bot(config.BOT_TOKEN)
    conn = store.connect(config.DB_PATH)
    bot.delete_webhook()  # 设过 webhook 的话 getUpdates 会 409
    log("机器人启动")
    offset = None
    pruned = None
    while True:
        try:
            now = int(time.time())
            day = datetime.now(ZoneInfo(config.DEFAULT_TZ)).date().isoformat()
            backup_if_due(conn, day)
            if pruned != day:
                store.prune_changes(conn, now)
                store.prune_pushed(conn, now)
                pruned = day
            wake = push(conn, now)
            updates = bot.get_updates(offset, poll_timeout(wake))
            for update in updates:
                offset = update["update_id"] + 1
                try:
                    handle_update(bot, update)
                except tg.TgError as exc:
                    log(f"处理 {update.get('update_id')} 出错：{exc}")
        except tg.TgError as exc:
            log(f"Telegram 出错：{exc}")
            time.sleep(30 if exc.code == 409 else 5)
        except sqlite3.OperationalError as exc:
            log(f"数据库出错：{exc}")
            time.sleep(5)


if __name__ == "__main__":
    main()
