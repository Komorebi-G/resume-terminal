#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Private stdio bridge: the Windows shell owns a client PTY, never the task PTY.

No listening port or terminal renderer. JSON carries control events and base64
carries the original terminal bytes to Microsoft's native WPF terminal control.
"""
import argparse
import base64
import contextlib
from collections import deque
import errno
import fcntl
import hashlib
import importlib.machinery
import importlib.util
import json
import os
from pathlib import Path
import pty
import re
import select
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import termios
import time
import urllib.parse
import threading
import queue


class ForwardStream:
    """One duplex stream, with one acknowledged 32 KiB chunk per direction."""
    def __init__(self, bridge, key, host, port):
        self.bridge, self.key = bridge, key
        self.socket = None
        self.closed = threading.Event()
        self.ack = threading.Event()
        self.input = queue.Queue(maxsize=2)
        threading.Thread(target=self.run, args=(host, port), daemon=True).start()

    def close(self):
        self.closed.set()
        self.ack.set()
        if self.socket:
            with contextlib.suppress(OSError):
                self.socket.shutdown(socket.SHUT_RDWR)
            self.socket.close()

    def write(self):
        try:
            while not self.closed.is_set():
                try:
                    data = self.input.get(timeout=.5)
                except queue.Empty:
                    continue
                if data is None:
                    self.socket.shutdown(socket.SHUT_WR)
                    return
                self.socket.sendall(data)
                self.bridge.emit('forward_ack', stream=self.key)
        except OSError:
            self.close()

    def run(self, host, port):
        error = {}
        try:
            self.socket = self.bridge.open_socket(host, port)
            self.socket.settimeout(None)
            if self.closed.is_set():
                return
            self.bridge.emit('forward_ready', stream=self.key)
            threading.Thread(target=self.write, daemon=True).start()
            while not self.closed.is_set():
                data = self.socket.recv(32768)
                if not data:
                    break
                self.ack.clear()
                self.bridge.emit('forward_data', stream=self.key, data=base64.b64encode(data).decode())
                while not self.closed.is_set() and not self.ack.wait(.5):
                    pass
        except OSError:
            if self.socket is None:
                error['error'] = 'connect'
        finally:
            self.close()
            self.bridge.emit('forward_closed', stream=self.key, **error)


class Notices:
    """Strip only the companion's control OSCs, including split sequences."""
    prefix = b"\x1b]0;__RESUME_ZMX_"

    def __init__(self, output, event):
        self.pending = b""
        self.output, self.event = output, event

    def feed(self, data):
        data = self.pending + data
        self.pending = b""
        while data:
            index = data.find(self.prefix)
            if index < 0:
                # A read can end in the middle of the control prefix.
                held = next((n for n in range(min(len(data), len(self.prefix) - 1), 0, -1)
                             if data.endswith(self.prefix[:n])), 0)
                self.output(data[:-held] if held else data)
                self.pending = data[-held:] if held else b""
                return
            self.output(data[:index])
            data = data[index:]
            ends = [(pos, size) for pos, size in
                    ((data.find(b"\x07"), 1), (data.find(b"\x1b\\"), 2)) if pos >= 0]
            if not ends:
                if len(data) < 8192:
                    self.pending = data
                else:
                    self.output(data)
                return
            end, size = min(ends)
            body = data[len(self.prefix):end]
            try:
                kind, payload = body.decode("ascii").split("__", 1)
                value = json.loads(urllib.parse.unquote(payload))
                if kind not in ("BUSY", "ATTACHED", "TAKEN") or not isinstance(value, dict):
                    raise ValueError("Unknown control notice")
                self.event(kind.lower(), value)
            except (ValueError, UnicodeError):
                self.output(data[:end + size])
            data = data[end + size:]

    def flush(self):
        self.output(self.pending)
        self.pending = b""


class Connection:
    def __init__(self, bridge, name, generation, request):
        self.name, self.generation, self.request = name, generation, request
        self.pid = self.fd = None
        self.attached = self.cancelled = False
        self.buffer = bytearray()
        self.input = deque()
        self.offset = 0
        self.notices = Notices(lambda data: bridge.output(self, data),
                               lambda kind, value: bridge.notice(self, kind, value))


class Bridge:
    clipboard_image_limit = 16 * 1024 * 1024

    def __init__(self, companion, device=None):
        self.device = device or "电脑 · " + socket.gethostname()
        self.helper_path = Path(companion).resolve()
        loader = importlib.machinery.SourceFileLoader("resume_companion", str(self.helper_path))
        spec = importlib.util.spec_from_loader(loader.name, loader)
        self.helper = importlib.util.module_from_spec(spec)
        loader.exec_module(self.helper)
        self.binary = self.helper.zmx_path()
        if not self.binary:
            raise RuntimeError("未找到 zmx，请先运行主机配套安装脚本。")
        self.initialize()

    def initialize(self):
        self.active = self.pending = None
        self.closed = False
        self.emit_lock = threading.Lock()
        self.streams = {}
        self.scanning_ports = False
        self.rows, self.columns = 30, 100

    def open_socket(self, host, port):
        return socket.create_connection((host, port), timeout=5)

    def ready(self):
        self.emit("ready", home=str(Path.home()), device=socket.gethostname())

    def emit(self, kind, **value):
        if self.closed:
            return
        try:
            with self.emit_lock:
                print(json.dumps(dict(type=kind, **value), ensure_ascii=True, separators=(",", ":")), flush=True)
        except BrokenPipeError:
            # A vanished GUI must not interrupt cleanup of either supervisor.
            self.closed = True

    def output(self, connection, data):
        if data:
            if connection is self.pending:
                connection.buffer.extend(data)
                del connection.buffer[:-65536]
            else:
                self.emit("output", generation=connection.generation,
                          data=base64.b64encode(data).decode("ascii"))

    def notice(self, connection, kind, value):
        if kind == "attached":
            # Keep the current terminal usable until the target really accepts
            # us. Cancelling or failing a handoff never disconnects the old one.
            self.stop(self.active, "switched")
            self.active, self.pending = connection, None
            connection.attached = True
            self.emit(kind, generation=connection.generation, **value)
            self.output(connection, bytes(connection.buffer))
            connection.buffer.clear()
        else:
            if kind == "taken":
                connection.attached = False
            self.emit(kind, generation=connection.generation, **value)

    def connections(self):
        return [c for c in (self.active, self.pending) if c is not None and c.fd is not None]

    def sessions(self):
        entries, _ = self.helper.listing(self.binary)
        sessions = []
        for name, entry in entries.items():
            clients = int(entry.get("clients", 0))
            record = self.helper.read_record(self.helper.LOCKS /
                                            (hashlib.sha256(name.encode()).hexdigest() + ".json"))
            title = self.helper.decoded_title(entry.get("resume_title", "")) or ""
            cwd = entry.get("cwd", "")
            if cwd.startswith("file://"):
                cwd = urllib.parse.unquote(urllib.parse.urlsplit(cwd).path)
            sessions.append(dict(name=name, title=title, cwd=cwd,
                                 pid=int(entry.get("pid", 0)), clients=clients,
                                 created=int(entry.get("created", 0)),
                                 device=(record.get("device") or "其他终端") if clients else "",
                                 current=bool(self.active and self.active.attached and name == self.active.name)))
        return sorted(sessions, key=lambda s: (s["created"], s["name"]))

    def resize(self):
        for connection in self.connections():
            fcntl.ioctl(connection.fd, termios.TIOCSWINSZ,
                        struct.pack("HHHH", self.rows, self.columns, 0, 0))

    def read_output(self, connection):
        try:
            data = os.read(connection.fd, 65536)
            if data:
                connection.notices.feed(data)
                return True
        except OSError as error:
            if error.errno == errno.EAGAIN:
                return True
            if error.errno not in (errno.EIO, errno.EBADF):
                raise
        return False

    def reap(self, connection, reason="ended"):
        if connection is None or connection.pid is None:
            return
        pid, status = os.waitpid(connection.pid, os.WNOHANG)
        if not pid:
            return
        while connection.fd is not None and select.select([connection.fd], [], [], 0)[0]:
            if not self.read_output(connection):
                break
        connection.notices.flush()
        os.close(connection.fd)
        connection.pid = connection.fd = None
        code = os.WEXITSTATUS(status) if os.WIFEXITED(status) else -os.WTERMSIG(status)
        if connection is self.pending:
            reason = "cancelled" if connection.cancelled else "failed"
        # Companion failures before ATTACHED contain a useful plain-text reason.
        detail = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", connection.buffer.decode("utf-8", errors="replace")).strip()
        if connection is self.active:
            self.active = None
        if connection is self.pending:
            self.pending = None
        self.emit("disconnected", generation=connection.generation, name=connection.name,
                  reason=reason, code=code, message=detail[-1000:])

    def stop(self, connection, reason="detached"):
        self.reap(connection, reason)
        if connection is None or connection.pid is None:
            return
        # Signal the connection supervisor, never zmx's persistent shell/task PID.
        with contextlib.suppress(ProcessLookupError):
            os.kill(connection.pid, signal.SIGTERM)
        deadline = time.monotonic() + 5
        while connection.pid is not None and time.monotonic() < deadline:
            if select.select([connection.fd], [], [], .05)[0]:
                self.read_output(connection)
            self.reap(connection, reason)
        if connection.pid is not None:
            with contextlib.suppress(ProcessLookupError):
                os.kill(connection.pid, signal.SIGKILL)
            # Let reap perform exactly the same cleanup/event path.
            while connection.pid is not None:
                self.reap(connection, reason)
                if connection.pid is not None:
                    time.sleep(.01)

    def detach(self):
        if self.pending:
            self.pending.cancelled = True
        self.stop(self.pending)
        self.stop(self.active)

    def write_input(self, connection):
        if not connection.input:
            return
        try:
            data = connection.input[0]
            written = os.write(connection.fd, memoryview(data)[connection.offset:connection.offset + 4096])
            connection.offset += written
            if connection.offset == len(data):
                connection.input.popleft()
                connection.offset = 0
        except OSError as error:
            if error.errno not in (errno.EAGAIN, errno.EIO, errno.EBADF):
                raise

    def clipboard(self, message):
        generation = message.get("generation")
        if (not isinstance(generation, int) or self.active is None or
                not self.active.attached or self.active.fd is None or
                self.active.generation != generation):
            raise ValueError("终端已经切换或断开，请重新粘贴。")
        if message["action"] == "clipboard_image":
            encoded = message.get("data")
            if not isinstance(encoded, str):
                raise ValueError("剪贴板图片格式无效。")
            if len(encoded) > ((self.clipboard_image_limit + 2) // 3) * 4:
                raise ValueError("剪贴板图片超过 16 MiB，请改为复制图片文件。")
            data = base64.b64decode(encoded, validate=True)
            if len(data) > self.clipboard_image_limit:
                raise ValueError("剪贴板图片超过 16 MiB，请改为复制图片文件。")
            if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                raise ValueError("剪贴板图片不是 PNG 格式。")
            folder = Path.home() / ".cache/resume-terminal/clipboard"
            folder.mkdir(mode=0o700, parents=True, exist_ok=True)
            folder.chmod(0o700)
            path = folder / (hashlib.sha256(data).hexdigest() + ".png")
            if not path.is_file() or path.read_bytes() != data:
                # A pasted attachment may be read only on a later submission,
                # so keep it beyond the lifetime of this GUI connection.
                temporary = None
                try:
                    with tempfile.NamedTemporaryFile(dir=folder, prefix=".paste-", delete=False) as stream:
                        temporary = Path(stream.name)
                        os.fchmod(stream.fileno(), 0o600)
                        stream.write(data)
                        stream.flush()
                        os.fsync(stream.fileno())
                    os.replace(temporary, path)
                finally:
                    if temporary is not None:
                        temporary.unlink(missing_ok=True)
            path.chmod(0o600)
            paths = [str(path)]
        elif message["action"] == "clipboard_upload":
            folder = Path.home() / ".cache/resume-terminal/clipboard"
            folder.mkdir(mode=0o700, parents=True, exist_ok=True)
            folder.chmod(0o700)
            paths = []
            for file in message.get("files", []):
                name = file.get("name", "")
                if not name or name in (".", "..") or any(c in name for c in "/\\\0\r\n"):
                    raise ValueError("剪贴板文件名无效。")
                data = base64.b64decode(file["data"], validate=True)
                target = folder / hashlib.sha256(data).hexdigest()
                target.mkdir(mode=0o700, exist_ok=True)
                path = target / name
                with tempfile.NamedTemporaryFile(dir=target, delete=False) as stream:
                    temporary = Path(stream.name)
                    try:
                        os.fchmod(stream.fileno(), 0o600)
                        stream.write(data)
                        stream.flush()
                        os.replace(temporary, path)
                    finally:
                        temporary.unlink(missing_ok=True)
                paths.append(str(path))
            if not paths:
                raise ValueError("剪贴板中没有文件。")
        else:
            files = message.get("paths")
            if not isinstance(files, list) or not files:
                raise ValueError("剪贴板中没有文件。")
            paths = []
            for file in files:
                if (not isinstance(file, str) or not file or
                        any(c in file for c in "\0\r\n")):
                    raise ValueError("剪贴板文件路径无效。")
                result = subprocess.run(["wslpath", "-a", "-u", file],
                                        capture_output=True, text=True, timeout=8)
                if result.returncode:
                    raise ValueError("无法转换剪贴板文件路径：" + file)
                path = Path(result.stdout.rstrip("\r\n"))
                if not path.is_absolute() or not path.exists():
                    raise ValueError("复制的文件不存在或无法访问：" + file)
                paths.append(str(path))
        self.emit("clipboard", id=message.get("id"), generation=generation, paths=paths)

    def scan_ports(self, request):
        try:
            source = self.helper_path.with_name('discover-ports.py')
            if not source.exists():
                source = Path(__file__).with_name('discover-ports.py')
            result = subprocess.run([sys.executable, str(source)], capture_output=True, text=True, timeout=4)
            result = json.loads(result.stdout)
            self.emit('ports', id=request, **result)
        except (OSError, ValueError, subprocess.SubprocessError):
            self.emit('ports', id=request, error='自动发现暂不可用，手动转发仍可用。')
        finally:
            self.scanning_ports = False

    def handle(self, message):
        action = message.get("action")
        request = message.get("id")
        if action == 'ports':
            if not self.scanning_ports:
                self.scanning_ports = True
                threading.Thread(target=self.scan_ports, args=(request,), daemon=True).start()
            else:
                self.emit('ports', id=request, error='busy')
        elif action == 'forward_open':
            key, host, port = message['stream'], message['host'], int(message['port'])
            # Addresses are data, never interpolated into a shell command.
            import ipaddress
            if host != 'localhost':
                ipaddress.ip_address(host)
            if not 1 <= port <= 65535 or key in self.streams:
                raise ValueError('Invalid forwarding request')
            self.streams = {k: v for k, v in self.streams.items() if not v.closed.is_set()}
            self.streams[key] = ForwardStream(self, key, host, port)
        elif action in ('forward_data', 'forward_ack', 'forward_eof', 'forward_close'):
            stream = self.streams.get(message['stream'])
            if stream and not stream.closed.is_set():
                if action == 'forward_ack':
                    stream.ack.set()
                elif action == 'forward_close':
                    stream.close()
                else:
                    data = base64.b64decode(message['data'], validate=True) if action == 'forward_data' else None
                    if data is not None and len(data) > 32768:
                        stream.close()
                    else:
                        try:
                            stream.input.put_nowait(data)
                        except queue.Full:
                            stream.close()
        elif action == "list":
            self.emit("sessions", id=request, sessions=self.sessions())
        elif action == "attach":
            if self.pending is not None:
                raise ValueError("请先完成或取消当前终端的接管。")
            name = message.get("name", "")
            if not isinstance(name, str) or not self.helper.valid_name(name):
                raise ValueError("名称需为 1–64 字节，不能含斜线、控制字符或以 - 开头。")
            existing = bool(message.get("existing", True))
            if existing and name not in self.helper.listing(self.binary)[0]:
                raise ValueError("这个终端已结束，请刷新列表后选择其他终端。")
            cwd = str(Path(message.get("cwd") or str(Path.home())).expanduser())
            if not existing and not Path(cwd).is_dir():
                raise ValueError("工作目录不存在：" + cwd)
            if self.active and self.active.name == name:
                self.emit("attached", generation=self.active.generation, name=name)
                return True
            connection = self.pending = Connection(self, name, int(message["generation"]), request)
            self.emit("connecting", generation=connection.generation, name=name)
            connection.pid, connection.fd = pty.fork()
            if connection.pid == 0:
                # The GUI is a fresh outer client even when installed from a zmx shell.
                try:
                    env = self.helper.ENV.copy()
                    env.pop("ZMX_SESSION", None)
                    env.pop("ZMX_SESSION_PREFIX", None)
                    env.setdefault("TERM", "xterm-256color")
                    env.setdefault("COLORTERM", "truecolor")
                    os.chdir(cwd if not existing else Path.home())
                    fcntl.ioctl(0, termios.TIOCSWINSZ,
                                struct.pack("HHHH", self.rows, self.columns, 0, 0))
                    argv = [sys.executable, str(self.helper_path), "--app", "--device", self.device]
                    if existing:
                        argv.append("--existing-only")
                    else:
                        argv.append("--new-only")
                    os.execve(sys.executable, argv + [name], env)
                except BaseException as error:
                    os.write(2, (str(error) + "\r\n").encode("utf-8", errors="replace"))
                    os._exit(127)
            os.set_blocking(connection.fd, False)
            self.resize()
        elif action == "resize":
            self.rows = max(2, min(500, int(message.get("rows", self.rows))))
            self.columns = max(10, min(1000, int(message.get("columns", self.columns))))
            self.resize()
        elif action in ("input", "reply"):
            connection = next((c for c in self.connections() if c.generation == int(message["generation"])), None)
            if connection is not None:
                if action == "reply":
                    connection.cancelled = message["reply"].get("action") != "takeover"
                    data = (json.dumps(message["reply"]) + "\n").encode()
                else:
                    if not connection.attached:
                        return True
                    data = base64.b64decode(message["data"], validate=True)
                if data:
                    connection.input.append(data)
        elif action in ("clipboard_image", "clipboard_files", "clipboard_upload"):
            self.clipboard(message)
        elif action == "detach":
            self.detach()
            self.emit("sessions", id=request, sessions=self.sessions())
        elif action == "cancel":
            if self.pending and self.pending.generation == int(message["generation"]):
                self.pending.cancelled = True
                self.stop(self.pending)
        elif action == "kill":
            name = message.get("name", "")
            if not self.helper.valid_name(name):
                raise ValueError("无效的终端名称。")
            result = subprocess.run([self.binary, "kill", name], env=self.helper.ENV,
                                    capture_output=True, text=True, timeout=8)
            if result.returncode:
                raise RuntimeError(result.stderr.strip() or result.stdout.strip() or "无法结束终端。")
            self.emit("sessions", id=request, sessions=self.sessions())
        elif action == "shutdown":
            return False
        else:
            raise ValueError("Unknown desktop action: " + str(action))
        return True

    def run(self):
        self.ready()
        pending = b""
        try:
            while not self.closed:
                for connection in self.connections():
                    self.reap(connection)
                connections = self.connections()
                readers = [sys.stdin.fileno()] + [c.fd for c in connections]
                writers = [c.fd for c in connections if c.input]
                ready, writable, _ = select.select(readers, writers, [], .2)
                for connection in connections:
                    if connection.fd is not None and connection.fd in ready:
                        self.read_output(connection)
                    if connection.fd is not None and connection.fd in writable:
                        self.write_input(connection)
                if sys.stdin.fileno() not in ready:
                    continue
                data = os.read(sys.stdin.fileno(), 65536)
                if not data:
                    break
                pending += data
                while b"\n" in pending:
                    line, pending = pending.split(b"\n", 1)
                    message = {}
                    try:
                        message = json.loads(line)
                        if not isinstance(message, dict):
                            raise ValueError("Expected a JSON object")
                        if not self.handle(message):
                            return
                    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
                        self.emit("error", id=message.get("id") if isinstance(message, dict) else None,
                                  generation=message.get("generation") if isinstance(message, dict) else None,
                                  message=str(error))
        finally:
            for stream in self.streams.values():
                stream.close()
            self.detach()


class PlainBridge(Bridge):
    """Run the terminal and SSH -W locally. No runtime, installation or file writes on the host."""
    name = "SSH 终端"

    def __init__(self, args):
        self.initialize()
        self.device = args.device
        self.command = ['ssh', '-F', '/dev/null', '-S', args.plain, '-o', 'BatchMode=yes',
                        '-o', 'ProxyCommand=false', '-p', args.port, '-l', args.user]

    def ready(self):
        self.emit("ready", home="~", device=self.device, plain=True)

    def sessions(self):
        return [dict(name=self.name, title="临时会话，断开后不保留", cwd="", device="", clients=0)]

    def open_socket(self, host, port):
        if host not in ('localhost', '::1', '127.0.0.1'):
            raise OSError("Only remote loopback targets are supported")
        # Pass a full-duplex FD to the existing authenticated ControlMaster. Its
        # lifetime follows the loopback socket even when the user stops mid-stream.
        local, remote = socket.socketpair()
        try:
            target = ('[' + host + ']' if ':' in host else host) + ':' + str(port)
            child = subprocess.Popen(self.command + ['-W', target, '--', self.device], stdin=remote,
                                     stdout=remote, stderr=subprocess.DEVNULL)
            threading.Thread(target=child.wait, daemon=True).start()
            return local
        except OSError:
            local.close()
            raise
        finally:
            remote.close()

    def handle(self, message):
        action = message.get('action')
        if action == 'ports':
            self.emit('ports', id=message.get('id'), error='plain')
        elif action == 'attach':
            if self.active:
                raise ValueError('请先断开当前普通 SSH 会话。')
            connection = self.active = Connection(self, self.name, int(message['generation']), message.get('id'))
            connection.pid, connection.fd = pty.fork()
            if connection.pid == 0:
                try:
                    os.environ['TERM'] = 'xterm-256color'
                    fcntl.ioctl(0, termios.TIOCSWINSZ, struct.pack("HHHH", self.rows, self.columns, 0, 0))
                    os.execvp('ssh', self.command + ['-tt', '-e', 'none', '--', self.device])
                except OSError:
                    os._exit(127)
            os.set_blocking(connection.fd, False)
            connection.attached = True
            self.emit('attached', name=self.name, generation=connection.generation)
        elif action == 'kill':
            raise ValueError('普通 SSH 没有持久终端。')
        elif action in ('clipboard_image', 'clipboard_files', 'clipboard_upload'):
            raise ValueError('普通 SSH 仅支持粘贴文字，文件和截图需要持久终端。')
        else:
            return super().handle(message)
        return True

    def notice(self, connection, kind, value):
        # No remote-work supervisor in a normal login shell.
        pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--companion", default=str(Path(__file__).with_name("remote-work")))
    parser.add_argument("--device")
    parser.add_argument("--plain")
    parser.add_argument("--user")
    parser.add_argument("--port", default="22")
    args = parser.parse_args()
    os.umask(0o077)
    bridge = PlainBridge(args) if args.plain else Bridge(args.companion, args.device)
    def stopped(*_):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, stopped)
    signal.signal(signal.SIGHUP, stopped)
    with contextlib.suppress(KeyboardInterrupt, BrokenPipeError):
        bridge.run()


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print(json.dumps(dict(type="error", message=str(error)), ensure_ascii=True), flush=True)
        sys.exit(1)
