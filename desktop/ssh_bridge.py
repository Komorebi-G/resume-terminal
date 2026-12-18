#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""OpenSSH transport for the desktop JSON bridge; credentials use private stdio/IPC."""
import base64
import contextlib
import hashlib
import json
import os
from pathlib import Path
import queue
import shlex
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time


def emit(kind, **value):
    with output_lock:
        print(json.dumps(dict(type=kind, **value), ensure_ascii=True), flush=True)


output_lock = threading.Lock()


def askpass():
    with socket.socket(socket.AF_UNIX) as connection:
        connection.connect(os.environ['RESUME_ASKPASS_SOCKET'])
        connection.sendall(json.dumps(sys.argv[-1]).encode() + b'\n')
        with connection.makefile('rb') as stream:
            answer = json.loads(stream.readline())
        if answer is None:
            return 1
        print(answer)
    return 0


# A short remote command reads only the bundle line; subsequent lines belong to
# bridge.run(). Do not mix buffered Python reads with its os.read protocol.
BOOTSTRAP = '''import base64,json,os,pathlib,subprocess,sys
line=bytearray()
while not line.endswith(b'\\n'):
 c=os.read(0,1)
 if not c: raise SystemExit('Missing desktop bundle')
 line.extend(c)
bundle=json.loads(base64.b64decode(line))
root=pathlib.Path.home()/'.local/share/resume-terminal/desktop/releases'/bundle['revision']
if bundle["install"]:
 root.mkdir(parents=True,exist_ok=True,mode=0o700)
for name,data in bundle['files'].items():
 p=root/name
 content=base64.b64decode(data)
 if not p.is_file() or p.read_bytes()!=content:
  if not bundle["install"]: raise SystemExit("配套文件已更改，请重新检查主机。")
  tmp=root/(name+'.'+str(os.getpid())+'.tmp')
  tmp.write_bytes(content);tmp.chmod(0o700);tmp.replace(p)
if bundle["install"]:
 result=subprocess.run(['sh',str(root/'install.sh')],stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=115)
 if result.returncode:
  print(json.dumps(dict(type='error',message=result.stdout.decode(errors='replace')[-1800:])),flush=True)
  raise SystemExit(1)
print("__RESUME_BRIDGE_V1__",flush=True)
os.execv(sys.executable,[sys.executable,'-I','-u',str(root/'bridge.py'),'--companion',str(root/'remote-work'),'--device',bundle['device']])
'''


def local_path(value):
    if value.startswith('/'):
        return Path(value)
    return Path(subprocess.check_output(['wslpath', '-a', '-u', value], text=True).rstrip('\r\n'))


def bundle(companion, installer):
    files = {name: path.read_bytes() for name, path in (
        ('bridge.py', Path(__file__).with_name('bridge.py')),
        ('discover-ports.py', Path(companion).with_name('discover-ports.py')),
        ('remote-work', Path(companion)), ('install.sh', Path(installer)))}
    revision = hashlib.sha256(b''.join(files.values())).hexdigest()[:16]
    return dict(revision=revision,
        device='电脑 · ' + socket.gethostname(),
        files={name: base64.b64encode(data).decode() for name, data in files.items()})


def inspect_host(command, companion, revision):
    """Send a read-only POSIX check. Never interpret login banners as bridge data."""
    check = Path(companion).with_name('check-host.sh').read_text()
    check += ('\nif [ -x "$HOME/.local/share/resume-terminal/desktop/releases/' + revision +
              '/bridge.py" ]; then printf "__RESUME_CACHED__\\\\n"; fi')
    try:
        result = subprocess.run(command + ['sh -c ' + shlex.quote(check)], stdin=subprocess.DEVNULL,
                                capture_output=True, timeout=15)
        lines = result.stdout.decode(errors='replace').splitlines()
        report = next(line for line in reversed(lines) if line.startswith('__RESUME_HOST_V1__|'))
        _, system, arch, python, binary, helper, ports, issues = report.split('|')
        if result.returncode or len(report) > 500:
            raise ValueError()
        return dict(system=system, arch=arch, python=python, binary=binary, helper=helper,
                    discovery=ports == 'yes', issues=issues,
                    prepared='__RESUME_CACHED__' in lines and binary == 'existing' and helper == 'ready')
    except (OSError, ValueError, subprocess.TimeoutExpired, StopIteration):
        return dict(issues='probe', prepared=False)


def run(companion, installer):
    configuration = json.loads(sys.stdin.buffer.readline())
    host = configuration['host']
    requests = queue.Queue(maxsize=64)
    answers = queue.Queue()
    stopped = threading.Event()
    master = process = None
    # Keep credentials out of argv, environment, temporary files and log output.
    def read_commands():
        try:
            for line in sys.stdin.buffer:
                message = json.loads(line)
                if message.get('action') == 'ssh_reply':
                    answers.put(bool(message.get('accept')))
                else:
                    requests.put(message)
                    if message.get('action') == 'shutdown':
                        return
        finally:
            stopped.set()
            answers.put(False)
            for child in (process, master):
                if child is not None and child.poll() is None:
                    child.terminate()

    with tempfile.TemporaryDirectory(prefix='resume-ssh-') as temporary:
        folder = Path(temporary)
        listener = socket.socket(socket.AF_UNIX)
        listener.bind(str(folder/'askpass.sock'))
        listener.listen(4)
        listener.settimeout(.5)
        password_attempts = 0

        def authentication():
            nonlocal password_attempts
            while not stopped.is_set():
                try:
                    connection, _ = listener.accept()
                except socket.timeout:
                    continue
                except OSError:
                    return
                with connection, connection.makefile('rb') as stream:
                    prompt = json.loads(stream.readline())
                    if 'yes/no' in prompt:
                        emit('ssh_host_key', message=prompt)
                        accepted = answers.get()
                        answer = 'yes' if accepted else None
                    else:
                        password_attempts += 1
                        answer = host.get('Credential', '') if password_attempts <= 3 else None
                    connection.sendall(json.dumps(answer).encode() + b'\n')

        state = Path.home()/'.local/state/resume-terminal/ssh'
        state.mkdir(parents=True, exist_ok=True, mode=0o700)
        known_hosts = state/'known_hosts'
        known_hosts.touch(mode=0o600, exist_ok=True)
        arguments = ['ssh', '-F', '/dev/null', '-T', '-o', 'StrictHostKeyChecking=ask',
            '-o', 'UserKnownHostsFile=' + str(known_hosts), '-o', 'GlobalKnownHostsFile=/dev/null',
            '-o', 'ConnectTimeout=15', '-o', 'ServerAliveInterval=15', '-o', 'ServerAliveCountMax=3',
            '-o', 'NumberOfPasswordPrompts=1', '-o', 'ForwardAgent=no', '-o', 'ClearAllForwardings=yes',
            '-p', str(host.get('Port', 22)), '-l', host['Username']]
        if host.get('PrivateKey'):
            key = folder/'identity'
            shutil.copyfile(local_path(host['PrivateKey']), key)
            key.chmod(0o600)
            arguments += ['-i', str(key), '-o', 'IdentitiesOnly=yes']
        else:
            arguments += ['-o', 'PubkeyAuthentication=no', '-o', 'PreferredAuthentications=password,keyboard-interactive']
        # A real executable askpass helper, without launching any GUI program.
        helper = folder/'askpass'
        helper.write_text('#!/bin/sh\nexec ' + shlex.quote(sys.executable) + ' ' + shlex.quote(str(Path(__file__).resolve())) + ' --askpass "$@"\n')
        helper.chmod(0o700)
        env = dict(os.environ, SSH_ASKPASS=str(helper), SSH_ASKPASS_REQUIRE='force',
                   DISPLAY='resume-askpass', RESUME_ASKPASS_SOCKET=str(folder/'askpass.sock'))
        control = str(folder / 'control')
        # One authenticated SSH connection serves inspection, the terminal and ordinary SSH
        # tunnels. A vanished control socket must never silently open a different connection.
        master = subprocess.Popen(arguments + ['-M', '-S', control, '-N', '--', host['Address']],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, env=env, start_new_session=True)
        threading.Thread(target=authentication, daemon=True).start()
        threading.Thread(target=read_commands, daemon=True).start()
        errors = bytearray()

        def read_errors(child):
            while True:
                data = child.stderr.read1(4096)
                if not data:
                    return
                errors.extend(data)
                del errors[:-16384]

        master_errors = threading.Thread(target=read_errors, args=(master,), daemon=True)
        master_errors.start()
        command = ['ssh', '-F', '/dev/null', '-S', control, '-o', 'BatchMode=yes', '-o', 'ProxyCommand=false',
                   '-p', str(host.get('Port', 22)), '-l', host['Username']]
        remote = command + ['-T', '--', host['Address']]
        plain = bool(host.get('PlainSsh'))
        prepared = False
        payload = bundle(companion, installer)
        error_reader = None

        write_lock = threading.Lock()

        def send(message):
            with write_lock:
                process.stdin.write(json.dumps(message).encode() + b'\n')
                process.stdin.flush()

        def forward():
            try:
                if not plain:
                    process.stdin.write(base64.b64encode(json.dumps(payload).encode()) + b'\n')
                    process.stdin.flush()
                while not stopped.is_set():
                    try:
                        message = requests.get(timeout=.5)
                    except queue.Empty:
                        continue
                    if not plain and message.get('action') == 'clipboard_files':
                        try:
                            # Send file bytes, rather than paths on this PC.
                            paths = [local_path(path) for path in message['paths']]
                            if any(not path.is_file() for path in paths):
                                raise ValueError('请选择可读取的文件；文件夹请先压缩。')
                            if sum(path.stat().st_size for path in paths) > 64 * 1024 * 1024:
                                raise ValueError('一次粘贴的文件总大小不能超过 64 MiB。')
                            message['files'] = [dict(name=path.name, data=base64.b64encode(path.read_bytes()).decode()) for path in paths]
                            message.pop('paths')
                            message['action'] = 'clipboard_upload'
                        except (OSError, ValueError, subprocess.SubprocessError) as error:
                            emit('error', id=message.get('id'), generation=message.get('generation'), message=str(error))
                            continue
                    send(message)
            except (OSError, ValueError, subprocess.SubprocessError) as error:
                emit('error', id=message.get('id') if 'message' in locals() else None,
                     generation=message.get('generation') if 'message' in locals() else None, message=str(error))
                if process.poll() is None:
                    process.terminate()

        try:
            while not Path(control).is_socket():
                if stopped.wait(.04):
                    return
                if master.poll() is not None:
                    master_errors.join(timeout=1)
                    raise RuntimeError(errors.decode(errors='replace').strip() or 'SSH 登录失败，请核对主机和登录凭据。')
            if not plain:
                report = inspect_host(remote, companion, payload['revision'])
                prepared = report['prepared'] and report['issues'] == 'ok'
                if not prepared:
                    emit('host_check', **report)
                    while not stopped.is_set():
                        if master.poll() is not None:
                            raise RuntimeError('主机连接已关闭，请重新连接。')
                        try:
                            message = requests.get(timeout=.5)
                        except queue.Empty:
                            continue
                        if message.get('action') != 'host_setup':
                            continue
                        mode = message.get('mode')
                        plain = mode == 'plain'
                        if not plain and (mode != 'install' or report['issues'] != 'ok'):
                            emit('error', message='已取消连接，未更改主机。')
                            return
                        break
            if stopped.is_set():
                return
            payload['install'] = not prepared
            if plain:
                launch = [sys.executable, '-u', str(Path(__file__).with_name('bridge.py')),
                          '--plain', control, '--device', host['Address'], '--port', str(host.get('Port', 22)),
                          '--user', host['Username']]
            else:
                boot = 'unset PYTHONHOME PYTHONPATH VIRTUAL_ENV; export PATH=/usr/bin:/bin:/usr/local/bin:$PATH; exec python3 -I -u -c ' + shlex.quote(BOOTSTRAP)
                launch = remote + ['sh -c ' + shlex.quote(boot)]
            process = subprocess.Popen(launch, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                       stderr=subprocess.PIPE, env=env, start_new_session=True)
            error_reader = threading.Thread(target=read_errors, args=(process,), daemon=True)
            error_reader.start()

            def watch_master():
                master.wait()
                if process.poll() is None:
                    process.terminate()

            threading.Thread(target=watch_master, daemon=True).start()
            threading.Thread(target=forward, daemon=True).start()
            started = plain
            for line in process.stdout:
                if not started:
                    if line.strip() == b'__RESUME_BRIDGE_V1__':
                        started = True
                    elif line.startswith(b'{"type": "error"'):
                        with contextlib.suppress(ValueError, KeyError):
                            detail = json.loads(line)['message']
                            errors.extend(str(detail).encode())
                    continue
                with output_lock:
                    sys.stdout.buffer.write(line)
                    sys.stdout.buffer.flush()
            process.wait(timeout=5)
            error_reader.join(timeout=1)
            if not stopped.is_set():
                detail = errors.decode('utf-8', errors='replace').strip()
                emit('error', message=detail or 'SSH 连接已关闭，请重新连接主机。')
        finally:
            stopped.set()
            answers.put(False)
            listener.close()
            for child in (process, master):
                if child is not None and child.poll() is None:
                    child.terminate()
                    with contextlib.suppress(subprocess.TimeoutExpired):
                        child.wait(timeout=4)
                    if child.poll() is None:
                        child.kill()
                        child.wait()


if __name__ == '__main__':
    if len(sys.argv) > 1 and sys.argv[1] == '--askpass':
        sys.exit(askpass())
    try:
        run(sys.argv[1], sys.argv[2])
    except Exception as error:
        emit('error', message=str(error))
        sys.exit(1)
