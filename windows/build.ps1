# Builds the x64 widget and embeds its native WARP application controller.
param(
    [string]$ZapretSource = 'D:\zapret-discord-youtube-1.10.4',
    [string]$OutputName = 'ZapretWidget.exe',
    [string]$Zapret2Archive
)
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$src = Join-Path $here 'src'
$fw = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319"
$wpf = Join-Path $fw 'WPF'
$ico = Join-Path $src 'app.ico'

Add-Type -AssemblyName System.Drawing
$sizes = 16, 24, 32, 48, 256
$images = foreach ($s in $sizes) {
    $bmp = New-Object Drawing.Bitmap $s, $s
    $g = [Drawing.Graphics]::FromImage($bmp)
    $g.SmoothingMode = 'AntiAlias'
    $r = [single]($s * 0.22)
    $d = $r * 2
    $m = [single]($s - 1)
    $path = New-Object Drawing.Drawing2D.GraphicsPath
    $path.AddArc(0, 0, $d, $d, 180, 90)
    $path.AddArc($m - $d, 0, $d, $d, 270, 90)
    $path.AddArc($m - $d, $m - $d, $d, $d, 0, 90)
    $path.AddArc(0, $m - $d, $d, $d, 90, 90)
    $path.CloseFigure()
    $bg = New-Object Drawing.SolidBrush ([Drawing.Color]::FromArgb(76, 194, 255))
    $g.FillPath($bg, $path)
    $bolt = @(
        (New-Object Drawing.PointF ($s * 0.57), ($s * 0.12)),
        (New-Object Drawing.PointF ($s * 0.26), ($s * 0.56)),
        (New-Object Drawing.PointF ($s * 0.47), ($s * 0.56)),
        (New-Object Drawing.PointF ($s * 0.41), ($s * 0.88)),
        (New-Object Drawing.PointF ($s * 0.74), ($s * 0.42)),
        (New-Object Drawing.PointF ($s * 0.53), ($s * 0.42))
    )
    $fg = New-Object Drawing.SolidBrush ([Drawing.Color]::FromArgb(6, 32, 46))
    $g.FillPolygon($fg, [Drawing.PointF[]]$bolt)
    $g.Dispose()
    $ms = New-Object IO.MemoryStream
    $bmp.Save($ms, [Drawing.Imaging.ImageFormat]::Png)
    $bmp.Dispose()
    , $ms.ToArray()
}
$out = New-Object IO.MemoryStream
$w = New-Object IO.BinaryWriter $out
$w.Write([uint16]0); $w.Write([uint16]1); $w.Write([uint16]$sizes.Count)
$offset = 6 + 16 * $sizes.Count
for ($i = 0; $i -lt $sizes.Count; $i++) {
    $sz = $sizes[$i]; if ($sz -ge 256) { $sz = 0 }
    $w.Write([byte]$sz); $w.Write([byte]$sz); $w.Write([byte]0); $w.Write([byte]0)
    $w.Write([uint16]1); $w.Write([uint16]32)
    $w.Write([uint32]$images[$i].Length); $w.Write([uint32]$offset)
    $offset += $images[$i].Length
}
foreach ($img in $images) { $w.Write([byte[]]$img) }
[IO.File]::WriteAllBytes($ico, $out.ToArray())

$refs = @(
    "$wpf\PresentationCore.dll", "$wpf\PresentationFramework.dll", "$wpf\WindowsBase.dll", "$fw\System.Xaml.dll",
    "$fw\System.dll", "$fw\System.Core.dll", "$fw\System.Management.dll", "$fw\System.ServiceProcess.dll",
    "$fw\System.Web.Extensions.dll", "$fw\System.IO.Compression.dll", "$fw\System.IO.Compression.FileSystem.dll",
    "$fw\System.Windows.Forms.dll", "$fw\System.Drawing.dll"
) | ForEach-Object { "/r:`"$_`"" }

# Pack zapret into the exe, leaving out personal lists, test results and its own update popup.
Add-Type -AssemblyName System.IO.Compression, System.IO.Compression.FileSystem
if (-not (Test-Path -LiteralPath (Join-Path $ZapretSource 'bin\winws.exe'))) { throw "zapret not found: $ZapretSource" }
$payload = Join-Path $src 'payload.zip'
Remove-Item -LiteralPath $payload -Force -ErrorAction SilentlyContinue
$skip = '^utils\\test results\\|^utils\\check_updates\.enabled$|^utils\\game_filter\.enabled$|^lists\\[^\\]*-user\.txt$|\.backup$'
$zip = [IO.Compression.ZipFile]::Open($payload, 'Create')
try {
    Get-ChildItem -LiteralPath $ZapretSource -Recurse -File | ForEach-Object {
        $rel = $_.FullName.Substring($ZapretSource.TrimEnd('\').Length + 1)
        if ($rel -notmatch $skip) {
            [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, ($rel -replace '\\', '/'), 'Optimal')
        }
    }
} finally { $zip.Dispose() }

$dist = Join-Path $here 'dist'
New-Item -ItemType Directory -Force -Path $dist | Out-Null
$exe = Join-Path $dist $OutputName
# Package the pinned upstream binaries and translate the two upstream example launchers
# to argument files consumed directly by the elevated helper.
$zapret2Hash = '5F989851C057A682CBE8AE893A8D1F32CC9B3FAF3A5D45F2E308D1F885DEA5FB'
if (-not $Zapret2Archive) {
    $Zapret2Archive = Join-Path $dist 'zapret-win-bundle-4840909.zip'
    if (-not (Test-Path -LiteralPath $Zapret2Archive)) {
        Invoke-WebRequest -UseBasicParsing -Uri 'https://codeload.github.com/bol-van/zapret-win-bundle/zip/4840909' -OutFile $Zapret2Archive
    }
}
if ((Get-FileHash -LiteralPath $Zapret2Archive -Algorithm SHA256).Hash -ne $zapret2Hash) {
    throw 'zapret2 upstream archive checksum mismatch.'
}
$zapret2Payload = Join-Path $dist 'zapret2-runtime.zip'
if (Test-Path -LiteralPath $zapret2Payload) { Remove-Item -LiteralPath $zapret2Payload }
$upstream = [IO.Compression.ZipFile]::OpenRead($Zapret2Archive)
$zip2 = [IO.Compression.ZipFile]::Open($zapret2Payload, 'Create')
try {
    $prefix = 'zapret-win-bundle-4840909/zapret-winws/'
    foreach ($entry in $upstream.Entries) {
        if (-not $entry.FullName.StartsWith($prefix) -or -not $entry.Name) { continue }
        $relative = $entry.FullName.Substring($prefix.Length)
        if ($relative -notmatch '^(winws2\.exe|cygwin1\.dll|WinDivert\.dll|WinDivert64\.sys)$|^(lua|files|windivert\.filter)/') { continue }
        $source = $entry.Open()
        $dest = $zip2.CreateEntry($relative, 'Optimal').Open()
        try { $source.CopyTo($dest) } finally { $dest.Dispose(); $source.Dispose() }
    }
    $presets = [ordered]@{
        'zapret2 (TCP + UDP)' = 'preset2_example.cmd'
        'zapret2 (WireGuard)' = 'preset2_wireguard.cmd'
    }
    foreach ($name in $presets.Keys) {
        $reader = New-Object IO.StreamReader($upstream.GetEntry($prefix + $presets[$name]).Open())
        try { $launcher = $reader.ReadToEnd() } finally { $reader.Dispose() }
        $argsMatch = [regex]::Match($launcher, '(?s)^start "[^"]+" /min "%~dp0winws2\.exe"\s*\^\r?\n(.+)$')
        if (-not $argsMatch.Success) { throw "Unsupported zapret2 upstream preset: $name" }
        $arguments = ($argsMatch.Groups[1].Value -replace '\^[ \t]*\r?\n\s*', ' ').Replace('%~dp0', '').Trim()
        $writer = New-Object IO.StreamWriter($zip2.CreateEntry("strategies/$name.args").Open())
        try { $writer.WriteLine($arguments) } finally { $writer.Dispose() }
        if ($name -eq 'zapret2 (TCP + UDP)') {
            # Keep the upstream HTTP/TLS profiles and remove UDP-related interception.
            $tcp = [regex]::Replace($arguments, '\s+--new\s+--filter-udp=.*$', '')
            if ($tcp -eq $arguments) { throw 'The upstream preset no longer has the expected TCP/UDP sections.' }
            $tcp = [regex]::Replace($tcp, '\s+--(?:blob|wf-raw-part)=\S+', '')
            $writer = New-Object IO.StreamWriter($zip2.CreateEntry('strategies/zapret2 (TCP only).args').Open())
            try { $writer.WriteLine($tcp) } finally { $writer.Dispose() }
        }
    }
} finally { $zip2.Dispose(); $upstream.Dispose() }

$vcvars = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat'
if (-not (Test-Path -LiteralPath $vcvars)) { throw 'MSVC x64 Build Tools are required to build the WARP controller.' }
$controller = Join-Path $dist 'ZapretWarpApps.exe'
$obj = Join-Path $dist 'ZapretWarpApps.obj'
cmd.exe /d /c "call `"$vcvars`" >nul && cl.exe /nologo /EHsc /O2 /MT /Fo`"$obj`" /Fe`"$controller`" `"$src\SplitTunnelVm.cpp`" /link advapi32.lib"
if ($LASTEXITCODE -ne 0) { throw "WARP controller build failed with code $LASTEXITCODE" }
Remove-Item -LiteralPath $obj
$cscArgs = @('/nologo', '/target:winexe', '/optimize+', '/platform:x64', '/codepage:65001', '/warn:3',
    "/out:`"$exe`"", "/win32icon:`"$ico`"", "/win32manifest:`"$src\app.manifest`"",
    "/resource:`"$src\Main.xaml`",ZapretWidget.Main.xaml", "/resource:`"$payload`",ZapretWidget.Payload.zip") + $refs + @("`"$src\Core.cs`"", "`"$src\Lists.cs`"", "`"$src\Widget.cs`"", "`"$src\ListsPage.cs`"", "`"$src\Telegram.cs`"", "`"$src\TgBridge.cs`"", "`"$src\TelegramCard.cs`"", "`"$src\Warp.cs`"")
$driver = Join-Path $dist 'route-test\WarpSplitVm.zip'
$driverFile = Join-Path $dist 'mullvad-split-tunnel.sys'
$driverZip = [IO.Compression.ZipFile]::OpenRead($driver)
try {
    [IO.Compression.ZipFileExtensions]::ExtractToFile($driverZip.GetEntry('mullvad-split-tunnel.sys'), $driverFile, $true)
} finally { $driverZip.Dispose() }
if ((Get-FileHash -LiteralPath $driverFile -Algorithm SHA256).Hash -ne '10CF25BBCFE51FD663A1FEC88A98E9B858F3A579589BB2EC496B66E4FDD1B201') {
    throw 'Mullvad driver checksum mismatch.'
}
$cscArgs += "/resource:`"$zapret2Payload`",ZapretWidget.Zapret2.zip"
$cscArgs += '/define:WIDGET', "/resource:`"$driverFile`",ZapretWidget.WarpApps.sys",
    "/resource:`"$controller`",ZapretWidget.WarpApps.exe", "`"$src\WarpApps.cs`"", "`"$src\SplitVmSetup.cs`""
$rsp = Join-Path $env:TEMP 'zapretwidget-build.rsp'
$relay = Join-Path $dist 'ZapretTelegramRelay.exe'
$relaySources = @('Telegram.cs', 'TgBridge.cs', 'TelegramRelayProcess.cs') | ForEach-Object { "`"$src\$_`"" }
$relayArgs = @('/nologo', '/target:exe', '/optimize+', '/platform:x64', '/codepage:65001', '/warn:3',
    '/define:TELEGRAM_WORKER', "/out:`"$relay`"") + $relaySources
[IO.File]::WriteAllLines($rsp, [string[]]$relayArgs, (New-Object Text.UTF8Encoding($false)))
& "$fw\csc.exe" "@$rsp"
if ($LASTEXITCODE -ne 0) { throw 'Telegram relay build failed.' }
$dnsProxy = Join-Path $src 'dnsproxy-windows-amd64-v0.86.0.zip'
if ((Get-FileHash -LiteralPath $dnsProxy).Hash -ne 'DEDC186DDD4B96BF92474F91D972F67DA0824E0141D09E3102FD96DB9F8A0DBC') {
    throw 'AdGuard dnsproxy checksum mismatch.'
}
$cscArgs += "/resource:`"$dnsProxy`",ZapretWidget.DnsProxy.zip", "`"$src\ServiceDnsProxy.cs`""
$dnsCatalog = Join-Path $src 'dns-catalog.tsv'
$cscArgs += "/resource:`"$dnsCatalog`",ZapretWidget.DnsCatalog.tsv"
$cscArgs += "`"$src\WarpQuic.cs`"", "`"$src\WarpRouteInfo.cs`"", "`"$src\GeoHideDns.cs`"", "`"$src\DnsBenchmark.cs`"",
    "/resource:`"$src\dbip-country-lite-2026-11.csv.gz`",ZapretWidget.GeoIp.csv.gz", 
    "/resource:`"$src\tachyon-snapshot.zip`",ZapretWidget.Tachyon.zip",
    "/resource:`"$src\amneziawg-amd64-3.1.0.msi`",ZapretWidget.AmneziaWG.msi"
$cscArgs += "/resource:`"$relay`",ZapretWidget.TelegramRelay.exe", "`"$src\TelegramRelayProcess.cs`"",
    "`"$src\TachyonBlock.cs`"", "/r:`"$fw\Microsoft.CSharp.dll`""
[IO.File]::WriteAllLines($rsp, [string[]]$cscArgs, (New-Object Text.UTF8Encoding($false)))
& "$fw\csc.exe" "@$rsp"
$code = $LASTEXITCODE
Remove-Item -LiteralPath $rsp -Force -ErrorAction SilentlyContinue
if ($code -ne 0) { throw "Build failed with code $code" }
"Built: $exe ($([math]::Round((Get-Item -LiteralPath $exe).Length / 1KB)) KB)"
