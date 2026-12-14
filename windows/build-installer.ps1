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

# GoyDPI 1.3.0 compares the textual version exactly. Terminate the
# loader's padded FileVersion in place so the installer offsets stay intact.
$installer = Join-Path $directory 'GoyDPI-Windows-x64-Setup.exe'
$setupVersion = [Diagnostics.FileVersionInfo]::GetVersionInfo($installer).FileVersion
if ($setupVersion -cne $fileVersion) {
    if ($setupVersion.TrimEnd(' ') -cne $fileVersion) {
        throw "Unexpected installer version: '$setupVersion'."
    }
    if ((Get-AuthenticodeSignature -LiteralPath $installer).Status -ne 'NotSigned') {
        throw 'Normalize FileVersion before signing the installer.'
    }
    $bytes = [IO.File]::ReadAllBytes($installer)
    $latin1 = [Text.Encoding]::GetEncoding(28591)
    $key = [regex]::Escape($latin1.GetString([Text.Encoding]::Unicode.GetBytes("FileVersion" + [char]0)))
    $value = [regex]::Escape($latin1.GetString([Text.Encoding]::Unicode.GetBytes($fileVersion)))
    $fields = [regex]::Matches($latin1.GetString($bytes), $key + '(?:\x00\x00)?' + $value + '(?<padding>(?:\x20\x00)+)\x00\x00')
    if ($fields.Count -ne 1) { throw 'Expected one padded FileVersion field.' }
    $bytes[$fields[0].Groups['padding'].Index] = 0
    [IO.File]::WriteAllBytes($installer, $bytes)
    if ([Diagnostics.FileVersionInfo]::GetVersionInfo($installer).FileVersion -cne $fileVersion) {
        throw 'The installer is incompatible with the GoyDPI 1.3.0 updater.'
    }
}
