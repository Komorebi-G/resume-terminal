#!/usr/bin/env python3
# Added for Resume Terminal, 2026-10-07. SPDX-License-Identifier: GPL-3.0-or-later
"""Run the Android route regression over two SSH ports and a real isolated zmx PTY.

Requires paramiko and the app/test APKs installed on the selected Android device.
The second entry delays each transport read to exercise output arriving in batches.
"""
import argparse
import base64
import contextlib
import http.server
import fcntl
import hashlib
import io
import json
import os
from pathlib import Path
import pty
import secrets
import select
import shutil
import signal
import socket
import struct
import subprocess
import tempfile
import termios
import threading
import time

import paramiko

parser = argparse.ArgumentParser()
parser.add_argument("--adb", required=True)
parser.add_argument("--adb-port", default="5038")
parser.add_argument("--host", default="10.0.2.2")
parser.add_argument("--output", required=True)
parser.add_argument("--serial", default="emulator-5554")
parser.add_argument("--host-key", choices=("rsa", "ed25519"), default="rsa",
                    help="Host key algorithm used by the isolated SSH server (default: rsa)")
parser.add_argument("--reverse", action="store_true", help="Reach the isolated fixture through adb reverse")
parser.add_argument("--ports-only", action="store_true", help="Test the port panel over SSH direct-tcpip and local HTTP")
args = parser.parse_args()
zmx = Path.home() / ".local/share/resume-terminal/bin/zmx"
if not zmx.is_file():
    import shutil
    zmx = Path(shutil.which("zmx") or "")
if not zmx.is_file():
    raise SystemExit("Install the Linux companion first")
if args.host_key == "ed25519":
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
    private_key = Ed25519PrivateKey.generate().private_bytes(
        serialization.Encoding.PEM, serialization.PrivateFormat.OpenSSH, serialization.NoEncryption())
    key = paramiko.Ed25519Key.from_private_key(io.StringIO(private_key.decode("ascii")))
else:
    key = paramiko.RSAKey.generate(2048)
password = secrets.token_hex(24)
fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(key.asbytes()).digest()).decode().rstrip("=")
stop = threading.Event()
connections = []
channels = []
processes = []

with tempfile.TemporaryDirectory(prefix="resume-route-") as directory:
    home = Path(directory)
    binary = home / ".local/share/resume-terminal/bin/zmx"
    binary.parent.mkdir(parents=True)
    binary.symlink_to(zmx.resolve())
    helper = home / ".local/bin/remote-work"
    helper.parent.mkdir(parents=True)
    shutil.copy2(Path(__file__).resolve().parent.parent / "app/src/main/assets/companion/remote-work", helper)
    state = home / ".local/state/resume-terminal/zmx"
    state.mkdir(parents=True)
    env = {name: value for name, value in os.environ.items()
           if name not in ("ZMX_SESSION", "ZMX_SESSION_PREFIX", "XDG_RUNTIME_DIR")}
    env.update(HOME=str(home), ZMX_DIR=str(state), ZMX_NO_DETACH_KEY="1", SHELL="/bin/sh", TERM="xterm-256color")
    program = (
        "import os,sys,tty;tty.setraw(0);"
        "os.write(1,('\\x1b]2;'+sys.argv[1]+'\\x07\\x1b[?2004h'+''.join('ROUTE_HISTORY_%03d 中文🙂\\r\\n'%i for i in range(160))).encode());\n"
        "pending=b''\n"
        "while True:\n"
        " data=os.read(0,4096)\n"
        " if not data:break\n"
        " pending=(pending+data)[-256:]\n"
        " if b'TITLE_UPDATE' in pending:\n"
        "  os.write(1,'\\x1b]2;课程实验 · 新标题🙂\\x1b\\\\'.encode());pending=b''\n"
        " os.write(1,b'ACK_'+data+b'\\r\\n')\n"
    )
    master, slave = pty.openpty()
    fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 40, 100, 0, 0))
    desktop = subprocess.Popen([str(helper), "--device", "电脑验证", "route-work", "python3", "-u", "-c", program,
                                "服务日志 · 中文🙂"],
                               env=env, stdin=slave, stdout=slave, stderr=slave)
    os.close(slave)
    processes.append(desktop)
    for name, title in (("terminal-1", "项目构建"), ("terminal-2", "课程实验 · 中文🙂"),
                        ("terminal-3", "后台任务监控")):
        seed_master, seed_slave = pty.openpty()
        seeded = subprocess.Popen([str(helper), "--device", "电脑验证", name, "python3", "-u", "-c", program, title],
                                  env=env, stdin=seed_slave, stdout=seed_slave, stderr=seed_slave)
        processes.append(seeded)
        os.close(seed_slave)
        seed_deadline = time.monotonic() + 8
        while not any(b"name=" + name.encode() + b"\t" in line and b"resume_title=" in line
                      for line in subprocess.check_output([str(binary), "list"], env=env).splitlines()):
            if time.monotonic() > seed_deadline:
                raise AssertionError("isolated terminal did not start: " + name)
            time.sleep(.05)
        os.close(seed_master)
        seeded.wait(timeout=5)

    def drain_desktop():
        while not stop.is_set():
            if select.select([master], [], [], .1)[0]:
                try:
                    if not os.read(master, 65536):
                        return
                except OSError:
                    return

    threading.Thread(target=drain_desktop, daemon=True).start()

    class Web(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.respond(b"FORWARD_OK")

        def do_POST(self):
            self.respond(self.rfile.read(min(int(self.headers["Content-Length"]), 1024 * 1024)))

        def respond(self, body):
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    web = None
    if args.ports_only:
        web = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Web)
        threading.Thread(target=web.serve_forever, daemon=True).start()

    def forward(channel):
        def pump(source, target):
            with contextlib.suppress(OSError, EOFError, paramiko.SSHException):
                while True:
                    data = source.recv(32768)
                    if not data:
                        break
                    target.sendall(data)
                target.shutdown(socket.SHUT_WR)
        with channel, socket.create_connection(web.server_address) as remote:
            threading.Thread(target=pump, args=(channel, remote), daemon=True).start()
            pump(remote, channel)

    class Server(paramiko.ServerInterface):
        def __init__(self):
            self.terminals = {}
            self.routes = set()

        def check_channel_direct_tcpip_request(self, chanid, origin, destination):
            if not web or destination[0] not in ("127.0.0.1", "localhost") or destination[1] != web.server_port:
                return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED
            self.routes.add(chanid)
            return paramiko.OPEN_SUCCEEDED

        def check_auth_password(self, username, candidate):
            return paramiko.AUTH_SUCCESSFUL if username == "fixture" and secrets.compare_digest(candidate, password) else paramiko.AUTH_FAILED

        def get_allowed_auths(self, username):
            return "password"

        def check_global_request(self, kind, message):
            return kind == "keepalive@openssh.com"

        def check_channel_request(self, kind, channel_id):
            return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

        def check_channel_pty_request(self, channel, term, width, height, pixelwidth, pixelheight, modes):
            fd, child_fd = pty.openpty()
            fcntl.ioctl(child_fd, termios.TIOCSWINSZ, struct.pack("HHHH", height, width, 0, 0))
            self.terminals[channel.get_id()] = [fd, child_fd, None]
            return True

        def check_channel_window_change_request(self, channel, width, height, pixelwidth, pixelheight):
            terminal = self.terminals[channel.get_id()]
            fcntl.ioctl(terminal[0], termios.TIOCSWINSZ, struct.pack("HHHH", height, width, 0, 0))
            if terminal[2] and terminal[2].poll() is None:
                os.killpg(terminal[2].pid, signal.SIGWINCH)
            return True

        def check_channel_exec_request(self, channel, command):
            def execute():
                terminal = self.terminals.get(channel.get_id())
                process = None
                try:
                    if terminal is None:
                        result = subprocess.run(["/bin/sh", "-c", command.decode()], env=env,
                                                capture_output=True, timeout=15)
                        channel.sendall(result.stdout)
                        channel.sendall_stderr(result.stderr)
                        channel.send_exit_status(result.returncode)
                        return
                    fd, child_fd, _ = terminal
                    process = subprocess.Popen(["/bin/sh", "-c", command.decode()], env=env,
                                               stdin=child_fd, stdout=child_fd, stderr=child_fd, start_new_session=True)
                    processes.append(process)
                    terminal[2] = process
                    os.close(child_fd)
                    while not channel.closed and not stop.is_set():
                        readable, _, _ = select.select([fd, channel], [], [], .1)
                        if not readable and process.poll() is not None:
                            break
                        if fd in readable:
                            data = os.read(fd, 8192)
                            if not data:
                                break
                            channel.sendall(data)
                        if channel in readable:
                            data = channel.recv(8192)
                            if not data:
                                break
                            os.write(fd, data)
                except (OSError, EOFError, paramiko.SSHException):
                    pass
                finally:
                    if terminal is not None:
                        os.close(terminal[0])
                    if process is not None and process.poll() is None:
                        process.terminate()
                    channel.close()

            threading.Thread(target=execute, daemon=True).start()
            return True

    def serve(connection):
        transport = paramiko.Transport(connection)
        connections.append(transport)
        transport.add_server_key(key)
        try:
            server = Server()
            transport.start_server(server=server)
            while transport.is_active() and not stop.is_set():
                channel = transport.accept(.1)
                if channel is not None:
                    channels.append(channel)
                    if channel.get_id() in server.routes:
                        threading.Thread(target=forward, args=(channel,), daemon=True).start()
        except (EOFError, OSError, paramiko.SSHException):
            pass
        finally:
            transport.close()

    listener = socket.socket()
    listener.bind(("127.0.0.1", 0))
    listener.listen(8)
    listener.settimeout(.1)
    port_a = listener.getsockname()[1]
    proxy = socket.socket()
    proxy.bind(("127.0.0.1", 0))
    proxy.listen(8)
    proxy.settimeout(.1)
    port_b = proxy.getsockname()[1]

    def accept_connections():
        while not stop.is_set():
            try:
                connection, _ = listener.accept()
            except socket.timeout:
                continue
            except OSError:
                if stop.is_set():
                    return
                raise
            threading.Thread(target=serve, args=(connection,), daemon=True).start()

    def relay(connection):
        upstream = socket.create_connection(("127.0.0.1", port_a))
        try:
            while not stop.is_set():
                readable, _, _ = select.select([connection, upstream], [], [], .1)
                for origin in readable:
                    data = origin.recv(8192)
                    if not data:
                        return
                    time.sleep(.02)
                    (upstream if origin is connection else connection).sendall(data)
        except OSError:
            pass
        finally:
            upstream.close()
            connection.close()

    def accept_proxy():
        while not stop.is_set():
            try:
                connection, _ = proxy.accept()
            except socket.timeout:
                continue
            except OSError:
                if stop.is_set():
                    return
                raise
            threading.Thread(target=relay, args=(connection,), daemon=True).start()

    threading.Thread(target=accept_connections, daemon=True).start()
    threading.Thread(target=accept_proxy, daemon=True).start()
    output = Path(args.output)
    output.mkdir(parents=True, exist_ok=True)
    adb_command = [args.adb, "-P", args.adb_port, "-s", args.serial]
    reversed_ports = []
    try:
        if args.reverse:
            for port in (port_a, port_b):
                subprocess.run(adb_command + ["reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}"], check=True)
                reversed_ports.append(port)
        deadline = time.monotonic() + 8
        while b"route-work" not in subprocess.check_output([str(zmx), "list", "--short"], env=env):
            if time.monotonic() > deadline:
                raise AssertionError("isolated zmx PTY did not start")
            time.sleep(.05)
        command = adb_command + ["shell", "am", "instrument", "-w"]
        suite = "PortRouteIntegrationTest" if args.ports_only else "ZmxRouteIntegrationTest"
        if web:
            command += ["-e", "route_fixture_web", str(web.server_port)]
        for name, value in {"class": "com.briqt.moke." + suite, "route_fixture_host": args.host,
                            "route_fixture_port_a": str(port_a), "route_fixture_port_b": str(port_b),
                            "route_fixture_password": password, "route_fixture_fingerprint": fingerprint}.items():
            command += ["-e", name, value]
        command.append("dev.lbh.remotework.debug.test/androidx.test.runner.AndroidJUnitRunner")
        result = subprocess.run(command, capture_output=True, timeout=240)
        log = result.stdout.decode(errors="replace") + result.stderr.decode(errors="replace")
        (output / "real-ssh-route.log").write_text(log)
        if result.returncode or "OK (1 test)" not in log or "FAILURES!!!" in log:
            raise AssertionError(log)
        captures = ("handoff-busy.png", "choose-other.png", "chosen-terminal-2.png", "handoff-phone.png",
                     "handoff-revoked.png", "handoff-returned.png", "alias-sessions.png", "disconnected-sessions.png",
                     "remote-ended-sessions.png", "terminal-titles.png", "terminal-title-updated.png")
        if args.ports_only:
            captures = ("forward-conflict.png", "forward-live.png", "forward-stopped.png", "forward-shared.png")
        for name in captures:
            capture = subprocess.run(adb_command + ["exec-out",
                "cat", "/sdcard/Android/data/dev.lbh.remotework.debug/files/" + name], capture_output=True, timeout=15)
            if capture.returncode or not capture.stdout.startswith(b"\x89PNG"):
                raise AssertionError("Missing actual UI screenshot: " + name)
            (output / name).write_bytes(capture.stdout)
        if args.ports_only:
            print(json.dumps({"ssh_http": True, "occupied_retry": True, "live_edit": True,
                              "shared": True, "paused": True, "released": True, "remembered": True}))
        else:
            print(json.dumps({"ssh_entry_changed": True, "same_remote_pid": True, "one_device_at_a_time": True,
                              "actual_takeover_dialog_and_cancel": True, "old_device_disconnected": True,
                              "cancel_selects_another_terminal": True, "aliases_deduplicated": True,
                              "remote_titles_visible": True, "dynamic_title_refresh": True,
                              "reopen_deduplicated": True, "disconnected_is_not_ended": True,
                              "restored_history": True, "draft_preserved": True, "live_output_after_six_resizes": True}))
    finally:
        for port in reversed_ports:
            subprocess.run(adb_command + ["reverse", "--remove", f"tcp:{port}"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        stop.set()
        if web:
            web.shutdown()
            web.server_close()
        listener.close()
        proxy.close()
        for connection in connections:
            connection.close()
        for name in ("route-work", "terminal-1", "terminal-2", "terminal-3"):
            subprocess.run([str(zmx), "kill", name], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        os.close(master)
        for process in processes:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                process.kill()
