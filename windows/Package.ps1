# Run after Build.ps1. Ship only the player and its private playback runtime.
$ErrorActionPreference = 'Stop'
$exe = Get-Item -LiteralPath (Join-Path $PSScriptRoot 'dist\TellyHo.exe')
$runtime = Get-Item -LiteralPath (Join-Path $PSScriptRoot 'dist\vlc')
foreach ($required in 'libvlc.dll','libvlccore.dll','LibVlcNotices.txt','plugins\codec\libavcodec_plugin.dll','plugins\demux\libmp4_plugin.dll') {
    if (-not (Test-Path -LiteralPath (Join-Path $runtime.FullName $required) -PathType Leaf)) {
        throw "Missing playback file $required. Run Build.ps1 -Installer."
    }
}
$icon = (Get-Item -LiteralPath (Join-Path $PSScriptRoot 'Assets\app.ico')).FullName
$output = Join-Path $PSScriptRoot 'dist\Telly-Ho-Windows-x64.msi'
$installer = New-Object -ComObject WindowsInstaller.Installer
$fileVersion = $installer.FileVersion($exe.FullName, $false)
$version = [version]$fileVersion
if ($version.Major -gt 255 -or $version.Minor -gt 255 -or $version.Build -lt 0 -or $version.Build -gt 65535 -or $version.Revision -ne 0) {
    throw "Cannot represent file version $version in Windows Installer."
}
$productVersion = $version.ToString(3)
# Change the product code for each major upgrade. The family and component stay fixed.
$productCode = '{DBDE1E53-3E49-43FE-85C0-0000' + ('{0:X2}{1:X2}{2:X4}' -f $version.Major,$version.Minor,$version.Build) + '}'
$upgradeCode = '{17EEB28F-B8D2-447F-BC17-65C9FB9436F3}'
$componentCode = '{562B8054-57AE-460A-ACE7-0B34C64D90AB}'
$packageCode = [guid]::NewGuid().ToString('B').ToUpperInvariant()
$work = [IO.Directory]::CreateDirectory((Join-Path $PSScriptRoot "artifacts\msi-$packageCode")).FullName
$msi = Join-Path $work 'Setup.msi'
$cab = Join-Path $work 'player.cab'
$runtimeCab = Join-Path $work 'playback.cab'

# Windows Installer imports table definitions and their data as tab-separated ASCII.
function Add-SetupTable([string]$Name, [string]$Schema, [int]$KeyCount, [string[]]$Rows) {
    $fields = $Schema.Split(' ')
    $columns = foreach ($field in $fields) { $field.Split(':')[0] }
    $types = foreach ($field in $fields) { $field.Split(':')[1] }
    $header = @(($columns -join "`t"), ($types -join "`t"), ((@($Name) + $columns[0..($KeyCount-1)]) -join "`t"))
    $data = foreach ($row in $Rows) {
        if ($row.Split('^').Count -ne $fields.Count) { throw "Invalid $Name row $row" }
        $row.Replace('^', "`t")
    }
    $file = Join-Path $work "$Name.idt"
    [IO.File]::WriteAllLines($file, [string[]]($header + $data), [Text.Encoding]::ASCII)
    try { $database.Import($work, "$Name.idt") }
    catch { throw "Failed to import $Name. $($_.Exception.Message)" }
}

function Add-SetupStream([string]$Table, [string]$Name, [string]$Path) {
    $record = $installer.CreateRecord(2)
    $record.GetType().InvokeMember('StringData', 'SetProperty', $null, $record, @(1,$Name))
    $record.SetStream(2, $Path)
    $view = $database.OpenView(('INSERT INTO `{0}` (`Name`, `Data`) VALUES (?, ?)' -f $Table))
    try { $view.Execute($record) }
    finally {
        $view.Close()
        [void][Runtime.InteropServices.Marshal]::ReleaseComObject($view)
        [void][Runtime.InteropServices.Marshal]::ReleaseComObject($record)
    }
}

function Get-SetupName([string]$Name, [string]$Key) {
    # MSI requires an 8.3 alias for longer names. Keys are unique within this cabinet.
    if ($Name -notmatch '^[A-Za-z0-9_.-]+$') { throw "Unexpected playback filename $Name" }
    if ($Name -match '^[A-Za-z0-9_-]{1,8}(\.[A-Za-z0-9_-]{1,3})?$') { return $Name }
    return "$Key|$Name"
}

function New-PlaybackCabinet {
    $rows = @{}
    foreach ($table in 'Directory','Component','FeatureComponents','Registry','RemoveFile','File') {
        $rows[$table] = [Collections.Generic.List[string]]::new()
    }
    $rows.Directory.Add('Playback^INSTALLDIR^vlc')
    $rows.RemoveFile.Add('RemovePlayback^Player^^Playback^2')
    $folders = @{ $runtime.FullName = 'Playback' }
    $items = Get-ChildItem -LiteralPath $runtime.FullName -Force -Recurse | Sort-Object FullName
    foreach ($item in @($runtime) + $items) {
        if ($item.Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) {
            throw "Unexpected link in playback runtime $($item.Name)"
        }
        if (-not $item.PSIsContainer -or $item.FullName -eq $runtime.FullName) { continue }
        $parent = $folders[$item.Parent.FullName]
        $id = 'Dir' + $folders.Count
        $folders[$item.FullName] = $id
        $name = Get-SetupName $item.Name $id
        $rows.Directory.Add("$id^$parent^$name")
        $rows.RemoveFile.Add("Remove$id^Player^^$id^2")
        if ($item.Parent.FullName -eq $runtime.FullName -and $item.Name -eq 'plugins') {
            $rows.RemoveFile.Add("PluginCache^Player^plugins.dat^$id^2")
        }
    }

    # The cabinet's order and member names must match File.Sequence and File.File exactly.
    $directives = @(
        '.Set Cabinet=ON'
        '.Set Compress=ON'
        '.Set CompressionType=LZX'
        '.Set CompressionMemory=21'
        '.Set MaxDiskSize=0'
        '.Set MaxCabinetSize=0'
        '.Set DiskDirectoryTemplate=.'
        '.Set CabinetNameTemplate=playback.cab'
    )
    $hash = [Security.Cryptography.SHA256]::Create()
    try {
        $members = foreach ($file in $items) {
            if ($file.PSIsContainer) { continue }
            $relative = $file.FullName.Substring($exe.DirectoryName.Length + 1)
            if ($file.Extension -eq '.exe' -or $file.Name -eq 'plugins.dat') {
                throw "Unexpected playback file $relative"
            }
            $directory = $folders[$file.DirectoryName]
            $sequence = $rows.File.Count + 2
            $key = "Vlc$sequence"
            $name = Get-SetupName $file.Name $key
            $version = $installer.FileVersion($file.FullName, $false)
            $language = $installer.FileVersion($file.FullName, $true)
            # A path-based ID keeps each component stable when other plugins are added or removed.
            # Per-user components need a distinct HKCU key path, including the native DLLs.
            $identity = [Text.Encoding]::UTF8.GetBytes($upgradeCode + $relative.ToLowerInvariant())
            $code = [guid]::new([byte[]]$hash.ComputeHash($identity)[0..15]).ToString('B').ToUpperInvariant()
            $rows.Component.Add("$key^$code^$directory^260^^$key")
            $rows.FeatureComponents.Add("Player^$key")
            $rows.Registry.Add("$key^1^Software\TellyHo\Installer\Playback^$relative^[ProductVersion]^$key")
            $rows.File.Add("$key^$key^$name^$($file.Length)^$version^$language^512^$sequence")
            '"..\..\dist\{0}" {1}' -f $relative,$key
        }
    }
    finally { $hash.Dispose() }
    [IO.File]::WriteAllLines((Join-Path $work 'playback.ddf'), [string[]]($directives + $members), [Text.Encoding]::ASCII)
    Push-Location -LiteralPath $work
    try {
        $log = & "$env:windir\System32\makecab.exe" /F playback.ddf
        if ($LASTEXITCODE -or -not (Test-Path -LiteralPath $runtimeCab)) {
            throw "Could not package the playback runtime. $($log | Select-Object -Last 4)"
        }
    }
    finally { Pop-Location }
    return $rows
}

function Add-SetupDialogs {
    Add-SetupTable TextStyle 'TextStyle:s72 FaceName:s32 Size:i2 Color:I4 StyleBits:I2' 1 @(
        'Body^Segoe UI^9^^'
        'Title^Segoe UI^14^^1'
    )
    Add-SetupTable Dialog 'Dialog:s72 HCentering:i2 VCentering:i2 Width:i2 Height:i2 Attributes:I4 Title:L128 Control_First:s72 Control_Default:S72 Control_Cancel:S72' 1 @(
        'InstallDlg^50^50^350^184^7^[ProductName] setup^Install^Install^Cancel'
        'MaintainDlg^50^50^350^150^7^[ProductName] setup^Repair^Repair^Cancel'
        'ProgressDlg^50^50^350^116^5^[ProductName] setup^Cancel^Cancel^Cancel'
        'FinishDlg^50^50^350^128^7^[ProductName] setup^Done^Done^Done'
        'FailedDlg^50^50^350^128^7^[ProductName] setup^Done^Done^Done'
        'CancelledDlg^50^50^350^128^7^[ProductName] setup^Done^Done^Done'
        'FilesInUse^50^50^350^182^7^[ProductName] setup^Retry^Retry^Cancel'
        'ErrorDlg^50^50^350^150^65539^[ProductName] setup^ErrorText^^'
    )
    $controls = @(
        'InstallDlg^Icon^Icon^15^12^32^32^1^^Logo^^'
        'InstallDlg^Title^Text^55^16^279^22^3^^{\Title}Install [ProductName] [ProductVersion]^^'
        'InstallDlg^Account^Text^18^51^314^31^3^^Setup adds [ProductName] to your Start menu for this Windows account. Close the player before updating. Your library and favourites stay on this PC.^^'
        'InstallDlg^Vlc^Text^18^87^314^30^3^^Playback is built in. Setup includes the VLC playback libraries for [ProductName]. You do not need to install VLC separately.^^'
        'InstallDlg^Path^Text^18^120^314^26^3^^[INSTALLDIR]^^'
        'InstallDlg^Install^PushButton^185^151^70^20^3^^&Install^Cancel^'
        'InstallDlg^Cancel^PushButton^262^151^70^20^3^^Cancel^Install^'
        'MaintainDlg^Title^Text^18^16^314^24^3^^{\Title}Manage [ProductName]^^'
        'MaintainDlg^Note^Text^18^51^314^50^3^^Repair the app or remove it from this account. Your providers, favourites and downloads will stay on this PC. Close the player before continuing.^^'
        'MaintainDlg^Repair^PushButton^108^117^70^20^3^^&Repair^Remove^'
        'MaintainDlg^Remove^PushButton^185^117^70^20^3^^R&emove^Cancel^'
        'MaintainDlg^Cancel^PushButton^262^117^70^20^3^^Cancel^Repair^'
        'ProgressDlg^Title^Text^18^18^314^23^3^^{\Title}[ProductName] setup^^'
        'ProgressDlg^Progress^ProgressBar^18^50^314^13^3^^^^'
        'ProgressDlg^Cancel^PushButton^262^83^70^20^3^^Cancel^Cancel^'
        'FinishDlg^Title^Text^18^16^314^24^3^^{\Title}Setup complete^^'
        'FinishDlg^Installed^Text^18^49^314^30^3^^Open [ProductName] from the Start menu to watch TV.^^'
        'FinishDlg^Removed^Text^18^49^314^30^2^^[ProductName] was removed. Your saved library is still on this PC.^^'
        'FinishDlg^Done^PushButton^262^95^70^20^3^^Finish^Done^'
        'FailedDlg^Title^Text^18^16^314^24^3^^{\Title}Setup could not finish^^'
        'FailedDlg^Note^Text^18^49^314^32^3^^Close [ProductName], check the available disk space and try again.^^'
        'FailedDlg^Done^PushButton^262^95^70^20^3^^Close^Done^'
        'CancelledDlg^Title^Text^18^16^314^24^3^^{\Title}Setup cancelled^^'
        'CancelledDlg^Note^Text^18^49^314^32^3^^Run the installer again when you are ready.^^'
        'CancelledDlg^Done^PushButton^262^95^70^20^3^^Close^Done^'
        'FilesInUse^Note^Text^18^14^314^32^3^^Close the following apps and select Retry. If you choose Ignore, Windows may need to restart.^^'
        'FilesInUse^Processes^ListBox^18^49^314^90^3^FileInUseProcess^^^'
        'FilesInUse^Retry^PushButton^108^149^70^20^3^^Retry^Ignore^'
        'FilesInUse^Ignore^PushButton^185^149^70^20^3^^Ignore^Cancel^'
        'FilesInUse^Cancel^PushButton^262^149^70^20^3^^Cancel^Retry^'
        'ErrorDlg^ErrorText^Text^18^14^314^93^3^^^^'
    )
    $events = @(
        'InstallDlg^Install^EndDialog^Return^1^1'
        'InstallDlg^Cancel^EndDialog^Exit^1^1'
        'MaintainDlg^Repair^ReinstallMode^omus^1^1'
        'MaintainDlg^Repair^Reinstall^ALL^1^2'
        'MaintainDlg^Repair^EndDialog^Return^1^3'
        'MaintainDlg^Remove^Remove^ALL^1^1'
        'MaintainDlg^Remove^EndDialog^Return^1^2'
        'MaintainDlg^Cancel^EndDialog^Exit^1^1'
        'ProgressDlg^Cancel^EndDialog^Exit^1^1'
        'FinishDlg^Done^EndDialog^Return^1^1'
        'FailedDlg^Done^EndDialog^Return^1^1'
        'CancelledDlg^Done^EndDialog^Return^1^1'
        'FilesInUse^Retry^EndDialog^Retry^1^1'
        'FilesInUse^Ignore^EndDialog^Ignore^1^1'
        'FilesInUse^Cancel^EndDialog^Exit^1^1'
    )
    foreach ($choice in 'Abort','Cancel','Ignore','No','Ok','Retry','Yes') {
        $letter = $choice[0]
        $controls += "ErrorDlg^$letter^PushButton^140^117^70^20^3^^$choice^^"
        $events += "ErrorDlg^$letter^EndDialog^Error$choice^1^1"
    }
    Add-SetupTable Control 'Dialog_:s72 Control:s50 Type:s20 X:i2 Y:i2 Width:i2 Height:i2 Attributes:I4 Property:S50 Text:L0 Control_Next:S50 Help:L50' 2 $controls
    Add-SetupTable ControlEvent 'Dialog_:s72 Control_:s50 Event:s50 Argument:l255 Condition:S255 Ordering:I2' 5 $events
    Add-SetupTable EventMapping 'Dialog_:s72 Control_:s50 Event:s50 Attribute:s50' 3 'ProgressDlg^Progress^SetProgress^Progress'
    Add-SetupTable ControlCondition 'Dialog_:s72 Control_:s50 Action:s50 Condition:s255' 4 @(
        'FinishDlg^Installed^Hide^REMOVE~="ALL" OR ACTION="ADMIN"'
        'FinishDlg^Removed^Show^REMOVE~="ALL"'
    )
    Add-SetupTable ListBox 'Property:s72 Order:i2 Value:l64 Text:L64' 2 @()
    Add-SetupTable Binary 'Name:s72 Data:v0' 1 @()
    Add-SetupStream Binary Logo $icon
}

function Add-SetupActions {
    $schema = 'Action:s72 Condition:S255 Sequence:I2'
    $cost = @('CostInitialize^^800','FileCost^^900','CostFinalize^^1000')
    $detect = @('FindRelatedProducts^NOT Installed^25','LaunchConditions^^100')
    $exitDialogs = @('FinishDlg^^-1','CancelledDlg^^-2','FailedDlg^^-3')
    $progress = @('ProgressDlg^^1280','ExecuteAction^^1300')
    Add-SetupTable InstallUISequence $schema 1 ($exitDialogs + $detect + $cost + @(
        'InstallDlg^NOT Installed AND NOT RESUME^1230'
        'MaintainDlg^Installed AND NOT (RESUME OR Preselected)^1250'
    ) + $progress)
    Add-SetupTable InstallExecuteSequence $schema 1 ($detect + $cost + @(
        'InstallValidate^^1400'
        'InstallInitialize^^1500'
        'RemoveExistingProducts^OLDERPRODUCTS^1510'
        'ProcessComponents^^1600'
        'UnpublishFeatures^^1800'
        'RemoveRegistryValues^^2600'
        'RemoveShortcuts^^3200'
        'RemoveFiles^^3500'
        'RemoveFolders^^3600'
        'CreateFolders^^3700'
        'InstallFiles^^4000'
        'CreateShortcuts^^4500'
        'WriteRegistryValues^^5000'
        'RegisterUser^^6000'
        'RegisterProduct^^6100'
        'PublishFeatures^^6300'
        'PublishProduct^^6400'
        'InstallFinalize^^6600'
    ))
    # msiexec /a extracts a source image without installing or registering the app.
    Add-SetupTable AdminUISequence $schema 1 ($exitDialogs + $cost + $progress)
    Add-SetupTable AdminExecuteSequence $schema 1 ($cost + @(
        'InstallValidate^^1400'
        'InstallInitialize^^1500'
        'InstallAdminPackage^^3900'
        'InstallFiles^^4000'
        'InstallFinalize^^6600'
    ))
}

function New-SetupPackage {
    $database = $installer.OpenDatabase($msi, 3)
    $summary = $database.SummaryInformation(15)
    try {
        $properties = @{
            2 = 'Installation Database'
            3 = 'Telly Ho! for Windows'
            4 = 'Telly Ho!'
            7 = 'x64;1033'
            9 = $packageCode
            14 = 500
            15 = 10 # Embedded cabinet, no elevated privileges.
            18 = 'Windows Installer'
        }
        foreach ($id in $properties.Keys) {
            $summary.GetType().InvokeMember('Property', 'SetProperty', $null, $summary, @($id,$properties[$id]))
        }
        $summary.Persist()

        # Omit ALLUSERS for a per-user install. Never install into the app's data directory.
        Add-SetupTable Property 'Property:s72 Value:l0' 1 @(
            "ProductCode^$productCode"
            "ProductVersion^$productVersion"
            "UpgradeCode^$upgradeCode"
            'ProductName^Telly Ho!'
            'ProductLanguage^1033'
            'Manufacturer^Telly Ho!'
            'ARPPRODUCTICON^TellyHo.ico'
            'DefaultUIFont^Body'
            'ErrorDialog^ErrorDlg'
            'MSIRESTARTMANAGERCONTROL^DisableShutdown'
            'SecureCustomProperties^OLDERPRODUCTS;NEWERPRODUCTS'
        )
        Add-SetupTable Upgrade 'UpgradeCode:s38 VersionMin:S20 VersionMax:S20 Language:S255 Attributes:i4 Remove:S255 ActionProperty:s72' 5 @(
            "$upgradeCode^^$productVersion^^0^^OLDERPRODUCTS"
            "$upgradeCode^$productVersion^^^2^^NEWERPRODUCTS"
        )
        Add-SetupTable LaunchCondition 'Condition:s255 Description:l255' 1 @(
            'Installed OR NOT NEWERPRODUCTS^A newer version of Telly Ho! is already installed.'
            'Installed OR NOT ALLUSERS^Install Telly Ho! for your own Windows account.'
        )
        Add-SetupTable Directory 'Directory:s72 Directory_Parent:S72 DefaultDir:l255' 1 (@(
            'TARGETDIR^^SourceDir'
            'LocalAppDataFolder^TARGETDIR^.'
            'ProgramsDir^LocalAppDataFolder^Programs'
            'INSTALLDIR^ProgramsDir^TellyHo'
            'ProgramMenuFolder^TARGETDIR^.'
        ) + $playback.Directory)
        Add-SetupTable Feature 'Feature:s38 Feature_Parent:S38 Title:L64 Description:L255 Display:I2 Level:i2 Directory_:S72 Attributes:i2' 1 'Player^^Telly Ho!^^1^1^INSTALLDIR^0'
        Add-SetupTable Component 'Component:s72 ComponentId:S38 Directory_:s72 Attributes:i2 Condition:S255 KeyPath:S72' 1 (@("Player^$componentCode^INSTALLDIR^260^^UserInstall") + $playback.Component)
        Add-SetupTable FeatureComponents 'Feature_:s38 Component_:s72' 2 (@('Player^Player') + $playback.FeatureComponents)
        Add-SetupTable Registry 'Registry:s72 Root:i2 Key:l255 Name:L255 Value:L0 Component_:s72' 1 (@('UserInstall^1^Software\TellyHo\Installer^Version^[ProductVersion]^Player') + $playback.Registry)
        Add-SetupTable RemoveFile 'FileKey:s72 Component_:s72 FileName:L255 DirProperty:s72 InstallMode:i2' 1 (@('EmptyFolder^Player^^INSTALLDIR^2') + $playback.RemoveFile)
        Add-SetupTable File 'File:s72 Component_:s72 FileName:l255 FileSize:i4 Version:S72 Language:S20 Attributes:I2 Sequence:i2' 1 (@("TellyHo.exe^Player^TellyHo.exe^$($exe.Length)^$fileVersion^0^512^1") + $playback.File)
        Add-SetupTable Shortcut 'Shortcut:s72 Directory_:s72 Name:l128 Component_:s72 Target:s72 Arguments:S255 Description:L255 Hotkey:I2 Icon_:S72 IconIndex:I2 ShowCmd:I2 WkDir:S72' 1 'StartMenu^ProgramMenuFolder^TELLYHO|Telly Ho!^Player^[#TellyHo.exe]^^Telly Ho! for Windows^^TellyHo.ico^0^1^INSTALLDIR'
        Add-SetupTable Icon 'Name:s72 Data:v0' 1 @()
        Add-SetupStream Icon TellyHo.ico $icon
        Add-SetupTable Media 'DiskId:i2 LastSequence:i4 DiskPrompt:L64 Cabinet:S255 VolumeLabel:S32 Source:S72' 1 @(
            '1^1^^#player.cab^^'
            "2^$($playback.File.Count + 1)^^#playback.cab^^"
        )
        Add-SetupStream _Streams player.cab $cab
        Add-SetupStream _Streams playback.cab $runtimeCab
        Add-SetupDialogs
        Add-SetupActions
        $database.Commit()
    }
    finally {
        [void][Runtime.InteropServices.Marshal]::ReleaseComObject($summary)
        [void][Runtime.InteropServices.Marshal]::ReleaseComObject($database)
    }
}

try {
    # The .NET publisher already compresses the player.
    & "$env:windir\System32\makecab.exe" /D Compress=OFF $exe.FullName $cab | Out-Null
    if ($LASTEXITCODE) { throw "makecab failed with code $LASTEXITCODE." }
    $playback = New-PlaybackCabinet
    New-SetupPackage
    Copy-Item -LiteralPath $msi -Destination $output -Force
    Get-Item -LiteralPath $output
}
finally {
    [void][Runtime.InteropServices.Marshal]::ReleaseComObject($installer)
    $expected = [IO.Path]::Combine($PSScriptRoot, 'artifacts', "msi-$packageCode")
    if ((Resolve-Path -LiteralPath $work).Path -ne $expected -or (Get-Item -LiteralPath $work).Attributes.HasFlag([IO.FileAttributes]::ReparsePoint)) {
        throw 'Unexpected packaging directory.'
    }
    Remove-Item -LiteralPath $work -Recurse -Force
}
