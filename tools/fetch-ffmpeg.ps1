# Downloads an LGPL ffmpeg build (decoder used by AirLink Receiver) into windows\AirLink.Receiver\ffmpeg
$ErrorActionPreference = 'Stop'
$dest = Join-Path $PSScriptRoot '..\windows\AirLink.Receiver\ffmpeg'
if (Test-Path (Join-Path $dest 'ffmpeg.exe')) { Write-Host 'ffmpeg.exe already present'; exit 0 }
$url = 'https://github.com/BtbN/FFmpeg-Builds/releases/latest/download/ffmpeg-master-latest-win64-lgpl.zip'
$zip = Join-Path $env:TEMP 'airlink-ffmpeg.zip'; $tmp = Join-Path $env:TEMP 'airlink-ffmpeg'
Invoke-WebRequest $url -OutFile $zip; if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
Expand-Archive $zip $tmp; $root = Get-ChildItem $tmp -Directory | Select-Object -First 1
New-Item -ItemType Directory -Force $dest | Out-Null
Copy-Item (Join-Path $root.FullName 'bin\ffmpeg.exe') $dest -Force
Copy-Item (Join-Path $root.FullName 'LICENSE.txt') (Join-Path $dest 'FFMPEG-LICENSE.txt') -Force -ErrorAction SilentlyContinue
Write-Host "ffmpeg installed to $dest"
