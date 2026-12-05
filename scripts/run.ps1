<#
.SYNOPSIS
    Unified entry point for this project. Fixes Windows console mojibake when running Java.

.DESCRIPTION
    Root cause: the Windows ANSI code page is GB2312. When java's stdout is piped or
    redirected, the JVM writes GB2312 bytes while the terminal decodes UTF-8 -> mojibake.
    Note: -Dfile.encoding=UTF-8 does NOT affect stdout (verified); you must set
    stdout.encoding / stderr.encoding explicitly (JDK 19+).

.PARAMETER Task
    build | main | behavior | behavior-batch | test | smoke | innovation | human | gui (default: main)

.PARAMETER Jdk
    JDK home directory (>= 25). Auto-detected when omitted.

.PARAMETER Log
    Also append the output to target\run.log (UTF-8).

.EXAMPLE
    .\scripts\run.ps1
    .\scripts\run.ps1 build
    .\scripts\run.ps1 gui
#>
param(
    [ValidateSet('build', 'main', 'behavior', 'behavior-batch', 'test', 'smoke', 'innovation', 'human', 'gui')]
    [string]$Task = 'main',
    [string]$Jdk = '',
    [switch]$Log
)

$ErrorActionPreference = 'Stop'

# ---------- 1. Force UTF-8 everywhere in the host ----------
try { chcp 65001 | Out-Null } catch { }
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

# ---------- 2. Locate a JDK >= 25 ----------
function Get-JdkVersion($exe) {
    if (-not (Test-Path $exe)) { return 0 }
    # 直接调用（避免 cmd /c 引号拼接在含空格路径下失效）；
    # java -version 走 stderr，PS 5.1 在 EAP=Stop 下会抛 NativeCommandError，这里临时放宽
    $prev = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $out = ''
    try { $out = (& $exe '-version' 2>&1 | Out-String) } catch { }
    $ErrorActionPreference = $prev
    if ($out -match '"(\d+)(\.(\d+))?') {
        $major = [int]$Matches[1]
        if ($major -eq 1 -and $Matches[3]) { $major = [int]$Matches[3] }
        return $major
    }
    return 0
}

$candidates = @()
if ($Jdk -ne '') { $candidates += (Join-Path $Jdk 'bin\java.exe') }
if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME 'bin\java.exe') }

# PATH 里的 java（Get-Command 取首次命中）
$pathJava = Get-Command 'java.exe' -ErrorAction SilentlyContinue
if ($pathJava) { $candidates += $pathJava.Source }

# VS Code ships its own Temurin runtime (redhat.java extension)
$vscodeExt = Join-Path $env:USERPROFILE '.vscode\extensions'
if (Test-Path $vscodeExt) {
    $candidates += @(Get-ChildItem -Path $vscodeExt -Recurse -Depth 5 -Filter 'java.exe' `
        -ErrorAction SilentlyContinue | Where-Object { $_.FullName -like '*redhat.java*' } |
        ForEach-Object { $_.FullName })
}
# Common JDK install roots（含各发行版默认目录；Adoptium 拼写勿写错）
$adoptiumLocal = ''
if ($env:LOCALAPPDATA) { $adoptiumLocal = Join-Path $env:LOCALAPPDATA 'Programs\Eclipse Adoptium' }
foreach ($base in @('C:\Program Files\Java', 'C:\Program Files\Eclipse Adoptium',
    'C:\Program Files\Microsoft', 'C:\Program Files\BellSoft', 'C:\Program Files\Zulu',
    'C:\Program Files\Amazon Corretto', 'C:\Program Files\IBM', $adoptiumLocal)) {
    if ($base -and (Test-Path $base)) {
        $candidates += @(Get-ChildItem -Path $base -Recurse -Depth 3 -Filter 'java.exe' `
            -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
    }
}

$javaExe = $null
$best = 0
$foundAny = $null
$foundAnyVer = 0
foreach ($candidate in ($candidates | Select-Object -Unique)) {
    $version = Get-JdkVersion $candidate
    if ($version -gt 0 -and $version -gt $foundAnyVer) { $foundAnyVer = $version; $foundAny = $candidate }
    if ($version -ge 25 -and $version -gt $best) { $best = $version; $javaExe = $candidate }
}

if (-not $javaExe) {
    Write-Host "[错误] 没有找到 JDK 25 及以上版本（JDK 17/21 等旧版本跑不了本项目）。" -ForegroundColor Red
    if ($foundAnyVer -gt 0) {
        Write-Host "       检测到 Java $foundAnyVer：$foundAny —— 版本过低，请升级到 JDK 25+。" -ForegroundColor Red
    }
    Write-Host "       已尝试的路径：" -ForegroundColor Red
    foreach ($candidate in ($candidates | Select-Object -Unique)) { Write-Host "         $candidate" }
    Write-Host "       解决方式（任选其一）：" -ForegroundColor Yellow
    Write-Host "         1) 装 Temurin JDK 25：https://adoptium.net/temurin/releases/?version=25" -ForegroundColor Yellow
    Write-Host "            或在 PowerShell 里执行：winget install EclipseAdoptium.Temurin.25.JDK" -ForegroundColor Yellow
    Write-Host "         2) 如果已经装好，指定路径运行：" -ForegroundColor Yellow
    Write-Host "            .\scripts\run.ps1 gui -Jdk 'C:\Program Files\Eclipse Adoptium\jdk-25.x.x-hotspot'" -ForegroundColor Yellow
    exit 2
}

$javacExe = Join-Path (Split-Path -Parent $javaExe) 'javac.exe'
Write-Host "JDK   : $javaExe  (Java $best)" -ForegroundColor DarkGray
Write-Host "编码   : 终端 $([Console]::OutputEncoding.WebName), 代码页 $((chcp) -replace '.*: ')" -ForegroundColor DarkGray

# ---------- 3. Dependency classpath ----------
# JavaFX 的 jar 按平台分目录：Windows 用 lib\win，macOS 用 lib\mac
$fxCp = (Get-ChildItem -Path 'lib\win' -Filter *.jar -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }) -join ';'

# The actual mojibake fix: file.encoding does not affect stdout
$javaFlags = @('-Dfile.encoding=UTF-8', '-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8')

function Invoke-JavaTask([string[]]$taskArgs, [string]$cp) {
    $all = $javaFlags + @('-cp', $cp) + $taskArgs
    if ($Log) {
        & $javaExe $all 2>&1 | ForEach-Object {
            Write-Output $_
            $_ | Out-File -Append -Encoding utf8 (Join-Path $root 'target\run.log')
        }
    }
    else {
        & $javaExe $all
    }
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

# Build before a fresh launch or after a source update, including double-click launchers.
$sources = @(Get-ChildItem -Path src -Recurse -Filter *.java)
$stamp = Get-Item 'target\classes\.compiled' -ErrorAction SilentlyContinue
if ($Task -eq 'build' -or !$stamp -or ($sources | Where-Object LastWriteTimeUtc -gt $stamp.LastWriteTimeUtc)) {
    New-Item -ItemType Directory -Force -Path 'target\classes' | Out-Null
    $javacArgs = @('--release', '25', '-encoding', 'UTF-8', '-Xlint:all', '-cp', $fxCp, '-d', 'target\classes') + $sources.FullName
    & $javacExe $javacArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    New-Item -ItemType File -Path 'target\classes\.compiled' -Force | Out-Null
    Write-Host "编译完成: $($sources.Count) 个源文件 -> target\classes" -ForegroundColor Green
}
if ($Task -eq 'build') { exit 0 }

switch ($Task) {
    'gui' {
        if (-not $fxCp) { Write-Host '[错误] lib\win 缺少 JavaFX，请先运行 .\scripts\download-javafx.ps1' -ForegroundColor Red; exit 3 }
        if (-not (Test-Path 'lib\win\glass.dll')) {
            Write-Host '[错误] lib\win 缺少 JavaFX 原生库（glass.dll）。请确认压缩包完整解压，或运行 .\scripts\download-javafx.ps1 重新下载。' -ForegroundColor Red; exit 5
        }
        $fxNative = Join-Path $root 'lib\win'
        $all = $javaFlags + @("-Djava.library.path=$fxNative", '--module-path', $fxCp, '--add-modules', 'javafx.controls',
            '--enable-native-access=javafx.graphics', '-cp', 'target\classes',
            'com.trading.ui.TradingPlatformApplication')
        Write-Host "[启动] $javaExe" -ForegroundColor DarkGray
        Write-Host "[启动] 如窗口未出现，请把本窗口全部输出截图反馈。" -ForegroundColor DarkGray
        & $javaExe $all
        if ($LASTEXITCODE -ne 0) { Write-Host "[错误] GUI 进程退出码 $LASTEXITCODE（Java 异常信息见上方）" -ForegroundColor Red; exit $LASTEXITCODE }
    }
    'main' { Invoke-JavaTask @('com.trading.Main') "target\classes;$fxCp" }
    'behavior' { Invoke-JavaTask @('com.trading.Main', '--behavior') "target\classes;$fxCp" }
    'behavior-batch' { Invoke-JavaTask @('com.trading.Main', '--behavior-batch') "target\classes;$fxCp" }
    'human' { Invoke-JavaTask @('com.trading.Main', '--human') "target\classes;$fxCp" }
    'test' { Invoke-JavaTask @('com.trading.test.CoreEngineTest') "target\classes;$fxCp" }
    'smoke' { Invoke-JavaTask @('com.trading.test.SimulationSmokeTest') "target\classes;$fxCp" }
    'innovation' { Invoke-JavaTask @('com.trading.test.InnovationDemoTest') "target\classes;$fxCp" }
}
