# Builds the Windows receiver and (if Inno Setup is installed) the installer. Run from any folder in PowerShell.
param([switch]$NoInstaller)
$ErrorActionPreference = 'Stop'; $root = Resolve-Path (Join-Path $PSScriptRoot '..')
& (Join-Path $PSScriptRoot 'fetch-ffmpeg.ps1')
dotnet publish "$root\windows\AirLink.Receiver\AirLink.Receiver.csproj" -c Release -r win-x64 --self-contained true -o "$root\windows\AirLink.Receiver\bin\publish"
if ($LASTEXITCODE -ne 0) { throw 'dotnet publish failed' }
if (-not $NoInstaller) {
  $iscc = Get-Command iscc.exe -ErrorAction SilentlyContinue; if (-not $iscc) { $p = "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe"; if (Test-Path $p) { $iscc = $p } }
  if ($iscc) { & $iscc "$root\windows\installer\airlink.iss"; Write-Host "Installer: $root\windows\installer\Output\AirLink-Setup.exe" } else { Write-Host 'Inno Setup not found: skipped installer (portable build is in windows\AirLink.Receiver\bin\publish)' }
}
