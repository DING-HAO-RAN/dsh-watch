$ErrorActionPreference = 'Stop'
$python = Get-Command python.exe -All -ErrorAction SilentlyContinue |
    Where-Object { $_.Source -notmatch '\\WindowsApps\\' } |
    Select-Object -ExpandProperty Source
$bundled = Join-Path $HOME '.cache/codex-runtimes/codex-primary-runtime/dependencies/python/python.exe'
foreach ($candidate in @($bundled) + @($python)) {
    if ($candidate -and (Test-Path -LiteralPath $candidate)) {
        & $candidate -I -B -u (Join-Path $PSScriptRoot 'reader.py')
        exit $LASTEXITCODE
    }
}
throw 'Python runtime unavailable'
