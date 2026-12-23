[CmdletBinding()]
param(
    [Parameter(Mandatory)] [string] $Image,
    [Parameter(Mandatory)] [string] $Work
)

$ErrorActionPreference = 'Stop'
$tools = Join-Path $Image 'app/tools'
$ffmpeg = Join-Path $tools 'ffmpeg.exe'
$ffprobe = Join-Path $tools 'ffprobe.exe'
if (!(Test-Path -LiteralPath (Join-Path $tools 'licenses/ffmpeg/LICENSE.txt') -PathType Leaf)) {
    throw 'The packaged FFmpeg license is missing.'
}
$inputs = (New-Item -ItemType Directory -Path (Join-Path $Work 'Видео 日本語')).FullName
$fixture = Join-Path $inputs 'Образец.mp4'
& $ffmpeg -v error -xerror -f lavfi -i 'testsrc2=size=320x240:rate=25' -frames:v 25 -c:v libx264 -preset ultrafast -qp 0 -threads 2 -pix_fmt yuv420p -an $fixture
if ($LASTEXITCODE -ne 0) { throw 'Could not create the video smoke test input.' }

$launcher = Join-Path $Image 'archive-compress.exe'
$unsupported = Join-Path $inputs 'Некорректное видео.mp4'
[IO.File]::WriteAllText($unsupported, 'Invalid MP4 used to verify copy fallback.')
foreach ($profile in 'high', 'fast') {
    $output = Join-Path $Work "Результат видео 日本語 $profile"
    $result = & $launcher run --input $inputs --output $output --video-quality $profile --jobs 1 --format json | ConvertFrom-Json
    if ($LASTEXITCODE -ne 0 -or $result.outcome -ne 'completed' -or $result.optimized -ne 1 -or $result.copied -ne 1) {
        throw "The packaged app did not publish both results in $profile mode."
    }
    $published = Join-Path $output 'Образец.mp4'
    $codec = & $ffprobe -v error -select_streams v:0 -show_entries stream=codec_name -of 'default=noprint_wrappers=1:nokey=1' $published
    if ($LASTEXITCODE -ne 0 -or $codec -ne 'hevc') { throw "The packaged app did not publish HEVC in $profile mode." }
    if ((Get-Item -LiteralPath $published).Length -gt 0.85 * (Get-Item -LiteralPath $fixture).Length) {
        throw "The published video did not save at least 15% in $profile mode."
    }
    $copy = Join-Path $output 'Некорректное видео.mp4'
    if ((Get-FileHash -LiteralPath $copy).Hash -ne (Get-FileHash -LiteralPath $unsupported).Hash) {
        throw "Copy fallback changed the original bytes in $profile mode."
    }
    $reason = if ($profile -eq 'fast') { 'video_hevc_fast' } else { 'video_hevc_verified' }
    if (!(Import-Csv -LiteralPath $result.reportPath | Where-Object 'Причина' -eq $reason)) {
        throw "The report did not record the $profile video mode."
    }
}
