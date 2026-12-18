#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Read-only. No downloads, shell profile changes, writes, or process/port scans.
# The final line is parsed by both clients. Login scripts may print banners.
unset PYTHONHOME PYTHONPATH VIRTUAL_ENV ZMX_SESSION ZMX_SESSION_PREFIX
PATH=/usr/bin:/bin:/usr/local/bin:${PATH:-}
export PATH
system=$(uname -s 2>/dev/null || printf unknown)
arch=$(uname -m 2>/dev/null || printf unknown)
python=missing
backend=download
helper=missing
ports=no
issues=
problem() { issues="${issues}${issues:+,}$1"; }
[ "$system" = Linux ] || problem system
case "$arch" in x86_64|arm64|aarch64) ;; *) problem architecture ;; esac
if command -v python3 >/dev/null 2>&1; then
    python=$(python3 -I -B -c 'import sys,pty,fcntl,termios,json,hashlib,pathlib,select; print("%d.%d" % sys.version_info[:2]); sys.exit(sys.version_info < (3,8))' 2>/dev/null) || problem python
    [ -n "$python" ] || python=broken
else
    problem python
fi
[ -r /proc/net/tcp ] && [ "$python" != missing ] && [ "$python" != broken ] && ports=yes
if [ -z "${HOME:-}" ] || [ ! -d "$HOME" ] || [ ! -w "$HOME" ]; then
    problem home
else
    for dir in .local .local/bin .local/share .local/share/resume-terminal .local/share/resume-terminal/bin .local/share/resume-terminal/desktop .local/state .local/state/resume-terminal .local/state/resume-terminal/zmx; do
        if [ -e "$HOME/$dir" ] && { [ ! -d "$HOME/$dir" ] || [ ! -w "$HOME/$dir" ] || [ ! -x "$HOME/$dir" ]; }; then
            problem write; break
        fi
    done
fi
wrapper=$HOME/.local/bin/remote-work
if [ -L "$wrapper" ] || { [ -e "$wrapper" ] && [ ! -f "$wrapper" ]; }; then
    helper=conflict
elif [ -f "$wrapper" ]; then
    if grep -Fq RESUME_SINGLE_DEVICE_V1 "$wrapper" 2>/dev/null; then
        helper=update
        if [ -x "$wrapper" ] && grep -Fq RESUME_TERMINAL_TITLE_V1 "$wrapper" && grep -Fq RESUME_TERMINAL_RESET_V1 "$wrapper"; then
            helper=ready
        fi
    elif grep -Fq .local/state/resume-terminal/zmx "$wrapper" 2>/dev/null; then helper=update
    else helper=conflict; fi
fi
[ "$helper" != conflict ] || problem conflict
binary=$HOME/.local/share/resume-terminal/bin/zmx
if [ ! -x "$binary" ]; then
    binary=$(command -v zmx 2>/dev/null || true)
    [ -n "$binary" ] || binary=$HOME/.local/bin/zmx
fi
if [ -f "$binary" ] && [ -x "$binary" ]; then
    backend=existing
    # Inspect metadata only. The installer validates the binary after consent.
fi
for tool in mkdir mktemp rm chmod mv cp grep cat dirname; do
    command -v "$tool" >/dev/null 2>&1 || problem "$tool"
done
if [ "$backend" = download ]; then
    for tool in curl tar gzip; do
        command -v "$tool" >/dev/null 2>&1 || problem "$tool"
    done
    command -v sha256sum >/dev/null 2>&1 || command -v shasum >/dev/null 2>&1 || problem sha256sum
fi
printf '\n__RESUME_HOST_V1__|%s|%s|%s|%s|%s|%s|%s\n' "$system" "$arch" "$python" "$backend" "$helper" "$ports" "${issues:-ok}"
