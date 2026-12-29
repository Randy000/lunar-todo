#!/bin/bash
# 机器人（todo-bot.service）：用网站那边 start.sh 建好的 venv，读同一份 .env。
# venv 还没建好就退出，systemd 过几秒重试（两个服务同时首次启动时别一起建 venv）。
set -e
cd "$(dirname "$0")"

if [ ! -f ".venv/bin/activate" ]; then
  echo "venv 还没建好（等 todo.service 的 start.sh 建）" >&2
  exit 1
fi
source .venv/bin/activate

if [ -f ".env" ]; then
  set -a
  source .env
  set +a
fi

exec python -u bot.py
