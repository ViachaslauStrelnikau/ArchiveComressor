[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $Destination,
    [Parameter(Mandatory)] [string] $SevenZip,
    [Parameter(Mandatory)] [uri] $KitUrl,
    [Parameter(Mandatory)] [ValidatePattern('^[0-9a-fA-F]{64}$')] [string] $KitSha256
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
if (-not $KitUrl.IsAbsoluteUri -or $KitUrl.Scheme -ne 'https') {
    throw 'The FFmpeg release kit URL must use HTTPS.'
}
$work = [IO.Directory]::CreateDirectory([IO.Path]::GetFullPath($Destination)).FullName
$archive = Join-Path $work 'ffmpeg-release-kit.zip'
Invoke-WebRequest -Uri $KitUrl -OutFile $archive -MaximumRedirection 5 -AllowInsecureRedirect:$false
if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash -ne $KitSha256) {
    throw 'SHA-256 mismatch for the FFmpeg release kit.'
}

$kit = Join-Path $work ('ffmpeg-' + [Guid]::NewGuid().ToString('N'))
& $SevenZip x $archive "-o$kit" -y 'bin\*' 'LICENSE.txt' 'ffmpeg-source.zip' | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'Extraction failed for the FFmpeg release kit.' }
foreach ($relative in 'bin/ffmpeg.exe', 'bin/ffprobe.exe', 'LICENSE.txt', 'ffmpeg-source.zip') {
    $item = Get-Item -LiteralPath (Join-Path $kit $relative)
    if ($item.PSIsContainer -or $item.Length -eq 0) { throw "Invalid FFmpeg release kit entry $relative." }
}
$source = Join-Path $kit 'ffmpeg-source.zip'
& $SevenZip t -tzip $source | Out-Host
if ($LASTEXITCODE -ne 0) { throw 'The FFmpeg corresponding source ZIP failed its archive check.' }

[pscustomobject] @{ VideoKit = $kit; SourceArchive = $source }
