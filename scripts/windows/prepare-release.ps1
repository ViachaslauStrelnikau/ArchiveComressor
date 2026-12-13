[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string] $Destination,
    [Parameter(Mandatory)]
    [string] $SevenZip,
    [string] $DownloadCache
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$work = [IO.Directory]::CreateDirectory([IO.Path]::GetFullPath($Destination)).FullName
if (-not $DownloadCache) {
    $DownloadCache = Join-Path $work 'downloads'
}
$cache = [IO.Directory]::CreateDirectory([IO.Path]::GetFullPath($DownloadCache)).FullName

function Get-PinnedPackage([string] $Repository, [string] $Tag, [string] $Name, [string] $Sha256, [string] $CacheFolder) {
    $folder = $cache
    if ($CacheFolder) {
        $folder = [IO.Directory]::CreateDirectory((Join-Path $cache $CacheFolder)).FullName
    }
    $file = Join-Path $folder $Name
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) {
        $download = "$file.$([Guid]::NewGuid().ToString('N')).partial"
        try {
            & gh release download $Tag --repo $Repository --pattern $name --output $download
            if ($LASTEXITCODE -ne 0) { throw "Download failed for $name." }
            if ((Get-FileHash -LiteralPath $download -Algorithm SHA256).Hash -ne $Sha256) {
                throw "SHA-256 mismatch for $name."
            }
            [IO.File]::Move($download, $file)
        } finally {
            if (Test-Path -LiteralPath $download) { Remove-Item -LiteralPath $download }
        }
    }
    if ((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash -ne $Sha256) {
        throw "SHA-256 mismatch for $name."
    }
    $file
}

function Expand-ReleaseFiles([string] $Archive, [string] $Folder, [string[]] $Entries) {
    & $SevenZip x $Archive "-o$Folder" -y @Entries | Out-Host
    if ($LASTEXITCODE -ne 0) { throw "Extraction failed for $Archive." }
}

$jdk = Get-PinnedPackage 'adoptium/temurin25-binaries' 'jdk-25.0.5.1+2' 'OpenJDK25U-jdk_x64_windows_hotspot_25.0.5.1_2.zip' '849d380ab0a64d9098e7d3a2de28beb73841c3b255c8284f019ccd8748c5eb5b'
$sdk = Get-PinnedPackage 'ip7z/7zip' '26.06' 'lzma2606.7z' '1d9da340870b12712e9068be178a4436fbad785486b62aed6e2aa88ea1e3bb65'
$sevenZipPackage = Get-PinnedPackage 'ip7z/7zip' '25.01' '7z2501-x64.exe' '78afa2a1c773caf3cf7edf62f857d2a8a5da55fb0fff5da416074c0d28b2b55f'
$sevenZipSource = Get-PinnedPackage 'ip7z/7zip' '25.01' '7z2501-src.7z' '2aed39b8f1238464475e9de7dda169a5e873a1dc8bbf4f664b943eaba5620181'
$jpeg = Get-PinnedPackage 'libjpeg-turbo/libjpeg-turbo' '3.2.1' 'libjpeg-turbo-3.2.1-vc-x64.exe' '1f05bc3ed1585e6b12a8b0c24c8c5f07b1f6d90d01b4b709b331bedc9d6e5838'
$png = Get-PinnedPackage 'oxipng/oxipng' 'v10.2.1' 'oxipng-10.2.1-x86_64-pc-windows-msvc.zip' '7e940f83ee46874b73f53031f96a15834cb70b220af27391fb06fe7b4dd798e1'
$jpegli = Get-PinnedPackage 'libjxl/libjxl' 'v0.11.2' 'jxl-x64-windows-static.zip' '97dc815bdd99ba243d8502050357342cf649251a5df069f8c3daee6828cbe0ce' 'libjxl-0.11.2'
$metric = Get-PinnedPackage 'libjxl/libjxl' 'v0.13.0' 'jxl-x64-windows-static.zip' 'e394519c05ea9e5b83947f89b40afbf1ea7c631a608406c5de945a4c5bdcdcb7' 'libjxl-0.13.0'

$assets = Join-Path $work ('verified-' + [Guid]::NewGuid().ToString('N'))
$null = New-Item -ItemType Directory -Path $assets
$tools = Join-Path $assets 'tools'
$licenseRoot = Join-Path $tools 'licenses'
$sevenZipLicenses = Join-Path $licenseRoot '7-Zip'
$jpegLicenses = Join-Path $licenseRoot 'libjpeg-turbo'
$pngLicenses = Join-Path $licenseRoot 'Oxipng'
foreach ($directory in $sevenZipLicenses, $jpegLicenses, $pngLicenses) {
    $null = [IO.Directory]::CreateDirectory($directory)
}

Expand-ReleaseFiles $jdk (Join-Path $assets 'jdk') @()
Expand-ReleaseFiles $sdk (Join-Path $assets 'sdk') @('bin\7zSD.sfx')
Expand-ReleaseFiles $sevenZipPackage $tools @('7z.exe', '7z.dll')
Expand-ReleaseFiles $sevenZipPackage $sevenZipLicenses @('License.txt')
Expand-ReleaseFiles $sevenZipSource $sevenZipLicenses @('DOC\copying.txt')
Copy-Item -LiteralPath $sevenZipSource -Destination $sevenZipLicenses

$jpegFiles = Join-Path $assets 'jpeg'
Expand-ReleaseFiles $jpeg $jpegFiles @('bin\jpegtran.exe', 'bin\jpeg62.dll', 'doc\LICENSE.md', 'doc\README.ijg')
foreach ($file in 'jpegtran.exe', 'jpeg62.dll') {
    Copy-Item -LiteralPath (Join-Path $jpegFiles "bin/$file") -Destination $tools
}
foreach ($file in 'LICENSE.md', 'README.ijg') {
    Copy-Item -LiteralPath (Join-Path $jpegFiles "doc/$file") -Destination $jpegLicenses
}

$pngFolder = 'oxipng-10.2.1-x86_64-pc-windows-msvc'
$pngFiles = Join-Path $assets 'png'
Expand-ReleaseFiles $png $pngFiles @("$pngFolder\oxipng.exe", "$pngFolder\LICENSE.txt")
Copy-Item -LiteralPath (Join-Path $pngFiles "$pngFolder/oxipng.exe") -Destination $tools
Copy-Item -LiteralPath (Join-Path $pngFiles "$pngFolder/LICENSE.txt") -Destination $pngLicenses

$jpegliFiles = Join-Path $assets 'jpegli'
$metricFiles = Join-Path $assets 'ssimulacra2'
Expand-ReleaseFiles $jpegli $jpegliFiles @('bin\cjpegli.exe', 'bin\LICENSE.*')
Expand-ReleaseFiles $metric $metricFiles @('x64-windows-static\bin\ssimulacra2.exe', 'x64-windows-static\licenses\*')
Copy-Item -LiteralPath (Join-Path $jpegliFiles 'bin/cjpegli.exe') -Destination $tools
Copy-Item -LiteralPath (Join-Path $metricFiles 'x64-windows-static/bin/ssimulacra2.exe') -Destination $tools
foreach ($directory in @('Jpegli', 'SSIMULACRA2')) {
    $null = [IO.Directory]::CreateDirectory((Join-Path $licenseRoot $directory))
}
Copy-Item -Path (Join-Path $jpegliFiles 'bin/LICENSE.*') -Destination (Join-Path $licenseRoot 'Jpegli')
Copy-Item -Path (Join-Path $metricFiles 'x64-windows-static/licenses/*') -Destination (Join-Path $licenseRoot 'SSIMULACRA2')

@'
Source releases used for ArchiveCompress
Temurin 25.0.5.1+2: https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2
LZMA SDK 26.06: https://www.7-zip.org/sdk.html
7-Zip 25.01: https://github.com/ip7z/7zip/releases/tag/25.01
libjpeg-turbo 3.2.1: https://github.com/libjpeg-turbo/libjpeg-turbo/releases/tag/3.2.1
Oxipng 10.2.1: https://github.com/oxipng/oxipng/releases/tag/v10.2.1
Jpegli from libjxl 0.11.2: https://github.com/libjxl/libjxl/releases/tag/v0.11.2
SSIMULACRA2 from libjxl 0.13.0: https://github.com/libjxl/libjxl/releases/tag/v0.13.0
SQLite JDBC 3.55.0.0: https://github.com/xerial/sqlite-jdbc/releases/tag/3.55.0.0
'@ | Set-Content -LiteralPath (Join-Path $licenseRoot 'SOURCES.txt') -Encoding ascii

[pscustomobject] @{
    JavaHome = (Resolve-Path -LiteralPath (Join-Path $assets 'jdk/jdk-25.0.5.1+2')).Path
    SfxStub = (Resolve-Path -LiteralPath (Join-Path $assets 'sdk/bin/7zSD.sfx')).Path
    ToolsDirectory = $tools
}
