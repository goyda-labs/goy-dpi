#ifndef AppBinary
  #error AppBinary must point to a built GoyDPI executable.
#endif

[Setup]
AppId={{7F0527D4-CA13-49DD-A2A9-0A71D3B7A43F}
AppName=GoyDPI
AppVersion={#AppVersion}
AppPublisher=Goyda Labs
AppPublisherURL=https://github.com/goyda-labs/goy-dpi
VersionInfoVersion={#FileVersion}
DefaultDirName={autopf}\GoyDPI
DefaultGroupName=GoyDPI
DisableDirPage=yes
DisableProgramGroupPage=yes
UninstallDisplayIcon={app}\GoyDPI.exe
OutputBaseFilename=GoyDPI-Windows-x64-Setup
SetupIconFile={#AppIcon}
PrivilegesRequired=admin
ArchitecturesAllowed=x64os
ArchitecturesInstallIn64BitMode=x64os
MinVersion=10.0
WizardStyle=modern
Compression=lzma2
SolidCompression=yes
CloseApplications=yes
RestartApplications=no
CloseApplicationsFilter=GoyDPI.exe

[Languages]
Name: "russian"; MessagesFile: "compiler:Languages\Russian.isl"
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; Flags: unchecked

[Files]
Source: "{#AppBinary}"; DestDir: "{app}"; DestName: "GoyDPI.exe"; Flags: replacesameversion

[Icons]
Name: "{autoprograms}\GoyDPI"; Filename: "{app}\GoyDPI.exe"
Name: "{autodesktop}\GoyDPI"; Filename: "{app}\GoyDPI.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\GoyDPI.exe"; Description: "{cm:LaunchProgram,GoyDPI}"; Flags: nowait postinstall skipifsilent
Filename: "{app}\GoyDPI.exe"; Flags: nowait skipifnotsilent runascurrentuser; Check: IsAppUpdate

[UninstallDelete]
Type: files; Name: "{app}\updates\GoyDPI-Setup-*.exe"
Type: dirifempty; Name: "{app}\updates"

[UninstallRun]
Filename: "{app}\GoyDPI.exe"; Parameters: "--remove-startup-tasks"; RunOnceId: "GoyDPIStartupTasks"; Flags: runhidden

[Code]
function IsAppUpdate(): Boolean;
var
  I: Integer;
begin
  Result := False;
  for I := 1 to ParamCount do
    if CompareText(ParamStr(I), '/GOYDPIUPDATE') = 0 then
      Result := True;
end;

function InitializeSetup(): Boolean;
var
  Release: Cardinal;
begin
  Result := RegQueryDWordValue(HKLM32, 'SOFTWARE\Microsoft\NET Framework Setup\NDP\v4\Full', 'Release', Release)
    and (Release >= 528040);
  if not Result then
    MsgBox('GoyDPI requires .NET Framework 4.8 or later.', mbError, MB_OK);
end;
