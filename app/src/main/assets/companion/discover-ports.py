#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Discover this user's TCP listeners without probing services or using root."""
import ipaddress
import json
import os
from pathlib import Path
import socket
import struct

SYSTEM_PORTS = {22, 53, 111, 135, 139, 445, 2375, 2376, 3306, 5432, 6379, 27017}
SYSTEM_PROCESSES = {'ssh', 'sshd', 'tailscaled', 'frpc', 'frps', 'docker-proxy',
                    'postgres', 'mysqld', 'mariadbd', 'redis-server', 'mongod',
                    'chrome', 'chromium', 'msedge', 'firefox', 'codex',
                    'fluidsynth', 'pulseaudio', 'pipewire'}


def discover():
    uid = os.getuid()
    listeners = {}
    if not Path('/proc/net/tcp').exists():
        raise OSError('Port discovery requires Linux /proc/net/tcp')
    for name in ('tcp', 'tcp6'):
        path = Path('/proc/net') / name
        if not path.exists():
            continue
        for line in path.read_text().splitlines()[1:]:
            fields = line.split()
            if fields[3] != '0A' or int(fields[7]) != uid:
                continue
            address, value = fields[1].split(':')
            port = int(value, 16)
            if port < 1024 or port in SYSTEM_PORTS:
                continue
            raw = b''.join(struct.pack('=I', int(address[i:i+8], 16))
                           for i in range(0, len(address), 8))
            host = socket.inet_ntop(socket.AF_INET6 if name == 'tcp6' else socket.AF_INET, raw)
            if ipaddress.ip_address(host).is_unspecified:
                host = '::1' if name == 'tcp6' else '127.0.0.1'
            listeners[fields[9]] = dict(port=port, host=host, process='', automatic=False)
    for process in Path('/proc').iterdir():
        if not process.name.isdigit():
            continue
        try:
            if process.stat().st_uid != uid:
                continue
            for fd in (process / 'fd').iterdir():
                try:
                    target = os.readlink(fd)
                except OSError:
                    continue
                entry = listeners.get(target[8:-1]) if target.startswith('socket:[') else None
                if entry is not None:
                    entry['process'] = (process / 'comm').read_text().strip()
                    command = (process / 'cmdline').read_bytes()
                    internal = any(marker in command for marker in (
                        b'org.gradle.launcher.daemon', b'org.jetbrains.kotlin.daemon',
                        b'org.eclipse.jdt.ls', b'kotlin-language-server'))
                    if internal:
                        entry['process'] = 'internal-tool'
                    entry['automatic'] = entry['process'] not in SYSTEM_PROCESSES and not internal
        except (OSError, PermissionError):
            continue
    # Prefer IPv4 when a service listens on both stacks; retain IPv6-only targets.
    ports = {}
    for entry in sorted(listeners.values(), key=lambda e: (e['port'], ':' in e['host'])):
        if entry['process'] in SYSTEM_PROCESSES or entry['process'] == 'internal-tool':
            continue
        ports.setdefault(entry['port'], entry)
    return list(ports.values())


if __name__ == '__main__':
    try:
        print(json.dumps(dict(ports=discover())))
    except OSError as error:
        print(json.dumps(dict(error=str(error))))
