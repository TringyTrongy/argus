# Puts every model the Sago app needs on the phone, skipping files that are already there.
#
#   .\scripts\push-models.ps1               # Gemma 4 E2B + speech models
#   .\scripts\push-models.ps1 -Model e4b
#   .\scripts\push-models.ps1 -Model both
#
# Moonshine (speech-to-text) is copied on the phone from the bench app, which downloads it the
# first time its voice suite runs (.\scripts\bench.ps1 -Suite voice).
param(
    [ValidateSet("e2b", "e4b", "both")][string]$Model = "e2b",
    [string]$ModelsDir = "C:\Users\viswe\Android\models"
)
# "Continue", not "Stop": adb writes progress to stderr, which PowerShell 5.1 would turn into a
# terminating error. Native calls are checked through $LASTEXITCODE instead.
$ErrorActionPreference = "Continue"
$pkg = "dev.sago.app"
$remote = "/sdcard/Android/data/$pkg/files"
$bench = "/sdcard/Android/data/dev.sago.bench/files"

$devices = (& adb devices) | Select-String "\tdevice$"
if (-not $devices) { throw "No adb device. Connect the phone with USB debugging enabled." }

# Directories adb creates inside Android/data/<app> belong to the shell user (mode 2770), and the app
# can't open them. Open up what was pushed; the app's own folder still keeps other apps out.
function Open-Pushed([string]$base) {
    & adb shell "cd '$base' 2>/dev/null && for d in models speech; do [ -e `$d ] && find `$d -type d -exec chmod 2777 {} + && find `$d -type f -exec chmod 0666 {} +; done; true"
}

function Push-IfMissing([string]$local, [string]$dest) {
    $size = (Get-Item $local).Length
    $remoteSize = (& adb shell "stat -c %s '$dest' 2>/dev/null") -as [long]
    if ($remoteSize -ne $size) {
        Write-Host "push $local"
        & adb shell "mkdir -p '$(($dest -replace '/[^/]+$',''))'"
        & adb push $local $dest 2>&1 | Out-Host
        if ($LASTEXITCODE -ne 0) { throw "adb push failed: $local" }
    } else {
        Write-Host "ok   $dest"
    }
}

# Starting the app once creates its external files dir.
& adb shell "am start -n $pkg/.MainActivity" | Out-Null
Start-Sleep -Seconds 2

$gemma = switch ($Model) {
    "e2b" { @("gemma-4-E2B-it.litertlm") }
    "e4b" { @("gemma-4-E4B-it.litertlm") }
    "both" { @("gemma-4-E2B-it.litertlm", "gemma-4-E4B-it.litertlm") }
}
foreach ($g in $gemma) { Push-IfMissing "$ModelsDir\$g" "$remote/models/$g" }

$speech = "$ModelsDir\speech"
Push-IfMissing "$speech\silero_vad.onnx" "$remote/speech/silero_vad.onnx"
# Fallback voice when Android has no offline TTS voice installed (Kokoro measured too slow on the OnePlus 15).
$voice = "sherpa-onnx-pocket-tts-int8-2026-01-26"
$count = (& adb shell "ls '$remote/speech/$voice' 2>/dev/null | wc -l") -as [int]
if ($count -lt 3) {
    Write-Host "push $voice"
    & adb shell "mkdir -p '$remote/speech'"
    & adb push "$speech\$voice" "$remote/speech/" | Out-Host
} else {
    Write-Host "ok   $remote/speech/$voice"
}

$moon = "small-streaming"
$have = (& adb shell "ls '$remote/speech/moonshine/$moon' 2>/dev/null | wc -l") -as [int]
if ($have -ge 2) {
    Write-Host "ok   $remote/speech/moonshine/$moon"
} else {
    $inBench = (& adb shell "ls '$bench/moonshine/$moon' 2>/dev/null | wc -l") -as [int]
    if ($inBench -ge 2) {
        Write-Host "copy Moonshine $moon from the bench app"
        & adb shell "mkdir -p '$remote/speech/moonshine' && cp -r '$bench/moonshine/$moon' '$remote/speech/moonshine/'"
    } else {
        Write-Warning "Moonshine $moon is not on the phone yet. Run .\scripts\bench.ps1 -Suite voice once (it downloads it), then run this script again."
    }
}

# Parakeet Unified EN 0.6B: the final transcript of each question (.\scripts\fetch-parakeet.ps1 gets it).
# (Its streaming export ran at about real time on the phone and isn't used; push that by hand to re-measure.)
foreach ($p in @("parakeet-unified-en-0.6b-int8")) {
    $dir = "$speech\$p"
    if (Test-Path "$dir\encoder.int8.onnx") {
        foreach ($f in @("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")) {
            Push-IfMissing "$dir\$f" "$remote/speech/$p/$f"
        }
    } else {
        Write-Host "skip $p (run .\scripts\fetch-parakeet.ps1 first)"
    }
}

# Speaker recognition for "only my voice" (.\scripts\fetch-speaker-model.ps1 gets it).
$speaker = "$speech\speaker\wespeaker_en_voxceleb_resnet34_LM.onnx"
if (Test-Path $speaker) { Push-IfMissing $speaker "$remote/speech/speaker/wespeaker_en_voxceleb_resnet34_LM.onnx" }
else { Write-Host "skip speaker model (run .\scripts\fetch-speaker-model.ps1 first)" }

Open-Pushed $remote
Write-Host "Done. Open Sago; the notification shows when the model is ready."
