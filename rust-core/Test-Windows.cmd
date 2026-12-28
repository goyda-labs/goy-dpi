@echo off
setlocal
cd /d "%~dp0" || exit /b 1
title GoyDPI Core - Windows network check
echo WinDivert loopback test and HTTPS comparison
echo example.org / www.youtube.com / discord.com
echo Four rounds. Reports stay in this folder. WinDivert64.sys will be loaded if needed after UAC approval.
if not exist ".\goydpi-core.exe" (
  echo Extract the entire ZIP before starting this test.
  pause
  exit /b 1
)
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -Command "$ErrorActionPreference='Stop'; $dir=(Get-Location).Path; $hashes=@{'goydpi-core.exe'='@EXE_SHA256@';'WinDivert.dll'='c1e060ee19444a259b2162f8af0f3fe8c4428a1c6f694dce20de194ac8d7d9a2';'WinDivert64.sys'='8da085332782708d8767bcace5327a6ec7283c17cfb85e40b03cd2323a90ddc2'}; foreach($name in $hashes.Keys) { if ((Get-FileHash -LiteralPath (Join-Path $dir $name) -Algorithm SHA256).Hash -ne $hashes[$name]) { throw ('Wrong file: '+$name) } }; $before=@(Get-ChildItem -File -Filter 'comparison-*.csv').Name; $p=Start-Process -FilePath (Join-Path $dir 'goydpi-core.exe') -WorkingDirectory $dir -Verb RunAs -ArgumentList 'compare --install-driver' -Wait -PassThru; $file=Get-ChildItem -File -Filter 'comparison-*.csv' | Where-Object { $before -notcontains $_.Name } | Sort-Object LastWriteTime -Descending | Select-Object -First 1; if ($file) { Write-Host ('Report: '+$file.Name); Import-Csv -LiteralPath $file.FullName | Format-Table -AutoSize; Get-Content -LiteralPath ([IO.Path]::ChangeExtension($file.FullName,'.txt')) }; exit $p.ExitCode"
set "result=%errorlevel%"
if not "%result%"=="0" echo Incomplete test. Check the report, UAC, Windows curl and driver loading errors.
pause
exit /b %result%
