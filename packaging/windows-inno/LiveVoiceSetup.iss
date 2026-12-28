; LiveVoice V3 Windows installer — sinh từ scripts/windows-models.json (26 asset)
; Tải model vào cache bền ({localappdata}\LiveVoice V3\SetupCache hoặc /CACHE=<dir>)
; rồi copy sang {app}\models qua [Files]; file sai/thiếu SHA-256 bị tải lại.
#define MyAppName "LiveVoice V3"
#define MyAppVersion "3.0.0-win4-b1"
#define MyAppPublisher "LiveVoice"

[Setup]
AppId={{E7C1F0F4-3A2B-4C9E-9D31-6B55A0F1D210}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppPublisher={#MyAppPublisher}
DefaultDirName={autopf}\LiveVoice V3
DefaultGroupName={#MyAppName}
DisableProgramGroupPage=yes
OutputDir={#SourcePath}\..\..\build-setup\output
OutputBaseFilename=LiveVoiceSetup-v3.0.0-win4-b1
SetupIconFile={#SourcePath}\LiveVoice.ico
UninstallDisplayIcon={app}\LiveVoice.ico
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog
ChangesAssociations=no

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Additional shortcuts:"

[Files]
; Mã nguồn + runtime Python 3.14.9 embeddable (một bản, không trùng lặp).
; Cây được dựng bởi scripts/build_setup_inno.py tại <repo>\build-setup\app.
Source: "..\..\build-setup\app\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "LiveVoice.ico"; DestDir: "{app}"; Flags: ignoreversion
; 26 model đã tải + kiểm SHA-256 ở [Code], nằm trong cache bền
#include "model_files.iss.inc"

[Icons]
Name: "{group}\Start LiveVoice Engine"; Filename: "{app}\LiveVoiceStart.bat"; IconFilename: "{app}\LiveVoice.ico"
Name: "{group}\HUONG-DAN"; Filename: "{app}\HUONG-DAN.txt"
Name: "{group}\Uninstall LiveVoice V3"; Filename: "{uninstallexe}"
Name: "{autodesktop}\LiveVoice V3"; Filename: "{app}\LiveVoiceStart.bat"; IconFilename: "{app}\LiveVoice.ico"; Tasks: desktopicon

[Run]
Filename: "{app}\HUONG-DAN.txt"; Description: "Open HUONG-DAN.txt"; Flags: postinstall skipifsilent nowait

[UninstallDelete]
Type: filesandordirs; Name: "{app}\runtime"
Type: filesandordirs; Name: "{app}\models"

[Code]
type
  TModelEntry = record
    Url: String;
    DestDir: String;
    DestName: String;
    Sha256: String;
    Size: Int64;
  end;

var
  DownloadPage: TDownloadWizardPage;
  Models: array of TModelEntry;
  ModelCount: Integer;

function GetCacheRoot(Param: String): String;
var
  I: Integer;
begin
  Result := ExpandConstant('{localappdata}\LiveVoice V3\SetupCache');
  for I := 1 to ParamCount do
    if Copy(ParamStr(I), 1, 7) = '/CACHE=' then
      Result := Copy(ParamStr(I), 8, MaxInt);
end;

procedure Add(const AUrl, ADestDir, ADestName, ASha256: String; ASize: Int64);
begin
  SetArrayLength(Models, ModelCount + 1);
  Models[ModelCount].Url := AUrl;
  Models[ModelCount].DestDir := ADestDir;
  Models[ModelCount].DestName := ADestName;
  Models[ModelCount].Sha256 := ASha256;
  Models[ModelCount].Size := ASize;
  ModelCount := ModelCount + 1;
end;

procedure InitializeWizard;
begin
  DownloadPage := CreateDownloadPage(SetupMessage(msgWizardPreparing), SetupMessage(msgPreparingDesc), nil);
  DownloadPage.ShowBaseNameInsteadOfUrl := True;
  ModelCount := 0;
  SetArrayLength(Models, 0);
  // Sinh từ scripts/windows-models.json: URL, thư mục, tên tệp, SHA-256, kích thước
#include "download_code.iss.inc"
end;

function CachePath(const E: TModelEntry): String;
begin
  Result := GetCacheRoot('') + '\' + E.DestDir + '\' + E.DestName;
end;

function FlatName(const E: TModelEntry): String;
begin
  Result := E.DestDir;
  StringChangeEx(Result, '/', '_', False);
  Result := Result + '__' + E.DestName;
end;

{ Tải từng model có thử lại tối đa 5 lần, kiểm kích thước + SHA-256;
  file đã đúng digest trong cache thì bỏ qua. Trả False nếu người dùng Cancel. }
function DownloadModels: Boolean;
var
  I, Attempt: Integer;
  CacheDir, CacheFile, TmpFile: String;
  Sz: Integer;
  Ok: Boolean;
begin
  Result := True;
  for I := 0 to ModelCount - 1 do begin
    CacheDir := ExtractFileDir(CachePath(Models[I]));
    CacheFile := CachePath(Models[I]);
    TmpFile := ExpandConstant('{tmp}') + '\' + FlatName(Models[I]);
    if not DirExists(CacheDir) then
      ForceDirectories(CacheDir);
    Ok := False;
    if FileExists(CacheFile) and FileSize(CacheFile, Sz) and ((Models[I].Size = 0) or (Sz = Models[I].Size)) and
       SameText(GetSHA256OfFile(CacheFile), Models[I].Sha256) then
      Ok := True;
    if not Ok then begin
      for Attempt := 1 to 5 do begin
        DeleteFile(TmpFile);
        DownloadPage.Clear;
        DownloadPage.Add(Models[I].Url, FlatName(Models[I]), Models[I].Sha256);
        DownloadPage.Show;
        try
          try
            DownloadPage.Download;
            if FileExists(TmpFile) and FileSize(TmpFile, Sz) and ((Models[I].Size = 0) or (Sz = Models[I].Size)) and
               SameText(GetSHA256OfFile(TmpFile), Models[I].Sha256) then begin
              if FileExists(CacheFile) then
                DeleteFile(CacheFile);
              if RenameFile(TmpFile, CacheFile) then
                Ok := True
              else begin
                if CopyFile(TmpFile, CacheFile, False) then
                  Ok := True;
                DeleteFile(TmpFile);
              end;
              if Ok then
                Break;
            end;
            Log('Model ' + Models[I].DestName + ' attempt ' + IntToStr(Attempt) + ': kích thước/SHA-256 chưa khớp');
          except
            if DownloadPage.AbortedByUser then begin
              DeleteFile(TmpFile);
              Result := False;
              Exit;
            end;
            Log('Model ' + Models[I].DestName + ' attempt ' + IntToStr(Attempt) + ': ' + GetExceptionMessage);
          end;
        finally
          DownloadPage.Hide;
        end;
      end;
    end;
    if not Ok then begin
      SuppressibleMsgBox('Không tải được hoặc sai SHA-256: ' + Models[I].DestDir + '\' + Models[I].DestName +
        '. Kiểm tra kết nối rồi chạy lại LiveVoiceSetup.exe (file đã tải đúng được giữ trong cache).',
        mbCriticalError, MB_OK, IDOK);
      Result := False;
      Exit;
    end;
  end;
end;

function NextButtonClick(CurPageID: Integer): Boolean;
begin
  if CurPageID = wpReady then
    Result := DownloadModels
  else
    Result := True;
end;
