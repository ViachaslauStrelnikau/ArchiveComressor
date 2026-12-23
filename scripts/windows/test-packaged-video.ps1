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
$output = Join-Path $Work 'Результат видео 日本語'
$fixture = Join-Path $inputs 'Образец.mp4'
& $ffmpeg -v error -xerror -f lavfi -i 'testsrc2=size=320x240:rate=25' -frames:v 25 -c:v libx264 -preset ultrafast -qp 0 -threads 2 -pix_fmt yuv420p -an $fixture
if ($LASTEXITCODE -ne 0) { throw 'Could not create the video smoke test input.' }

$launcher = Join-Path $Image 'archive-compress.exe'
$result = & $launcher run --input $inputs --output $output --video-quality high --jobs 1 --format json | ConvertFrom-Json
if ($LASTEXITCODE -ne 0 -or $result.outcome -ne 'completed' -or $result.optimized -ne 1) {
    throw 'The packaged app did not publish an optimized video.'
}
$published = Join-Path $output 'Образец.mp4'
$codec = & $ffprobe -v error -select_streams v:0 -show_entries stream=codec_name -of 'default=noprint_wrappers=1:nokey=1' $published
if ($LASTEXITCODE -ne 0 -or $codec -ne 'hevc') { throw 'The packaged app did not publish HEVC.' }
