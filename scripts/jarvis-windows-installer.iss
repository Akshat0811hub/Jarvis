; Inno Setup 6 Script for Project J.A.R.V.I.S. Windows Companion
; Builds a signed-ready standard-user Windows installer (no administrator required)

[Setup]
AppName=Project J.A.R.V.I.S. Companion
AppVersion=1.0.0
AppPublisher=Personal AI Ecosystem
DefaultDirName={localappdata}\Programs\ProjectJARVIS
DefaultGroupName=Project J.A.R.V.I.S.
PrivilegesRequired=lowest
OutputDir=..\dist\windows
OutputBaseFilename=JARVIS-Companion-Setup-1.0.0-x64
Compression=lzma2
SolidCompression=yes
WizardStyle=modern

[Files]
Source: "..\dist\windows\app\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\J.A.R.V.I.S. Companion"; Filename: "{app}\Jarvis.Companion.exe"
Name: "{autodesktop}\J.A.R.V.I.S. Companion"; Filename: "{app}\Jarvis.Companion.exe"

[Run]
Filename: "{app}\Jarvis.Companion.exe"; Description: "Launch J.A.R.V.I.S. Companion"; Flags: nowait postinstall skipifsilent
