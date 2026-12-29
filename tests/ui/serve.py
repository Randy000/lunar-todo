"""给浏览器测试起一个本地站：临时数据目录、名单空（= 只放管理员 999999999）、Cookie 不要求 https、不连机器人。

用法：.venv/bin/python tests/ui/serve.py [端口，默认 5093]
JWT 密钥默认 "u" * 48（tests/ui/smoke.js 用同一个自己签 cookie 进门）。单线程，跟线上 gunicorn -w 1 一样。
"""

import os
import sys
import tempfile
from pathlib import Path

port = int(sys.argv[1]) if len(sys.argv) > 1 else 5093
tmp = Path(tempfile.mkdtemp(prefix="todo-ui-"))
os.environ.update({
    "JWT_SECRET": os.environ.get("JWT_SECRET", "u" * 48),
    "COOKIE_SECURE": "0",
    "ADMIN_CHAT_IDS": "999999999",
    "TODO_DATA_DIR": str(tmp / "data"),
    "ALLOWED_ACCOUNTS_FILE": str(tmp / "allowed.json"),
    "TODO_BOT_TOKEN": "",
    # 网页推送的 VAPID sub：测试站别带正式站的域名出去（真订上推送、点「试一条」会发到 Google / Mozilla / Apple）
    "TODO_VAPID_SUB": os.environ.get("TODO_VAPID_SUB", "https://example.com"),
})
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

import app  # noqa: E402

print(f"todo 测试站 http://127.0.0.1:{port}  数据 {tmp}", flush=True)
app.app.run(host="127.0.0.1", port=port, debug=False, use_reloader=False, threaded=False)
