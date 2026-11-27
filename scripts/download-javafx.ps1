# JavaFX 依赖下载脚本（Windows PowerShell 可直接执行）
# 用途：把 JavaFX 官方 Windows SDK（jar + 原生 dll）下载到项目 lib\win\ 目录，
#       供编译与运行 GUI 使用。注意：JavaFX 的 jar 按平台区分（Mac 的 jar 不能在 Windows 用），
#       macOS 端在 lib\mac\。本项目压缩包已内置 lib\win，仅在从源码仓库全新克隆时才需要跑本脚本。
# 用法： .\scripts\download-javafx.ps1
#       .\scripts\download-javafx.ps1 -Version 25.0.4

param(
    [string]$Version = "25.0.4"
)

$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$libDir = Join-Path $root "lib\win"
New-Item -ItemType Directory -Force -Path $libDir | Out-Null

$url = "https://download2.gluonhq.com/openjfx/$Version/openjfx-${Version}_windows-x64_bin-sdk.zip"
$zip = Join-Path $env:TEMP "openjfx-$Version-windows-x64-sdk.zip"
$extract = Join-Path $env:TEMP "openjfx-$Version-extract"

Write-Host "目标目录: $libDir   版本: $Version"
Write-Host "下载: $url"
Invoke-WebRequest -Uri $url -OutFile $zip -UseBasicParsing -TimeoutSec 600

if (Test-Path $extract) { Remove-Item -Recurse -Force $extract }
Expand-Archive -Path $zip -DestinationPath $extract -Force
$sdk = Get-ChildItem -Path $extract -Directory | Select-Object -First 1
if (-not $sdk) { Write-Host "[错误] 压缩包结构异常: $extract" -ForegroundColor Red; exit 1 }

# jar + javafx.properties
Copy-Item (Join-Path $sdk.FullName "lib\*") $libDir -Force
# 原生 dll；WebView / 媒体播放的原生库本项目未使用，且 webkit 有 90+MB，跳过
Get-ChildItem (Join-Path $sdk.FullName "bin\*.dll") | Where-Object {
    $_.Name -notin @("jfxwebkit.dll", "gstreamer-lite.dll", "jfxmedia.dll")
} | ForEach-Object { Copy-Item $_.FullName $libDir -Force }

Remove-Item -Recurse -Force $extract
Remove-Item -Force $zip

$jarCount = (Get-ChildItem $libDir -Filter *.jar | Measure-Object).Count
$dllCount = (Get-ChildItem $libDir -Filter *.dll | Measure-Object).Count
Write-Host "完成: $jarCount 个 jar + $dllCount 个 dll -> $libDir" -ForegroundColor Green
Write-Host "接下来: .\scripts\run.ps1 build   然后 .\scripts\run.ps1 gui"
