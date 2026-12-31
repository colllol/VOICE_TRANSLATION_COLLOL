; LiveVoice V3 Windows installer — sinh từ scripts/windows-models.json (69 asset)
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
; Nén cân bằng tốc độ cài: lzma2 (mặc định) giải nén nhanh hơn mức nén cực đại nhiều,
; setup to hơn một chút nhưng cài xong sớm hơn đáng kể trên máy yếu.
Compression=lzma2
SolidCompression=yes
SetupLogging=yes
RestartApplications=no
CloseApplications=no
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

[Components]
; Sau khi chọn thư mục cài (wpSelectDir), Inno mở trang "Chọn thành phần":
; core bất biến (Flags: fixed), lang* tick sẵn; bỏ tick = không tải/copy.
Name: "core"; Description: "Lõi bắt buộc — Việt/Anh (ASR, MT, TTS, VAD)"; Types: full compact custom; Flags: fixed
Name: "langzh"; Description: "Tiếng Trung (Trung <-> Anh — MT)"; Types: full
Name: "langja"; Description: "Tiếng Nhật (Nhật <-> Anh — MT)"; Types: full
Name: "langko"; Description: "Tiếng Hàn (Hàn -> Anh + giọng Piper)"; Types: full
Name: "langde"; Description: "Tiếng Đức (Đức <-> Anh + giọng Piper)"; Types: full

[Files]
; Mã nguồn + runtime Python 3.14.9 embeddable (một bản, không trùng lặp).
; Cây được dựng bởi scripts/build_setup_inno.py tại <repo>\build-setup\app.
Source: "..\..\build-setup\app\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "LiveVoice.ico"; DestDir: "{app}"; Flags: ignoreversion
; 69 model đã tải + kiểm SHA-256 ở [Code], nằm trong cache bền
#include "model_files.iss.inc"

[Icons]
Name: "{group}\LiveVoice V3 (Giao diện)"; Filename: "{app}\LiveVoiceStart.bat"; Parameters: "--gui"; IconFilename: "{app}\LiveVoice.ico"
Name: "{group}\Start LiveVoice Engine"; Filename: "{app}\LiveVoiceStart.bat"; Parameters: "--engine"; IconFilename: "{app}\LiveVoice.ico"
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
    Component: String;
  end;

var
  DownloadPage: TDownloadWizardPage;
  Models: array of TModelEntry;
  ModelCount: Integer;
  TotalBytes: Int64;
  DoneBytes: Int64;
  CurrentIndex: Integer;

function FmtGB(V: Int64): String;
begin
  Result := Format('%.2f', [V / 1073741824.0]) + ' GB';
end;

function OnDownloadProgress(const Url, FileName: String; const Progress, ProgressMax: Int64): Boolean;
var
  Done: Int64;
begin
  { Thanh tiến độ là của toàn bộ phần tải: TotalBytes = tổng 69 model trừ
    file đã có đúng digest trong cache. DoneBytes = byte đã tải xong của các
    file trước (cộng ở OnFileCompleted), Progress = byte hiện tại của file
    đang tải. Inno gọi SetProgress(Progress, ProgressMax) TRƯỚC callback này,
    nên callback ghi đè lại Max=1000 và Position theo tổng tiến độ; vì thế
    thanh chạy đơn điệu 0..100%, không chạy ngược khi sang file mới.
    Kẹp Done vào [0, TotalBytes] vì Progress có thể vượt/âm nếu máy chủ báo
    khác kích thước trong khoá. }
  Done := DoneBytes + Progress;
  if Done < 0 then Done := 0;
  if TotalBytes > 0 then begin
    if Done > TotalBytes then Done := TotalBytes;
    DownloadPage.ProgressBar.Style := npbstNormal;
    DownloadPage.ProgressBar.Max := 1000;
    DownloadPage.ProgressBar.Position := Integer(Round(Done * 1000.0 / TotalBytes));
    DownloadPage.ProgressBar.Visible := True;
    DownloadPage.Msg1Label.Caption := Format('Đang tải model %d/%d; còn lại %s. Vui lòng giữ kết nối.', [CurrentIndex + 1, ModelCount, FmtGB(TotalBytes - Done)]);
  end else
    DownloadPage.Msg1Label.Caption := Format('Đang tải model %d/%d; vui lòng giữ kết nối.', [CurrentIndex + 1, ModelCount]);
  DownloadPage.Msg2Label.Caption := Models[CurrentIndex].DestName;
  Result := True;
end;

function GetCacheRoot(Param: String): String;
var
  I: Integer;
begin
  Result := ExpandConstant('{localappdata}\LiveVoice V3\SetupCache');
  for I := 1 to ParamCount do
    if Copy(ParamStr(I), 1, 7) = '/CACHE=' then
      Result := Copy(ParamStr(I), 8, MaxInt);
end;

procedure Add(const AUrl, ADestDir, ADestName, ASha256, AComponent: String; ASize: Int64);
begin
  SetArrayLength(Models, ModelCount + 1);
  Models[ModelCount].Url := AUrl;
  Models[ModelCount].DestDir := ADestDir;
  Models[ModelCount].DestName := ADestName;
  Models[ModelCount].Sha256 := ASha256;
  Models[ModelCount].Size := ASize;
  Models[ModelCount].Component := AComponent;
  ModelCount := ModelCount + 1;
end;

procedure InitializeWizard;
begin
  DownloadPage := CreateDownloadPage(SetupMessage(msgWizardPreparing), SetupMessage(msgPreparingDesc), @OnDownloadProgress);
  DownloadPage.ShowBaseNameInsteadOfUrl := True;
  DownloadPage.ProgressBar.Max := 1000;
  ModelCount := 0;
  TotalBytes := 0;
  DoneBytes := 0;
  CurrentIndex := 0;
  SetArrayLength(Models, 0);
  // Sinh từ scripts/windows-models.json: URL, thư mục, tên tệp, SHA-256, kích thước
#include "download_code.iss.inc"
end;

function ModelSelected(const E: TModelEntry): Boolean;
begin
  Result := (E.Component = '') or (E.Component = 'core') or
            WizardIsComponentSelected(E.Component);
end;

function CachePath(const E: TModelEntry): String;
begin
  Result := GetCacheRoot('') + '\' + E.DestDir + '\' + E.DestName;
end;

function ModelSkipped(const E: TModelEntry): Boolean;
var
  Sz: Integer;
begin
  Result := FileExists(CachePath(E)) and FileSize(CachePath(E), Sz) and
    ((E.Size = 0) or (Sz = E.Size)) and SameText(GetSHA256OfFile(CachePath(E)), E.Sha256);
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
  Ok, WasSkipped: Boolean;
begin
  Result := True;
  DoneBytes := 0;
  for I := 0 to ModelCount - 1 do begin
    if not ModelSelected(Models[I]) then
      Continue;
    CurrentIndex := I;
    CacheDir := ExtractFileDir(CachePath(Models[I]));
    CacheFile := CachePath(Models[I]);
    TmpFile := ExpandConstant('{tmp}') + '\' + FlatName(Models[I]);
    if not DirExists(CacheDir) then
      ForceDirectories(CacheDir);
    Ok := ModelSkipped(Models[I]);
    WasSkipped := Ok;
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
    { Chỉ file tải mới mới tính vào DoneBytes — file bị bỏ qua (đã có trong
      cache) không nằm trong TotalBytes (xem NextButtonClick). }
    if not WasSkipped then
      DoneBytes := DoneBytes + Models[I].Size;
  end;
end;

function NextButtonClick(CurPageID: Integer): Boolean;
var
  I: Integer;
begin
  if CurPageID = (wpReady - 1) then begin
    { Tổng dung lượng cần tải = tổng 69 model trừ các model đã có đúng
      kích thước + SHA-256 trong cache; chạy một lần trước khi sang trang Ready. }
    TotalBytes := 0;
    for I := 0 to ModelCount - 1 do
      if ModelSelected(Models[I]) and not ModelSkipped(Models[I]) then
        TotalBytes := TotalBytes + Models[I].Size;
    Log(Format('Tổng cần tải: %s', [FmtGB(TotalBytes)]));
  end;
  if CurPageID = wpReady then
    Result := DownloadModels
  else
    Result := True;
end;
