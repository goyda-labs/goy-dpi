$ErrorActionPreference = 'Stop'
$root = Resolve-Path (Join-Path $PSScriptRoot '../..')
$compiler = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319/csc.exe'
$out = Join-Path $root 'target/csharp-x64'
New-Item -ItemType Directory -Force -Path $out | Out-Null
Copy-Item (Join-Path $root 'target/release/goydpi_ffi.dll') $out -Force
Copy-Item (Join-Path $PSScriptRoot 'README.md') $out -Force
$assembly = Join-Path $out 'GoyDpi.Native.dll'
$smoke = Join-Path $out 'Smoke.exe'
& $compiler /nologo /target:library /platform:x64 /optimize+ /warnaserror+ "/out:$assembly" (Join-Path $PSScriptRoot 'GoyDpiCore.cs')
if ($LASTEXITCODE -ne 0) { throw 'Adapter compilation failed' }
& $compiler /nologo /platform:x64 /optimize+ /warnaserror+ "/reference:$assembly" "/out:$smoke" (Join-Path $root 'ffi/tests/Smoke.cs')
if ($LASTEXITCODE -ne 0) { throw 'Smoke test compilation failed' }
& $smoke
if ($LASTEXITCODE -ne 0) { throw 'C# ABI test failed' }
