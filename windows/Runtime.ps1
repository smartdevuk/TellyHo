param([string]$Destination = 'dist\vlc')
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Add-Type -AssemblyName System.IO.Compression.FileSystem

# Use only VideoLAN's x64 binaries. Fetch once at build time, never at install or playback.
$package = 'videolan.libvlc.windows.3.0.24.nupkg'
$archive = Join-Path ([IO.Directory]::CreateDirectory((Join-Path $PSScriptRoot 'artifacts')).FullName) $package
$hash = '3DA3F37EE2B2B10E5C788D830A3B513658C36521EA1B0F966ED86EB69F41EF3C'
if (-not (Test-Path -LiteralPath $archive -PathType Leaf)) {
    $url = "https://api.nuget.org/v3-flatcontainer/videolan.libvlc.windows/3.0.24/$package"
    Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $archive -TimeoutSec 300
}
if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $hash) {
    throw "The VideoLAN download failed its integrity check. Remove $archive and retry the build."
}

$target = [IO.Path]::GetFullPath([IO.Path]::Combine($PSScriptRoot, $Destination))
if ($target -notin @((Join-Path $PSScriptRoot 'dist\vlc'), (Join-Path $PSScriptRoot 'artifacts\qa\vlc'))) {
    throw 'Unexpected playback output directory.'
}
for ($dir = [IO.DirectoryInfo]::new($target); $dir.FullName -ne $PSScriptRoot; $dir = $dir.Parent) {
    if ($dir.Exists -and ($dir.Attributes -band [IO.FileAttributes]::ReparsePoint)) { throw "Linked directory $dir" }
}
if (Test-Path -LiteralPath $target) {
    if (Get-ChildItem -Force -LiteralPath $target -Recurse | Where-Object { $_.Attributes -band [IO.FileAttributes]::ReparsePoint }) {
        throw 'Unexpected link in the playback output.'
    }
    Remove-Item -LiteralPath $target -Recurse -Force
}

# Keep playback, seeking, hardware acceleration, subtitle, snapshot and local recording modules.
# Leave out VLC's application, web UI, scripts, disc access, encoders and streaming servers.
$folders = 'audio_filter','audio_mixer','audio_output','codec','d3d11','d3d9','demux','packetizer',
    'stream_filter','text_renderer','video_chroma','video_filter','video_output'
$skip = 'x26410b','qsv','twolame','edummy','demux_chromecast','demuxdump','record','afile','scene'
$recording = 'imem','mux_ts','access_output_file','stream_out_standard'
$include = @('filesystem','http','https','tcp','attachment','access_concat','gnutls','xml','memory_keystore','subsdelay') + $recording
$zip = [IO.Compression.ZipFile]::OpenRead($archive)
try {
    foreach ($entry in $zip.Entries) {
        if (-not $entry.FullName.StartsWith('build/x64/')) { continue }
        $path = $entry.FullName.Substring(10)
        if ($path -match '^plugins/([a-z0-9_]+)/lib([a-z0-9_]+)_plugin\.dll$') {
            $group = $Matches[1]
            $module = $Matches[2]
            if (($group -notin $folders -and $module -notin $include) -or $module -in $skip) { continue }
        } elseif ($path -notin 'libvlc.dll','libvlccore.dll','hrtfs/dodeca_and_7channel_3DSL_HRTF.sofa') { continue }
        $output = Join-Path $target $path
        [void][IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($output))
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $output)
        if ($path.StartsWith('plugins/') -and $module -in $recording) { $recording = @($recording -ne $module) }
    }
    if ($recording) { throw "Missing VideoLAN recording modules: $($recording -join ', ')" }
} finally { $zip.Dispose() }
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'Assets\LibVlcNotices.txt') -Destination $target
