#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Two real SSH endpoints and the Windows UI, with isolated terminal state.

Run with: uv run --with paramiko==3.5.1 python scripts/test-desktop-hosts.py --output <directory>
"""
import argparse
import base64
import contextlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import paramiko

parser = argparse.ArgumentParser()
parser.add_argument('--output', required=True)
parser.add_argument('--forwards-only', action='store_true')
args = parser.parse_args()
repo = Path(__file__).resolve().parent.parent
output = Path(args.output).resolve()
output.mkdir(parents=True, exist_ok=True)
powershell = '/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe'
binary = shutil.which('zmx') or str(Path.home()/'.local/share/resume-terminal/bin/zmx')


def windows(path):
    return subprocess.check_output(['wslpath', '-w', str(path)], text=True).strip()


class Endpoint:
    def __init__(self, home, key, client_key):
        self.home = home
        self.key = key
        self.client_key = client_key
        self.closed = threading.Event()
        self.connections = []
        self.children = []
        self.forward_port = None
        self.listener = socket.socket()
        self.listener.bind(('127.0.0.1', 0))
        self.listener.listen(10)
        self.listener.settimeout(.3)
        self.port = self.listener.getsockname()[1]
        target = home/'.local/bin/zmx'
        target.parent.mkdir(parents=True)
        target.symlink_to(Path(binary).resolve())
        threading.Thread(target=self.accept, daemon=True).start()

    def execute(self, channel, command):
        env = dict(os.environ, HOME=str(self.home), SHELL='/bin/sh', TERM='xterm-256color',
                   ZMX_DIR=str(self.home/'.local/state/resume-terminal/zmx'))
        env.pop('ZMX_SESSION', None)
        if command.startswith("sh -c "):
            # A chatty login shell must not corrupt health checks or the JSON bridge.
            channel.sendall(b'Welcome to the fixture host!\n')
            env['PYTHONHOME'] = '/invalid/virtualenv'
        child = subprocess.Popen(['/bin/sh', '-c', command], cwd=self.home, env=env,
                                 stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.children.append(child)

        def input_stream():
            try:
                while True:
                    data = channel.recv(65536)
                    if not data:
                        break
                    child.stdin.write(data)
                    child.stdin.flush()
            except (OSError, EOFError):
                pass
            finally:
                with contextlib.suppress(OSError):
                    child.stdin.close()

        def errors():
            with contextlib.suppress(OSError, EOFError):
                while True:
                    data = os.read(child.stderr.fileno(), 65536)
                    if not data:
                        return
                    channel.sendall_stderr(data)

        threading.Thread(target=input_stream, daemon=True).start()
        threading.Thread(target=errors, daemon=True).start()
        try:
            while True:
                data = os.read(child.stdout.fileno(), 65536)
                if not data:
                    break
                channel.sendall(data)
            channel.send_exit_status(child.wait(timeout=8))
        except (OSError, EOFError):
            pass
        finally:
            channel.close()

    def accept(self):
        endpoint = self

        class Server(paramiko.ServerInterface):
            def __init__(self):
                self.routes = {}

            def check_channel_pty_request(self, channel, term, width, height, pixelwidth, pixelheight, modes):
                return True

            def check_channel_shell_request(self, channel):
                threading.Thread(target=endpoint.execute, args=(channel, "exec script -qefc '/bin/sh -i' /dev/null"), daemon=True).start()
                return True

            def check_channel_direct_tcpip_request(self, chanid, origin, destination):
                if destination != ('localhost', endpoint.forward_port):
                    return paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED
                self.routes[chanid] = destination
                return paramiko.OPEN_SUCCEEDED

            def get_allowed_auths(self, username):
                return 'publickey' if endpoint.client_key else 'password'

            def check_auth_password(self, username, password):
                return paramiko.AUTH_SUCCESSFUL if username == 'fixture' and password == 'fixture-password' and not endpoint.client_key else paramiko.AUTH_FAILED

            def check_auth_publickey(self, username, key):
                return paramiko.AUTH_SUCCESSFUL if username == 'fixture' and endpoint.client_key and key == endpoint.client_key else paramiko.AUTH_FAILED

            def check_channel_request(self, kind, channel_id):
                return paramiko.OPEN_SUCCEEDED if kind == 'session' else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

            def check_channel_exec_request(self, channel, command):
                threading.Thread(target=endpoint.execute, args=(channel, command.decode()), daemon=True).start()
                return True

        def forward(channel, destination):
            with socket.create_connection(destination) as remote:
                def pump(source, target):
                    with contextlib.suppress(OSError, EOFError):
                        while True:
                            data = source.recv(32768)
                            if not data:
                                break
                            target.sendall(data)
                        target.shutdown(socket.SHUT_WR)
                threading.Thread(target=pump, args=(channel, remote), daemon=True).start()
                pump(remote, channel)
            channel.close()

        def serve(connection):
            transport = paramiko.Transport(connection)
            self.connections.append(transport)
            transport.add_server_key(self.key)
            try:
                server = Server()
                transport.start_server(server=server)
                channels = []
                while transport.is_active() and not self.closed.is_set():
                    channel = transport.accept(.3)
                    if channel:
                        channels.append(channel)
                        destination = server.routes.pop(channel.get_id(), None)
                        if destination:
                            threading.Thread(target=forward, args=(channel, destination), daemon=True).start()
            except (EOFError, OSError, paramiko.SSHException):
                pass
            finally:
                transport.close()

        while not self.closed.is_set():
            try:
                connection, _ = self.listener.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            threading.Thread(target=serve, args=(connection,), daemon=True).start()

    def close(self):
        self.closed.set()
        self.listener.close()
        for transport in self.connections:
            transport.close()
        for child in self.children:
            with contextlib.suppress(subprocess.TimeoutExpired):
                child.wait(timeout=5)
            if child.poll() is None:
                child.terminate()
        env = dict(os.environ, HOME=str(self.home), ZMX_DIR=str(self.home/'.local/state/resume-terminal/zmx'))
        subprocess.run([binary, 'kill', '同名终端'], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


local = subprocess.check_output([powershell, '-NoProfile', '-NonInteractive', '-Command',
    '[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); [Environment]::GetFolderPath("LocalApplicationData")'],
    text=True).strip()
build = Path(subprocess.check_output(['wslpath', '-u', local], text=True).strip()) / 'ResumeTerminal/Build' / (
    'desktop-forward-check' if args.forwards_only else 'desktop-check')
subprocess.run([powershell, '-NoLogo', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass',
                '-File', windows(repo/'desktop/build.ps1'), '-Verify', '-Output', windows(build)], check=True)
with tempfile.TemporaryDirectory(prefix='resume-host-check-') as temporary:
    home = Path(temporary)
    for directory in ('client', 'a', 'b'):
        (home/directory).mkdir()
    (home/'client/.local/bin').mkdir(parents=True)
    (home/'client/.local/bin/zmx').symlink_to(Path(binary).resolve())
    client_key = paramiko.RSAKey.generate(2048)
    private_key = home/'encrypted key 中文'
    client_key.write_private_key_file(str(private_key), password='fixture-passphrase')
    endpoints = [Endpoint(home/'a', paramiko.RSAKey.generate(2048), None),
                 Endpoint(home/'b', paramiko.RSAKey.generate(2048), client_key)]
    settings = build/'host-test-settings.json'
    configuration = dict(Distro=os.environ.get('WSL_DISTRO_NAME', 'dev'), Bridge=str(repo/'desktop/bridge.py'),
        Companion=str(repo/'app/src/main/assets/companion/remote-work'),
        Installer=str(repo/'app/src/main/assets/companion/install.sh'),
        Hosts=[dict(Id='local-wsl', Label='本机 WSL', Local=True),
               dict(Id='a', Label='设备 A · 密码', Address='127.0.0.1', Port=endpoints[0].port, Username='fixture'),
               dict(Id='b', Label='设备 B · 私钥', Address='127.0.0.1', Port=endpoints[1].port, Username='fixture', PrivateKey=str(private_key))])
    servers = []
    if args.forwards_only:
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *_):
                pass

            def do_GET(self):
                data = b'FORWARD_OK'
                self.send_response(200)
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                data = self.rfile.read(int(self.headers['Content-Length']))
                self.send_response(200)
                self.send_header('Content-Length', str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        class IPv6Server(ThreadingHTTPServer):
            address_family = socket.AF_INET6

        fixtures = {}
        for name in ('auto', 'ipv6', 'ignored', 'fixed', 'dynamic'):
            server = (IPv6Server if name == 'ipv6' else ThreadingHTTPServer)(('::1' if name == 'ipv6' else '127.0.0.1', 0), Handler)
            fixtures[name] = server.server_port
            servers.append(server)
            threading.Thread(target=server.serve_forever, daemon=True).start()
        # The service is absent at first; start it on demand without changing its port.
        dynamic_port = fixtures['dynamic']
        servers[-1].shutdown(); servers[-1].server_close(); servers.pop()
        def dynamic_service():
            while not (home/'start-extra').exists():
                time.sleep(.05)
            server = ThreadingHTTPServer(('127.0.0.1', dynamic_port), Handler)
            servers.append(server)
            threading.Thread(target=server.serve_forever, daemon=True).start()
            while not (home/'stop-extra').exists():
                time.sleep(.05)
            server.shutdown(); server.server_close()
        threading.Thread(target=dynamic_service, daemon=True).start()
        (home/'fixtures.json').write_text(json.dumps(fixtures))
        endpoints[1].forward_port = fixtures['auto']
        (home/'b/.local/bin/remote-work').write_text('unrelated-file')
        configuration['Hosts'][0]['DiscoverPorts'] = False
        configuration['Hosts'][1]['IgnoredPorts'] = str(fixtures['ignored']) + ', ' + str(fixtures['fixed'])
        configuration['Hosts'][1]['ForwardPorts'] = str(fixtures['fixed'])
    else:
        for host in configuration['Hosts']:
            host['DiscoverPorts'] = False
    settings.write_text(json.dumps(configuration))
    try:
        result = subprocess.run([str(build/'VerifyDesktop.exe'), '--forwards-only' if args.forwards_only else '--hosts-only', windows(settings),
            str(home/'client'), windows(output), windows(home/'a'), windows(home/'b'), windows(home)],
            capture_output=True, text=True, timeout=110)
        (output/'hosts-check.txt').write_text(result.stdout + result.stderr)
        if args.forwards_only:
            assert (home/'b/.local/bin/remote-work').read_text() == 'unrelated-file'
            assert not (home/'b/.local/share/resume-terminal/desktop').exists()
        print(result.stdout, end='')
        if result.returncode:
            raise RuntimeError(result.stderr or 'Host check failed')
    finally:
        for server in servers:
            server.shutdown(); server.server_close()
        for endpoint in endpoints:
            endpoint.close()
        time.sleep(.3)
