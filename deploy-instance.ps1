# Build and deploy yardsite into a test instance, refusing to touch the jar while
# Minecraft is running.
#
# Why the guard: NeoForge loads classes lazily from the jar. Overwriting the jar
# while the game is up leaves the already-opened zip with a stale index, and the
# NEXT class that gets loaded for the first time fails with
#   NoClassDefFoundError / ClassNotFoundException
# even though the new jar does contain it. That is a hard client crash
# (2026-11-29: clicking "create world" in the fine view right after a hot swap).
#
# Usage:
#   .\deploy-instance.ps1 -Target 1.20.1
#   .\deploy-instance.ps1 -Target 1.21.1
#   .\deploy-instance.ps1 -Target 1.21.1 -NoBuild
#   .\deploy-instance.ps1 -Target 1.21.1 -DryRun
#   .\deploy-instance.ps1 -Target 1.21.1 -VersionDir "D:\MC\versions\foo"

param(
    [Parameter(Mandatory = $true)][ValidateSet('1.20.1', '1.21.1')][string]$Target,
    [string]$VersionDir,
    [string]$MinecraftRoot = "$env:USERPROFILE\Desktop\工具箱\Minecraft\.minecraft",
    [switch]$NoBuild,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'

$site = $PSScriptRoot

$profile = if ($Target -eq '1.20.1') {
    @{ Platform = 'forge-1.20.1'; Jar = 'yardsite-0.3.0+1.20.1-forge.jar'; Pattern = '1.20.1-Forge*' }
} else {
    @{ Platform = 'neoforge-1.21.1'; Jar = 'yardsite-0.3.0+1.21.1-neoforge.jar'; Pattern = '1.21.1*' }
}

if (-not $MinecraftRoot) { throw 'pass -MinecraftRoot (the .minecraft folder)' }

if (-not $VersionDir) {
    $versionsDir = Join-Path $MinecraftRoot 'versions'
    if (-not (Test-Path -LiteralPath $versionsDir)) { throw "versions folder not found: $versionsDir" }
    $candidates = @(Get-ChildItem -LiteralPath $versionsDir -Directory |
        Where-Object { $_.Name -like $profile.Pattern } |
        Sort-Object LastWriteTime -Descending)
    if ($candidates.Count -eq 0) {
        throw "no instance folder matching '$($profile.Pattern)' under $versionsDir; pass -VersionDir"
    }
    if ($candidates.Count -gt 1) {
        Write-Host "[deploy] several matches, using newest:" -ForegroundColor Yellow
        $candidates | ForEach-Object { Write-Host "         $($_.Name)  $($_.LastWriteTime)" }
    }
    $VersionDir = $candidates[0].FullName
}

$modsDir = Join-Path $VersionDir 'mods'
if (-not (Test-Path -LiteralPath $modsDir)) { throw "mods folder not found: $modsDir" }

# --- guard: is Minecraft running on this instance? -------------------------
$leaf = Split-Path $VersionDir -Leaf
$running = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' or Name='javaw.exe'" |
    Where-Object { $_.CommandLine -and $_.CommandLine -like "*$leaf*" })
if ($running.Count -gt 0) {
    $pids = ($running | ForEach-Object { $_.ProcessId }) -join ', '
    throw ("Minecraft for this instance is still running (pid $pids). Close the game first: " +
        "overwriting the jar under a live game breaks class loading (NoClassDefFoundError).")
}

$jar = Join-Path $site "$($profile.Platform)\build\libs\$($profile.Jar)"
$dest = Join-Path $modsDir $profile.Jar

# --- build ----------------------------------------------------------------
if (-not $NoBuild) {
    if ($DryRun) {
        Write-Host "[dry] would build $($profile.Platform)" -ForegroundColor Yellow
    } else {
        Write-Host "[deploy] building $($profile.Platform) (offline)..." -ForegroundColor Cyan
        & (Join-Path $site 'gradlew.bat') -p $profile.Platform build --offline -q
        if ($LASTEXITCODE -ne 0) { throw "build failed ($($profile.Platform)), exit $LASTEXITCODE" }
    }
}

if (-not (Test-Path -LiteralPath $jar)) { throw "built jar not found: $jar (build first)" }
$built = Get-Item -LiteralPath $jar

# --- back up whatever is in mods now, then copy ----------------------------
$stamp = Get-Date -Format 'HHmm'
$bak = "$dest.bak-$stamp"
if (Test-Path -LiteralPath $dest) {
    if ($DryRun) {
        Write-Host "[dry] would back up -> $bak" -ForegroundColor Yellow
    } else {
        Copy-Item -LiteralPath $dest -Destination $bak -Force
    }
}

if ($DryRun) {
    Write-Host "[dry] would copy $($built.FullName) ($($built.Length) B) -> $dest" -ForegroundColor Yellow
} else {
    Copy-Item -LiteralPath $jar -Destination $dest -Force
    $ok = (Get-FileHash $jar).Hash -eq (Get-FileHash $dest).Hash
    Write-Host ("[deploy] {0} -> {1}" -f $built.Name, $dest) -ForegroundColor Green
    Write-Host ("[deploy] {0} bytes, hash match: {1}, rollback: {2}" -f $built.Length, $ok, $bak) -ForegroundColor Green
    if (-not $ok) { throw 'copy verification failed (hash mismatch)' }
}
