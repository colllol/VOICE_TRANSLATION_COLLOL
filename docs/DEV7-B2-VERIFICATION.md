# LiveVoice dev7-b2 — biên bản kiểm chứng

Ngày build: **2026-12-18** (máy Windows của người phát triển). Phạm vi: đóng gói
PhoWhisper tiếng Việt, ưu tiên model, cảnh báo fallback, tách chất lượng ngữ nghĩa
khỏi smoke kỹ thuật, nhãn độ trễ, provenance trong APK.

Tài liệu này **chỉ** ghi những gì đã chạy được trên máy build. Mọi mục chưa đo
được nằm ở mục 6 và không được suy diễn thành đã đạt.

## 1. Định danh bản build

| Trường | Giá trị |
|---|---|
| `versionCode` | `9` |
| `versionName` | `3.0.0-dev7-b2` |
| `applicationId` | `com.livevoice.app` |
| `targetSdkVersion` | `36` |
| ABI | `arm64-v8a` |
| APK | `android/app/build/outputs/apk/debug/app-debug.apk` |
| Kích thước | `1.224.152.270` bytes |
| SHA-256 | `208f3293da417e7dece8ec25e04aeda8550ab8b50d383fecc561adedf1ccba9b` |
| Commit nguồn | `09743f5e2b1238263868b0adbcc150fe304ee34b` (`dirty = true`) |

`dirty = true` là đúng: bản build này chứa thay đổi chưa commit của chính nhóm A.
Sau khi tách các commit local, đối chiếu lại SHA-256 của toàn bộ **1.763 tệp nguồn**
ghi trong provenance với cây làm việc: **0 tệp thiếu, 0 tệp lệch**. APK được build
trước khi tách commit nên trường `source_commit` vẫn là `09743f5`; không build lại
APK sau commit, vì vậy các commit A không tự thay đổi hash APK.

## 2. Lệnh build

```bash
cd android
bash gradlew -PpocketAssetsDir=<scratch>/lv-pocket-build/assets \
  :app:testDebugUnitTest :mtcore:test :app:lintDebug :app:assembleDebug --console=plain
```

Kết quả Gradle: `BUILD SUCCESSFUL in 38s`, `60 actionable tasks: 17 executed, 43 up-to-date`.

`-PpocketAssetsDir` trỏ tới bản phục hồi hash-pinned của gói Pocket trong thư mục
scratch. Lý do: 11 tệp gốc dưới `models/pocket-dev6/assets/pocket/` trả
`AccessDeniedException` / `PermissionError 13` khi mở trên máy này. Không thay đổi
quyền, không `takeown`, không xóa nguồn gốc; đường dẫn mặc định vẫn là nguồn gốc
khi không truyền property.

## 3. Kết quả tự động

| Phạm vi | Kết quả | Nguồn |
|---|---|---|
| `:app:testDebugUnitTest` | **206 test, 0 lỗi, 0 bỏ qua** (28 tệp XML) | `android/app/build/test-results/testDebugUnitTest` |
| `:mtcore:test` | **16 test, 0 lỗi, 0 bỏ qua** (3 tệp XML) | `android/mtcore/build/test-results/test` |
| `:app:lintDebug` | **0 lỗi**, 34 cảnh báo, 2 gợi ý | `android/app/build/reports/lint-results-debug.xml` |
| `scripts/tests` (Python) | đạt, gồm verifier APK và fetch offline | `python -m unittest discover -s scripts/tests` |
| `verify_offline_apk.py` | `EXIT=0`, `ok` | `$TMPDIR/vv.json` |
| `apksigner verify` | `EXIT=0`, `Verifies`, v2 `true`, 1 signer (`CN=Android Debug`) | build-tools `36.0.0` |
| `zipalign -c -P 16 -v 4` | `EXIT=0`, `Verification successful` | build-tools `36.0.0` |

## 4. Nội dung APK

- `assets/offline/manifest.tsv`: **29 mục** ngoại tuyến (verifier đếm).
- `assets/offline/asr/`: có **cả hai** `ggml-PhoWhisper-base-q5_1.bin`
  (`59.707.642` bytes, SHA-256 `fb9388ae89e3d2dcc3a15c464f9f4c9304bcfc6fb78d00c97ad4fd0a9f899065`)
  và `ggml-base-q5_1.bin` (`59.707.625` bytes) làm dự phòng.
- `assets/build-provenance.json`: schema `1`, `version_code 9`,
  `version_name 3.0.0-dev7-b2`, `generated_at 2026-12-18T07:37:21.275259Z`,
  **1.763 tệp nguồn** kèm SHA-256 từng tệp, `native_dirty false`.
- Provenance được nối vào task graph: `:app:generateBuildProvenance` là dependency
  của `preBuild`, và `sourceSets` dùng thư mục đầu ra của task. Dry-run xác nhận
  `:app:generateBuildProvenance` xuất hiện trong graph của `:app:assembleDebug`;
  `outputs.upToDateWhen { false }` + `outputs.cacheIf { false }` buộc sinh lại.

## 5. Chất lượng dịch — **chưa đạt**

Task riêng `:mtcore:offlineMtQuality` (parameterized, chạy đủ 6 ca kể cả khi một ca
hỏng):

```
QUALITY tests=6 failures=1
FAIL semanticQualityGate[0: zh->vi '火车站在哪里？' mustContain [nhà ga|trạm tàu|trạm xe lửa|ga tàu, đâu]]
     java.lang.AssertionError: MT zh→vi thiếu [nhà ga/trạm tàu/trạm xe lửa/ga tàu]: 'Tàu ở đâu?'
```

Kết luận: **5/6**. Bản dịch rơi mất khái niệm “nhà ga”, chỉ còn “tàu”. Không nới
fixture, không đổi model, không hardcode bản dịch để ép xanh. Task này **tách khỏi**
`:mtcore:test`, nên build kỹ thuật xanh không che mất lỗi ngữ nghĩa.

Smoke kỹ thuật 30 chiều chỉ chứng minh pipeline tạo ra chuỗi khác câu nguồn; nó
không phải thước đo độ đúng nghĩa.

## 6. Chưa kiểm chứng

- Cài đặt, chạy và dịch thực tế trên thiết bị Android. `adb devices -l` trả danh
  sách rỗng trong suốt phiên; không ghép đôi thiết bị mới.
- Độ trễ thật (ASR+MT) trên máy; mới chỉ đổi nhãn cho đúng nghĩa.
- Hành vi micro, VAD, hàng đợi, TTS và phát lại trên thiết bị.
- Chất lượng nghe của 6 giọng trên Android.
- Chất lượng ASR tiếng Việt trên thiết bị: mới có benchmark desktop
  (`pywhispercpp`, 40 WAV VIVOS, 492 âm tiết): generic WER `35,16 %`, RTF `0,538`;
  PhoWhisper WER `9,96 %`, RTF `0,510`. Đây **không** phải số đo Android/JNI.
- Bản release ký production. APK ở trên là bản `debug`, ký bằng chứng chỉ debug.
- Việc sẵn sàng phát hành: **không**, vì mục 5 còn đỏ.

## 7. Cách tự kiểm tra lại

```bash
python scripts/verify_offline_apk.py android/app/build/outputs/apk/debug/app-debug.apk
cd android && bash gradlew :mtcore:offlineMtQuality --console=plain
cd android && bash gradlew :app:testDebugUnitTest :mtcore:test :app:lintDebug --console=plain
```

Lệnh thứ hai phải còn đỏ cho tới khi chất lượng `zh→vi` được sửa thật.
