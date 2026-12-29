# todo（待办）

像 Microsoft To Do 的待办，加中国农历：农历日期、农历重复、节气、法定节假日调休。用 Telegram 验证码登录，每人只看自己的。

## 需要什么

- 一台 Linux 服务器（systemd、nginx），Python 3.10
- 一个指向它的域名和 HTTPS 证书
- 一个你自己的 Telegram 机器人（找 @BotFather 建，拿 token）

## 部署

下面按代码放在 `/opt/todo`、用普通用户运行来写。

```bash
sudo mkdir -p /opt/todo && sudo chown "$USER": /opt/todo
git clone https://github.com/Randy000/lunar-todo.git /opt/todo
cd /opt/todo
```

在 `/opt/todo/.env` 里写（然后 `chmod 600 .env`）：

```
TODO_BOT_TOKEN=机器人的 token
ADMIN_CHAT_IDS=你的 Telegram Chat ID
TODO_BASE_URL=https://你的域名
```

还不知道自己的 Chat ID：先不写这一行，起服务后给机器人发 `/start`，它会回给你；填进去后 `systemctl --user restart todo todo-bot`。

```bash
mkdir -p ~/.config/systemd/user
cp deploy/todo.service deploy/todo-bot.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now todo todo-bot
sudo loginctl enable-linger "$USER"     # 退出登录后服务继续跑
curl -s localhost:8768/healthz          # {"ok":true}（第一次要等依赖装完）
```

最后配 nginx 和证书：参考 `deploy/nginx.conf` 和 `deploy/README.md`「nginx + 证书」。

- 把里面的 `todo.example.com` 全换成你的域名。
- 那份配置只开 TLS 1.3，并用了 `X25519MLKEM768`，需要 OpenSSL 3.5 以上。版本较旧时删掉 `ssl_ecdh_curve` 那一行。

## 要改的地方

- 安卓 app 的网址写在 `android/app/build.gradle`，改成你的再自己打包（`android/build.sh`）。
- 管理页的「网站更新」依赖仓库以外的脚本，用不了。更新用 `git pull`，然后 `systemctl --user restart todo todo-bot`。

登录白名单在 `/admin.html` 里加人（只有管理员能进）。

## 许可证

MIT，见 `LICENSE`。农历库 `static/vendor/lunar.js` 来自 6tail，许可证见 `static/vendor/lunar.LICENSE`。
