# Puts every model the Argus app needs on the phone, skipping files that are already there.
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
$ErrorActionPreference = "Stop"
$pkg = "dev.argus.app"
$remote = "/sdcard/Android/data/$pkg/files"
$bench = "/sdcard/Android/data/dev.argus.bench/files"

$devices = (& adb devices) | Select-String "\tdevice$"
if (-not $devices) { throw "No adb device. Connect the phone with USB debugging enabled." }

function Push-IfMissing([string]$local, [string]$dest) {
    $size = (Get-Item $local).Length
    $remoteSize = (& adb shell "stat -c %s '$dest' 2>/dev/null") -as [long]
    if ($remoteSize -ne $size) {
        Write-Host "push $local"
        & adb shell "mkdir -p '$(($dest -replace '/[^/]+$',''))'"
        & adb push $local $dest | Out-Host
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
$kokoro = "kokoro-int8-multi-lang-v1_0"
$count = (& adb shell "ls '$remote/speech/$kokoro' 2>/dev/null | wc -l") -as [int]
if ($count -lt 3) {
    Write-Host "push $kokoro"
    & adb shell "mkdir -p '$remote/speech'"
    & adb push "$speech\$kokoro" "$remote/speech/" | Out-Host
} else {
    Write-Host "ok   $remote/speech/$kokoro"
}

$kws = "$speech\kws"
if (Test-Path "$kws\keywords.txt") {
    foreach ($f in @("encoder.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt", "keywords.txt")) {
        Push-IfMissing "$kws\$f" "$remote/speech/kws/$f"
    }
} else {
    Write-Host "skip wake word: run .\scripts\fetch-wake-model.ps1 first"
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

Write-Host "Done. Open Argus; the notification shows when the model is ready."
