[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string] $Destination,
    [string] $Jar = (Join-Path $PSScriptRoot '../target/archive-compress.jar'),
    [string] $JavaHome = $env:JAVA_HOME,
    [string] $ExpectedJavaVersion = '25.0.5.1',
    [string] $ToolsDirectory,
    [string] $SfxStub,
    [string] $SevenZip = '7z.exe'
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
$artifact = Join-Path $output $(if ($SfxStub) { 'ArchiveCompress.exe' } else { 'ArchiveCompress-windows-x64.zip' })
if ((Test-Path -LiteralPath $artifact) -or ($SfxStub -and (Test-Path -LiteralPath "$artifact.sha256"))) {
    throw "Output already exists at $artifact."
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
    if (-not ('ArchiveCompressPackaging.ExecutableManifest' -as [type])) {
        Add-Type -Path (Join-Path $PSScriptRoot 'windows/ExecutableManifest.cs')
    }
    # jpackage places its Windows manifest in the en-US resource (1033).
    $consoleLauncher = Get-Item -LiteralPath (Join-Path $image 'archive-compress.exe')
    $consoleLauncher.IsReadOnly = $false
    [ArchiveCompressPackaging.ExecutableManifest]::Apply($consoleLauncher.FullName,
        (Join-Path $PSScriptRoot 'windows/ArchiveCompress-console.manifest'), 1033)
    if ($SfxStub) {
        $stub = Join-Path $stage '7zSD.sfx'
        Copy-Item -LiteralPath $SfxStub -Destination $stub
        [ArchiveCompressPackaging.ExecutableManifest]::Apply($stub, (Join-Path $PSScriptRoot 'windows/ArchiveCompress.manifest'), 0)
        $payload = Join-Path $stage 'payload.7z'
        Push-Location $image
        try {
            & $SevenZip a -t7z '-m0=LZMA' '-md=8m' $payload '.\*' | Out-Host
            if ($LASTEXITCODE -ne 0) { throw 'Self-extracting payload compression failed.' }
        } finally {
            Pop-Location
        }
        $stagedExe = Join-Path $stage 'ArchiveCompress.exe'
        $stream = [IO.File]::Open($stagedExe, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write)
        try {
            foreach ($part in $stub, (Join-Path $PSScriptRoot 'windows/sfx-config.txt'), $payload) {
                $sourceStream = [IO.File]::OpenRead($part)
                try { $sourceStream.CopyTo($stream) } finally { $sourceStream.Dispose() }
            }
        } finally {
            $stream.Dispose()
        }
        & $SevenZip t -t7z $stagedExe | Out-Host
        if ($LASTEXITCODE -ne 0) { throw 'Self-extracting EXE integrity check failed.' }
        $hash = (Get-FileHash -LiteralPath $stagedExe -Algorithm SHA256).Hash.ToLowerInvariant()
        $stagedChecksum = Join-Path $stage 'ArchiveCompress.exe.sha256'
        "$hash  ArchiveCompress.exe" | Set-Content -LiteralPath $stagedChecksum -Encoding ascii
        [IO.File]::Move($stagedExe, $artifact)
        [IO.File]::Move($stagedChecksum, "$artifact.sha256")
    } else {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $stagedArchive = Join-Path $stage 'ArchiveCompress.zip'
        [IO.Compression.ZipFile]::CreateFromDirectory($image, $stagedArchive, [IO.Compression.CompressionLevel]::Optimal, $true)
        [IO.File]::Move($stagedArchive, $artifact)
    }
    Write-Output $artifact
} finally {
    $resolvedStage = (Resolve-Path -LiteralPath $stage).Path
    $stageEntry = Get-Item -LiteralPath $resolvedStage -Force
    if ($resolvedStage -ne $stage -or $stageEntry.Parent.FullName -ne $output -or
        ($stageEntry.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Unexpected package staging path $resolvedStage."
    }
    Remove-Item -LiteralPath $resolvedStage -Recurse -Force
}
