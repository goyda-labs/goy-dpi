@echo off
setlocal
cd /d "%~dp0" || exit /b 1
title GoyDPI Core - Windows network check
echo WinDivert loopback test and HTTPS comparison
echo example.org / www.youtube.com / discord.com
echo Four rounds. Reports stay in this folder. No driver installation.
if not exist ".\goydpi-core.exe" (
  echo Extract the entire ZIP before starting this test.
  pause
  exit /b 1
)
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -Command "$ErrorActionPreference='Stop'; $dir=(Get-Location).Path; $before=@(Get-ChildItem -File -Filter 'comparison-*.csv').Name; $p=Start-Process -FilePath (Join-Path $dir 'goydpi-core.exe') -WorkingDirectory $dir -Verb RunAs -ArgumentList 'compare' -Wait -PassThru; $file=Get-ChildItem -File -Filter 'comparison-*.csv' | Where-Object { $before -notcontains $_.Name } | Sort-Object LastWriteTime -Descending | Select-Object -First 1; if ($file) { Write-Host ('Report: '+$file.Name); Import-Csv -LiteralPath $file.FullName | Format-Table -AutoSize; Get-Content -LiteralPath ([IO.Path]::ChangeExtension($file.FullName,'.txt')) }; exit $p.ExitCode"
set "result=%errorlevel%"
if not "%result%"=="0" echo Incomplete test. Check UAC, Windows curl and the installed WinDivert 2.2 driver.
pause
exit /b %result%
