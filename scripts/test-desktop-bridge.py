#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Real zmx persistence/ownership checks for the desktop's private stdio bridge."""
import base64
import hashlib
import json
import os
from pathlib import Path
import select
import shutil
import stat
import subprocess
import tempfile
import time

REPO = Path(__file__).resolve().parent.parent
binary = shutil.which("zmx") or str(Path.home() / ".local/share/resume-terminal/bin/zmx")


class Client:
    def __init__(self, env):
        self.process = subprocess.Popen(["python3", "-u", str(REPO / "desktop/bridge.py"),
            "--companion", str(REPO / "app/src/main/assets/companion/remote-work")],
            env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.pending = b""
        self.events = []
        self.output = b""
        self.until(lambda: any(e["type"] == "ready" for e in self.events), "bridge starts")

    def send(self, **value):
        self.process.stdin.write((json.dumps(value) + "\n").encode())
        self.process.stdin.flush()

    def pump(self):
        if select.select([self.process.stdout], [], [], .03)[0]:
            data = os.read(self.process.stdout.fileno(), 65536)
            if not data:
                raise AssertionError("Bridge exited: " + self.process.stderr.read().decode())
            self.pending += data
            while b"\n" in self.pending:
                line, self.pending = self.pending.split(b"\n", 1)
                event = json.loads(line)
                self.events.append(event)
                if event["type"] == "output":
                    self.output += base64.b64decode(event["data"])

    def until(self, condition, label):
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            self.pump()
            if condition():
                return
        raise AssertionError(label + ": " + repr(self.events[-8:]) + repr(self.output[-800:]))

    def attached(self, generation, name, existing=True):
        self.send(action="attach", generation=generation, name=name, existing=existing)
        self.until(lambda: any(e["type"] == "attached" and e["generation"] == generation for e in self.events),
                   "attach " + name)

    def input(self, generation, data):
        self.send(action="input", generation=generation, data=base64.b64encode(data).decode())

    def close(self):
        if self.process.poll() is None:
            self.process.stdin.close()
            self.process.wait(timeout=10)
        assert self.process.returncode == 0, self.process.stderr.read()


with tempfile.TemporaryDirectory(prefix="resume-desktop-") as directory:
    home = Path(directory)
    zmx = home / ".local/bin/zmx"
    zmx.parent.mkdir(parents=True)
    zmx.symlink_to(Path(binary).resolve())
    env = dict(os.environ, HOME=directory, SHELL="/bin/sh", TERM="xterm-256color")
    env.pop("ZMX_SESSION", None)
    env["ZMX_DIR"] = str(home / ".local/state/resume-terminal/zmx")
    clients = []

    def listing():
        raw = subprocess.check_output([binary, "list"], env=env).decode()
        return {entry["name"]: entry for entry in
                (dict(field.split("=", 1) for field in line.strip().split("\t")) for line in raw.splitlines())}

    try:
        first = Client(env); clients.append(first)
        first.attached(1, "工作 A", False)
        first.input(1, b"KEEP=value; export KEEP; printf 'READY_A\\n'\r")
        first.until(lambda: b"READY_A\r\n" in first.output, "shell input")
        pid = listing()["工作 A"]["pid"]
        first.attached(2, "工作 B", False)
        assert listing()["工作 A"]["pid"] == pid and listing()["工作 A"]["clients"] == "0"
        first.attached(3, "工作 A")
        first.input(3, b"printf 'RESTORED_%s_END\\n' \"$KEEP\"\r")
        first.until(lambda: b"RESTORED_value_END\r\n" in first.output, "switch preserves shell environment")
        assert listing()["工作 A"]["pid"] == pid

        # Exercise the actual bridge protocol with a real attached terminal.
        # Clipboard contents are supplied by the Windows shell; these checks
        # never read or replace the user's operating-system clipboard.
        png = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl6qMsAAAAASUVORK5CYII=")
        cache = home / ".cache/resume-terminal/clipboard"

        def clipboard_reply(client, request, **value):
            client.send(id=request, **value)
            client.until(lambda: any(e.get("id") == request and e["type"] in ("clipboard", "error")
                                     for e in client.events), "clipboard " + request)
            return next(e for e in client.events if e.get("id") == request and
                        e["type"] in ("clipboard", "error"))

        stale = clipboard_reply(first, "paste-stale-first", action="clipboard_image", generation=2,
                                data=base64.b64encode(png).decode())
        assert stale["type"] == "error" and stale["generation"] == 2
        assert not cache.exists(), "stale clipboard paste must not write any cache files"
        image = clipboard_reply(first, "paste-image", action="clipboard_image", generation=3,
                                data=base64.b64encode(png).decode())
        image_path = cache / (hashlib.sha256(png).hexdigest() + ".png")
        assert image == dict(type="clipboard", id="paste-image", generation=3, paths=[str(image_path)])
        assert image_path.read_bytes() == png
        assert stat.S_IMODE(cache.stat().st_mode) == 0o700
        assert stat.S_IMODE(image_path.stat().st_mode) == 0o600
        image_mtime = image_path.stat().st_mtime_ns
        duplicate = clipboard_reply(first, "paste-image-again", action="clipboard_image", generation=3,
                                    data=base64.b64encode(png).decode())
        assert duplicate["paths"] == [str(image_path)]
        assert image_path.stat().st_mtime_ns == image_mtime, "identical image should be reused"
        assert list(cache.iterdir()) == [image_path], "atomic image write leaked temporary files"
        stale = clipboard_reply(first, "paste-stale-later", action="clipboard_image", generation=2,
                                data=base64.b64encode(png + b"stale").decode())
        assert stale["type"] == "error" and list(cache.iterdir()) == [image_path]
        for request, encoded in (("paste-invalid-png", base64.b64encode(b"not an image").decode()),
                                 ("paste-invalid-base64", "not base64!?"),
                                 ("paste-too-large", base64.b64encode(png + b"x" * (16 * 1024 * 1024)).decode())):
            error = clipboard_reply(first, request, action="clipboard_image", generation=3, data=encoded)
            assert error["type"] == "error" and error["generation"] == 3
            assert list(cache.iterdir()) == [image_path]

        # The fixtures live on Windows' drive, including quoting-sensitive and
        # Unicode names, to cover literal wslpath conversion instead of a stub.
        with tempfile.TemporaryDirectory(prefix="resume-clipboard-", dir="/mnt/c/Users/Public") as windows_directory:
            windows_fixture = Path(windows_directory)
            copied_image = windows_fixture / "截图 '中文' $(literal).png"
            copied_image.write_bytes(png)
            copied_text = windows_fixture / "notes 中文.txt"
            copied_text.write_text("clipboard file fixture", encoding="utf-8")
            windows_paths = [subprocess.check_output(["wslpath", "-w", str(path)], text=True).rstrip("\r\n")
                             for path in (copied_image, copied_text)]
            files = clipboard_reply(first, "paste-files", action="clipboard_files", generation=3,
                                    paths=windows_paths)
            assert files == dict(type="clipboard", id="paste-files", generation=3,
                                 paths=[str(copied_image), str(copied_text)])
            assert Path(files["paths"][0]).read_bytes() == png
            missing = clipboard_reply(first, "paste-missing-file", action="clipboard_files", generation=3,
                                      paths=[windows_paths[1] + ".missing"])
            assert missing["type"] == "error" and missing["generation"] == 3

        first.send(action="resize", rows=37, columns=121)
        first.input(3, b"stty size\r")
        first.until(lambda: b"37 121\r\n" in first.output, "real PTY dimensions")
        text = "用途 · 中文🙂"
        first.input(3, ("printf '\\033]2;" + text + "\\007'\r").encode())
        first.send(action="list", id="titles")
        first.until(lambda: any(e["type"] == "sessions" and e.get("id") == "titles" for e in first.events), "listing")
        deadline = time.monotonic() + 8
        while time.monotonic() < deadline:
            if listing()["工作 A"].get("resume_title"):
                break
            time.sleep(.05)
        assert base64.urlsafe_b64decode(listing()["工作 A"]["resume_title"] + "==").decode() == text

        second = Client(env); clients.append(second)
        second.attached(1, "工作 B")
        second.send(action="attach", generation=2, name="工作 A", existing=True)
        second.until(lambda: any(e["type"] == "busy" for e in second.events), "desktop gets takeover event")
        assert listing()["工作 A"]["clients"] == "1"
        second.send(action="reply", generation=2, reply=dict(action="cancel"))
        second.until(lambda: any(e["type"] == "disconnected" and e["generation"] == 2 for e in second.events), "cancel")
        assert listing()["工作 A"]["pid"] == pid and listing()["工作 A"]["clients"] == "1"
        assert listing()["工作 B"]["clients"] == "1", "cancel must preserve the previous connection"
        second.input(1, b"printf 'CANCEL_KEPT_CURRENT\\n'\r")
        second.until(lambda: b"CANCEL_KEPT_CURRENT\r\n" in second.output, "current terminal stays usable after cancel")

        second.send(action="attach", id="duplicate", generation=3, name="工作 A", existing=False)
        second.until(lambda: any(e["type"] == "disconnected" and e["generation"] == 3 for e in second.events), "duplicate creation")
        assert listing()["工作 B"]["clients"] == "1" and listing()["工作 A"]["clients"] == "1", "duplicate creation must not take over"
        second.send(action="attach", id="bad-cwd", generation=4, name="新终端", existing=False, cwd=directory + "/missing")
        second.until(lambda: any(e["type"] == "error" and e.get("id") == "bad-cwd" for e in second.events), "invalid directory")
        assert listing()["工作 B"]["clients"] == "1"

        second.events.clear()
        second.send(action="attach", generation=5, name="工作 A", existing=True)
        second.until(lambda: any(e["type"] == "busy" for e in second.events), "takeover prompt")
        busy = next(e for e in second.events if e["type"] == "busy")
        second.send(action="reply", generation=5, reply=dict(action="takeover", expected="stale-owner-token"))
        second.until(lambda: sum(e["type"] == "busy" for e in second.events) == 2, "stale owner token must prompt again")
        assert listing()["工作 B"]["clients"] == "1" and listing()["工作 A"]["clients"] == "1"
        second.send(action="reply", generation=5, reply=dict(action="takeover", expected=busy["token"]))
        second.until(lambda: any(e["type"] == "attached" for e in second.events), "confirmed takeover")
        first.until(lambda: any(e["type"] == "taken" for e in first.events), "old desktop knows new owner")
        taken_paste = clipboard_reply(first, "paste-after-takeover", action="clipboard_image", generation=3,
                                      data=base64.b64encode(png + b"taken").decode())
        assert taken_paste["type"] == "error" and list(cache.iterdir()) == [image_path]
        assert listing()["工作 A"]["pid"] == pid
        second.input(5, b"printf 'TAKEN_%s_END\\n' \"$KEEP\"\r")
        second.until(lambda: b"TAKEN_value_END\r\n" in second.output, "takeover keeps task")

        second.send(action="attach", id="missing", generation=6, name="已结束", existing=True)
        second.until(lambda: any(e["type"] == "error" and e.get("id") == "missing" for e in second.events), "missing PTY")
        assert listing()["工作 A"]["clients"] == "1", "invalid target must keep existing connection"
        second.send(action="detach", id="leave")
        second.until(lambda: any(e["type"] == "sessions" and e.get("id") == "leave" for e in second.events), "detach")
        assert listing()["工作 A"]["pid"] == pid and listing()["工作 A"]["clients"] == "0"
        second.attached(7, "工作 A")
        second.close()
        assert listing()["工作 A"]["pid"] == pid and listing()["工作 A"]["clients"] == "0", "window EOF preserves task"
        assert image_path.read_bytes() == png, "clipboard image must outlive GUI connections"

        first.attached(4, "工作 B")
        first.input(4, b"exit\r")
        first.until(lambda: any(e["type"] == "disconnected" and e["generation"] == 4 for e in first.events), "shell exits")
        assert "工作 B" not in listing()
        first.attached(5, "阻塞输入", False)
        first.input(5, b"python3 -u -c \"import tty,time;tty.setraw(0);print('INPUT_BLOCKED');time.sleep(60)\"\r")
        first.until(lambda: b"INPUT_BLOCKED\r\n" in first.output or b"INPUT_BLOCKED\n" in first.output, "non-reading task")
        first.input(5, b"x" * (512 * 1024))
        started = time.monotonic()
        first.send(action="list", id="paste-responsive")
        first.until(lambda: any(e["type"] == "sessions" and e.get("id") == "paste-responsive" for e in first.events), "list while paste is blocked")
        assert time.monotonic() - started < 1.5, "blocked paste stalled bridge control requests"
        first.send(action="detach", id="blocked-detach")
        first.until(lambda: any(e["type"] == "sessions" and e.get("id") == "blocked-detach" for e in first.events), "detach with queued input")
        assert listing()["阻塞输入"]["clients"] == "0"
        first.attached(6, "阻塞输入")
        first.process.stdout.close()
        first.send(action="list", id="closed-window")
        first.process.stdin.close()
        first.process.wait(timeout=10)
        assert first.process.returncode == 0, first.process.stderr.read()
        assert listing()["阻塞输入"]["clients"] == "0", "broken GUI output pipe leaves its terminal owned"
        print("PASS: real PTYs, clipboard PNG/cache permissions/deduplication/limits, stale paste rejection, literal Windows file paths, safe switching/cancel, atomic duplicate rejection, stale owner, Unicode/title, resize, blocked-paste responsiveness, detach, EOF and shell exit")
    finally:
        for client in clients:
            client.close()
        for name in ("工作 A", "工作 B", "阻塞输入"):
            subprocess.run([binary, "kill", name], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(.2)
