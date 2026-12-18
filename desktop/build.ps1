# SPDX-License-Identifier: GPL-3.0-or-later
param(
    [string]$Source = $PSScriptRoot,
    [string]$Output = (Join-Path $env:LOCALAPPDATA 'ResumeTerminal\Build\desktop-development'),
    [string]$TerminalPackage = (Join-Path $env:LOCALAPPDATA 'ResumeTerminal\Build\terminal-1.25.260303002'),
    [switch]$Verify
)
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force -Path $Output | Out-Null
$framework = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319'
$wpf = Join-Path $framework 'WPF'
$compiler = Join-Path $framework 'csc.exe'
$references = @(
    (Join-Path $wpf 'PresentationFramework.dll'),
    (Join-Path $wpf 'PresentationCore.dll'),
    (Join-Path $wpf 'WindowsBase.dll'),
    (Join-Path $framework 'System.Xaml.dll'),
    (Join-Path $framework 'System.Web.Extensions.dll'),
    (Join-Path $framework 'System.Security.dll'),
    (Join-Path $TerminalPackage 'Microsoft.Terminal.Wpf.dll')
)
$arguments = @('/nologo', '/target:winexe', '/platform:x64', '/optimize+',
    ('/out:' + (Join-Path $Output 'ResumeTerminal.exe')),
    ('/win32icon:' + (Join-Path $Source 'icon.ico')),
    ('/win32manifest:' + (Join-Path $Source 'app.manifest')))
foreach ($reference in $references) { $arguments += '/reference:' + $reference }
$arguments += Join-Path $Source 'ResumeTerminal.cs'
$arguments += Join-Path $Source 'Workspace.cs'
$arguments += Join-Path $Source 'Dialogs.cs'
$arguments += Join-Path $Source 'PortForwards.cs'
$arguments += Join-Path $Source 'ForwardWindow.cs'
& $compiler @arguments
if ($LASTEXITCODE -ne 0) { throw "Desktop compilation failed ($LASTEXITCODE)." }
Copy-Item -LiteralPath (Join-Path $Source 'MainWindow.xaml') -Destination $Output -Force
Copy-Item -LiteralPath (Join-Path $Source 'icon.ico') -Destination $Output -Force
foreach ($name in @('Microsoft.Terminal.Wpf.dll', 'Microsoft.Terminal.Control.dll')) {
    Copy-Item -LiteralPath (Join-Path $TerminalPackage $name) -Destination $Output -Force
}
if ($Verify) {
    $testArguments = @('/nologo', '/target:exe', '/platform:x64', '/optimize+',
        ('/out:' + (Join-Path $Output 'VerifyDesktop.exe')),
        ('/win32manifest:' + (Join-Path $Source 'app.manifest')),
        '/reference:System.Drawing.dll', ('/reference:' + (Join-Path $Output 'ResumeTerminal.exe')))
    foreach ($reference in $references) { $testArguments += '/reference:' + $reference }
    $testArguments += Join-Path $Source 'VerifyDesktop.cs'
    & $compiler @testArguments
    if ($LASTEXITCODE -ne 0) { throw 'Desktop verification harness compilation failed.' }
}
Write-Output (Join-Path $Output 'ResumeTerminal.exe')
