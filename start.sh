#!/bin/bash
# 网站（todo.service）：建 / 更新 venv → 读 .env → 准备 JWT 密钥 → gunicorn -w 1。
set -e
cd "$(dirname "$0")"

if [ ! -f ".venv/bin/activate" ]; then
  rm -rf .venv
  "${PYTHON:-python3}" -m venv .venv
fi
source .venv/bin/activate
pip install -q -r requirements.txt

# .env 只在服务器上（TODO_BOT_TOKEN、ALLOWED_CHAT_IDS 之类），见 deploy/README.md
if [ -f ".env" ]; then
  set -a
  source .env
  set +a
fi

# -s 不是 -f：空文件也要重新生成，不能拿空密钥签 cookie。先写 .tmp 再改名，不会留下半个密钥。
# 删掉 .jwt_secret 再重启 = 所有人重新登录。app.py 那边还有一道：短于 32 个字符所有请求回 503。
if [ ! -s ".jwt_secret" ]; then
  (umask 077; python3 -c "import secrets; print(secrets.token_urlsafe(48))" > .jwt_secret.tmp)
  mv -f .jwt_secret.tmp .jwt_secret
fi
export JWT_SECRET="$(cat .jwt_secret)"

# -w 1：验证码在进程内存里，多 worker 会「A 发的码 B 验不了」
exec gunicorn -w 1 -b "127.0.0.1:${TODO_PORT:-8768}" app:app --access-logfile - --error-logfile -
