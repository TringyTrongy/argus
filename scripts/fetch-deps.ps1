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
