[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string] $Destination,
    [string] $Jar = (Join-Path $PSScriptRoot '../target/archive-compress.jar'),
    [string] $JavaHome = $env:JAVA_HOME,
    [string] $ExpectedJavaVersion = '25.0.5.1',
    [string] $ToolsDirectory
)

$ErrorActionPreference = 'Stop'
if ([Environment]::OSVersion.Platform -ne [PlatformID]::Win32NT -or
    [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne [Runtime.InteropServices.Architecture]::X64) {
    throw 'Build the portable package on Windows x64.'
}
if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    throw 'Set JAVA_HOME to the Windows x64 JDK used for packaging.'
}
$jpackage = Join-Path (Resolve-Path -LiteralPath $JavaHome).Path 'bin/jpackage.exe'
$jdkVersion = (& $jpackage --version | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or $jdkVersion -ne $ExpectedJavaVersion) {
    throw "Expected JDK $ExpectedJavaVersion, found $jdkVersion."
}
$jarPath = (Resolve-Path -LiteralPath $Jar).Path
$toolFiles = @()
$licenseFolder = $null
if ($ToolsDirectory) {
    $tools = (Resolve-Path -LiteralPath $ToolsDirectory).Path
    foreach ($required in '7z.exe', '7z.dll', 'jpegtran.exe', 'oxipng.exe') {
        if (-not (Test-Path -LiteralPath (Join-Path $tools $required) -PathType Leaf)) {
            throw "Missing native tool $required."
        }
    }
    $toolFiles = Get-ChildItem -LiteralPath $tools -File | Where-Object {
        $_.Name -in '7z.exe', '7z.dll', 'jpegtran.exe', 'oxipng.exe' -or
        $_.Name -like 'jpeg*.dll' -or $_.Name -like 'turbojpeg*.dll'
    }
    $licenseFolder = Join-Path $tools 'licenses'
}

$output = [IO.Directory]::CreateDirectory([IO.Path]::GetFullPath($Destination)).FullName
$output = (Resolve-Path -LiteralPath $output).Path
$archive = Join-Path $output 'ArchiveCompress-windows-x64.zip'
if (Test-Path -LiteralPath $archive) {
    throw "Output already exists at $archive."
}
$stage = Join-Path $output ('.package-' + [Guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $stage
try {
    $packageInput = Join-Path $stage 'input'
    $null = New-Item -ItemType Directory -Path $packageInput
    Copy-Item -LiteralPath $jarPath -Destination (Join-Path $packageInput 'archive-compress.jar')
    $launchOptions = Join-Path $stage 'cli.properties'
    @(
        'main-class=archivecompressor.cli.Main'
        'win-console=true'
    ) | Set-Content -LiteralPath $launchOptions -Encoding ascii
    $imageDestination = Join-Path $stage 'image'
    $arguments = @(
        '--type', 'app-image'
        '--name', 'ArchiveCompress'
        '--dest', $imageDestination
        '--input', $packageInput
        '--main-jar', 'archive-compress.jar'
        '--main-class', 'archivecompressor.ui.DesktopMain'
        '--add-launcher', "archive-compress=$launchOptions"
        '--add-modules', 'java.desktop,java.sql,java.prefs,jdk.localedata'
        '--java-options', '--enable-native-access=ALL-UNNAMED'
        '--java-options', '-Darchivecompress.tools=$APPDIR/tools'
    )
    & $jpackage @arguments
    if ($LASTEXITCODE -ne 0) {
        throw "jpackage failed with exit code $LASTEXITCODE."
    }
    $image = Join-Path $imageDestination 'ArchiveCompress'
    if ($ToolsDirectory) {
        $packagedTools = Join-Path $image 'app/tools'
        $null = New-Item -ItemType Directory -Path $packagedTools
        foreach ($tool in $toolFiles) {
            Copy-Item -LiteralPath $tool.FullName -Destination $packagedTools
        }
        if (Test-Path -LiteralPath $licenseFolder -PathType Container) {
            Copy-Item -LiteralPath $licenseFolder -Destination $packagedTools -Recurse
        }
    }
    foreach ($launcher in 'ArchiveCompress.exe', 'archive-compress.exe') {
        if (-not (Test-Path -LiteralPath (Join-Path $image $launcher) -PathType Leaf)) {
            throw "Missing launcher $launcher."
        }
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $stagedArchive = Join-Path $stage 'ArchiveCompress.zip'
    [IO.Compression.ZipFile]::CreateFromDirectory($image, $stagedArchive, [IO.Compression.CompressionLevel]::Optimal, $true)
    [IO.File]::Move($stagedArchive, $archive)
    Write-Output $archive
} finally {
    $resolvedStage = (Resolve-Path -LiteralPath $stage).Path
    $stageEntry = Get-Item -LiteralPath $resolvedStage -Force
    if ($resolvedStage -ne $stage -or $stageEntry.Parent.FullName -ne $output -or
        ($stageEntry.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Unexpected package staging path $resolvedStage."
    }
    Remove-Item -LiteralPath $resolvedStage -Recurse -Force
}
