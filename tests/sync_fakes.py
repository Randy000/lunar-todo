"""网页同步（白名单页「网站更新」卡）那条路的替身：假的 systemd-run / systemctl / todo-sync。

本机（macOS）没有 systemd，服务器上那支 todo-sync 也不在仓库里，所以 app.py 的 /api/admin/sync 只能对着替身测：
  · systemd-run：认 app.py 传的那几个参数，`--setenv` 照设，命令放到后台跑（start_new_session，跟真的一样立刻返回），
    pid 记在 units/<单元>.pid；同名单元还活着就照真的报「already exists」退 1。
    bin/systemd-run.fail 存在 = 起不来（内容当 stderr），bin/systemd-run.calls 逐行记每次的参数。
  · systemctl：只认 `--user is-active <单元>.service`，按 pid 还在不在答 active / inactive。
  · todo-sync：打几行字（带一行 ANSI 颜色、报一下拿没拿到密钥）；bin/sync.out 追加输出、bin/sync.sleep 睡几秒、
    bin/sync.rc 退出码。

真服务器上 systemd-run 能不能从 todo.service 里连上 user manager，这里测不出来 —— 那一条只能上线后点一次「只检查，不改」看。
"""
import sys
from pathlib import Path

SYSTEMD_RUN = r'''#!{py}
import json, os, subprocess, sys
from pathlib import Path
here = Path(__file__).resolve().parent
units = here / "units"
units.mkdir(exist_ok=True)
def alive(pid):
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    try:   # 容器里 PID 1 不一定收尸：僵尸 kill(0) 照样成功，得看 /proc 里的状态
        return open(f"/proc/{pid}/stat").read().rsplit(")", 1)[1].split()[0] != "Z"
    except OSError:
        return True   # 没有 /proc（macOS）：kill 成功就是活着


args = sys.argv[1:]
with open(here / "systemd-run.calls", "a", encoding="utf-8") as f:
    f.write(json.dumps({"args": args, "env": sorted(os.environ)}, ensure_ascii=False) + "\n")
fail = here / "systemd-run.fail"
if fail.exists():
    sys.stderr.write(fail.read_text(encoding="utf-8"))
    sys.exit(1)
unit, env, i = None, {}, 0
while i < len(args) and args[i].startswith("-"):
    a = args[i]
    if a.startswith("--unit="):
        unit = a.split("=", 1)[1]
    elif a.startswith("--setenv="):
        k, v = a.split("=", 1)[1].split("=", 1)
        env[k] = v
    i += 1
if args[i:i + 1] == ["--"]:
    i += 1
pidf = units / f"{unit}.pid"
if pidf.exists():
    try:
        pid = int(pidf.read_text())
    except ValueError:
        pid = None
    if pid and alive(pid):
        sys.stderr.write(f"Failed to start transient service unit: Unit {unit}.service already exists.\n")
        sys.exit(1)
child_env = dict(os.environ)
child_env.update(env)
p = subprocess.Popen(args[i:], env=child_env, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                     stderr=subprocess.DEVNULL, start_new_session=True)
pidf.write_text(str(p.pid))
'''

SYSTEMCTL = r'''#!{py}
import os, sys
from pathlib import Path
def alive(pid):
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    try:   # 容器里 PID 1 不一定收尸：僵尸 kill(0) 照样成功，得看 /proc 里的状态
        return open(f"/proc/{pid}/stat").read().rsplit(")", 1)[1].split()[0] != "Z"
    except OSError:
        return True   # 没有 /proc（macOS）：kill 成功就是活着


args = sys.argv[1:]
if "is-active" not in args:
    sys.exit(1)
unit = args[-1][:-len(".service")] if args[-1].endswith(".service") else args[-1]
pidf = Path(__file__).resolve().parent / "units" / f"{unit}.pid"
try:
    running = alive(int(pidf.read_text()))
except (OSError, ValueError):
    running = False
print("active" if running else "inactive")
sys.exit(0 if running else 3)
'''

TODO_SYNC = r'''#!/bin/sh
here=$(cd "$(dirname "$0")" && pwd)
echo "todo-sync（替身）参数：[$*]"
echo "JWT_SECRET=${JWT_SECRET:-没带过来} TODO_BOT_TOKEN=${TODO_BOT_TOKEN:-没带过来} LANG=$LANG"
case ":$PATH:" in *":$HOME/bin:"*) echo "PATH 里有 ~/bin" ;; esac
[ -f "$here/sync.out" ] && cat "$here/sync.out"
printf '\033[32m上色的一行\033[0m\n'
[ -f "$here/sync.sleep" ] && sleep "$(cat "$here/sync.sleep")"
echo "替身跑完了"
exit "$(cat "$here/sync.rc" 2>/dev/null || echo 0)"
'''


def install(bin_dir) -> Path:
    """把三个替身写进 bin_dir（可执行），回 bin_dir。"""
    bin_dir = Path(bin_dir)
    bin_dir.mkdir(parents=True, exist_ok=True)
    for name, body in (("systemd-run", SYSTEMD_RUN), ("systemctl", SYSTEMCTL), ("todo-sync", TODO_SYNC)):
        p = bin_dir / name
        p.write_text(body.replace("{py}", sys.executable), encoding="utf-8")
        p.chmod(0o755)
    return bin_dir
