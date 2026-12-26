# 构建 DSH Remote 账号交接助手（DSH中继.exe）。
#
# 只使用 Windows 自带的 .NET Framework 4.8 C# 编译器，因此目标机无需安装 SDK、Node.js
# 或 WebView2；另附按需运行的 documents 目录。助手负责开机自启、局域网发现以及登记手表专属
# remote 客户端。旧中继界面与服务的源码仍在仓库中，但不参与这里的编译。
[CmdletBinding()]
param(
    [string]$WorkRoot = (Split-Path -Parent $PSScriptRoot),
    [string]$BuildRoot = $env:WATCH_BUILD_ROOT,
    [string]$OutputDir = '',
    [string]$AppVersion = '1.0.0'
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)

$WorkRoot = [IO.Path]::GetFullPath($WorkRoot)
if (-not $BuildRoot) { $BuildRoot = Join-Path $WorkRoot 'build-app' }
$BuildRoot = [IO.Path]::GetFullPath($BuildRoot)
if (-not $OutputDir) { $OutputDir = Join-Path $WorkRoot 'dist\DSH中继' }
$OutputDir = [IO.Path]::GetFullPath($OutputDir)

$src = Join-Path $WorkRoot 'desktop\src'
$sourceNames = @(
    'HandoffProgram.cs',
    'RemoteHandoff.cs',
    'HandoffForm.cs',
    'Autostart.cs',
    'StartupLog.cs',
    'Http.cs'
)
$sources = @()
foreach ($name in $sourceNames) {
    $path = Join-Path $src $name
    if (-not (Test-Path -LiteralPath $path)) { throw "缺少源文件：$path" }
    $sources += $path
}

$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path -LiteralPath $csc)) { throw "找不到 C# 编译器：$csc（需要 .NET Framework 4.x）" }

$build = Join-Path $BuildRoot ('handoff-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force $build | Out-Null

try {
    Write-Host "编译 $($sources.Count) 个源文件…"
    $out = Join-Path $build 'DSH中继.exe'
    $argsFile = Join-Path $build 'csc.rsp'
    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add('/nologo')
    $lines.Add('/target:winexe')
    $lines.Add('/platform:anycpu')
    $lines.Add('/optimize+')
    $lines.Add('/langversion:5')
    $lines.Add('/out:"' + $out + '"')
    $lines.Add('/reference:"System.dll"')
    $lines.Add('/reference:"System.Core.dll"')
    $lines.Add('/reference:"System.Drawing.dll"')
    $lines.Add('/reference:"System.Windows.Forms.dll"')
    # JavaScriptSerializer 用于解析插件凭据与账号服务器返回的 JSON。
    $lines.Add('/reference:"System.Web.Extensions.dll"')
    $manifest = Join-Path $src 'app.manifest'
    if (-not (Test-Path -LiteralPath $manifest)) { throw "缺少清单文件：$manifest" }
    $lines.Add('/win32manifest:"' + $manifest + '"')

    $infoFile = Join-Path $build 'AssemblyInfo.cs'
    $infoText = @"
using System.Reflection;
[assembly: AssemblyTitle("DSH Remote Handoff")]
[assembly: AssemblyProduct("DSH Remote 账号交接助手")]
[assembly: AssemblyDescription("Locally discovers and hands off the logged-in DSH Remote account to a watch")]
[assembly: AssemblyVersion("1.0.0.0")]
[assembly: AssemblyFileVersion("1.0.0.0")]
[assembly: AssemblyInformationalVersion("$AppVersion")]
"@
    [IO.File]::WriteAllText($infoFile, $infoText, [Text.UTF8Encoding]::new($true))
    $lines.Add('"' + $infoFile + '"')
    foreach ($source in $sources) { $lines.Add('"' + $source + '"') }
    [IO.File]::WriteAllLines($argsFile, $lines, [Text.UTF8Encoding]::new($false))

    $logFile = Join-Path $build 'csc.log'
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $csc ('@' + $argsFile) 2>&1 | Out-File -FilePath $logFile -Encoding utf8
        $exit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $saved
    }
    if ($exit -ne 0) {
        Write-Host ([IO.File]::ReadAllText($logFile, [Text.UTF8Encoding]::new($false)))
        throw "编译失败（退出码 $exit）"
    }

    Write-Host '组装分发目录…'
    # data\ 保存已确认的手表绑定；重建时保留，手表无需重新确认。
    $preserved = Join-Path $OutputDir 'data'
    $backup = $null
    if (Test-Path -LiteralPath $preserved) {
        $backup = Join-Path ([IO.Path]::GetTempPath()) ('handoff-data-' + [guid]::NewGuid().ToString('N'))
        Copy-Item -LiteralPath $preserved -Destination $backup -Recurse -Force
    }
    if (Test-Path -LiteralPath $OutputDir) { Remove-Item -LiteralPath $OutputDir -Recurse -Force }
    New-Item -ItemType Directory -Force $OutputDir | Out-Null
    if ($backup -ne $null -and (Test-Path -LiteralPath $backup)) {
        Copy-Item -LiteralPath $backup -Destination $preserved -Recurse -Force
        Remove-Item -LiteralPath $backup -Recurse -Force -ErrorAction SilentlyContinue
        Write-Host '  已保留 data\（手表绑定记录）'
    }
    Copy-Item -LiteralPath $out -Destination (Join-Path $OutputDir 'DSH中继.exe') -Force
    Copy-Item -LiteralPath (Join-Path $WorkRoot 'desktop/documents') -Destination $OutputDir -Recurse
    $usage = Join-Path $WorkRoot 'desktop\使用说明.txt'
    if (Test-Path -LiteralPath $usage) { Copy-Item -LiteralPath $usage -Destination $OutputDir -Force }

    Write-Host ''
    Write-Host "构建成功：$OutputDir"
    Get-ChildItem -LiteralPath $OutputDir -File | ForEach-Object {
        Write-Host ("  {0,-22} {1,8:N2} MB" -f $_.Name, ($_.Length / 1MB))
    }
} finally {
    if (Test-Path -LiteralPath $build) { Remove-Item -LiteralPath $build -Recurse -Force -ErrorAction SilentlyContinue }
}
