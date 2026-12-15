param([switch]$SkipToolsBuild)
$ErrorActionPreference = 'Stop'
$androidRoot = [IO.Path]::GetFullPath($PSScriptRoot)
Push-Location -LiteralPath $androidRoot
try {
    if (-not $SkipToolsBuild) {
        & docker build -t tellyho-android-build .
        if ($LASTEXITCODE -ne 0) { throw 'Android build tools could not be prepared.' }
    }
    & docker run --rm --memory=4g --memory-swap=4g --cpus=2 `
        --tmpfs /workspace/app/build/intermediates/dex_metadata_directory/fireTvRelease:rw,size=32m `
        --tmpfs /workspace/app/build/intermediates/dex_metadata_directory/mobileRelease:rw,size=32m `
        -v "${androidRoot}:/workspace" -v tellyho-android-gradle:/cache -v tellyho-android-signing:/signing `
        tellyho-android-build bash scripts/build.sh
    if ($LASTEXITCODE -ne 0) { throw 'Android checks or APK build failed.' }
    Write-Host "Telly Ho! ready: $androidRoot\dist\Telly-Ho.apk"
    Write-Host "Fire TV edition: $androidRoot\dist\Telly-Ho-Fire-TV.apk"
    Write-Host "Software audio source: $androidRoot\dist\Telly-Ho-audio-sources.zip"
} finally { Pop-Location }
