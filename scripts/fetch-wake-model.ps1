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
# Pinned on the first fetch (2026-10-12).
$sha = "F170013B4716E41B62B9BFD809687C207CEF798EF9BC6534D524E17AF9B6561A"
$got = (Get-FileHash $archive -Algorithm SHA256).Hash
if ($got -ne $sha) { Remove-Item $archive; throw "SHA-256 mismatch for $name.tar.bz2: $got" }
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
# Python writes the file itself, as UTF-8 without a BOM: the BPE units start with U+2581, which
# PowerShell 5.1 mangles both when reading python's stdout and when writing ASCII.
$kw = Join-Path $out "keywords.txt"
$py = "import sentencepiece as s, sys; sp = s.SentencePieceProcessor(model_file=sys.argv[1]); line = ' '.join(sp.encode(sys.argv[2], out_type=str)) + ' #' + sys.argv[3] + ' @' + sys.argv[4]; open(sys.argv[5], 'w', encoding='utf-8', newline='\n').write(line + '\n')"
# -P, not -I: -I also hides the user site-packages where pip puts sentencepiece.
& python -E -P -c $py $bpe $Phrase $Threshold $tag $kw
if ($LASTEXITCODE -ne 0) { throw "Tokenising failed; install sentencepiece: python -m pip install sentencepiece" }
$line = [System.IO.File]::ReadAllText($kw, [System.Text.Encoding]::UTF8).Trim()
Write-Host "keywords.txt: $line"
Write-Host "Done: $out"
