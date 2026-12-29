"""谁能登录：网站（app.py）和机器人（bot.py，回 /start 时说清楚在不在名单里）共用这一道。

名单本身在 allowed_accounts.py，本站的规矩写在这里：
网页 /admin.html 上改、热生效；管理员只认 .env 里的 ADMIN_CHAT_IDS，没有默认值（仓库给别人部署用，不能默认是谁）。

⚠️ 名单没配（名单文件和 ALLOWED_CHAT_IDS 都空）时**只放管理员**：机器人谁都搜得到、谁都能给它发 /start 收验证码。
"""

import sys

import allowed_accounts

allowed_accounts.init("todo", env_names=("ALLOWED_CHAT_IDS",), default_admins=())
if not allowed_accounts.ADMIN_ACCOUNTS:
    print("[AUTH] .env 里没有 ADMIN_CHAT_IDS：没有管理员，/admin.html 谁都用不了", file=sys.stderr, flush=True)


def norm(account):
    """数据库里的用户 id：跟 allowed_accounts 比较时同一种写法（去空白、去开头的 @、小写）。"""
    s = str(account or "").strip()
    if s.startswith("@"):
        s = s[1:]
    return s.lower()


def is_admin(account):
    return allowed_accounts.is_admin(account)


def allowed(account):
    if allowed_accounts.is_admin(account):
        return True
    if allowed_accounts.snapshot()["source"] == "none":
        return False
    return allowed_accounts.is_allowed(account)
