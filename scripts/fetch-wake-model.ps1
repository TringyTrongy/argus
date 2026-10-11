# Fetches the "Hey Argus" keyword spotter (sherpa-onnx open-vocabulary KWS, English, about 5 MB
# int8) and writes keywords.txt with "HEY ARGUS" tokenised for its BPE units.
# Output: C:\Users\viswe\Android\models\speech\kws\ (then run .\scripts\push-models.ps1).
#
# Needs Python with sentencepiece for the tokenising step:  python -m pip install sentencepiece
param(
    [string]$ModelsDir = "C:\Users\viswe\Android\models",
    [string]$Phrase = "HEY ARGUS",
    [double]$Threshold = 0.25
)
$ErrorActionPreference = "Stop"
$name = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
$url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/$name.tar.bz2"
$dl = Join-Path $ModelsDir "speech\dl-kws"
$out = Join-Path $ModelsDir "speech\kws"
New-Item -ItemType Directory -Force $dl, $out | Out-Null

$archive = Join-Path $dl "$name.tar.bz2"
if (-not (Test-Path $archive)) {
    Write-Host "download $url"
    Invoke-WebRequest -Uri $url -OutFile $archive
}
Write-Host "sha256 $((Get-FileHash $archive -Algorithm SHA256).Hash)  (record it in CLAUDE.md on first fetch)"
tar -xjf $archive -C $dl
$src = Join-Path $dl $name

# The app expects fixed names; take the int8 chunked models.
function Pick([string]$pattern) {
    $f = Get-ChildItem $src -Filter $pattern | Where-Object { $_.Name -like "*int8*" } | Select-Object -First 1
    if (-not $f) { $f = Get-ChildItem $src -Filter $pattern | Select-Object -First 1 }
    if (-not $f) { throw "No $pattern in $src" }
    return $f.FullName
}
Copy-Item (Pick "encoder*.onnx") (Join-Path $out "encoder.onnx") -Force
Copy-Item (Pick "decoder*.onnx") (Join-Path $out "decoder.onnx") -Force
Copy-Item (Pick "joiner*.onnx") (Join-Path $out "joiner.onnx") -Force
Copy-Item (Join-Path $src "tokens.txt") (Join-Path $out "tokens.txt") -Force

$bpe = Join-Path $src "bpe.model"
$tag = ($Phrase -replace "\s+", "_")
$py = "import sentencepiece as s, sys; sp = s.SentencePieceProcessor(model_file=sys.argv[1]); print(' '.join(sp.encode(sys.argv[2], out_type=str)) + ' #' + sys.argv[3] + ' @' + sys.argv[4])"
$line = & python -I -c $py $bpe $Phrase $Threshold $tag
if ($LASTEXITCODE -ne 0) { throw "Tokenising failed; install sentencepiece: python -m pip install sentencepiece" }
Set-Content -Path (Join-Path $out "keywords.txt") -Value $line -Encoding ascii
Write-Host "keywords.txt: $line"
Write-Host "Done: $out"
