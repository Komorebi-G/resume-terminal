#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Build one Windows x64 installer in WSL, using only the files on the release allowlist."""
import argparse
import hashlib
from pathlib import Path, PureWindowsPath
import shutil
import subprocess
import tempfile
import zipfile

from install import CLIENT_FILES, POWERSHELL, REPO, VERSION, build_client, linux, windows

FILES = (
    "LICENSE", "THIRD_PARTY_NOTICES.md", "desktop/MICROSOFT_TERMINAL_LICENSE.txt", "desktop/icon.ico",
    "desktop/install.py", "desktop/bridge.py", "desktop/ssh_bridge.py", "desktop/setup/bootstrap.sh",
    "desktop/publish.ps1", "desktop/shortcuts.ps1",
    "app/src/main/assets/companion/install.sh", "app/src/main/assets/companion/check-host.sh",
    "app/src/main/assets/companion/discover-ports.py", "app/src/main/assets/companion/remote-work",
)


def main():
    parser = argparse.ArgumentParser(description="制作续端 PC 独立 Windows x64 安装程序")
    parser.add_argument("--output", type=Path, required=True, help="目标 .exe 文件")
    args = parser.parse_args()
    if args.output.suffix.lower() != ".exe":
        parser.error("请指定 .exe 文件")
    local = PureWindowsPath(subprocess.check_output([POWERSHELL, "-NoProfile", "-NonInteractive", "-Command",
        "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); [Environment]::GetFolderPath('LocalApplicationData')"],
        text=True).strip())
    cache = local / "ResumeTerminal/Build"
    root = linux(cache)
    root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root, prefix="setup-build-") as staging:
        stage = Path(staging)
        native = stage / "client"
        build_client(windows(native), cache / ("terminal-" + VERSION))
        bundle = stage / "payload.zip"
        with zipfile.ZipFile(bundle, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
            for name in FILES:
                archive.write(REPO / name, name)
            for name in CLIENT_FILES:
                archive.write(native / name, "desktop/native/" + name)
        with zipfile.ZipFile(bundle) as archive:
            if archive.testzip() is not None:
                raise RuntimeError("安装文件校验失败")
        output = stage / "ResumeTerminal-Setup.exe"
        framework = Path("/mnt/c/Windows/Microsoft.NET/Framework64/v4.0.30319")
        dependencies = ("WPF/WindowsBase.dll", "WPF/PresentationFramework.dll", "WPF/PresentationCore.dll",
                        "System.Xaml.dll", "System.IO.Compression.dll", "System.IO.Compression.FileSystem.dll")
        desktop = REPO / "desktop"
        icon = windows(desktop / "icon.ico")
        payload = windows(bundle)
        subprocess.run([str(framework / "csc.exe"), "/nologo", "/optimize+", "/target:winexe",
                        "/platform:x64", "/codepage:65001", "/out:" + windows(output), "/win32icon:" + icon,
                        "/win32manifest:" + windows(desktop / "app.manifest"),
                        "/resource:" + windows(desktop / "setup/Setup.xaml") + ",Setup.xaml",
                        "/resource:" + icon + ",icon.ico", "/resource:" + payload + ",payload.zip",
                        *["/reference:" + windows(framework / f) for f in dependencies],
                        windows(desktop / "setup/Setup.cs")], check=True)
        args.output.parent.mkdir(exist_ok=True, parents=True)
        shutil.copyfile(output, args.output)
        print(hashlib.sha256(args.output.read_bytes()).hexdigest(), args.output)


if __name__ == "__main__":
    main()
