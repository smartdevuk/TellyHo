param(
    [switch]$SkipChecks,
    [switch]$Installer,
    [switch]$SmokeTests
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot.Replace('\','/')
function Invoke-WindowsAppBuild {
    docker run --rm -e DOTNET_CLI_TELEMETRY_OPTOUT=1 -e DOTNET_NOLOGO=1 -v "${root}:/src" -v tellyho-windows-nuget:/root/.nuget/packages -w /src mcr.microsoft.com/dotnet/sdk:10.0 dotnet @args
    if ($LASTEXITCODE) { throw 'Telly Ho! build step failed.' }
}
if (-not $SkipChecks) {
    Invoke-WindowsAppBuild run --project Tests/Tests.csproj -c Release
}
if ($SmokeTests) {
    Invoke-WindowsAppBuild publish TellyHo.Windows.csproj -c Release '-p:SmokeTests=true' '-p:EnableCompressionInSingleFile=false' -o /src/artifacts/qa
    & (Join-Path $PSScriptRoot 'Runtime.ps1') -Destination (Join-Path $PSScriptRoot 'artifacts\qa\vlc')
    $preview = Join-Path $root 'artifacts/qa/TellyHo.exe'
    $process = Start-Process -FilePath $preview -ArgumentList '--smoke' -WindowStyle Hidden -PassThru
    if (-not $process.WaitForExit(150000) -or $process.ExitCode -ne 0) {
        throw "Windows UI checks failed. See artifacts/smoke-$($process.Id)-*/."
    }
}
Invoke-WindowsAppBuild publish TellyHo.Windows.csproj -c Release '-p:SmokeTests=false' -o /src/dist
& (Join-Path $PSScriptRoot 'Runtime.ps1')
Get-Item -LiteralPath (Join-Path $root dist/TellyHo.exe)
if ($Installer) { & (Join-Path $PSScriptRoot 'Package.ps1') }
