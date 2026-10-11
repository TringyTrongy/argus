# Milestone 1 benchmark driver: install the bench app, push models that are missing on the
# device, run suites, wait for completion and pull the JSON results into bench-results/.
#
#   .\scripts\bench.ps1 -Model e2b -Suite all
#   .\scripts\bench.ps1 -Model e4b -Suite llm,screen -SkipInstall
param(
    [string]$Model = "e2b",
    [string]$Suite = "all",
    [int]$SoakMinutes = 20,
    [string]$ModelsDir = "C:\Users\viswe\Android\models",
    [switch]$SkipInstall,
    [switch]$SkipPush,
    [int]$TimeoutMinutes = 180
)
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $PSScriptRoot
$pkg = "dev.argus.bench"
$remote = "/sdcard/Android/data/$pkg/files"

$devices = (& adb devices) | Select-String "\tdevice$"
if (-not $devices) { throw "No adb device. Connect the phone with USB debugging enabled." }

if (-not $SkipInstall) {
    Push-Location $root
    & .\gradlew.bat :bench:assembleDebug -q
    if ($LASTEXITCODE -ne 0) { throw "Build failed" }
    Pop-Location
    & adb install -r -g "$root\bench\build\outputs\apk\debug\bench-debug.apk"
    if ($LASTEXITCODE -ne 0) { throw "Install failed" }
}

function Push-IfMissing([string]$local, [string]$dest) {
    $size = (Get-Item $local).Length
    $remoteSize = (& adb shell "stat -c %s '$dest' 2>/dev/null") -as [long]
    if ($remoteSize -ne $size) {
        Write-Host "push $local -> $dest"
        & adb shell "mkdir -p '$(Split-Path $dest -Parent | ForEach-Object { $_ -replace '\\','/' })'"
        & adb push $local $dest | Out-Host
    }
}

if (-not $SkipPush) {
    # Starting the activity once creates the app's external files dir.
    & adb shell "am start -n $pkg/.BenchActivity" | Out-Null
    Start-Sleep -Seconds 2
    $gemma = if ($Model -eq "e4b") { "gemma-4-E4B-it.litertlm" } else { "gemma-4-E2B-it.litertlm" }
    Push-IfMissing "$ModelsDir\$gemma" "$remote/models/$gemma"
    $speech = "$ModelsDir\speech"
    Push-IfMissing "$speech\silero_vad.onnx" "$remote/speech/silero_vad.onnx"
    foreach ($d in @("kokoro-int8-multi-lang-v1_0", "sherpa-onnx-supertonic-3-tts-int8-2026-05-11", "sherpa-onnx-pocket-tts-int8-2026-01-26")) {
        $marker = (& adb shell "ls '$remote/speech/$d' 2>/dev/null | wc -l") -as [int]
        if ($marker -lt 3) {
            Write-Host "push $d"
            & adb shell "mkdir -p '$remote/speech'"
            & adb push "$speech\$d" "$remote/speech/" | Out-Host
        }
    }
}

& adb logcat -c
& adb shell "am start -n $pkg/.BenchActivity --es suite '$Suite' --es model '$Model' --es soakMinutes '$SoakMinutes'" | Out-Host
Write-Host "Running $Suite on $Model ..."

$deadline = (Get-Date).AddMinutes($TimeoutMinutes)
$done = $null
while ((Get-Date) -lt $deadline -and -not $done) {
    Start-Sleep -Seconds 15
    $lines = & adb logcat -d -s ArgusBench:I AndroidRuntime:E
    $lines | Select-Object -Last 3 | ForEach-Object { Write-Host $_ }
    $done = $lines | Select-String "DONE (.+\.json)" | Select-Object -Last 1
    if ($lines | Select-String "FATAL EXCEPTION") { throw "App crashed; see adb logcat" }
}
if (-not $done) { throw "Timed out waiting for the run to finish" }

$out = Join-Path $root "bench-results"
New-Item -ItemType Directory -Force $out | Out-Null
& adb pull "$remote/results/." $out | Out-Host
Write-Host "Results in $out"
