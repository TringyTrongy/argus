# Fetches NVIDIA Parakeet Unified EN 0.6B (int8, sherpa-onnx's export of nvidia/parakeet-unified-en-0.6b,
# NVIDIA Open Model License) and unpacks it where push-models.ps1 looks for it:
#   C:\Users\viswe\Android\models\speech\parakeet-unified-en-0.6b-int8\                     (final transcripts)
#   C:\Users\viswe\Android\models\speech\parakeet-unified-en-0.6b-int8-streaming-1120ms\     (-Streaming: live test)
# About 501 MB each. Then: .\scripts\push-models.ps1
param(
    [string]$ModelsDir = "C:\Users\viswe\Android\models",
    [switch]$Streaming
)
$ErrorActionPreference = "Stop"
$base = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
$models = @(
    @{ Name = "sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming"; Dir = "parakeet-unified-en-0.6b-int8"; Sha = "99f63605b3a85a54c250c0869670a687b7d6598a47bf2421515e1f839a76e150" }
)
if ($Streaming) {
    $models += @{ Name = "sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-streaming-1120ms"; Dir = "parakeet-unified-en-0.6b-int8-streaming-1120ms"; Sha = "4788229a6dd03be33f8243ccee48e33a8d15df7b448cb99150b0ccddd1b02d74" }
}
$speech = Join-Path $ModelsDir "speech"
foreach ($m in $models) {
    $out = Join-Path $speech $m.Dir
    if (Test-Path (Join-Path $out "encoder.int8.onnx")) { Write-Host "ok   $out"; continue }
    # Each download in its own empty folder, unpacked there, then only the model files are kept.
    $dl = Join-Path $speech "dl-$($m.Name)"
    New-Item -ItemType Directory -Force $dl | Out-Null
    $archive = Join-Path $dl "$($m.Name).tar.bz2"
    if (-not (Test-Path $archive)) {
        Write-Host "Downloading $($m.Name) (about 501 MB)"
        Invoke-WebRequest -Uri "$base/$($m.Name).tar.bz2" -OutFile $archive -UseBasicParsing
    }
    $sha = (Get-FileHash $archive -Algorithm SHA256).Hash.ToLower()
    if ($sha -ne $m.Sha) { throw "SHA-256 mismatch for $archive : $sha" }
    tar -xjf $archive -C $dl
    if ($LASTEXITCODE -ne 0) { throw "tar failed on $archive" }
    New-Item -ItemType Directory -Force $out | Out-Null
    foreach ($f in @("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")) {
        Copy-Item (Join-Path (Join-Path $dl $m.Name) $f) (Join-Path $out $f)
    }
    Write-Host "ok   $out"
}
