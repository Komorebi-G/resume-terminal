#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Run from the installer directory mounted in the selected WSL distribution.
set -eu
unset PYTHONHOME PYTHONPATH VIRTUAL_ENV ZMX_SESSION ZMX_SESSION_PREFIX
export PATH="/usr/bin:/bin:/usr/local/bin:${PATH:-}"
if ! command -v python3 >/dev/null 2>&1 || ! python3 -I -B -c 'import sys; sys.exit(sys.version_info < (3,8))'; then
    echo "需要 Python 3.8 或更高版本。请在所选发行版中安装 python3。" >&2
    exit 2
fi
if ! command -v ssh >/dev/null 2>&1; then
    echo "缺少 SSH 客户端。请在所选发行版中安装 openssh-client。" >&2
    exit 3
fi
if ! command -v wslpath >/dev/null || ! test -x /mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe; then
    echo "需要启用 WSL 与 Windows 互操作，并挂载 Windows 系统盘到 /mnt/c。" >&2
    exit 4
fi
exec python3 -I -B -X utf8 desktop/install.py --prebuilt "$@"
