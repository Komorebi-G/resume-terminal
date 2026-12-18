#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Launch the actual Windows app offscreen; save native window captures outside the repo."""
import argparse
import json
import os
import pty
import fcntl
import signal
import select
import termios
import struct
from pathlib import Path, PureWindowsPath
import shutil
import subprocess
import tempfile
import time

parser = argparse.ArgumentParser()
parser.add_argument("--output", required=True)
parser.add_argument("--first-run-only", action="store_true", help="检查仅连接远端时的首次启动和取消流程")
parser.add_argument("--window-only", action="store_true", help="检查真实 Windows 窗口的屏幕适配、标题栏和最小化/最大化")
parser.add_argument("--zoom-only", action="store_true", help="检查原生终端 Ctrl＋滚轮字号、真实 PTY 尺寸及鼠标协议")
args = parser.parse_args()
repo = Path(__file__).resolve().parent.parent
output = Path(args.output).resolve()
output.mkdir(parents=True, exist_ok=True)
powershell = "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
binary = shutil.which("zmx") or str(Path.home() / ".local/share/resume-terminal/bin/zmx")


def windows(path):
    return subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()


win_repo = windows(repo)
distro = PureWindowsPath(win_repo).anchor.strip("\\").split("\\")[1]
windows_local = subprocess.check_output([powershell, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
    "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); [Environment]::GetFolderPath('LocalApplicationData')"], text=True).strip()
build_output = str(PureWindowsPath(windows_local) / "ResumeTerminal/Build/desktop-check")
subprocess.run([powershell, "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-File", windows(repo / "desktop/build.ps1"), "-Output", build_output, "-Verify"], check=True)

with tempfile.TemporaryDirectory(prefix="resume-native-") as directory:
    home = Path(directory)
    zmx = home / ".local/bin/zmx"
    zmx.parent.mkdir(parents=True)
    zmx.symlink_to(Path(binary).resolve())
    (home / "native-tab-completion-probe").write_text("TAB_COMPLETION_SUCCESS\n")
    (home / "demo.py").write_text('''import os,tty,time,signal,select
from pathlib import Path
tty.setraw(0)
Path("task.pid").write_text(str(os.getpid()))
mouse = False
def draw(*args):
    size=os.get_terminal_size(0)
    Path("dimensions").write_text(f"{size.columns} {size.lines}")
    lines=["", "  \\x1b[1;38;2;121;225;192m续端 · 原生终端界面\\x1b[0m", "",
      "  在电脑和手机之间，继续同一份工作。", "",
      "  \\x1b[38;2;130;170;255m~/projects/juicessh\\x1b[0m", "",
      "  \\x1b[38;2;121;225;192m✓\\x1b[0m  持久终端已恢复", "",
      "  \\x1b[38;2;121;225;192m✓\\x1b[0m  中文、英文与 Emoji  🙂", "",
      "  \\x1b[38;2;121;225;192m✓\\x1b[0m  24 位颜色与 ANSI 原生显示", "",
      "  \\x1b[38;2;121;225;192m✓\\x1b[0m  切换与关闭窗口后，任务继续运行", "",
      "  \\x1b[38;2;133;143;163m点击左侧选择其他终端，或按 Ctrl+Tab 切换。\\x1b[0m"]
    os.write(1,("\\x1b[?1049h\\x1b[H\\x1b[2J"+"\\r\\n".join(lines[:size.lines-2])+"\\x1b[?2004h").encode())
    if mouse: os.write(1,b"\\x1b[?1000h\\x1b[?1006h")
signal.signal(signal.SIGWINCH,draw)
os.write(1,"\\x1b]2;原生终端界面 · 中文输入与工作现场\\x07".encode())
draw()
while True:
    Path("heartbeat").write_text(str(time.monotonic()))
    if select.select([0],[],[],.1)[0]:
        data=os.read(0,65536)
        with open("input.txt","ab") as f:f.write(data)
        if b"\\x1e" in data:
            mouse = True
            draw()
        if b"\\x1f" in data:
            mouse = False
            os.write(1,b"\\x1b[?1000l\\x1b[?1006l")
        if b"\\x1d" in data:
            Path("flood.started").touch()
            until=time.monotonic()+2
            while time.monotonic()<until:
                os.write(1,b"  live terminal output 0123456789 abcdefghijklmnopqrstuvwxyz\\r\\n"*128)
                time.sleep(.002)
            Path("flood.done").touch()
            draw()
''')
    # Settings use Windows atomic File.Replace, just like the installed app.
    settings = Path(subprocess.check_output(["wslpath", "-u", str(PureWindowsPath(build_output) / "test-settings.json")], text=True).strip())
    settings.write_text(json.dumps(dict(Distro=distro, Bridge=str(repo / "desktop/bridge.py"),
                          Companion=str(repo / "app/src/main/assets/companion/remote-work"),
                          Font="Cascadia Mono", FontSize=12, SshSetup=args.first_run_only)))
    env = dict(os.environ, HOME=directory, ZMX_DIR=str(home / ".local/state/resume-terminal/zmx"))
    env.pop("ZMX_SESSION", None)
    env.pop("ZMX_SESSION_PREFIX", None)
    if args.window_only or args.first_run_only:
        executable = subprocess.check_output(["wslpath", "-u", str(PureWindowsPath(build_output) / "VerifyDesktop.exe")], text=True).strip()
        result = subprocess.run([executable, "--first-run-only" if args.first_run_only else "--window-only", windows(settings), directory, windows(output)],
                                capture_output=True, text=True, timeout=40)
        (output / "window-check.txt").write_text(result.stdout + result.stderr)
        print(result.stdout, end="")
        if result.returncode:
            raise RuntimeError(result.stderr or "Window verification failed; see window-check.txt")
        raise SystemExit(0)
    fixtures = ["检查终端 %02d" % index for index in range(1, 9)]
    try:
        for name in fixtures:
            pid, fd = pty.fork()
            if pid == 0:
                fcntl.ioctl(0, termios.TIOCSWINSZ, struct.pack("HHHH", 30, 100, 0, 0))
                os.chdir(home)
                os.execve(binary, [binary, "attach", name, "/bin/sh"], env)
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                if select.select([fd], [], [], .1)[0]:
                    if os.read(fd, 65536): break
            os.close(fd)
            os.waitpid(pid, 0)
        executable = subprocess.check_output(["wslpath", "-u", str(PureWindowsPath(build_output) / "VerifyDesktop.exe")], text=True).strip()
        result = subprocess.run([executable,
                                 windows(settings), directory, windows(output), windows(home)] + (["--zoom-only"] if args.zoom_only else []),
                                capture_output=True, text=True, timeout=80)
        (output / "native-check.txt").write_text(result.stdout + result.stderr)
        print(result.stdout, end="")
        if result.returncode:
            raise RuntimeError(result.stderr or "Native verification failed; see native-check.txt")
    finally:
        for name in fixtures + ["项目 A", "项目 B"]:
            subprocess.run([binary, "kill", name], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(.2)
