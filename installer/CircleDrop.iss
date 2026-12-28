; CircleDrop Windows per-user installer (Inno Setup 6)
; Builds CircleDrop-Setup-1.0.0.exe containing ONLY CircleDrop.exe (no config,
; certificates, keystore, design files, or user data).

#define MyAppName "CircleDrop"
#define MyAppVersion "1.0.0"
#define MyAppPublisher "harinxrn"
#define MyAppExeName "CircleDrop.exe"

[Setup]
AppId={{8F3B6D1A-5C2E-4A91-B7D4-3E8A9C1F2045}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} {#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={localappdata}\Programs\{#MyAppName}
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
UsePreviousAppDir=yes
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
ArchitecturesInstallIn64BitMode=x64compatible
OutputDir=..\dist\windows
OutputBaseFilename=CircleDrop-Setup-{#MyAppVersion}
SetupIconFile=..\assets\circledrop.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
CloseApplications=yes
CloseApplicationsFilter={#MyAppExeName}
UsePreviousTasks=yes
RestartApplications=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "startup"; Description: "Start CircleDrop with Windows"; GroupDescription: "Startup:"

[Files]
Source: "..\dist\windows\{#MyAppExeName}"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\{#MyAppName}"; Filename: "{app}\{#MyAppExeName}"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueType: string; ValueName: "CircleDrop"; ValueData: """{app}\{#MyAppExeName}"""; Flags: uninsdeletevalue; Tasks: startup

[UninstallDelete]
; Remove Explorer context menu and startup entries created by the app or installer.
; Never delete user config (%APPDATA%\CircleDrop), legacy config, certificates,
; History, or received files in Downloads.

[Run]
Filename: "{app}\{#MyAppExeName}"; Description: "Launch CircleDrop"; Flags: nowait postinstall skipifsilent

[Code]
const
  TRAY_WINDOW_CLASS = 'DropIT_TrayWindowClass';
  SINGLE_INSTANCE_MUTEX = 'Local\CircleDrop_SingleInstance_v1';
  WM_CLOSE_MSG = $0010;
  UNINSTALL_KEY = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\{8F3B6D1A-5C2E-4A91-B7D4-3E8A9C1F2045}_is1';
  RUN_KEY = 'Software\Microsoft\Windows\CurrentVersion\Run';

function PostMessageW(hWnd: HWND; Msg: UINT; wParam: Longint; lParam: Longint): BOOL;
  external 'PostMessageW@user32.dll stdcall';

function IsCircleDropRunning(): Boolean;
begin
  Result := CheckForMutexes(SINGLE_INSTANCE_MUTEX) or (FindWindowByClassName(TRAY_WINDOW_CLASS) <> 0);
end;

function RequestGracefulClose(ActionLabel: String; Silent: Boolean): Boolean;
var
  Hwnd: HWND;
  Retries: Integer;
  PromptRes: Integer;
begin
  Result := True;
  if not IsCircleDropRunning() then
    Exit;

  if not Silent then
  begin
    PromptRes := MsgBox(
      'CircleDrop is currently running.' + #13#10 + #13#10 +
      'Click OK to close CircleDrop gracefully and continue ' + ActionLabel + ', or Cancel to abort.',
      mbConfirmation,
      MB_OKCANCEL
    );
    if PromptRes <> IDOK then
    begin
      Result := False;
      Exit;
    end;
  end;

  Hwnd := FindWindowByClassName(TRAY_WINDOW_CLASS);
  if Hwnd <> 0 then
    PostMessageW(Hwnd, WM_CLOSE_MSG, 0, 0);

  Retries := 0;
  while IsCircleDropRunning() and (Retries < 50) do
  begin
    Sleep(100);
    Retries := Retries + 1;
  end;

  if IsCircleDropRunning() then
  begin
    if not Silent then
      MsgBox(
        'CircleDrop did not close in time. Please quit CircleDrop from the system tray icon and try again.',
        mbError,
        MB_OK
      );
    Result := False;
  end;
end;

function IsUpgradeInstall(): Boolean;
begin
  Result := RegValueExists(HKCU, UNINSTALL_KEY, 'UninstallString');
end;

procedure CurPageChanged(CurPageID: Integer);
var
  Idx: Integer;
begin
  // On upgrade, do not silently re-enable Start with Windows if the user turned it off
  // either in the app (deleting Run\CircleDrop) or during a previous install.
  if (CurPageID = wpSelectTasks) and IsUpgradeInstall() then
  begin
    if not RegValueExists(HKCU, RUN_KEY, 'CircleDrop') then
    begin
      Idx := WizardForm.TasksList.Items.IndexOf('Start CircleDrop with Windows');
      if Idx >= 0 then
        WizardForm.TasksList.Checked[Idx] := False;
    end;
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  Result := '';
  if not RequestGracefulClose('installing CircleDrop', WizardSilent) then
    Result := 'CircleDrop is still running. Close it from the system tray icon and try again.';
end;

function InitializeUninstall(): Boolean;
begin
  Result := RequestGracefulClose('uninstalling CircleDrop', UninstallSilent);
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usPostUninstall then
  begin
    RegDeleteKeyIncludingSubkeys(HKCU, 'Software\Classes\*\shell\CircleDropSend');
    RegDeleteKeyIncludingSubkeys(HKCU, 'Software\Classes\*\shell\DropITSend');
    RegDeleteValue(HKCU, RUN_KEY, 'CircleDrop');
    if not UninstallSilent then
    begin
      MsgBox(
        'CircleDrop has been uninstalled.' + #13#10 + #13#10 +
        'Your settings, paired devices, certificates, History, and received files in Downloads were kept.',
        mbInformation,
        MB_OK
      );
    end;
  end;
end;
