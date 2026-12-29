# 部署（一台 VPS）

| 什么 | 在哪 |
|---|---|
| 代码 | `/opt/todo`（普通用户的） |
| 数据 | `~/.local/state/todo/todo.db`（SQLite WAL）、每天备份 `~/.local/state/todo/backups/`（留 30 份，机器人进程做） |
| 推送钥匙 | `~/.local/state/todo/vapid.pem`（网页推送的 VAPID 私钥，头一次用到时生成，0600）。**别丢**：丢了所有浏览器的提醒都推不过去，得各自打开网页重订 |
| 白名单 | `~/.local/state/todo-allowed-accounts.json`（网页 `/admin.html` 改） |
| 密钥 | `/opt/todo/.env`（`TODO_BOT_TOKEN`，0600）、`/opt/todo/.jwt_secret`（start.sh 生成） |
| 服务 | systemd **user** 单元 `todo`（gunicorn 127.0.0.1:8768）、`todo-bot`（机器人 + 到点的网页推送：**它停了就不推**） |
| nginx | `/etc/nginx/sites-available/todo`（副本 `deploy/nginx.conf`） |
| 域名 | `todo.example.com`，A 记录 → 你的服务器 IP（用 Cloudflare 的话选灰云，不代理） |

## 第一次上线

前提（人做）：@BotFather 建机器人拿 token；Cloudflare 加上面那条 A 记录。

```bash
ss -ltnp | grep -w 8768              # 端口没被占
sudo mkdir -p /opt/todo && sudo chown "$USER": /opt/todo
# 代码放进 /opt/todo（git clone 或 rsync），然后：
cd /opt/todo
(umask 077; printf 'TODO_BOT_TOKEN=%s\nADMIN_CHAT_IDS=%s\nTODO_BASE_URL=%s\n' '<token>' '<你的 Chat ID>' 'https://<域名>' > .env)   # token 只放这里，别进仓库、别贴聊天
mkdir -p ~/.config/systemd/user && cp deploy/todo.service deploy/todo-bot.service ~/.config/systemd/user/
systemctl --user daemon-reload && systemctl --user enable --now todo todo-bot
curl -s localhost:8768/healthz        # {"ok":true}
journalctl --user -u todo-bot -n 20   # 「机器人启动」
```

### nginx + 证书（webroot：不停 nginx，别的站不受影响）

```bash
sudo mkdir -p /var/www/certbot
# 1. 先只启用 deploy/nginx.conf 的第一个 server 块（80 端口 + acme 目录）
sudo nginx -t && sudo systemctl reload nginx
sudo certbot certonly --webroot -w /var/www/certbot --key-type ecdsa --elliptic-curve secp384r1 -d todo.example.com \
     --deploy-hook 'systemctl reload nginx'      # 续期后 nginx 要 reload，不然一直用旧证书
# 2. 再换成整份 deploy/nginx.conf
sudo cp /opt/todo/deploy/nginx.conf /etc/nginx/sites-available/todo
sudo ln -sf /etc/nginx/sites-available/todo /etc/nginx/sites-enabled/todo
sudo nginx -t && sudo systemctl reload nginx
sudo certbot renew --dry-run --cert-name todo.example.com   # 过了才算完
```

### 验收

1. `curl -sI https://todo.example.com/` → 302 `/login.html`
2. 给机器人发 `/start` → 回 Chat ID；网页填它 → 收验证码 → 登进去
3. 伪造登录：拿**错的密钥**签一张 `td_auth` 打 `/api/bootstrap` → 必须 401；对的 → 200
4. 第二天看 `~/.local/state/todo/backups/` 有当天的备份

## 以后更新

`git pull`，然后 `systemctl --user restart todo todo-bot`。管理页的「网站更新」要靠仓库以外的脚本，用不了。

依赖只由网站的 `start.sh` 装（`pip install -r requirements.txt`）；2026-12-18 多了 `cryptography`（网页推送）。机器人比网站先起来也不怕：推送那步记一笔「网页推送出错：ModuleNotFoundError…」，下一圈再试。

回退：GitHub 上 `git revert` 再同步。库结构只往前迁移（`store.MIGRATIONS`），回退老代码前先备份 `todo.db`。

## 排查

```bash
systemctl --user status todo todo-bot
journalctl --user -u todo -n 50       # 网站
journalctl --user -u todo-bot -n 50   # 机器人回 /start、每天备份（「备份 todo-<日期>.db」）、到点网页推送（只记出错）；验证码是网站发的，看上一条
```
- 机器人 409：有别的进程也在 getUpdates 这个机器人（只能有一个收消息的）
- 登录页说「机器人发不过去」：那个人还没给机器人发过 `/start`
- 名单文件和 `ALLOWED_CHAT_IDS` 都空 = 只有 `.env` 里 `ADMIN_CHAT_IDS` 的人能登录；没配 `ADMIN_CHAT_IDS` = 没有管理员（`access.py`）
- 网页提醒没到：网页「设置 → 到点提醒」看那个浏览器「推成过」的日期和红字；点「试一条」；`todo-bot` 在不在跑；机器人日志里的「网页推送出错」
