# Builds portable CircleDrop.exe and (if Inno Setup 6 is installed) CircleDrop-Setup-1.0.0.exe.
$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
Push-Location $repoRoot
try {
    $distDir = Join-Path $repoRoot "dist\windows"
    New-Item -ItemType Directory -Force -Path $distDir | Out-Null

    cargo build --release --bin CircleDrop
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $builtExe = Join-Path $repoRoot "target\release\CircleDrop.exe"
    $portableExe = Join-Path $distDir "CircleDrop.exe"
    Copy-Item -Force $builtExe $portableExe

    $iscc = @(
        (Get-Command ISCC -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source -ErrorAction SilentlyContinue),
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe",
        "C:\Program Files (x86)\Inno Setup 6\ISCC.exe",
        "C:\Program Files\Inno Setup 6\ISCC.exe"
    ) | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1

    if ($iscc) {
        & $iscc (Join-Path $PSScriptRoot "CircleDrop.iss")
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        Write-Output "Built installer: $(Join-Path $distDir 'CircleDrop-Setup-1.0.0.exe')"
    } else {
        Write-Warning "Inno Setup 6 (ISCC.exe) not found. Install with: winget install JRSoftware.InnoSetup"
        Write-Warning "Portable exe is ready at: $portableExe"
    }
} finally {
    Pop-Location
}
