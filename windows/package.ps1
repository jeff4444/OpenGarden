# Builds the Windows app for a release, on a Windows PC: build\release\OpenGarden-<version>-windows-x64.exe,
# one installer, named by the version in version.properties, with its SHA-256 beside it.
#
#   windows\package.ps1           build it (the shared core's tests first)
#   windows\package.ps1 upload    add that installer to the GitHub release of this version, and its
#                                 checksum to the release's SHA256SUMS.txt. The release is made on the
#                                 Mac by ./release.sh publish, which builds the phone and Mac apps
#                                 and, publishing again, leaves this installer where it is. Needs
#                                 the gh tool signed in.
#
# The installer puts OpenGarden in the person's own %LOCALAPPDATA%\OpenGarden App, with no
# administrator, and adds it to the Start menu and the desktop; a later one updates it in place, and
# it is removed from Settings, Apps. It isn't signed (that needs a code-signing certificate), so
# Windows SmartScreen asks once whether to run it. See docs/WINDOWS.md.
#
# Needs a JDK 17 or later with jpackage (JAVA_HOME, or one in ~\.jdks) and Visual Studio's C++ tools
# for the native layer (windows\native\build.cmd finds them). The build fetches the WiX Toolset,
# which jpackage makes the installer with, the first time.
param([string]$Do = "build")
$ErrorActionPreference = "Stop"
Set-Location (Split-Path $PSScriptRoot -Parent)

$props = @{}
Get-Content version.properties | ForEach-Object { if ($_ -match '^(\w+)=(.*)$') { $props[$Matches[1]] = $Matches[2].Trim() } }
$version = "$($props.major).$($props.minor).$($props.patch)"
if ($props.stage -ne "stable") { $version += "-$($props.stage).$($props.build)" }
$out = "build\release"
$name = "OpenGarden-$version-windows-x64.exe"
$installer = Join-Path $out $name

if ($Do -ne "upload") {
    if (-not $env:JAVA_HOME) {
        $jdk = Get-ChildItem "$env:USERPROFILE\.jdks" -Directory -ErrorAction SilentlyContinue |
            Where-Object { Test-Path (Join-Path $_.FullName "bin\jpackage.exe") } | Sort-Object Name -Descending | Select-Object -First 1
        if (-not $jdk) { throw "No JDK with jpackage: set JAVA_HOME to one." }
        $env:JAVA_HOME = $jdk.FullName
    }
    # Settings for trying things out must never end up inside an app people use.
    Remove-Item Env:OPENGARDEN_JVM_ARGS -ErrorAction SilentlyContinue

    Write-Host "==> Tests"
    & .\gradlew.bat -q :core:test
    if ($LASTEXITCODE -ne 0) { throw "The core's tests failed." }

    Write-Host "==> Windows app"
    $made = "windows\build\compose\binaries\main\exe"
    $app = "windows\build\compose\binaries\main\app"
    Remove-Item -Recurse -Force $made, $app -ErrorAction SilentlyContinue
    # The installer is made from the same jars and resources as the app folder beside it
    # (createDistributable), which is built fresh too, so that what is checked here, and what can
    # be tried out from there, is what the installer holds. (packageExe alone leaves an old app
    # folder where it was.)
    & .\gradlew.bat -q :windows:createDistributable :windows:packageExe
    if ($LASTEXITCODE -ne 0) { throw "The Windows app didn't build." }
    if (-not (Test-Path "$app\OpenGarden\app\resources\opengarden-native.exe")) { throw "The native layer is missing from the app." }
    if (-not (Test-Path "$app\OpenGarden\app\resources\opengarden-media.exe")) { throw "OpenGarden Media is missing from the app." }
    if (-not (Test-Path "$app\OpenGarden\app\resources\opengarden-camera.dll")) { throw "OpenGarden Camera is missing from the app." }
    if (-not (Test-Path "$app\OpenGarden\app\resources\opengarden-camera-setup.exe")) { throw "OpenGarden Camera's setup is missing from the app." }
    if (-not (Test-Path "$app\OpenGarden\app\resources\opengarden-drag.dll")) { throw "The library for dragging files out of the app is missing from it." }
    $exe = Get-ChildItem $made -Filter "*.exe" | Select-Object -First 1
    if (-not $exe) { throw "jpackage made no installer." }

    New-Item -ItemType Directory -Force $out | Out-Null
    # jpackage makes its installer read-only, and a copy keeps that.
    Remove-Item $installer, "$installer.sha256" -Force -ErrorAction SilentlyContinue
    if (Test-Path $installer) { throw "Couldn't replace the installer already in $out." }
    Copy-Item $exe.FullName $installer
    Set-ItemProperty $installer -Name IsReadOnly -Value $false
    $hash = (Get-FileHash $installer -Algorithm SHA256).Hash.ToLower()
    "$hash  $name" | Set-Content -Encoding ascii "$installer.sha256"
    Write-Host ("==> Built {0}: {1:N1} MB" -f $name, ((Get-Item $installer).Length / 1MB))
    exit 0
}

if (-not (Test-Path $installer)) { throw "Nothing built for $version in $out." }
$hash = (Get-FileHash $installer -Algorithm SHA256).Hash.ToLower()
if ((Get-Content "$installer.sha256" -Raw).Split(" ")[0] -ne $hash) { throw "$name is not the file that was built." }
& gh release view "v$version" *> $null
if ($LASTEXITCODE -ne 0) { throw "There is no release v$version yet: publish it from the Mac with ./release.sh publish first." }

Write-Host "==> Adding $name to v$version"
$work = Join-Path ([System.IO.Path]::GetTempPath()) ("opengarden-" + [guid]::NewGuid())
New-Item -ItemType Directory $work | Out-Null
try {
    & gh release download "v$version" -p SHA256SUMS.txt -D $work
    $sums = Join-Path $work "SHA256SUMS.txt"
    $lines = @()
    if (Test-Path $sums) { $lines = @(Get-Content $sums | Where-Object { $_ -and -not $_.EndsWith($name) }) }
    $lines += "$hash  $name"
    # One line each, as shasum writes them, so `shasum -a 256 -c` still reads it.
    [System.IO.File]::WriteAllText($sums, ($lines -join "`n") + "`n")
    & gh release upload "v$version" $installer $sums --clobber
    if ($LASTEXITCODE -ne 0) { throw "The upload failed." }
} finally {
    Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
}
