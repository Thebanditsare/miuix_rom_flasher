# Downloads the pinned upstream ROOT patch assets into META-INF\tools so the flasher can patch
# Magisk / KernelSU-LKM / FolkPatch / APatch images fully offline. Every file is checked against
# the SHA-256 recorded here; the same hashes are pinned in RootManagerSupport.mingw.kt, so a
# version bump must update both places.
#
# Usage (repo root):  powershell -ExecutionPolicy Bypass -File tools\fetch-root-assets.ps1 [-Force]

param([switch]$Force)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
Add-Type -AssemblyName System.IO.Compression.FileSystem

$repo = Split-Path -Parent $PSScriptRoot
$tools = Join-Path $repo 'META-INF\tools'
$work = Join-Path ([IO.Path]::GetTempPath()) "winflasher-root-assets"
New-Item -ItemType Directory -Force $work | Out-Null

function Get-Sha256([string]$path) { (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant() }

function Assert-Hash([string]$path, [string]$sha) {
    $actual = Get-Sha256 $path
    if ($actual -ne $sha) { throw "SHA-256 mismatch for $path`n expected $sha`n actual   $actual" }
}

# Downloads $url into the scratch dir (cached across runs) and verifies it.
function Get-Upstream([string]$url, [string]$sha) {
    $target = Join-Path $work ([IO.Path]::GetFileName($url))
    if ((Test-Path -LiteralPath $target) -and (Get-Sha256 $target) -eq $sha) { return $target }
    Write-Host "download $url"
    $part = "$target.part"
    Invoke-WebRequest -Uri $url -OutFile $part -UseBasicParsing -UserAgent 'Hanfy-ROM-Flasher'
    Assert-Hash $part $sha
    Move-Item -Force -LiteralPath $part -Destination $target
    return $target
}

function Install-File([string]$source, [string]$dest, [string]$sha) {
    New-Item -ItemType Directory -Force (Split-Path -Parent $dest) | Out-Null
    Copy-Item -Force -LiteralPath $source -Destination $dest
    Assert-Hash $dest $sha
    Write-Host "  ok $($dest.Substring($repo.Length + 1))"
}

function Test-Installed([string]$dest, [string]$sha) {
    -not $Force -and (Test-Path -LiteralPath $dest) -and (Get-Sha256 $dest) -eq $sha
}

function Install-Download([string]$url, [string]$dest, [string]$sha) {
    if (Test-Installed $dest $sha) { return }
    Install-File (Get-Upstream $url $sha) $dest $sha
}

function Install-ZipEntry([string]$archive, [string]$entry, [string]$dest, [string]$sha) {
    if (Test-Installed $dest $sha) { return }
    $tmp = Join-Path $work ([Guid]::NewGuid().ToString('N'))
    $zip = [IO.Compression.ZipFile]::OpenRead($archive)
    try {
        $item = $zip.GetEntry($entry)
        if (-not $item) { throw "$entry missing from $archive" }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($item, $tmp, $true)
    } finally { $zip.Dispose() }
    try { Install-File $tmp $dest $sha } finally { Remove-Item -Force -LiteralPath $tmp -ErrorAction SilentlyContinue }
}

# KernelSU-Next / ReSukiSU ship their arm64 ksuinit (and ReSukiSU its modules) only as
# rust-embed raw DEFLATE streams inside the daemon. Offsets match RootManagerSupport.mingw.kt.
function Install-Embedded([string]$daemon, [int]$offset, [int]$length, [string]$dest, [string]$sha) {
    if (Test-Installed $dest $sha) { return }
    $tmp = Join-Path $work ([Guid]::NewGuid().ToString('N'))
    $bytes = [IO.File]::ReadAllBytes($daemon)
    $source = [IO.MemoryStream]::new($bytes, $offset, $length, $false)
    $inflate = [IO.Compression.DeflateStream]::new($source, [IO.Compression.CompressionMode]::Decompress)
    try {
        $output = [IO.File]::Create($tmp)
        try { $inflate.CopyTo($output) } finally { $output.Dispose() }
    } finally { $inflate.Dispose(); $source.Dispose() }
    try { Install-File $tmp $dest $sha } finally { Remove-Item -Force -LiteralPath $tmp -ErrorAction SilentlyContinue }
}

# ---------------------------------------------------------------- Magisk
Write-Host '== Magisk'
Install-Download 'https://github.com/topjohnwu/Magisk/releases/download/v31.1/Magisk-v31.1.apk' `
    (Join-Path $tools 'magisk\Magisk-v31.1.apk') '89cefac0a318afa39fb3880c45c87b036c05bc1ebf02a7a715b7f8d7c26ac6e7'

# ---------------------------------------------------------------- KernelSU family
$kmis = 'android12-5.10', 'android13-5.10', 'android13-5.15', 'android14-5.15', 'android14-6.1', 'android15-6.6', 'android16-6.12', 'android17-6.18'

Write-Host '== KernelSU official v3.3.1'
$base = 'https://github.com/tiann/KernelSU/releases/download/v3.3.1'
$dir = Join-Path $tools 'kernelsu\kernelsu-official'
Install-Download "$base/ksuinit-aarch64" "$dir\ksuinit-aarch64" '365c66e5435a9ecdb3dbb23ceda2d9253568defeee3682af95220087094eff5d'
$hashes = @{
    'android12-5.10' = '11373ebe84e2ff1848b0e075f6ad325b96f298f19c45db5c180a48119e476256'
    'android13-5.10' = '0714eb724d0ad862e11f560f695aae18f09fd20bffe93129b17d976d253fa29d'
    'android13-5.15' = '70da6b2b93329441b81d18581671ff4e0580984630095bc155b295d07e9802fd'
    'android14-5.15' = 'aa0c03bc2e3f70697f66a34231f1ce593b6317dfa7b9850a3ce6fcdbf6b70c3b'
    'android14-6.1'  = '27d45be86a68e03aa9d8e103fe229c66245f5c3ddccd236e52272131ad156f0e'
    'android15-6.6'  = 'e57ce23de951be6b0dee5030f6724322fed126aa4af71828994437bfb0bb61ad'
    'android16-6.12' = '7e25d68419d08535d35e3630d9f0ff1a08e97a7026d36e878991eecb13554d9f'
    'android17-6.18' = 'd848bcbeb3f4daffeea4b2ad2d70aac8f79211ce9f15f200dd87c7b8d68ebe30'
}
foreach ($k in $kmis) { Install-Download "$base/lkm-aarch64-${k}_kernelsu.ko" "$dir\lkm-aarch64-${k}_kernelsu.ko" $hashes[$k] }

Write-Host '== KernelSU-Next v3.4.2'
$base = 'https://github.com/KernelSU-Next/KernelSU-Next/releases/download/v3.4.2'
$dir = Join-Path $tools 'kernelsu\kernelsu-next'
$initDest = "$dir\ksuinit-aarch64"
$initSha = 'bd7dbc13500819eca90356d6af03647a5ddf11d5a0d6d14c5818066cde0698b3'
if (-not (Test-Installed $initDest $initSha)) {
    $daemon = Get-Upstream "$base/ksud-aarch64-linux-android" '2771a2ae989b522b5d70f3288ad5a2f379488962d09c1fe11e13a745eba89362'
    Install-Embedded $daemon 0x3c0097 329046 $initDest $initSha
}
$hashes = @{
    'android12-5.10' = '9978f9f6b791d9cae8ccab204b4084bb5f5cda5e7641c01809429a93f046a970'
    'android13-5.10' = 'e29592cb7196869662df503b116e4efc48c92b0cdf8cb0dfe21e0567e59254c1'
    'android13-5.15' = 'd58d71d00e1ff49998a9c6d690fa2d8aa9567959ecff399a1b9ccc20199e68f0'
    'android14-5.15' = 'fac9464f54ebca4d1d7fd1ee3a4b8744bcb1965759dc1d7b68346ae9c85c9dd2'
    'android14-6.1'  = '961d2ef0e135a71d2620f10ebdc6932ff5b43069c5cf7da595fba5ab666c4b72'
    'android15-6.6'  = '8d610b3070d4aa6fb116008c2e2caf4e3972aa73744d9106dc257a50e9bda66d'
    'android16-6.12' = '67c5d9e9026c52ff4c9b2e681aa81d1884160282ecef71bfa72f53e7a8c211e7'
    'android17-6.18' = '71931508be33ae4a0c24e5d727299835bea5add595020adf8e19b87fd223f593'
}
foreach ($k in $kmis) { Install-Download "$base/aarch64_${k}_kernelsu.ko" "$dir\aarch64_${k}_kernelsu.ko" $hashes[$k] }

Write-Host '== SukiSU-Ultra v3.0.0'
$base = 'https://github.com/SukiSU-Ultra/SukiSU-Ultra/releases/download/v3.0.0'
$dir = Join-Path $tools 'kernelsu\sukisu-ultra'
Install-Download "$base/ksuinit-aarch64" "$dir\ksuinit-aarch64" '8ccf81d30ba553aae9c66e617e0440fbad3d1ad48c5f046c636566a448ea1763'
$hashes = @{
    'android12-5.10' = '3b669b23b8b826a30666189514fdcf9db8eb11e55453df3c2d9c29d788bca65b'
    'android13-5.10' = '44717e29957cff855f7e6a36cddfab5aad750f75ff208f3c7517a0c60d6ab3c8'
    'android13-5.15' = 'd28d9aef604af9d50a74aa04a8651bf46ed9b2d3ef78a4cddbf7b631a773bb3f'
    'android14-5.15' = '71714a9de7dc4de14d3a005c97ff79a3d7d91ff56bc69c305e63663dbe811dff'
    'android14-6.1'  = '73748b0b87a674b9384181c52bb38619e9298fee77ca77974b6df1e5f75d095f'
    'android15-6.6'  = 'e95d40f51d5a6aa59f5321a39e704240569c6bd167131a052678a4871984ec3e'
    'android16-6.12' = '9a9e9288c073a0336143b920356f4f8fce4b1615bd053034782bc99bb57929cb'
    'android17-6.18' = '823a82a7a40c46ef3ff19fa3ec58356af794a149399cece09c93ab0ae97d48a2'
}
foreach ($k in $kmis) { Install-Download "$base/lkm-aarch64-${k}_kernelsu.ko" "$dir\lkm-aarch64-${k}_kernelsu.ko" $hashes[$k] }

Write-Host '== ReSukiSU 4.2.0-rc3'
$base = 'https://github.com/cctv18/ReSukiSU_CI/releases/download/ReSukiSU_37180105212'
$dir = Join-Path $tools 'kernelsu\resukisu'
$ranges = @{
    'android12-5.10' = @(0x526a0, 125590, '6203d588d391c0f67597a23f08e1159fc8182957bd41b40ba901478462605b59')
    'android13-5.10' = @(0x2b30f9, 126670, '63ee35d368a2130f88bdeec766fcfa42d0ecbe60d3cd63c91940e638b2aebada')
    'android13-5.15' = @(0x71136, 138705, '8079886f390619705e24bf56ee33dd4ad59ed53d0cb515ae295775495a3847a8')
    'android14-5.15' = @(0x92f07, 171646, 'dc797c98705c099fdc4d786f6caed8e870b13e9ee47c273e9f6b41bd513868ca')
    'android14-6.1'  = @(0xbcd85, 142696, '41542511f64b6de46d196b6a5758ae2e2a5a0fcfdaae46c9a2240cdfa4ce1f76')
    'android15-6.6'  = @(0xdfaed, 122527, '36d66044b170f9ebdc9fee62b0be1d17b9ba6e982ba56a291cbeaddf595484fb')
    'android16-6.12' = @(0xfd98c, 142915, '18f5185e790e8a6c0b13b5ae99bf4cc2c06582cf868a654a8497c957f084c40b')
    'android17-6.18' = @(0x1207cf, 133613, '03f2b635cf918a3575cfb8482f6d290913414db0d054a58f810468bf2c3e6958')
}
$initDest = "$dir\ksuinit-aarch64"
$initSha = '733d9cc2cc0801042b59f63c1a277f00924fc856f8cfe45349ee881310d59814'
$pending = @($kmis | Where-Object { -not (Test-Installed "$dir\$($_)_kernelsu.ko" $ranges[$_][2]) })
if ($pending.Count -gt 0 -or -not (Test-Installed $initDest $initSha)) {
    $apk = Get-Upstream "$base/ReSukiSU_v4.2.0-rc3_35203-arm64-v8a-release.apk" '8c760adde1a256202e9b6e7c0523219f0b7af71c4f5306bd3b564875d8d70dad'
    $daemon = Join-Path $work 'resukisu-libksud.so'
    $zip = [IO.Compression.ZipFile]::OpenRead($apk)
    try { [IO.Compression.ZipFileExtensions]::ExtractToFile($zip.GetEntry('lib/arm64-v8a/libksud.so'), $daemon, $true) } finally { $zip.Dispose() }
    Assert-Hash $daemon 'd8af226c736bc39a41e728ce1e032e128cc9479457c0832b0f8a62e440426e92'
    Install-Embedded $daemon 0x24a516 333125 $initDest $initSha
    foreach ($k in $kmis) { Install-Embedded $daemon $ranges[$k][0] $ranges[$k][1] "$dir\${k}_kernelsu.ko" $ranges[$k][2] }
}

# ---------------------------------------------------------------- KernelPatch family
Write-Host '== KernelPatch kptools 0.13.9 (Windows)'
$dir = Join-Path $tools 'kernelpatch'
$kptools = @{
    'kptools.exe'  = 'b4ff25dd4d6bca1217e93f0fd93cae6aed8b41ab16002d03812f1ff5339d3a92'
    'msys-2.0.dll' = 'd5983eccf5ac3340bc35774f68e576ea1735eb01e7a7578d9bfb30e8b065a5e2'
    'msys-z.dll'   = '8b74060f4f22944933e0ef41023109d95e594d7678a4bd666da7e78bcc6a6a82'
}
if (@($kptools.Keys | Where-Object { -not (Test-Installed "$dir\$_" $kptools[$_]) }).Count -gt 0) {
    $archive = Get-Upstream 'https://github.com/bmax121/KernelPatch/releases/download/0.13.9/kptools-msys2-win.7z' '30cc725d2baceafdf5d2e02fc62865830668195d2d349421d3b53a7924e49ed0'
    $out = Join-Path $work 'kptools-win'
    Remove-Item -Recurse -Force -LiteralPath $out -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $out | Out-Null
    & tar.exe -xf $archive -C $out
    if ($LASTEXITCODE -ne 0) { throw "tar failed to extract $archive" }
    foreach ($name in $kptools.Keys) { Install-File (Join-Path $out "win\$name") "$dir\$name" $kptools[$name] }
}

Write-Host '== FolkPatch 115465 kpimg'
$apk = $null
$fpDest = "$dir\folkpatch\kpimg"
$fpSha = '7ff9508143c3c5b3a1ff6c0ae78bf142228c19c4fe09cf61df4bd2060c4d327b'
if (-not (Test-Installed $fpDest $fpSha)) {
    $apk = Get-Upstream 'https://github.com/LyraVoid/FolkPatch/releases/download/115465/FolkPatch_115465_c458d7e1_on_main-release.apk' '7e9ed128ba9617b6cb50498832d15733cb87df3023eab6b6919830307e7be259'
    Install-ZipEntry $apk 'assets/kpimg' $fpDest $fpSha
}

Write-Host '== APatch 11289 kpimg'
$apDest = "$dir\apatch\kpimg"
$apSha = 'efbe3bec7c6d552a1dbce45982ecd966c2866a1fe517dabeab05cd1caf70bef4'
if (-not (Test-Installed $apDest $apSha)) {
    $apk = Get-Upstream 'https://github.com/bmax121/APatch/releases/download/11289/APatch_11289_e5b8618_HEAD-release-signed.apk' '2e5804eaa4c7d90172fc0daedc313175935c13e7047eab09d7ce007cfde470b7'
    Install-ZipEntry $apk 'assets/kpimg' $apDest $apSha
}

Write-Host 'All ROOT patch assets are present and verified.'
