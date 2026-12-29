"""网站和机器人两个进程共用的配置，全部来自环境变量（start.sh / start_bot.sh 从 .env 读进来）。"""

import os
from pathlib import Path

# 数据不放代码目录：代码目录会被 git 同步整个覆盖。
DATA_DIR = Path(os.environ.get("TODO_DATA_DIR", Path.home() / ".local/state/todo"))
DB_PATH = DATA_DIR / "todo.db"
BACKUP_DIR = DATA_DIR / "backups"
BACKUP_KEEP = 30

# 专用机器人（2026-11-19 用户定）：只发登录验证码（2026-11-20 起提醒、每日汇总不发了）。只在服务器的 .env 里。
BOT_TOKEN = os.environ.get("TODO_BOT_TOKEN", "").strip()

# 网站地址，机器人回话里用。没有默认值：别人部署的站漏配时，不能把他的人指到我们这里。
BASE_URL = os.environ.get("TODO_BASE_URL", "").strip().rstrip("/")

# 网页推送（到点提醒，webpush.py）：VAPID 钥匙第一次用时生成，网站、机器人两个进程读同一份。
# 丢了 / 换了 = 所有浏览器要在网页上重新开（打开网页时会自己重订）。
VAPID_KEY = DATA_DIR / "vapid.pem"
# VAPID 的 sub：推送服务出问题时找谁（Apple 只认 https: / mailto:）
VAPID_SUB = os.environ.get("TODO_VAPID_SUB") or BASE_URL or "https://github.com/Randy000/lunar-todo"

# 新用户的时区。日期（我的一天、截止日期、提醒）一律按用户时区算，不跟浏览器 / 服务器走。
DEFAULT_TZ = "Asia/Shanghai"
