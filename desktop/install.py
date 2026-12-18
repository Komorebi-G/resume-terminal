#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Install the native Windows shell and WSL bridge for the current WSL user."""
import argparse
import hashlib
import json
import os
import pwd
from pathlib import Path, PureWindowsPath
import shutil
import subprocess
import sys
import tempfile
import urllib.request
import uuid
import zipfile

PACKAGE = "ci.microsoft.terminal.wpf"
VERSION = "1.25.260303002"
CHECKSUM = "3e639a019607432552f8bb3385b51d065ff8cb19608d4c7e17528c9481a10545"
POWERSHELL = "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
REPO = Path(__file__).resolve().parent.parent


def windows(path):
    return subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()


def linux(path):
    return Path(subprocess.check_output(["wslpath", "-u", str(path)], text=True).strip())


def publish_bundle(command, stage, output, settings):
    """Verify the Windows commit even if closing the old WSL host interrupts stdio."""
    expected = {path.name: hashlib.sha256(path.read_bytes()).digest() for path in stage.iterdir()
                if path.is_file() and path.name not in {"publication.json", "settings.json"}}
    receipt = stage.with_suffix(".published")
    process = subprocess.Popen(command)
    while True:
        try:
            status = process.wait(timeout=2)
            break
        except subprocess.TimeoutExpired:
            if receipt.exists():
                # publish.ps1 has finished all writes. Only its WSL relay can still be waiting.
                try:
                    status = process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.terminate()
                    status = process.wait(timeout=5)
                break
    if not receipt.is_file() or receipt.read_text(encoding="utf-8-sig") != "complete":
        if status:
            raise subprocess.CalledProcessError(status, command)
        raise RuntimeError("未收到 Windows 安装完成的标记，请检查安装目录。")
    receipt.unlink()
    for name, digest in expected.items():
        if hashlib.sha256((output / name).read_bytes()).digest() != digest:
            raise RuntimeError("安装文件校验失败：" + name)
    saved = json.loads((output / "settings.json").read_text(encoding="utf-8-sig"))
    if any(saved.get(key) != value for key, value in settings.items()):
        raise RuntimeError("程序与桥接配置不匹配，请检查安装目录。")
    if status:
        print(f"Windows 安装进程返回 {status}，已核对完成标记、安装文件和桥接配置。", file=sys.stderr)


CLIENT_FILES = ("ResumeTerminal.exe", "MainWindow.xaml", "Microsoft.Terminal.Wpf.dll", "Microsoft.Terminal.Control.dll")


def build_client(win_stage, win_package):
    package_output = linux(win_package)
    package_output.mkdir(parents=True, exist_ok=True)
    cache = Path.home() / ".cache/resume-terminal-build"
    cache.mkdir(parents=True, exist_ok=True)
    archive = cache / (PACKAGE + "." + VERSION + ".nupkg")
    if not archive.is_file():
        print("下载 Windows Terminal 原生控件…", flush=True)
        temporary = archive.with_suffix(".download")
        try:
            with urllib.request.urlopen("https://api.nuget.org/v3-flatcontainer/" + PACKAGE + "/" + VERSION + "/" + archive.name,
                                        timeout=90) as response, temporary.open("wb") as stream:
                shutil.copyfileobj(response, stream)
            if hashlib.sha256(temporary.read_bytes()).hexdigest() != CHECKSUM:
                raise RuntimeError("Windows Terminal 控件校验失败。")
            temporary.replace(archive)
        finally:
            temporary.unlink(missing_ok=True)
    if hashlib.sha256(archive.read_bytes()).hexdigest() != CHECKSUM:
        raise RuntimeError("缓存的 Windows Terminal 控件校验失败，请删除 " + str(archive) + " 后重试。")
    with zipfile.ZipFile(archive) as package:
        wanted = {"lib/net472/Microsoft.Terminal.Wpf.dll", "runtimes/win-x64/native/Microsoft.Terminal.Control.dll"}
        found = set()
        for entry in package.namelist():
            normalized = entry.replace("\\", "/")
            if normalized in wanted:
                (package_output / normalized.rsplit("/", 1)[-1]).write_bytes(package.read(entry))
                found.add(normalized)
        if found != wanted:
            raise RuntimeError("Windows Terminal 控件包缺少必要文件。")
    subprocess.run([POWERSHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-File", windows(REPO / "desktop/build.ps1"), "-Output", str(win_stage),
                    "-TerminalPackage", str(win_package)], check=True)


def main():
    parser = argparse.ArgumentParser(description="安装续端 PC：Windows 原生窗口，支持本机 WSL 和多台 SSH 主机。")
    parser.add_argument("--distro", help="默认从当前 WSL 路径识别发行版名")
    parser.add_argument("--restart", action="store_true", help="构建完成后正常关闭旧窗口并更新，保留终端任务")
    parser.add_argument("--prebuilt", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--check-bundle", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--skip-local", action="store_true", help="只安装 SSH 客户端和桥接文件，保留已有的本机配套")
    args = parser.parse_args()
    if args.check_bundle:
        if not args.prebuilt or args.restart:
            parser.error("安装包自检不支持启动或覆盖程序")
        # A real install with a disposable Linux HOME and Windows shortcuts.
        # Never read the running user's settings, update their app or run zmx on their PTYs.
        binary = Path.home() / ".local/share/resume-terminal/bin/zmx"
        if not binary.is_file():
            binary = Path(shutil.which("zmx") or Path.home() / ".local/bin/zmx")
        with tempfile.TemporaryDirectory(prefix="resume-setup-") as base:
            os.environ["HOME"] = base
            test = REPO / "installer-check"
            test.mkdir()
            folders = {}
            for key in ("Local", "Desktop", "Programs"):
                (test / key).mkdir()
                folders[key] = windows(test / key)
            if not args.skip_local and binary.is_file():
                target = Path(base) / ".local/bin/zmx"
                target.parent.mkdir(parents=True)
                target.symlink_to(binary.resolve())
            install(args, folders)
            settings = test / "Local/ResumeTerminal/Desktop/settings.json"
            checked = json.loads(settings.read_text(encoding="utf-8-sig"))
            if checked.get("SshSetup") != args.skip_local:
                raise RuntimeError("首次启动模式检查失败")
            if (Path(base) / ".local/bin/remote-work").is_file() == args.skip_local:
                raise RuntimeError("本机配套安装检查失败")
            if args.skip_local and (Path(base) / ".local/share/resume-terminal/bin/zmx").exists():
                raise RuntimeError("仅连接远端时不应安装本机 zmx")
        return
    install(args)


def install(args, folders=None):
    detected = os.environ.get("WSL_DISTRO_NAME") or PureWindowsPath(windows("/")).anchor.strip("\\").split("\\")[1]
    if args.distro and args.distro != detected:
        raise RuntimeError("请在目标 WSL 发行版中运行安装器，当前发行版为 " + detected)
    if not shutil.which("ssh"):
        raise RuntimeError("需要 OpenSSH 客户端，请在 WSL 中安装 openssh-client。")
    if folders is None:
        folders = json.loads(subprocess.check_output([POWERSHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
            "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); "
            "@{Local=[Environment]::GetFolderPath('LocalApplicationData'); "
            "Desktop=[Environment]::GetFolderPath('Desktop'); "
            "Programs=[Environment]::GetFolderPath('Programs')} | ConvertTo-Json -Compress"], text=True))
    local = PureWindowsPath(folders["Local"])
    win_output = local / "ResumeTerminal/Desktop"
    output = linux(win_output)
    win_stage = local / ("ResumeTerminal/Build/desktop-stage-" + uuid.uuid4().hex[:12])
    stage = linux(win_stage)
    if args.prebuilt:
        stage.mkdir(parents=True, exist_ok=False)
        for name in CLIENT_FILES:
            shutil.copyfile(REPO / "desktop/native" / name, stage / name)
    else:
        build_client(win_stage, local / ("ResumeTerminal/Build/terminal-" + VERSION))
    # Each bundle has immutable bridge/helper paths. An already running window
    # keeps its matching pair throughout preparation and publication.
    sources = [REPO / "app/src/main/assets/companion/check-host.sh", REPO / "desktop/bridge.py", REPO / "desktop/ssh_bridge.py", REPO / "app/src/main/assets/companion/discover-ports.py",
               REPO / "app/src/main/assets/companion/remote-work", REPO / "app/src/main/assets/companion/install.sh"]
    revision = hashlib.sha256(b"".join(p.read_bytes() for p in sources)).hexdigest()[:16]
    installed = Path.home() / ".local/share/resume-terminal/desktop/releases" / revision
    installed.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(installed, 0o700)
    for source, name in ((REPO / "desktop/bridge.py", "bridge.py"),
                         (REPO / "app/src/main/assets/companion/check-host.sh", "check-host.sh"),
                         (REPO / "app/src/main/assets/companion/discover-ports.py", "discover-ports.py"),
                         (REPO / "desktop/ssh_bridge.py", "ssh_bridge.py"),
                         (REPO / "app/src/main/assets/companion/install.sh", "install.sh"),
                         (REPO / "app/src/main/assets/companion/remote-work", "remote-work")):
        temporary = installed / (name + ".tmp")
        shutil.copyfile(source, temporary)
        temporary.chmod(0o700)
        temporary.replace(installed / name)
    settings = dict(Distro=detected, User=pwd.getpwuid(os.getuid()).pw_name,
                    Bridge=str(installed / "bridge.py"), Companion=str(installed / "remote-work"),
                    Installer=str(installed / "install.sh"))
    for name in ("LICENSE", "THIRD_PARTY_NOTICES.md"):
        shutil.copyfile(REPO / name, stage / name)
    shutil.copyfile(REPO / "desktop/MICROSOFT_TERMINAL_LICENSE.txt", stage / "MICROSOFT_TERMINAL_LICENSE.txt")
    shutil.copyfile(REPO / "desktop/icon.ico", stage / "icon.ico")
    # Validate everything before touching the live Windows installation.
    subprocess.run(["python3", "-m", "py_compile", str(installed / "bridge.py"), str(installed / "ssh_bridge.py"),
                    str(installed / "remote-work")], check=True)
    if not args.skip_local:
        subprocess.run(["sh", str(REPO / "app/src/main/assets/companion/install.sh")], check=True)
    settings["SshSetup"] = args.skip_local
    publication = stage / "publication.json"
    publication.write_text(json.dumps(dict(Output=str(win_output), Stage=str(win_stage), Settings=settings), ensure_ascii=True))
    publish = [POWERSHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
               "-File", windows(REPO / "desktop/publish.ps1"), "-Configuration", windows(publication)]
    if args.restart:
        publish.append("-Restart")
    publish_bundle(publish, stage, output, settings)
    # Structured data carries Unicode paths through PowerShell without shell interpolation.
    shortcut_data = output / "shortcuts.json"
    shortcut_data.write_text(json.dumps(dict(Exe=str(win_output / "ResumeTerminal.exe"),
        WorkingDirectory=str(win_output), Icon=str(win_output / "icon.ico"),
        Paths=[str(PureWindowsPath(folders["Desktop"]) / "续端 PC.lnk"),
               str(PureWindowsPath(folders["Programs"]) / "续端 PC.lnk")]), ensure_ascii=True))
    subprocess.run([POWERSHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-File", windows(REPO / "desktop/shortcuts.ps1"), "-Configuration", windows(shortcut_data)], check=True)
    shortcut_data.unlink()
    if args.restart:
        # Explorer may already have opened the published executable. Detach from
        # the WSL relay so the installer can exit while the GUI stays running.
        subprocess.run([POWERSHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
            r"""$ErrorActionPreference = 'Stop'
            $exe = Join-Path $env:LOCALAPPDATA 'ResumeTerminal\Desktop\ResumeTerminal.exe'
            if (-not (Get-Process -Name ResumeTerminal -ErrorAction SilentlyContinue | Where-Object { $_.Path -ieq $exe })) {
                $launch = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
                    CommandLine = ('"' + $exe + '" --no-activate')
                    CurrentDirectory = Split-Path $exe
                }
                if ($launch.ReturnValue -ne 0) { throw "Launch failed: $($launch.ReturnValue)" }
            }"""], check=True)
    print("已安装：" + str(win_output / "ResumeTerminal.exe"))
    print("桌面与开始菜单入口：续端 PC")


if __name__ == "__main__":
    main()
