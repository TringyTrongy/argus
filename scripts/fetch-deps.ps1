# Fetches dependencies that are not on Maven Central / Google Maven into third_party/maven,
# verifying each against a pinned SHA-256. Safe to re-run: verified files are skipped.
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$repo = Join-Path $root "third_party\maven"

$deps = @(
    # Static-link build: onnxruntime is linked into libsherpa-onnx-jni.so, so it does not
    # collide with the (different, slimmer) libonnxruntime.so that moonshine-voice ships.
    @{
        Group = "com.k2fsa.sherpa.onnx"; Artifact = "sherpa-onnx-static"; Version = "1.13.8"
        Url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-static-link-onnxruntime-1.13.8.aar"
        Sha256 = "b22c3fc1b6a45666d28892bb2f7694beeb77a8362d7ebd77c1a5431ec9435471"
    }
)

# Native libraries taken out of an AAR into third_party/<Dir>/jniLibs, picked up by :core.
# moonshine-voice 0.1.5 bundles ONNX Runtime 1.23.2, whose KleidiAI SME2 kernels crash (SIGILL) on
# CPUs with SME but not SME2, such as the Snapdragon 8 Elite Gen 5. ORT 1.28 fixes it, so the
# official 1.28.0 runtime replaces Moonshine's copy (it talks to ORT only through the C API).
$natives = @(
    @{
        Name = "onnxruntime-android 1.28.0"
        Url = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.28.0/onnxruntime-android-1.28.0.aar"
        Sha256 = "f351a0638696f54b35184290dbc001d66daae17281ad0b548d2c70347d53b8a9"
        Dir = "onnxruntime"
        Entry = "jni/arm64-v8a/libonnxruntime.so"
        Verdef = @("VERS_1.28.0", "VERS_1.23.2")
    }
)

# Intel RealSense SDK (librealsense) source, built by :realsense's CMake for the D455 depth camera.
# v2.50.0 is the version the Hearsight app runs on this phone; Intel's tag, unchanged except that the
# configure step's internet check is switched off (it downloads a file on every build).
$librealsense = @{
    Url = "https://github.com/IntelRealSense/librealsense/archive/refs/tags/v2.50.0.tar.gz"
    Sha256 = "cafeb2ed1efe5f42c4bd874296ce2860c7eebd15a9ce771f94580e0d0622098d"
    Archive = "librealsense-dl\librealsense-2.50.0.tar.gz"
    Dir = "librealsense"
}
$lrsArchive = Join-Path $root "third_party\$($librealsense.Archive)"
$lrsDir = Join-Path $root "third_party\$($librealsense.Dir)"
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $lrsArchive) | Out-Null
$ok = (Test-Path $lrsArchive) -and ((Get-FileHash $lrsArchive -Algorithm SHA256).Hash.ToLower() -eq $librealsense.Sha256)
if (-not $ok) {
    Write-Host "Downloading $($librealsense.Url)"
    Invoke-WebRequest -Uri $librealsense.Url -OutFile $lrsArchive -UseBasicParsing
    $hash = (Get-FileHash $lrsArchive -Algorithm SHA256).Hash.ToLower()
    if ($hash -ne $librealsense.Sha256) { Remove-Item $lrsArchive; throw "SHA-256 mismatch for librealsense ($hash)" }
}
if (-not (Test-Path (Join-Path $lrsDir "include\librealsense2\rs.h"))) {
    New-Item -ItemType Directory -Force -Path $lrsDir | Out-Null
    & tar -xzf $lrsArchive -C $lrsDir --strip-components=1
    if ($LASTEXITCODE -ne 0) { throw "Extracting librealsense failed" }
}
Set-Content -Path (Join-Path $lrsDir "CMake\connectivity_check.cmake") -Encoding ascii -Value @"
# Sago: no network check while building. Upstream downloads a file from librealsense.intel.com on every
# configure; Sago builds only the Android library, which needs nothing from the internet.
set(INTERNET_CONNECTION OFF)
"@
Write-Host "OK librealsense 2.50.0 -> $lrsDir"

foreach ($n in $natives) {
    $dest = Join-Path $root "third_party\$($n.Dir)\jniLibs\arm64-v8a"
    $so = Join-Path $dest ([IO.Path]::GetFileName($n.Entry))
    $aar = Join-Path $root "third_party\$($n.Dir)\$([IO.Path]::GetFileName($n.Url))"
    New-Item -ItemType Directory -Force -Path $dest | Out-Null
    $ok = (Test-Path $aar) -and ((Get-FileHash $aar -Algorithm SHA256).Hash.ToLower() -eq $n.Sha256)
    if (-not $ok) {
        Write-Host "Downloading $($n.Url)"
        Invoke-WebRequest -Uri $n.Url -OutFile $aar -UseBasicParsing
        $hash = (Get-FileHash $aar -Algorithm SHA256).Hash.ToLower()
        if ($hash -ne $n.Sha256) { Remove-Item $aar; throw "SHA-256 mismatch for $($n.Name) ($hash)" }
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [IO.Compression.ZipFile]::OpenRead($aar)
    try {
        $entry = $zip.GetEntry($n.Entry)
        if (-not $entry) { throw "$($n.Entry) not found in $($n.Name)" }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $so, $true)
    } finally { $zip.Dispose() }
    if ($n.Verdef) {
        # Rename the symbol-version definition so libmoonshine.so (linked against VERS_1.23.2) loads it.
        & python -I (Join-Path $PSScriptRoot "patch_elf_verdef.py") $so $n.Verdef[0] $n.Verdef[1]
        if ($LASTEXITCODE -ne 0) { throw "Patching $($n.Name) failed" }
    }
    Write-Host "OK $($n.Name) -> $so"
}

foreach ($d in $deps) {
    $dir = Join-Path $repo (($d.Group -replace '\.', '\') + "\" + $d.Artifact + "\" + $d.Version)
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $base = "$($d.Artifact)-$($d.Version)"
    $aar = Join-Path $dir "$base.aar"
    $ok = (Test-Path $aar) -and ((Get-FileHash $aar -Algorithm SHA256).Hash.ToLower() -eq $d.Sha256)
    if (-not $ok) {
        Write-Host "Downloading $($d.Url)"
        Invoke-WebRequest -Uri $d.Url -OutFile $aar -UseBasicParsing
        $hash = (Get-FileHash $aar -Algorithm SHA256).Hash.ToLower()
        if ($hash -ne $d.Sha256) { Remove-Item $aar; throw "SHA-256 mismatch for $base ($hash)" }
    }
    $pom = @"
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>$($d.Group)</groupId>
  <artifactId>$($d.Artifact)</artifactId>
  <version>$($d.Version)</version>
  <packaging>aar</packaging>
</project>
"@
    Set-Content -Path (Join-Path $dir "$base.pom") -Value $pom -Encoding utf8
    Write-Host "OK $($d.Group):$($d.Artifact):$($d.Version)"
}
