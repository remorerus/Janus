#define MyAppVersion "1.1.1"
[Setup]
AppId={{E14F2A89-DB7A-4A8B-8F44-2D5D8A2E1B31}
AppName=RE:Vision Windows Agent
AppVersion={#MyAppVersion}
AppPublisher=RE:Vision
DefaultDirName={autopf}\REVision Windows Agent
DisableDirPage=yes
DisableProgramGroupPage=yes
PrivilegesRequired=admin
ArchitecturesAllowed=x64
ArchitecturesInstallIn64BitMode=x64
Uninstallable=no
OutputDir=..\artifacts
OutputBaseFilename=RE-Vision-Windows-Agent-vNext-Setup-win-x64
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
CloseApplications=no
RestartApplications=no
SetupLogging=yes

[Files]
; Stage the payload and diagnostic manifest in TEMP. The live EXE is replaced only after the service is stopped.
Source: "..\publish\Revision.WindowsAgent.exe"; DestDir: "{tmp}"; Flags: ignoreversion
Source: "..\publish\VERSION"; DestDir: "{tmp}"; Flags: ignoreversion
Source: "Install-VNext.ps1"; DestDir: "{tmp}"; Flags: ignoreversion
Source: "Run-Install-VNext.ps1"; DestDir: "{tmp}"; Flags: ignoreversion

[Code]
procedure CurStepChanged(CurStep: TSetupStep);
var
  ResultCode: Integer;
  Params: String;
  ScriptPath: String;
  PayloadPath: String;
begin
  if CurStep = ssPostInstall then
  begin
    ScriptPath := ExpandConstant('{tmp}\Run-Install-VNext.ps1');
    PayloadPath := ExpandConstant('{tmp}\Revision.WindowsAgent.exe');
    Params := '-NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' +
      ScriptPath + '" -InstallScriptPath "' + ExpandConstant('{tmp}\Install-VNext.ps1') +
      '" -PayloadPath "' + PayloadPath + '"';
    if not Exec(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'),
      Params, '', SW_SHOW, ewWaitUntilTerminated, ResultCode) then
      RaiseException('Не удалось запустить установку службы RE:Vision Windows Agent.');
    if ResultCode <> 0 then
      RaiseException('Установка Windows Agent завершилась с ошибкой. Код PowerShell: ' +
        IntToStr(ResultCode) + '. Диагностический журнал: %ProgramData%\RevisionWindowsAgent\updates\Install-VNext-diagnostic.log');
    ShellExec('', 'http://127.0.0.1:47821/manager', '', '', SW_SHOWNORMAL, ewNoWait, ResultCode);
  end;
end;
