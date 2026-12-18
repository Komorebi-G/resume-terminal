#!/usr/bin/env python3
# Added for Resume Terminal, 2026-10-11. SPDX-License-Identifier: GPL-3.0-or-later
"""Run real Android touch gestures against a delayed SSH mouse-scrolling TUI.

Requires Paramiko and debug app/test APKs already installed on the dedicated emulator.
Screenshots and observations are saved to --output, outside the project.
"""
import argparse
import base64
import fcntl
import hashlib
import json
from pathlib import Path
import os
import pty
import secrets
import select
import signal
import socket
import struct
import subprocess
import tempfile
import termios
import threading
import time

import paramiko


PROGRAM = r'''
import os, re, signal, struct, fcntl, termios, tty
tty.setraw(0)
position = 1000
typed = b""
pending = b""
history = False
history_input = b""
mouse = re.compile(rb"\x1b\[<(\d+);\d+;\d+[mM]")

def render(*unused):
    rows, cols = struct.unpack("HHHH", fcntl.ioctl(0, termios.TIOCGWINSZ, b"\0" * 8))[:2]
    lines = ["WEAK NETWORK: input 180 ms / repaint 220 ms", "Drag, lift, then reverse direction.",
             "SCROLL_POSITION: %d" % position, "TYPED: " + typed.decode(errors="replace")]
    lines += ["Remote content row %04d" % (position + i) for i in range(max(0, rows - 6))]
    os.write(1, ("\x1b[H\x1b[2J" + "\r\n".join(line[:max(1, cols - 1)] for line in lines)).encode())

signal.signal(signal.SIGWINCH, render)
os.write(1, b"\x1b[?1049h\x1b[?1000h\x1b[?1006h\x1b[?25l")
render()
while True:
    data = os.read(0, 8192)
    if not data:
        break
    if history:
        history_input += data
        os.write(1, b"HISTORY_INPUT: " + history_input + b"\r\n")
        continue
    pending += data
    while pending:
        if pending.startswith(b"\x1b"):
            match = mouse.match(pending)
            if match:
                button = int(match.group(1))
                if button == 64:
                    position -= 1
                elif button == 65:
                    position += 1
                pending = pending[match.end():]
            elif pending.startswith(b"\x1b[A") or pending.startswith(b"\x1b[B"):
                position += -1 if pending[2:3] == b"A" else 1
                pending = pending[3:]
            elif len(pending) < 32:
                break
            else:
                pending = pending[1:]
        else:
            typed += pending[:1]
            pending = pending[1:]
    if b"HISTORY\n" in typed or b"HISTORY\r" in typed:
        history = True
        signal.signal(signal.SIGWINCH, signal.SIG_IGN)
        os.write(1, b"\x1b[?1000l\x1b[?1006l\x1b[?1049l\x1b[?25h")
        os.write(1, "".join("LOCAL_HISTORY_%04d: real SSH output\r\n" % i for i in range(1200)).encode())
        os.write(1, b"HISTORY_READY\r\n")
    else:
        render()
'''


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", required=True)
    parser.add_argument("--adb-port", default="5038")
    parser.add_argument("--host", default="10.0.2.2")
    parser.add_argument("--serial", default="emulator-5554")
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    if args.adb_port != "5038" or args.serial != "emulator-5554":
        raise SystemExit("This fixture targets only the dedicated emulator-5554 on ADB port 5038")
    output = Path(args.output)
    output.mkdir(parents=True, exist_ok=True)
    key = paramiko.RSAKey.generate(2048)
    password = secrets.token_hex(24)
    fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(key.asbytes()).digest()).decode().rstrip("=")
    stop = threading.Event()
    transports = []
    processes = []
    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen(4)
    listener.settimeout(.1)
    port = listener.getsockname()[1]

    with tempfile.TemporaryDirectory(prefix="resume-scroll-") as directory:
        program = Path(directory) / "mouse-tui.py"
        program.write_text(PROGRAM)

        class Server(paramiko.ServerInterface):
            def __init__(self):
                self.terminal = None

            def check_auth_password(self, username, candidate):
                return paramiko.AUTH_SUCCESSFUL if username == "fixture" and secrets.compare_digest(candidate, password) else paramiko.AUTH_FAILED

            def get_allowed_auths(self, username):
                return "password"

            def check_global_request(self, kind, message):
                return kind == "keepalive@openssh.com"

            def check_channel_request(self, kind, channel_id):
                return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

            def check_channel_pty_request(self, channel, term, width, height, pixelwidth, pixelheight, modes):
                master, slave = pty.openpty()
                fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", height, width, 0, 0))
                self.terminal = [master, slave, None]
                return True

            def check_channel_window_change_request(self, channel, width, height, pixelwidth, pixelheight):
                if self.terminal is not None:
                    fcntl.ioctl(self.terminal[0], termios.TIOCSWINSZ, struct.pack("HHHH", height, width, 0, 0))
                    process = self.terminal[2]
                    if process is not None and process.poll() is None:
                        os.killpg(process.pid, signal.SIGWINCH)
                return True

            def check_channel_exec_request(self, channel, command):
                if command != b"scroll-fixture" or self.terminal is None:
                    return False
                master, slave, _ = self.terminal
                process = subprocess.Popen(["python3", "-u", str(program)], stdin=slave, stdout=slave,
                                           stderr=slave, start_new_session=True)
                processes.append(process)
                self.terminal[2] = process
                os.close(slave)

                def receive_input():
                    try:
                        while not stop.is_set() and not channel.closed:
                            # A constrained uplink exposes queued wheel events rather than
                            # letting dozens of reports arrive as one fast read.
                            data = channel.recv(32)
                            if not data:
                                return
                            time.sleep(.18)
                            os.write(master, data)
                    except (OSError, EOFError, paramiko.SSHException):
                        pass

                def send_output():
                    try:
                        while not stop.is_set() and not channel.closed:
                            if not select.select([master], [], [], .1)[0]:
                                continue
                            time.sleep(.22)
                            data = bytearray()
                            while select.select([master], [], [], 0)[0] and len(data) < 65536:
                                chunk = os.read(master, 8192)
                                if not chunk:
                                    return
                                data += chunk
                            if data:
                                channel.sendall(bytes(data))
                    except (OSError, EOFError, paramiko.SSHException):
                        pass
                    finally:
                        channel.close()
                        if process.poll() is None:
                            process.terminate()
                        os.close(master)

                threading.Thread(target=receive_input, daemon=True).start()
                threading.Thread(target=send_output, daemon=True).start()
                return True

        def serve(connection):
            transport = paramiko.Transport(connection)
            transports.append(transport)
            channels = []
            transport.add_server_key(key)
            try:
                transport.start_server(server=Server())
                while transport.is_active() and not stop.is_set():
                    channel = transport.accept(.1)
                    if channel is not None:
                        channels.append(channel)
            except (EOFError, OSError, paramiko.SSHException):
                pass
            finally:
                transport.close()

        def accept_connections():
            while not stop.is_set():
                try:
                    connection, _ = listener.accept()
                except socket.timeout:
                    continue
                except OSError:
                    return
                threading.Thread(target=serve, args=(connection,), daemon=True).start()

        threading.Thread(target=accept_connections, daemon=True).start()
        adb = [args.adb, "-P", args.adb_port, "-s", args.serial]
        command = adb + ["shell", "am", "instrument", "-w"]
        for name, value in {"class": "com.briqt.moke.RemoteScrollIntegrationTest", "scroll_fixture_host": args.host,
                            "scroll_fixture_port": str(port), "scroll_fixture_password": password,
                            "scroll_fixture_fingerprint": fingerprint}.items():
            command += ["-e", name, value]
        command.append("dev.lbh.remotework.debug.test/androidx.test.runner.AndroidJUnitRunner")
        try:
            result = subprocess.run(command, capture_output=True, timeout=150)
            log = result.stdout.decode(errors="replace") + result.stderr.decode(errors="replace")
            (output / "real-ssh-scroll.log").write_text(log)
            for name in ("scroll-remote-ready.png", "scroll-up-stopped.png", "scroll-up-later.png",
                         "scroll-reverse-stopped.png", "scroll-reverse-later.png", "scroll-input-preserved.png",
                         "scroll-local-history-stopped.png", "scroll-observations.json"):
                capture = subprocess.run(adb + ["exec-out", "cat", "/sdcard/Android/data/dev.lbh.remotework.debug/files/" + name],
                                         capture_output=True, timeout=15)
                if capture.returncode == 0 and (capture.stdout.startswith(b"\x89PNG")
                        if name.endswith(".png") else capture.stdout.startswith(b"{")):
                    (output / name).write_bytes(capture.stdout)
            if result.returncode or "OK (1 test)" not in log or "FAILURES!!!" in log:
                raise AssertionError(log)
            print(json.dumps({"actual_touch_drag": True, "input_delay_ms": 180, "repaint_delay_ms": 220,
                              "remote_stops_after_inflight_output": True, "reverse_direction": True,
                              "typing_preserved": True, "local_history_inertia_and_touch_stop": True}))
        finally:
            stop.set()
            listener.close()
            for transport in transports:
                transport.close()
            for process in processes:
                if process.poll() is None:
                    process.terminate()
                try:
                    process.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    process.kill()


if __name__ == "__main__":
    main()
