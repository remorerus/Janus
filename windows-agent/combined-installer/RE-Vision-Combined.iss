#define ProductVersion "1.1.1-ssh.20261214"
[Setup]
AppId={{7F19E3B2-43E7-4C11-9D0D-8A6C3E4A7214}
AppName=RE:Vision Windows Agent + SSH Agent
AppVersion={#ProductVersion}
AppPublisher=RE:Vision
DefaultDirName={autopf}\REVision Combined Installer
DisableDirPage=yes
DisableProgramGroupPage=yes
PrivilegesRequired=admin
ArchitecturesAllowed=x64
ArchitecturesInstallIn64BitMode=x64
Uninstallable=no
OutputDir=..\artifacts
OutputBaseFilename=RE-Vision-Windows-SSH-Agent-Setup-win-x64
Compression=lzma2
SolidCompression=yes
WizardStyle=modern
CloseApplications=no
RestartApplications=no
SetupLogging=yes

[Files]
; This is the exact, previously built Windows Agent #206 installer. It is not rebuilt here.
Source: "payload\RE-Vision-Windows-Agent-vNext-Setup-win-x64.exe"; DestDir: "{tmp}"; Flags: ignoreversion
Source: "..\..\ssh-agent\publish\Revision.SshAgent.exe"; DestDir: "{tmp}"; Flags: ignoreversion
Source: "..\..\ssh-agent\publish\run-ssh-command.ps1"; DestDir: "{tmp}"; Flags: ignoreversion
Source: "..\..\ssh-agent\publish\install-ssh-agent.ps1"; DestDir: "{tmp}"; Flags: ignoreversion

[Code]
procedure CurStepChanged(CurStep: TSetupStep);
var
  ResultCode: Integer;
  AgentSetup: String;
  InstallScript: String;
  Params: String;
begin
  if CurStep = ssPostInstall then
  begin
    AgentSetup := ExpandConstant('{tmp}\RE-Vision-Windows-Agent-vNext-Setup-win-x64.exe');
    if not Exec(AgentSetup, '/VERYSILENT /SUPPRESSMSGBOXES /NORESTART /SP-', '',
      SW_HIDE, ewWaitUntilTerminated, ResultCode) then
      RaiseException('Не удалось запустить установщик Windows Agent.');
    if ResultCode <> 0 then
      RaiseException('Установка Windows Agent завершилась с ошибкой. Код: ' + IntToStr(ResultCode));

    InstallScript := ExpandConstant('{tmp}\install-ssh-agent.ps1');
    Params := '-NoLogo -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "' + InstallScript + '"';
    if not Exec(ExpandConstant('{sys}\WindowsPowerShell\v1.0\powershell.exe'),
      Params, '', SW_HIDE, ewWaitUntilTerminated, ResultCode) then
      RaiseException('Не удалось запустить установку SSH Agent.');
    if ResultCode <> 0 then
      RaiseException('Установка SSH Agent завершилась с ошибкой. Код PowerShell: ' + IntToStr(ResultCode));
  end;
end;
