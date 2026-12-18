#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Check bundle publication/rollback in isolated Windows folders, without closing apps."""
import json
import runpy
from pathlib import Path, PureWindowsPath
import subprocess
import tempfile
import time

REPO = Path(__file__).resolve().parent.parent
POWERSHELL = "/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"


def windows(path):
    return subprocess.check_output(["wslpath", "-w", str(path)], text=True).strip()


local = subprocess.check_output([POWERSHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command",
    "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); [Environment]::GetFolderPath('LocalApplicationData')"], text=True).strip()
build = Path(subprocess.check_output(["wslpath", "-u", str(PureWindowsPath(local) / "ResumeTerminal/Build")], text=True).strip())
with tempfile.TemporaryDirectory(prefix="publish-check-", dir=build) as directory:
    root = Path(directory)
    live, stage = root / "Desktop", root / "stage"
    live.mkdir(); stage.mkdir()
    (live / "ResumeTerminal.exe").write_bytes(b"previous bundle")
    (stage / "ResumeTerminal.exe").write_bytes(b"new bundle")
    (live / "settings.json").write_text(json.dumps(dict(Font="Consolas", FontSize=13, Width=940, LastSession="测试工作")))
    config = stage / "publication.json"
    config.write_text(json.dumps(dict(Output=windows(live), Stage=windows(stage), Settings=dict(Distro="dev", User="test", Bridge="new/bridge.py"))))
    command = [POWERSHELL, "-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass"]
    locker = root / "hold-directory.ps1"
    ready = root / "lock-ready"
    locker.write_text("""param([string]$Path, [string]$Ready)
Add-Type @'
using System;
using System.Runtime.InteropServices;
using Microsoft.Win32.SafeHandles;
public static class FolderLock {
    [DllImport("kernel32.dll", CharSet=CharSet.Unicode, SetLastError=true)]
    public static extern SafeFileHandle CreateFile(string path, uint access, uint share, IntPtr security, uint creation, uint flags, IntPtr template);
}
'@
$handle = [FolderLock]::CreateFile($Path, 0, 1, [IntPtr]::Zero, 3, 0x02000000, [IntPtr]::Zero)
if ($handle.IsInvalid) { throw 'Failed to hold isolated directory' }
[IO.File]::WriteAllText($Ready, 'held')
Start-Sleep -Milliseconds 1400
$handle.Dispose()
""")
    holder = subprocess.Popen(command + ["-File", windows(locker), "-Path", windows(live), "-Ready", windows(ready)],
                              stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    deadline = time.monotonic() + 8
    while not ready.exists() and holder.poll() is None and time.monotonic() < deadline:
        time.sleep(.05)
    assert ready.exists(), holder.stderr.read()
    publish = runpy.run_path(str(REPO / 'desktop/install.py'))['publish_bundle']
    # Simulate the non-zero process exit observed after a successful WSL/Windows handoff.
    completed = root / "after-commit.ps1"
    completed.write_text("param($Publish, $Config)\n& $Publish -Configuration $Config\nexit 1\n")
    publish(command + ["-File", windows(completed), windows(REPO / "desktop/publish.ps1"), windows(config)],
            stage, live, dict(Distro="dev", User="test", Bridge="new/bridge.py"))
    holder.wait(timeout=5)
    assert not stage.with_suffix('.published').exists()
    settings = json.loads((live / "settings.json").read_text(encoding="utf-8-sig"))
    assert settings["Font"] == "Consolas" and settings["Width"] == 940 and settings["LastSession"] == "测试工作"
    assert settings["Bridge"] == "new/bridge.py" and settings["User"] == "test"
    assert (live / "ResumeTerminal.exe").read_bytes() == b"new bundle"
    assert (root / "desktop-previous/ResumeTerminal.exe").read_bytes() == b"previous bundle"

    stage.mkdir()
    (stage / "ResumeTerminal.exe").write_bytes(b"failed update")
    config.write_text(json.dumps(dict(Output=windows(live), Stage=windows(stage), Settings=dict(Bridge="failed/bridge.py"))))
    wrapper = root / "fail-move.ps1"
    wrapper.write_text("""param([string]$Publish, [string]$Configuration, [string]$FailStage)
$ErrorActionPreference = 'Stop'
function Move-Item {
    param([string]$LiteralPath, [string]$Destination)
    if ($LiteralPath -eq $FailStage) { throw 'Injected publication failure' }
    Microsoft.PowerShell.Management\\Move-Item -LiteralPath $LiteralPath -Destination $Destination
}
& $Publish -Configuration $Configuration
""")
    before = (live / "settings.json").read_bytes()
    result = subprocess.run(command + ["-File", windows(wrapper), "-Publish", windows(REPO / "desktop/publish.ps1"),
        "-Configuration", windows(config), "-FailStage", windows(stage / "ResumeTerminal.exe")], capture_output=True, text=True, errors="replace")
    assert result.returncode != 0 and "Injected publication failure" in result.stderr
    assert not stage.with_suffix(".published").exists(), "failure must not signal success"
    assert (live / "ResumeTerminal.exe").read_bytes() == b"new bundle", "failed publication loses the old executable"
    assert (live / "settings.json").read_bytes() == before, "failed publication replaces saved settings"
    print("PASS: Windows publication works with a held directory, preserves settings, and restores the installed bundle on a failed swap")
