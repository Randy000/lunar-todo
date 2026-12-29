"""测试公共环境：必须在 import app / access / config 之前 import 本模块（它们 import 时就读环境变量）。"""

import json
import os
import tempfile
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

TMP = Path(tempfile.mkdtemp(prefix="todo-test-"))
os.environ["JWT_SECRET"] = "t" * 48
os.environ["COOKIE_SECURE"] = "0"
os.environ["ALLOWED_ACCOUNTS_FILE"] = str(TMP / "allowed.json")
os.environ["TODO_DATA_DIR"] = str(TMP / "data")
os.environ["TODO_BOT_TOKEN"] = "123:test"
os.environ["TODO_BASE_URL"] = "https://todo.example"
os.environ.pop("ALLOWED_CHAT_IDS", None)
os.environ["ADMIN_CHAT_IDS"] = "999999999"

from tg import TgError  # noqa: E402  环境变量设好以后再 import

ADMIN = "999999999"
ALICE = "111111111"
BOB = "222222222"
CST = ZoneInfo("Asia/Shanghai")


def set_whitelist(*accounts):
    """写名单文件；不传 = 空名单（= 只放管理员）。"""
    path = Path(os.environ["ALLOWED_ACCOUNTS_FILE"])
    if accounts:
        path.write_text(json.dumps({"version": 1, "accounts": {a: "" for a in accounts}}), encoding="utf-8")
    elif path.exists():
        path.unlink()


def ts(local):
    """「2026-11-19 10:00」（北京时间）→ UTC 秒。"""
    return int(datetime.strptime(local, "%Y-%m-%d %H:%M").replace(tzinfo=CST).timestamp())


class FakeBot:
    """假 Telegram：记下发了什么；fail 设成 TgError 就让下一次发送抛它。"""

    def __init__(self):
        self.sent, self.edits, self.answers = [], [], []
        self.fail = None

    def send_message(self, chat_id, text, buttons=None):
        if self.fail:
            exc, self.fail = self.fail, None
            raise exc
        self.sent.append((str(chat_id), text, buttons))
        return {"message_id": len(self.sent)}

    def edit_message(self, chat_id, message_id, text, buttons=None):
        self.edits.append((str(chat_id), message_id, text))

    def answer_callback(self, callback_id, text=None):
        self.answers.append((callback_id, text))

    def get_me(self, http_timeout=None):
        self.get_me_calls = getattr(self, "get_me_calls", 0) + 1
        if getattr(self, "get_me_fail", False):
            raise TgError(0, "网络错误 ConnectTimeout")
        return {"username": "todo_test_bot"}
