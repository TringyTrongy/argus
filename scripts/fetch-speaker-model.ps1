# Fetches the speaker-recognition model behind "only my voice": WeSpeaker's ResNet34 trained on
# VoxCeleb (English, large-margin fine-tuned), as exported by sherpa-onnx (Apache-2.0), 26.5 MB, to
#   C:\Users\viswe\Android\models\speech\speaker\wespeaker_en_voxceleb_resnet34_LM.onnx
# (3D-Speaker's CAM++ export was tried first and dropped: the same voice's first 3 s and first 4 s
# scored 0.27 on the phone, its scores swinging with the clip's length.)
# The SHA-256 is the Hugging Face copy's (csukuangfj/speaker-embedding-models); the GitHub release
# lists no digest for it. Then: .\scripts\push-models.ps1
param([string]$ModelsDir = "C:\Users\viswe\Android\models")
$ErrorActionPreference = "Stop"
$name = "wespeaker_en_voxceleb_resnet34_LM.onnx"
$sha = "e9848563da86f263117134dfd7ad63c92355b37de492b55e325400c9d9c39012"
$url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/$name"
$dir = Join-Path $ModelsDir "speech\speaker"
$out = Join-Path $dir $name
if (Test-Path $out) {
    if ((Get-FileHash $out -Algorithm SHA256).Hash.ToLower() -eq $sha) { Write-Host "ok   $out"; exit 0 }
    Remove-Item $out
}
New-Item -ItemType Directory -Force $dir | Out-Null
$part = "$out.part"
Write-Host "Downloading $name (26.5 MB)"
Invoke-WebRequest -Uri $url -OutFile $part -UseBasicParsing
$got = (Get-FileHash $part -Algorithm SHA256).Hash.ToLower()
if ($got -ne $sha) { Remove-Item $part; throw "SHA-256 mismatch for $name : $got" }
Move-Item $part $out
Write-Host "ok   $out"
