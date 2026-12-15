param(
    [switch]$UseCnMirrors = $false,
    [string]$GitHubMirrorPrefix = "",
    [string]$CacheDir = "",
    [switch]$CopyToDesktop = $false,
    [switch]$Lite = $false,
    [switch]$Compat = $false,
    [string]$ArmArch = "",
    [switch]$DisableKleidiAi = $false
)

$ErrorActionPreference = "Stop"
$env:GIT_TERMINAL_PROMPT = "0"
$env:GCM_INTERACTIVE = "never"

Write-Host "=== SubNova v10.0 Automated Builder ===" -ForegroundColor Cyan

$ProjectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $ProjectRoot

if (![string]::IsNullOrWhiteSpace($CacheDir) -and !(Test-Path $CacheDir)) {
    throw "Specified -CacheDir does not exist: $CacheDir"
}

function Resolve-GitHubUrl([string]$Url) {
    if (![string]::IsNullOrWhiteSpace($GitHubMirrorPrefix)) {
        $prefix = $GitHubMirrorPrefix.TrimEnd('/')
        return "$prefix/$Url"
    }
    return $Url
}

function Resolve-HuggingFaceUrl([string]$Url) {
    if ($UseCnMirrors) {
        return ($Url -replace '^https://huggingface\.co/', 'https://hf-mirror.com/')
    }
    return $Url
}

function Find-CachedAsset([string]$RelativeSubPath, [string]$FilePattern) {
    if ([string]::IsNullOrWhiteSpace($CacheDir) -or !(Test-Path $CacheDir)) {
        return $null
    }

    $searchRoots = @($CacheDir)
    $childDirs = Get-ChildItem -Path $CacheDir -Directory -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending
    foreach ($dir in $childDirs) {
        $searchRoots += $dir.FullName
    }

    foreach ($root in $searchRoots) {
        $probe = if ($RelativeSubPath -eq ".") { $root } else { Join-Path $root $RelativeSubPath }
        if (Test-Path $probe) {
            $hit = Get-ChildItem -Path $probe -Filter $FilePattern -File -ErrorAction SilentlyContinue |
                Select-Object -First 1
            if ($hit -and $hit.Length -gt 1024) { return $hit.FullName }
        }
    }

    $flatHit = Get-ChildItem -Path $CacheDir -Filter $FilePattern -File -ErrorAction SilentlyContinue |
        Select-Object -First 1
    if ($flatHit -and $flatHit.Length -gt 1024) { return $flatHit.FullName }

    return $null
}

function Find-CachedDirectory([string]$RelativeSubPath, [scriptblock]$Validator) {
    if ([string]::IsNullOrWhiteSpace($CacheDir) -or !(Test-Path $CacheDir)) {
        return $null
    }

    $candidates = @()
    $direct = Join-Path $CacheDir $RelativeSubPath
    if (Test-Path $direct) { $candidates += $direct }

    $leaf = Split-Path -Leaf $RelativeSubPath
    $flat = Join-Path $CacheDir $leaf
    if (($flat -ne $direct) -and (Test-Path $flat)) { $candidates += $flat }

    $childDirs = Get-ChildItem -Path $CacheDir -Directory -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending
    foreach ($dir in $childDirs) {
        $probe = Join-Path $dir.FullName $RelativeSubPath
        if (Test-Path $probe) { $candidates += $probe }
    }

    foreach ($cand in $candidates) {
        if (& $Validator $cand) { return $cand }
    }
    return $null
}

function Download-Resume([string]$Url, [string]$OutFile) {
    $parent = Split-Path -Parent $OutFile
    if (!(Test-Path $parent)) { New-Item -ItemType Directory -Path $parent -Force | Out-Null }
    Write-Host "Downloading: $Url -> $OutFile"
    & curl.exe -f -L -C - --retry 5 --retry-delay 3 -o $OutFile $Url
    if ($LASTEXITCODE -ne 0 -or !(Test-Path $OutFile) -or (Get-Item $OutFile).Length -lt 1024) {
        throw "Download failed for $Url"
    }
}

# 0) Optional: reuse release keystore + keystore.properties from -CacheDir when explicitly provided
if (!(Test-Path (Join-Path $ProjectRoot "subnova-release.jks")) -and ![string]::IsNullOrWhiteSpace($CacheDir)) {
    $cachedJks = Find-CachedAsset "." "subnova-release.jks"
    if ($cachedJks) {
        Write-Host "Reusing signing keystore from $cachedJks"
        Copy-Item $cachedJks $ProjectRoot -Force
        $cachedProps = Join-Path (Split-Path -Parent $cachedJks) "keystore.properties"
        if (Test-Path $cachedProps) { Copy-Item $cachedProps $ProjectRoot -Force }
    }
}

# 1) Ensure llama.cpp (must support llama_batch_ext_init & LLAMA_LOAD_MODE_MMAP)
# Official upstream: https://github.com/ggml-org/llama.cpp
$LlamaDir = Join-Path $ProjectRoot "app\src\main\cpp\llama.cpp"
if (!(Test-Path (Join-Path $LlamaDir "include\llama.h"))) {
    if (Test-Path $LlamaDir) { Remove-Item $LlamaDir -Recurse -Force }
    $existingLlama = Find-CachedDirectory "app\src\main\cpp\llama.cpp" {
        param($dir)
        $hdr = Join-Path $dir "include\llama.h"
        (Test-Path $hdr) -and
        (Select-String -Path $hdr -Pattern "llama_batch_ext_init" -Quiet) -and
        (Select-String -Path $hdr -Pattern "LLAMA_LOAD_MODE_MMAP" -Quiet)
    }
    if ($existingLlama) {
        Write-Host "Reusing compatible llama.cpp from $existingLlama"
        Copy-Item -Path $existingLlama -Destination $LlamaDir -Recurse -Force
    } else {
        $zipPath = Join-Path $ProjectRoot "temp_llama.zip"
        $llamaUrl = Resolve-GitHubUrl "https://github.com/ggml-org/llama.cpp/archive/refs/heads/master.zip"
        Download-Resume $llamaUrl $zipPath
        Expand-Archive -Path $zipPath -DestinationPath (Join-Path $ProjectRoot "temp_llama_ext") -Force
        $extracted = Get-ChildItem -Path (Join-Path $ProjectRoot "temp_llama_ext") -Directory | Select-Object -First 1
        Move-Item -Path $extracted.FullName -Destination $LlamaDir -Force
        Remove-Item $zipPath -Force -ErrorAction SilentlyContinue
        Remove-Item (Join-Path $ProjectRoot "temp_llama_ext") -Recurse -Force -ErrorAction SilentlyContinue
    }
}

# 1b) Pre-fetch KleidiAI source if not already cached (avoids repeated CMake FetchContent downloads)
# Official upstream: https://github.com/ARM-software/kleidiai
$KleidiDir = Join-Path $ProjectRoot "app\src\main\cpp\kleidiai-src"
if (!(Test-Path (Join-Path $KleidiDir "CMakeLists.txt"))) {
    $existingKleidi = Find-CachedDirectory "app\src\main\cpp\kleidiai-src" {
        param($dir)
        Test-Path (Join-Path $dir "CMakeLists.txt")
    }
    if ($existingKleidi) {
        if (Test-Path $KleidiDir) { Remove-Item $KleidiDir -Recurse -Force }
        Write-Host "Reusing kleidiai-src from $existingKleidi"
        Copy-Item -Path $existingKleidi -Destination $KleidiDir -Recurse -Force
    } else {
        $ggmlCpuCmake = Join-Path $LlamaDir "ggml\src\ggml-cpu\CMakeLists.txt"
        if (Test-Path $ggmlCpuCmake) {
            $m = Select-String -Path $ggmlCpuCmake -Pattern 'KLEIDIAI_COMMIT_TAG\s+"?(v[0-9.]+)"?' | Select-Object -First 1
            if ($m -and $m.Matches.Count -gt 0) {
                $kTag = $m.Matches[0].Groups[1].Value
                $kTar = Join-Path $ProjectRoot "temp_kleidiai.tar.gz"
                $kExt = Join-Path $ProjectRoot "temp_kleidiai_ext"
                try {
                    $kleidiUrl = Resolve-GitHubUrl "https://github.com/ARM-software/kleidiai/releases/download/$kTag/kleidiai-$kTag-src.tar.gz"
                    Download-Resume $kleidiUrl $kTar
                    if (Test-Path $kExt) { Remove-Item $kExt -Recurse -Force }
                    New-Item -ItemType Directory -Path $kExt -Force | Out-Null
                    tar -xzf $kTar -C $kExt
                    $kSub = Get-ChildItem -Path $kExt -Directory | Select-Object -First 1
                    if ($kSub -and (Test-Path (Join-Path $kSub.FullName "CMakeLists.txt"))) {
                        if (Test-Path $KleidiDir) { Remove-Item $KleidiDir -Recurse -Force }
                        Move-Item -Path $kSub.FullName -Destination $KleidiDir -Force
                        Write-Host "Pre-fetched KleidiAI $kTag into $KleidiDir"
                    }
                } catch {
                    Write-Host "KleidiAI pre-fetch skipped (will use CMake FetchContent): $_"
                } finally {
                    Remove-Item $kTar -Force -ErrorAction SilentlyContinue
                    Remove-Item $kExt -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }
    }
}

# 2) Optional local sherpa-onnx Android AAR (falls back automatically to JitPack v1.13.5 in Gradle)
# Official upstream: https://github.com/k2-fsa/sherpa-onnx/releases
$LibsDir = Join-Path $ProjectRoot "app\libs"
if (!(Test-Path $LibsDir)) { New-Item -ItemType Directory -Path $LibsDir -Force | Out-Null }
if (!(Get-ChildItem -Path $LibsDir -Filter "sherpa-onnx-*.aar" -ErrorAction SilentlyContinue)) {
    $cachedAar = Find-CachedAsset "app\libs" "sherpa-onnx-*.aar"
    if ($cachedAar) {
        Write-Host "Reusing sherpa-onnx AAR from $cachedAar"
        Copy-Item $cachedAar $LibsDir -Force
    } else {
        Write-Host "No local app\libs\sherpa-onnx-*.aar found -- Gradle will automatically fetch com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5 from JitPack." -ForegroundColor Yellow
    }
}

# 3) Ensure SenseVoice + Silero VAD + Sakura-1.5B (Q4_K_M preferred to stay under 4.29GB APK limit)
# Official upstreams:
#   SenseVoice:  https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models
#   Silero VAD:  https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx
#   Sakura-1.5B: https://huggingface.co/SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF
$SvDir = Join-Path $ProjectRoot "app\src\main\assets\models\sense-voice"
$VadDir = Join-Path $ProjectRoot "app\src\main\assets\models\vad"
$TrDir = Join-Path $ProjectRoot "app\src\main\assets\models\translator"
$HqDir = Join-Path $ProjectRoot "app\src\main\assets\models\translator-hq"
if ($Lite) {
    New-Item -ItemType Directory -Path $SvDir, $VadDir, $TrDir -Force | Out-Null
} else {
    New-Item -ItemType Directory -Path $SvDir, $VadDir, $TrDir, $HqDir -Force | Out-Null
}

if (!(Test-Path (Join-Path $SvDir "model.int8.onnx")) -or !(Test-Path (Join-Path $SvDir "tokens.txt"))) {
    $cachedSv = Find-CachedAsset "app\src\main\assets\models\sense-voice" "model.int8.onnx"
    if ($cachedSv) {
        $cachedSvDir = Split-Path -Parent $cachedSv
        Copy-Item $cachedSv (Join-Path $SvDir "model.int8.onnx") -Force
        $cachedTokens = Join-Path $cachedSvDir "tokens.txt"
        if (Test-Path $cachedTokens) {
            Copy-Item $cachedTokens (Join-Path $SvDir "tokens.txt") -Force
        }
    }
    if (!(Test-Path (Join-Path $SvDir "model.int8.onnx")) -or !(Test-Path (Join-Path $SvDir "tokens.txt"))) {
        throw "Missing sense-voice model.int8.onnx and/or tokens.txt in app\src\main\assets\models\sense-voice\ -- download SenseVoice from https://github.com/k2-fsa/sherpa-onnx/releases/tag/asr-models (or pass -CacheDir <path>)."
    }
}

if (!(Test-Path (Join-Path $VadDir "silero_vad.onnx"))) {
    $cachedVad = Find-CachedAsset "app\src\main\assets\models\vad" "silero_vad.onnx"
    if ($cachedVad) {
        Copy-Item $cachedVad $VadDir -Force
    } else {
        $vadUrl = Resolve-GitHubUrl "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx"
        Download-Resume $vadUrl (Join-Path $VadDir "silero_vad.onnx")
    }
}

if (!(Get-ChildItem -Path $TrDir -Filter "*.gguf" -ErrorAction SilentlyContinue)) {
    $cached15b = Find-CachedAsset "app\src\main\assets\models\translator" "*Q4_K_M*.gguf"
    if (!$cached15b) { $cached15b = Find-CachedAsset "app\src\main\assets\models\translator" "*.gguf" }
    if ($cached15b) {
        Write-Host "Reusing Sakura-1.5B from $cached15b"
        Copy-Item $cached15b $TrDir -Force
    } else {
        throw "Missing Sakura-1.5B Q4_K_M GGUF in app\src\main\assets\models\translator\ -- download from https://huggingface.co/SakuraLLM/Sakura-1.5B-Qwen2.5-v1.0-GGUF (or pass -CacheDir <path>)."
    }
}

# 4) Ensure GalTransl-v4-4B-2601 Q5_K_S GGUF split into 500MB chunks (Full edition only)
# Official upstream: https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601
if ($Lite) {
    Write-Host "Lite edition enabled: skipping GalTransl-v4-4B-2601 4B model download and packaging." -ForegroundColor Yellow
} else {
    $existingParts = Get-ChildItem -Path $HqDir -Filter "Galtransl-v4-4B-2601-Q5_K_S.gguf.part*" -File -ErrorAction SilentlyContinue
    if (!$existingParts -or $existingParts.Count -lt 6) {
        $cachedPart0 = Find-CachedAsset "app\src\main\assets\models\translator-hq" "Galtransl-v4-4B-2601-Q5_K_S.gguf.part00"
        if ($cachedPart0) {
            $cachedHqDir = Split-Path -Parent $cachedPart0
            Write-Host "Reusing pre-split 4B chunks from $cachedHqDir"
            Copy-Item (Join-Path $cachedHqDir "Galtransl-v4-4B-2601-Q5_K_S.gguf.part*") $HqDir -Force
        } else {
            $Temp4bDir = Join-Path $ProjectRoot "temp_4b"
            $Temp4b = Join-Path $Temp4bDir "Galtransl-v4-4B-2601-Q5_K_S.gguf"
            if (!(Test-Path $Temp4b) -or (Get-Item $Temp4b).Length -lt 2500000000) {
                $galTranslUrl = Resolve-HuggingFaceUrl "https://huggingface.co/SakuraLLM/GalTransl-v4-4B-2601/resolve/main/Galtransl-v4-4B-2601-Q5_K_S.gguf"
                Download-Resume $galTranslUrl $Temp4b
            }
            Write-Host "Splitting 4B GGUF into 500MB chunks..."
            Get-ChildItem -Path $HqDir -ErrorAction SilentlyContinue | Remove-Item -Force
            $chunkSize = 500 * 1024 * 1024
            $expectedTotalBytes = (Get-Item $Temp4b).Length
            $totalWritten = 0L
            $inStream = [System.IO.File]::OpenRead($Temp4b)
            $buffer = New-Object byte[] (4 * 1024 * 1024)
            $partIndex = 0
            try {
                while ($inStream.Position -lt $inStream.Length) {
                    $partPath = Join-Path $HqDir ("Galtransl-v4-4B-2601-Q5_K_S.gguf.part{0:D2}" -f $partIndex)
                    $outStream = [System.IO.File]::Create($partPath)
                    $written = 0L
                    try {
                        while ($written -lt $chunkSize -and $inStream.Position -lt $inStream.Length) {
                            $toRead = [int][Math]::Min($buffer.Length, $chunkSize - $written)
                            $n = $inStream.Read($buffer, 0, $toRead)
                            if ($n -le 0) { break }
                            $outStream.Write($buffer, 0, $n)
                            $written += $n
                        }
                    } finally { $outStream.Close() }
                    $totalWritten += $written
                    Write-Host ("  Wrote {0} ({1:N1} MB)" -f (Split-Path -Leaf $partPath), ($written / 1MB))
                    $partIndex++
                }
            } finally { $inStream.Close() }

            if ($totalWritten -ne $expectedTotalBytes -or $partIndex -lt 1) {
                throw "4B GGUF split verification failed (written=$totalWritten, expected=$expectedTotalBytes, parts=$partIndex)."
            }
            Remove-Item $Temp4bDir -Recurse -Force -ErrorAction SilentlyContinue
            Write-Host "Cleaned temporary directory: $Temp4bDir"
        }
    }
}

# 5) Ensure Gradle runner
$GradleCmd = $null
if (!(Test-Path (Join-Path $ProjectRoot "gradlew.bat")) -and ![string]::IsNullOrWhiteSpace($CacheDir)) {
    $cachedGw = Find-CachedAsset "." "gradlew.bat"
    if ($cachedGw) {
        $cachedRoot = Split-Path -Parent $cachedGw
        Copy-Item $cachedGw $ProjectRoot -Force
        $cachedJar = Join-Path $cachedRoot "gradle\wrapper\gradle-wrapper.jar"
        if (Test-Path $cachedJar) {
            New-Item -ItemType Directory -Force -Path (Join-Path $ProjectRoot "gradle\wrapper") | Out-Null
            Copy-Item $cachedJar (Join-Path $ProjectRoot "gradle\wrapper\gradle-wrapper.jar") -Force
        }
    }
}
if ((Test-Path (Join-Path $ProjectRoot "gradlew.bat")) -and (Test-Path (Join-Path $ProjectRoot "gradle\wrapper\gradle-wrapper.jar"))) {
    $GradleCmd = ".\gradlew.bat"
} elseif (Get-Command gradle -ErrorAction SilentlyContinue) {
    $GradleCmd = "gradle"
} else {
    throw "Neither gradlew.bat+gradle-wrapper.jar nor system gradle found. Install Gradle 8.9+ (or run 'gradle wrapper --gradle-version 8.9')."
}

$GradleArgs = @()
if ($UseCnMirrors) {
    $GradleArgs += "-PuseCnMirrors=true"
}
if ($Lite) {
    $GradleArgs += "-PsubnovaLite=true"
}

$ArchSuffix = ""
$trimmedArmArch = if ($null -ne $ArmArch) { $ArmArch.Trim() } else { "" }
if (![string]::IsNullOrWhiteSpace($trimmedArmArch)) {
    $GradleArgs += "-PsubnovaArmArch=$trimmedArmArch"
    $sanitizedArch = ($trimmedArmArch.ToLowerInvariant() -replace '[^a-z0-9._-]', '_').Trim('_')
    if ([string]::IsNullOrWhiteSpace($sanitizedArch)) {
        $sanitizedArch = "custom"
    }
    $ArchSuffix = "-arch-$sanitizedArch"
} elseif ($Compat) {
    $GradleArgs += "-PsubnovaArmArch=armv8.2-a+dotprod+fp16"
    $ArchSuffix = "-compat"
}

if ($DisableKleidiAi) {
    $GradleArgs += "-PsubnovaKleidiAi=false"
    if ([string]::IsNullOrWhiteSpace($ArchSuffix)) {
        $ArchSuffix = "-nokleidiai"
    } else {
        $ArchSuffix = "$ArchSuffix-nokleidiai"
    }
}

Write-Host "Running unit tests via $GradleCmd (testDebugUnitTest --no-daemon)..." -ForegroundColor Cyan
& $GradleCmd testDebugUnitTest --no-daemon @GradleArgs
if ($LASTEXITCODE -ne 0) {
    throw "testDebugUnitTest failed!"
}

$editionLabel = if ($Lite) { "Lite" } else { "Full" }
$buildProfile = if ($DisableKleidiAi) { "ARM64 CPU, KleidiAI OFF" } else { "pure ARM64 KleidiAI CPU" }
Write-Host "Running Gradle release build via $GradleCmd (--no-daemon --max-workers=2, $editionLabel edition, $buildProfile)..." -ForegroundColor Cyan
& $GradleCmd assembleRelease --no-daemon --max-workers=2 @GradleArgs
if ($LASTEXITCODE -ne 0) {
    throw "assembleRelease failed!"
}

$releaseDir = Join-Path $ProjectRoot "app\build\outputs\apk\release"
$apk = Get-ChildItem -Path $releaseDir -Filter "*.apk" -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notlike "*-unsigned.apk" } |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if (!$apk) {
    $apk = Get-ChildItem -Path $releaseDir -Filter "*-unsigned.apk" -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($apk) {
        Write-Warning "No signed release APK found; packaging unsigned APK ($($apk.Name)). Configure subnova-release.jks + keystore.properties (or SUBNOVA_STORE_PASSWORD/SUBNOVA_KEY_ALIAS/SUBNOVA_KEY_PASSWORD) for a signed build."
    } else {
        throw "No release APK found in $releaseDir!"
    }
}

$editionSuffix = if ($Lite) { "-lite" } else { "" }
$apkFileName = "SubNova-v10.0$editionSuffix$ArchSuffix.apk"
$distDir = Join-Path $ProjectRoot "dist"
New-Item -ItemType Directory -Path $distDir -Force | Out-Null
$finalApk = Join-Path $distDir $apkFileName
Copy-Item $apk.FullName $finalApk -Force

if ($CopyToDesktop) {
    $desktop = [Environment]::GetFolderPath("Desktop")
    $desktopApk = Join-Path $desktop $apkFileName
    Copy-Item $finalApk $desktopApk -Force
    Write-Host "Copied APK to Desktop: $desktopApk" -ForegroundColor Cyan
}

$apkBytes = (Get-Item $finalApk).Length
$sizeGb = $apkBytes / 1GB
Write-Host ("SUCCESS! Built {0} ({1:N2} GiB, {2:N0} bytes)" -f $finalApk, $sizeGb, $apkBytes) -ForegroundColor Green
if ($apkBytes -ge 4294967295) {
    throw "APK size ($apkBytes bytes) exceeds ZIP32 4,294,967,295-byte ceiling!"
} elseif ($apkBytes -ge 4200000000) {
    Write-Warning "APK ($apkBytes bytes) is close to 4,294,967,295-byte ZIP32 ceiling!"
}
if ($Lite -and $apkBytes -ge 2147483648) {
    Write-Warning "Lite APK ($apkBytes bytes) exceeds the GitHub Releases 2 GiB (2,147,483,648 bytes) single-asset limit!"
}
