; Inno Setup 6 script for AirLink Receiver. Build with tools\build-windows.ps1
#define AppName "AirLink Receiver"
#define AppVer "1.0.0"
[Setup]
AppId={{5B1C3E52-7D0A-4C2B-9E55-A17C0A1E1001}
AppName={#AppName}
AppVersion={#AppVer}
AppPublisher=AirLink (open source)
DefaultDirName={autopf}\AirLink
DefaultGroupName=AirLink
OutputBaseFilename=AirLink-Setup
OutputDir=Output
Compression=lzma2
SolidCompression=yes
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin
UninstallDisplayIcon={app}\AirLink.exe
WizardStyle=modern
[Files]
Source: "..\AirLink.Receiver\bin\publish\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
[Icons]
Name: "{group}\AirLink Receiver"; Filename: "{app}\AirLink.exe"
Name: "{autodesktop}\AirLink Receiver"; Filename: "{app}\AirLink.exe"; Tasks: desktopicon
[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"
[Run]
; Allow the phone relay's video (UDP from the USB tether network) to reach the receiver.
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""AirLink Receiver"" dir=in action=allow program=""{app}\AirLink.exe"" protocol=UDP profile=any"; Flags: runhidden
Filename: "{app}\AirLink.exe"; Description: "Launch AirLink"; Flags: nowait postinstall skipifsilent
[UninstallRun]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=""AirLink Receiver"""; Flags: runhidden
