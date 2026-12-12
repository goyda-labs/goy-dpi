param(
    [string]$AppBinary = (Join-Path $PSScriptRoot 'dist\GoyDPI.exe'),
    [string]$OutputDirectory = (Join-Path $PSScriptRoot 'dist'),
    [string]$InnoSetupCompiler
)

$ErrorActionPreference = 'Stop'
$binary = (Resolve-Path -LiteralPath $AppBinary).Path
$icon = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot 'dist\app.ico')).Path
$fileVersion = (Get-Item -LiteralPath $binary).VersionInfo.FileVersion
$appVersion = ([version]$fileVersion).ToString(3)

if (!$InnoSetupCompiler) {
    $command = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    if ($command) { $InnoSetupCompiler = $command.Source }
    else {
        $InnoSetupCompiler = @(
            (Join-Path $env:LOCALAPPDATA 'Programs\Inno Setup 6\ISCC.exe'),
            (Join-Path ${env:ProgramFiles(x86)} 'Inno Setup 6\ISCC.exe'),
            (Join-Path $env:ProgramFiles 'Inno Setup 6\ISCC.exe')
        ) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    }
}
if (!$InnoSetupCompiler) { throw 'Inno Setup 6 is required. Set -InnoSetupCompiler to ISCC.exe.' }

$directory = (New-Item -ItemType Directory -Force $OutputDirectory).FullName
$script = Join-Path $PSScriptRoot 'GoyDPI.iss'
& $InnoSetupCompiler "/DAppBinary=$binary" "/DAppIcon=$icon" "/DAppVersion=$appVersion" "/DFileVersion=$fileVersion" "/O$directory" $script
if ($LASTEXITCODE) { throw "Inno Setup compilation failed ($LASTEXITCODE)." }
