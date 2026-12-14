[CmdletBinding()]
param(
    [Parameter(Mandatory)]
    [string] $SourceDirectory,
    [Parameter(Mandatory)]
    [string] $NdkDirectory
)

$ErrorActionPreference = 'Stop'
$source = (Resolve-Path -LiteralPath $SourceDirectory).Path
$revision = & git -C $source rev-parse HEAD
if ($LASTEXITCODE -ne 0 -or $revision -ne '7efde1b1296eaaa187b70e951894dde17527489c') {
    throw 'Use the hufrea/byedpi v0.17.3 source checkout.'
}
if (& git -C $source status --porcelain --untracked-files=no) {
    throw 'The ByeDPI checkout contains local changes.'
}

$compiler = Join-Path $NdkDirectory 'toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe'
$sources = 'main.c', 'packets.c', 'conev.c', 'proxy.c', 'desync.c', 'mpool.c', 'extend.c' |
    ForEach-Object { Join-Path $source $_ }
$targets = [ordered] @{
    'armeabi-v7a' = 'armv7a-linux-androideabi28'
    'arm64-v8a' = 'aarch64-linux-android28'
    'x86' = 'i686-linux-android28'
    'x86_64' = 'x86_64-linux-android28'
}
$flags = '-D_DEFAULT_SOURCE', '-std=c99', '-O2', '-fPIE', '-pie',
    '-Wl,-z,max-page-size=16384', '-Wl,--strip-all'
$buildDirectory = Join-Path $PSScriptRoot 'app/build/byedpi'
$null = New-Item -ItemType Directory -Path $buildDirectory -Force

foreach ($abi in $targets.Keys) {
    $output = Join-Path $buildDirectory "ciadpi-$abi"
    & $compiler "--target=$($targets[$abi])" @flags @sources -o $output
    if ($LASTEXITCODE -ne 0) { throw "Could not build ByeDPI for $abi." }
}

foreach ($abi in $targets.Keys) {
    $destination = Join-Path $PSScriptRoot "app/src/main/jniLibs/$abi/libciadpi_exec.so"
    Copy-Item -LiteralPath (Join-Path $buildDirectory "ciadpi-$abi") -Destination $destination
}
