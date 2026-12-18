# SPDX-License-Identifier: GPL-3.0-or-later
param([Parameter(Mandatory=$true)][string]$Configuration, [switch]$Restart)
$ErrorActionPreference = 'Stop'
$data = Get-Content -LiteralPath $Configuration -Raw -Encoding UTF8 | ConvertFrom-Json
$liveExe = Join-Path $data.Output 'ResumeTerminal.exe'
$running = @(Get-Process -Name ResumeTerminal -ErrorAction SilentlyContinue | Where-Object { $_.Path -ieq $liveExe })
if ($running.Count -gt 0 -and -not $Restart) {
    throw 'A complete update is staged. Close Resume Terminal and rerun, or use --restart for a graceful update. The installed bundle is unchanged.'
}
foreach ($process in $running) {
    if (-not $process.CloseMainWindow() -or -not $process.WaitForExit(8000)) {
        throw 'The old window did not close. The installed bundle is unchanged; persistent terminals are untouched.'
    }
}
# Read settings after closing, so the old window can save its latest dimensions.
$settings = @{Font='Cascadia Mono'; FontSize=12}
$settingsPath = Join-Path $data.Output 'settings.json'
if (Test-Path -LiteralPath $settingsPath) {
    try {
        $saved = Get-Content -LiteralPath $settingsPath -Raw -Encoding UTF8 | ConvertFrom-Json
        foreach ($property in $saved.PSObject.Properties) { $settings[$property.Name] = $property.Value }
    } catch { Write-Warning 'Invalid saved settings will be kept in the previous bundle.' }
}
foreach ($property in $data.Settings.PSObject.Properties) { $settings[$property.Name] = $property.Value }
[IO.File]::WriteAllText((Join-Path $data.Stage 'settings.json'), ($settings | ConvertTo-Json -Depth 4), [Text.UTF8Encoding]::new($false))
$backup = Join-Path (Split-Path $data.Stage) 'desktop-previous'
if (Test-Path -LiteralPath $backup) { Remove-Item -LiteralPath $backup -Recurse -Force }
New-Item -ItemType Directory -Path $backup -Force | Out-Null
New-Item -ItemType Directory -Path $data.Output -Force | Out-Null
function Move-PublishedFile([string]$Source, [string]$Destination) {
    $deadline = [DateTime]::UtcNow.AddSeconds(8)
    while ($true) {
        try { Move-Item -LiteralPath $Source -Destination $Destination; return }
        catch [IO.IOException] {
            if ([DateTime]::UtcNow -ge $deadline) { throw }
            Start-Sleep -Milliseconds 150
        }
    }
}
$payload = @(Get-ChildItem -LiteralPath $data.Stage -File | Where-Object { $_.Name -ne 'publication.json' })
$changed = @($payload | Where-Object {
    $installed = Join-Path $data.Output $_.Name
    -not (Test-Path -LiteralPath $installed) -or
        (Get-FileHash -LiteralPath $_.FullName).Hash -ne (Get-FileHash -LiteralPath $installed).Hash
})
if ($changed.Count -gt 0 -and -not ($changed.Name -contains 'ResumeTerminal.exe')) {
    $changed += @($payload | Where-Object { $_.Name -eq 'ResumeTerminal.exe' })
}
$saved = [Collections.Generic.List[string]]::new()
$written = [Collections.Generic.List[string]]::new()
try {
    # Keep the directory itself: Explorer/WSL may hold it open after the app
    # closes. Remove the executable first and publish it last, so a shortcut
    # cannot start a partially updated bundle. Identical DLLs stay in place.
    $order = @($changed | Sort-Object @{Expression={if ($_.Name -eq 'ResumeTerminal.exe') { 0 } else { 1 }}})
    foreach ($file in $order) {
        $installed = Join-Path $data.Output $file.Name
        if (Test-Path -LiteralPath $installed) {
            Move-PublishedFile $installed (Join-Path $backup $file.Name)
            $saved.Add($file.Name)
        }
    }
    foreach ($file in @($order | Where-Object { $_.Name -ne 'ResumeTerminal.exe' }) + @($order | Where-Object { $_.Name -eq 'ResumeTerminal.exe' })) {
        Move-PublishedFile $file.FullName (Join-Path $data.Output $file.Name)
        $written.Add($file.Name)
    }
} catch {
    foreach ($name in $written) { Remove-Item -LiteralPath (Join-Path $data.Output $name) -Force }
    foreach ($name in @($saved | Where-Object { $_ -ne 'ResumeTerminal.exe' }) + @($saved | Where-Object { $_ -eq 'ResumeTerminal.exe' })) {
        Move-PublishedFile (Join-Path $backup $name) (Join-Path $data.Output $name)
    }
    throw
}
Remove-Item -LiteralPath $data.Stage -Recurse -Force
# An interop relay may lose its exit status when a WSL window closes.
# This is the final commit marker, outside the live application directory.
[IO.File]::WriteAllText([IO.Path]::ChangeExtension($data.Stage, '.published'), 'complete')
