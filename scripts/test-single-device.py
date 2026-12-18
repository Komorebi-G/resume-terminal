#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the shipped owner lock against real zmx PTYs in an isolated home."""
import argparse
import base64
import fcntl
import json
import os
from pathlib import Path
import pty
import re
import select
import shutil
import signal
import struct
import subprocess
import tempfile
import termios
import time
import urllib.parse

parser = argparse.ArgumentParser()
parser.add_argument("--output")
args = parser.parse_args()
repo = Path(__file__).resolve().parent.parent
binary = shutil.which("zmx")
if not binary:
    binary = str(Path.home() / ".local/share/resume-terminal/bin/zmx")
clients = []
report = {}

with tempfile.TemporaryDirectory(prefix="resume-single-owner-") as directory:
    home = Path(directory)
    helper = home / ".local/bin/remote-work"
    helper.parent.mkdir(parents=True)
    shutil.copy2(repo / "app/src/main/assets/companion/remote-work", helper)
    zmx = home / ".local/share/resume-terminal/bin/zmx"
    zmx.parent.mkdir(parents=True)
    zmx.symlink_to(Path(binary).resolve())
    state = home / ".local/state/resume-terminal/zmx"
    state.mkdir(parents=True)
    env = dict(os.environ, HOME=str(home), ZMX_DIR=str(state), TERM="xterm-256color")
    env.pop("ZMX_SESSION", None)
    env.pop("ZMX_SESSION_PREFIX", None)
    task = home / "task.py"
    task.write_text(
        "import os,tty,time,select,signal,json\n"
        "tty.setraw(0)\n"
        "def size(*_):\n"
        " s=os.get_terminal_size(0)\n"
        " open('dimensions','w').write(json.dumps([s.columns,s.lines]))\n"
        "signal.signal(signal.SIGWINCH,size);size()\n"
        "def title(value,st=False):\n"
        " payload=('\\x1b]'+('2;' if st else '0;')+value+('\\x1b\\\\' if st else '\\x07')).encode()\n"
        " for i in range(0,len(payload),2):\n"
        "  os.write(1,payload[i:i+2]);time.sleep(.005)\n"
        "title('电脑用途 · API中文🙂')\n"
        "os.write(1,('\\x1b[?1003h\\x1b[?1006h\\x1b[?1004h\\x1b[?2004h\\x1b[?25l'"
        "+''.join('HANDOFF_HISTORY_%03d 中文🙂\\r\\n'%i for i in range(180))"
        "+'TASK_READY\\r\\n').encode())\n"
        "while True:\n"
        " open('heartbeat','w').write(str(time.monotonic()))\n"
        " if select.select([0],[],[],.1)[0]:\n"
        "  data=os.read(0,4096)\n"
        "  if not data:break\n"
        "  if data.startswith(b'TITLE:'):title(data[6:].decode(),True)\n"
        "  os.write(1,b'ACK_'+data+b'\\r\\n')\n")

    class Client:
        def __init__(self, device, app=False, dims=(100, 40), command=(), native=False, name="handoff"):
            self.pid, self.fd = pty.fork()
            if self.pid == 0:
                os.chdir(home)
                fcntl.ioctl(0, termios.TIOCSWINSZ, struct.pack("HHHH", dims[1], dims[0], 0, 0))
                argv = ([str(zmx), "attach", name] if native else
                        [str(helper), "--device", device] + (["--app"] if app else []) + [name])
                os.execve(argv[0], argv + list(command), env)
            self.data = b""
            self.closed = False
            self.exited = False
            os.set_blocking(self.fd, False)
            clients.append(self)

        def pump(self):
            if not self.closed:
                try:
                    while select.select([self.fd], [], [], 0)[0]:
                        data = os.read(self.fd, 65536)
                        if not data:
                            break
                        self.data += data
                except (OSError, BlockingIOError):
                    pass
            if not self.exited:
                self.exited = bool(os.waitpid(self.pid, os.WNOHANG)[0])

        def send(self, value):
            os.write(self.fd, value if isinstance(value, bytes) else value.encode())

        def notices(self, kind):
            matches = re.findall(rb"\x1b]0;__RESUME_ZMX_" + kind.encode() + rb"__([^\x07]*)\x07", self.data)
            return [json.loads(urllib.parse.unquote(value.decode())) for value in matches]

        def close(self):
            if not self.closed:
                os.close(self.fd)
                self.closed = True

    def await_state(condition, label, timeout=12):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            for client in clients:
                client.pump()
            if condition():
                return
            time.sleep(.03)
        raise AssertionError(label + ": " + repr([client.data[-600:] for client in clients]))

    def listing(name="handoff"):
        result = subprocess.check_output([str(zmx), "list"], env=env, stderr=subprocess.DEVNULL).decode()
        entries = [dict(field.split("=", 1) for field in line.strip().split("\t")) for line in result.splitlines()]
        return next(entry for entry in entries if entry["name"] == name)

    def consent(client, busy):
        client.send(json.dumps(dict(action="takeover", expected=busy["token"])) + "\n")

    def tracked_title():
        value = listing().get("resume_title", "")
        return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4)).decode()

    def unchanged(pid):
        entry = listing()
        assert int(entry["pid"]) == pid and int(entry["clients"]) == 1, entry

    def dimensions():
        try:
            return json.loads((home / "dimensions").read_text())
        except (OSError, ValueError):
            return None

    def terminal_modes(client):
        modes = {}
        for parameters, setting in re.findall(rb"\x1b\[\?([0-9;]+)([hl])", client.data):
            for parameter in parameters.split(b";"):
                modes[int(parameter)] = setting == b"h"
        return modes

    try:
        pc = Client("电脑 A", command=("python3", "-u", str(task)))
        await_state(lambda: b"TASK_READY" in pc.data, "initial desktop")
        assert terminal_modes(pc).get(1003) and terminal_modes(pc).get(1006)
        pid = int(listing()["pid"])
        unchanged(pid)
        await_state(lambda: tracked_title() == "电脑用途 · API中文🙂", "split OSC 0 title metadata")
        report["desktop_split_osc_title_is_stored_on_the_live_pty"] = True
        cancelled = Client("手机取消", app=True)
        await_state(lambda: cancelled.notices("BUSY"), "cancel prompt")
        unchanged(pid)
        cancelled.send('{"action":"cancel"}\n')
        await_state(lambda: cancelled.exited, "cancelled connection")
        unchanged(pid)
        report["cancel_preserves_current_owner"] = True

        stale = Client("手机", app=True, dims=(71, 27))
        await_state(lambda: stale.notices("BUSY"), "phone prompt")
        original_prompt = stale.notices("BUSY")[-1]
        pc2 = Client("电脑 B", dims=(132, 45))
        await_state(lambda: b"[y/N]" in pc2.data, "desktop prompt")
        pc2.send("y\r")
        await_state(lambda: pc.exited and b"TASK_READY" in pc2.data, "desktop takeover")
        flags = termios.tcgetattr(pc.fd)[3]
        assert flags & termios.ECHO and flags & termios.ICANON, "outer desktop terminal left in raw mode"
        assert not any(terminal_modes(pc).get(mode) for mode in
                       (9, 1000, 1001, 1002, 1003, 1004, 1005, 1006, 1015, 1016, 2004))
        assert terminal_modes(pc).get(25), "outer desktop cursor must be visible"
        unchanged(pid)
        consent(stale, original_prompt)
        await_state(lambda: len(stale.notices("BUSY")) == 2, "stale confirmation is rechecked")
        assert not pc2.exited
        unchanged(pid)
        consent(stale, stale.notices("BUSY")[-1])
        await_state(lambda: pc2.exited and stale.notices("ATTACHED"), "phone takeover")
        await_state(lambda: b"TASK_READY" in stale.data, "phone receives the task snapshot")
        assert b"\x1b]2;" + "电脑用途 · API中文🙂".encode() + b"\x07" in stale.data
        assert terminal_modes(stale).get(1003) and terminal_modes(stale).get(1006)
        await_state(lambda: dimensions() == [71, 27], "new phone dimensions")
        assert b"HANDOFF_HISTORY_000" in stale.data
        stale.send("PHONE_INPUT")
        await_state(lambda: b"ACK_PHONE_INPUT" in stale.data, "phone can continue task")
        stale.send("TITLE:手机用途 · 调试服务器🙂")
        await_state(lambda: tracked_title() == "手机用途 · 调试服务器🙂", "split OSC 2 ST updates metadata")
        stale.send("TITLE:" + "🙂" * 300)
        await_state(lambda: tracked_title() == "🙂" * 256, "long UTF-8 title survives zmx labels")
        stale.send("TITLE:")
        await_state(lambda: "resume_title" not in listing(), "empty title removes previous metadata")
        stale.send("TITLE:最终用途 · 构建任务")
        await_state(lambda: tracked_title() == "最终用途 · 构建任务", "title changes after clearing")
        unchanged(pid)
        report["phone_receives_cached_title_without_task_restart"] = True
        report["split_osc_st_and_title_changes_preserve_task_input"] = True
        report["titles_are_bounded_without_losing_utf8_or_hitting_a_label_limit"] = True
        report["stale_confirmation_requires_fresh_consent"] = True
        report["same_pid_history_and_new_dimensions"] = True
        report["revoked_desktop_restores_terminal_input_mode"] = True
        report["revoked_desktop_disables_mouse_and_focus_reports"] = True
        report["phone_task_keeps_its_mouse_mode"] = True

        contenders = [Client("抢占 " + str(i), app=True, dims=(90 + i, 35)) for i in range(2)]
        await_state(lambda: all(c.notices("BUSY") for c in contenders), "two simultaneous prompts")
        for contender in contenders:
            consent(contender, contender.notices("BUSY")[-1])
        await_state(lambda: sum(bool(c.notices("ATTACHED")) for c in contenders) == 1 and
                    sum(len(c.notices("BUSY")) == 2 for c in contenders) == 1, "one race winner")
        winner = next(c for c in contenders if c.notices("ATTACHED"))
        loser = next(c for c in contenders if not c.notices("ATTACHED"))
        await_state(lambda: stale.exited and stale.notices("TAKEN"), "revoked app is told who took over")
        unchanged(pid)
        loser.send('{"action":"cancel"}\n')
        await_state(lambda: loser.exited, "race loser cancellation")
        report["simultaneous_takeover_has_one_winner"] = True

        before = (home / "heartbeat").read_text()
        winner.close()
        await_state(lambda: winner.exited and int(listing()["clients"]) == 0, "disconnect releases lock")
        await_state(lambda: (home / "heartbeat").read_text() not in ("", before), "task continues without clients")
        returned = Client("电脑返回", dims=(120, 50))
        await_state(lambda: b"TASK_READY" in returned.data, "return without occupied prompt")
        assert b"[y/N]" not in returned.data
        await_state(lambda: dimensions() == [120, 50], "desktop dimensions")
        unchanged(pid)
        report["abrupt_disconnect_releases_lock_and_keeps_task"] = True

        # A supervisor crash may leave a native client: the next owner must still ask.
        os.kill(returned.pid, signal.SIGKILL)
        await_state(lambda: returned.exited, "supervisor crash")
        survivor = Client("异常恢复", app=True)
        await_state(lambda: survivor.notices("BUSY") or survivor.notices("ATTACHED"), "recover crashed owner")
        if survivor.notices("BUSY"):
            consent(survivor, survivor.notices("BUSY")[-1])
        await_state(lambda: survivor.notices("ATTACHED"), "crash recovery")
        unchanged(pid)
        report["supervisor_crash_does_not_leave_a_permanent_lock"] = True
        survivor.close()
        await_state(lambda: survivor.exited and int(listing()["clients"]) == 0, "prepare old client")

        legacy = Client("旧版本", native=True)
        await_state(lambda: b"TASK_READY" in legacy.data, "legacy attachment")
        guarded = Client("新电脑")
        await_state(lambda: b"[y/N]" in guarded.data, "legacy owner still needs consent")
        guarded.send("y\r")
        await_state(lambda: legacy.exited and b"TASK_READY" in guarded.data, "take over old unguarded client")
        unchanged(pid)
        report["legacy_clients_require_takeover_and_are_detached"] = True

        shell = Client("离开命令", name="detach-check")
        await_state(lambda: b"$" in shell.data or b"#" in shell.data, "persistent shell prompt")
        shell_pid = listing("detach-check")["pid"]
        shell.send(str(helper) + " --detach\r")
        await_state(lambda: shell.exited and int(listing("detach-check")["clients"]) == 0,
                    "detach command exits the connection")
        assert listing("detach-check")["pid"] == shell_pid
        report["desktop_detach_command_keeps_the_shell"] = True

        # The stable selector name may be reused, but the old PTY's metadata must not survive.
        subprocess.run([str(zmx), "kill", "handoff"], env=env, check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        await_state(lambda: guarded.exited, "old named task exits")
        recreated = Client("同名新任务", name="handoff", command=("python3", "-u", "-c",
            "import os,tty,time;tty.setraw(0);os.write(1,b'NEW_TASK\\r\\n');time.sleep(60)"))
        await_state(lambda: b"NEW_TASK" in recreated.data, "same name starts a different PTY")
        assert listing()["pid"] != str(pid)
        assert "resume_title" not in listing(), "new PTY inherited an old title"
        assert "最终用途".encode() not in recreated.data
        report["same_name_new_pid_does_not_inherit_old_title"] = True
        print(json.dumps(report, ensure_ascii=False, indent=2))
        if args.output:
            Path(args.output).write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    finally:
        for name in ("handoff", "detach-check"):
            subprocess.run([str(zmx), "kill", name], env=env,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for client in clients:
            client.close()
            if not client.exited:
                try:
                    os.kill(client.pid, signal.SIGTERM)
                    os.waitpid(client.pid, 0)
                except ProcessLookupError:
                    pass
