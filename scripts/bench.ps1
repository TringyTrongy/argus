# Milestone 1 benchmark driver: install the bench app, push models that are missing on the
# device, run suites, wait for completion and pull the JSON results into bench-results/.
#
#   .\scripts\bench.ps1 -Model e2b -Suite all
#   .\scripts\bench.ps1 -Model e4b -Suite llm,screen -SkipInstall
#
# The first voice run downloads the Moonshine ASR models on the phone (download.moonshine.ai).
param(
    [string]$Model = "e2b",
    [string[]]$Suite = @("all"),
    [ValidateSet("off", "on", "default")][string]$Mtp = "off",
    [int]$SoakMinutes = 20,
    [string]$ModelsDir = "C:\Users\viswe\Android\models",
    [switch]$SkipInstall,
    [switch]$SkipPush,
    [int]$TimeoutMinutes = 180
)
# "Continue", not "Stop": adb writes progress to stderr, which PowerShell 5.1 would turn into a
# terminating error. Native calls are checked through $LASTEXITCODE instead.
$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot
$pkg = "dev.argus.bench"
$remote = "/sdcard/Android/data/$pkg/files"
$suiteArg = ($Suite -join ",")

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

# Directories adb creates inside Android/data/<app> belong to the shell user (mode 2770), and the app
# can't open them. Open up what was pushed; the app's own folder still keeps other apps out.
function Open-Pushed([string]$base) {
    & adb shell "cd '$base' 2>/dev/null && for d in models speech; do [ -e `$d ] && find `$d -type d -exec chmod 2777 {} + && find `$d -type f -exec chmod 0666 {} +; done; true"
}

function Push-IfMissing([string]$local, [string]$dest) {
    $size = (Get-Item $local).Length
    $remoteSize = (& adb shell "stat -c %s '$dest' 2>/dev/null") -as [long]
    if ($remoteSize -ne $size) {
        Write-Host "push $local -> $dest"
        & adb shell "mkdir -p '$(Split-Path $dest -Parent | ForEach-Object { $_ -replace '\\','/' })'"
        & adb push $local $dest 2>&1 | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "adb push failed: $local" }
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

# Fresh process (cold-start numbers depend on it), screen on, keyguard dismissed if there is no secure lock.
Open-Pushed $remote
& adb shell "am force-stop $pkg"
& adb shell "input keyevent KEYCODE_WAKEUP"
& adb shell "wm dismiss-keyguard"
& adb logcat -c
& adb shell "am start -n $pkg/.BenchActivity --es suite '$suiteArg' --es model '$Model' --es mtp '$Mtp' --es soakMinutes '$SoakMinutes'" | Out-Host
Write-Host "Running $suiteArg on $Model (mtp $Mtp) ..."

$out = Join-Path $root "bench-results"
New-Item -ItemType Directory -Force $out | Out-Null
try {
    $deadline = (Get-Date).AddMinutes($TimeoutMinutes)
    $done = $null
    $seenPid = $false
    while ((Get-Date) -lt $deadline -and -not $done) {
        Start-Sleep -Seconds 15
        $lines = & adb logcat -d -s ArgusBench:V AndroidRuntime:E DEBUG:F libc:F
        $lines | Select-String "ArgusBench" | Select-Object -Last 3 | ForEach-Object { Write-Host $_ }
        $done = $lines | Select-String "DONE (.+\.json)" | Select-Object -Last 1
        if ($done) { break }
        if ($lines | Select-String "Run failed") { throw "Run failed; see adb logcat -s ArgusBench" }
        if ($lines | Select-String "FATAL EXCEPTION.*$pkg|Process: $pkg|Fatal signal") { throw "App crashed; see adb logcat -b crash" }
        $procId = (& adb shell "pidof $pkg") -join ""
        if ($procId) { $seenPid = $true }
        elseif ($seenPid) {
            & adb logcat -d -b crash | Select-Object -Last 40 | Out-Host
            throw "Bench process died (native crash or low-memory kill)"
        }
    }
    if (-not $done) { throw "Timed out waiting for the run to finish" }
}
finally {
    # Rows are flushed after every measurement, so a failed run still has partial results.
    & adb pull "$remote/results/." $out | Out-Host
    Write-Host "Results in $out"
}
