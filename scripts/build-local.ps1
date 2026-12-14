param([switch] $SkipTests)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

try {
    $project = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
    Set-Location -LiteralPath $project
    foreach ($command in @('gh', 'mvn.cmd')) {
        if (-not (Get-Command $command -ErrorAction SilentlyContinue)) {
            throw "$command was not found. Install GitHub CLI and Maven and add them to PATH."
        }
    }
    $sevenZip = Join-Path $env:ProgramFiles '7-Zip/7z.exe'
    if (-not (Test-Path -LiteralPath $sevenZip -PathType Leaf)) {
        $command = Get-Command '7z.exe' -ErrorAction SilentlyContinue
        if ($null -eq $command) { throw '7z.exe was not found. Install 7-Zip or add it to PATH.' }
        $sevenZip = $command.Source
    }

    # Keep jpackage paths short and cache verified downloads between builds.
    $buildRoot = Join-Path $env:LOCALAPPDATA 'ArchiveCompress/build'
    $cache = Join-Path $buildRoot 'downloads'
    $kit = & (Join-Path $PSScriptRoot 'windows/prepare-release.ps1') -Destination $buildRoot -DownloadCache $cache -SevenZip $sevenZip
    $env:JAVA_HOME = $kit.JavaHome

    $mavenArguments = @('--batch-mode', '--no-transfer-progress')
    if ($SkipTests) { $mavenArguments += '-DskipTests' }
    $mavenArguments += 'verify'
    & mvn.cmd @mavenArguments
    if ($LASTEXITCODE -ne 0) { throw 'Maven verify failed.' }

    $output = Join-Path $buildRoot ('output/build-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
    $packageArguments = @{
        Destination = $output
        JavaHome = $kit.JavaHome
        ToolsDirectory = $kit.ToolsDirectory
        SfxStub = $kit.SfxStub
        SevenZip = $sevenZip
    }
    if ($env:ARCHIVE_COMPRESS_VIDEO_KIT) { $packageArguments.VideoKit = $env:ARCHIVE_COMPRESS_VIDEO_KIT }
    $builtExe = & (Join-Path $PSScriptRoot 'package-windows.ps1') @packageArguments
    $exe = Join-Path $project 'ArchiveCompress.exe'
    $temporaryExe = Join-Path $project ('.ArchiveCompress-' + [Guid]::NewGuid().ToString('N') + '.tmp')
    $temporaryChecksum = "$temporaryExe.sha256"
    try {
        Copy-Item -LiteralPath $builtExe -Destination $temporaryExe
        Copy-Item -LiteralPath "$builtExe.sha256" -Destination $temporaryChecksum
        [IO.File]::Move($temporaryExe, $exe, $true)
        [IO.File]::Move($temporaryChecksum, "$exe.sha256", $true)
    } finally {
        if (Test-Path -LiteralPath $temporaryExe) { Remove-Item -LiteralPath $temporaryExe }
        if (Test-Path -LiteralPath $temporaryChecksum) { Remove-Item -LiteralPath $temporaryChecksum }
    }
    Write-Host ""
    Write-Host "Build completed: $exe"
    Write-Host "SHA-256 file: $exe.sha256"
} catch {
    Write-Error $_
    exit 1
}
