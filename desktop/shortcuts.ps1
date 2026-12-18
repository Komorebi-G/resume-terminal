# SPDX-License-Identifier: GPL-3.0-or-later
param([Parameter(Mandatory=$true)][string]$Configuration)
$ErrorActionPreference = 'Stop'
$data = Get-Content -LiteralPath $Configuration -Raw -Encoding UTF8 | ConvertFrom-Json
$shell = New-Object -ComObject WScript.Shell
foreach ($path in $data.Paths) {
    $shortcut = $shell.CreateShortcut($path)
    $shortcut.TargetPath = $data.Exe
    $shortcut.WorkingDirectory = $data.WorkingDirectory
    $shortcut.IconLocation = $data.Icon
    $shortcut.WindowStyle = 1
    $shortcut.Description = 'Resume Terminal - persistent WSL terminals'
    $shortcut.Save()
}
