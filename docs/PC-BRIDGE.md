# LiveVoice V3 — cầu âm thanh hai chiều cho Telegram Web trên Windows

Cầu PC đưa **tiếng dịch** vào hai đầu phát riêng. Nó không điều khiển Telegram, không chọn thiết bị mặc định, không cài driver và không tự khởi động engine. Mặc định chỉ kiểm tra; **chỉ `--run` mới mở luồng thu/phát**.

## 1. Đấu hai cáp độc lập

Tên `Input` và `Output` nhìn từ phía **cáp**: ứng dụng phát vào `Input`, ứng dụng khác thu ở `Output`. Mỗi hàng dưới đây là một đường riêng, không nối A với B.

| Chiều mặc định | Nguồn thu của cầu | Đích phát của cầu | Thiết bị do người dùng chọn trong Telegram Web |
|---|---|---|---|
| `out` · bạn nói Việt → Anh | `--mic-in`: mic vật lý | `--cable-a-out`: **CABLE-A Input** | Mic: **CABLE-A Output** |
| `in` · bên kia nói Anh → Việt | `--cable-b-in`: **CABLE-B Output** | `--headphones-out`: tai nghe riêng | Loa/đầu ra: **CABLE-B Input** |

- Telegram **không** dùng mic thật. Chỉ Telegram phát vào B; chỉ cầu phát vào A. Không dùng chung một cáp cho hai chiều, kể cả khi Windows cho nó nhiều ID.
- Dùng tai nghe, không loa ngoài, không Stereo Mix, loopback, monitor, “Listen to this device” hay đường trộn trả âm về mic. Không đặt A/B làm thiết bị mặc định toàn hệ thống. Cầu không chuyển thẳng tiếng gốc khi dịch lỗi.
- Nếu Telegram Web/trình duyệt không chọn được **cả hai** đầu riêng, chỉ có một cáp, tên thiết bị mơ hồ hoặc không chắc đường âm thanh: **dừng ở bước kiểm tra**. Không đổi tên thiết bị để vượt kiểm tra. Tên và ID không chứng minh được đường dây thực; cầu không có bộ khử vọng và không phát hiện được mọi vòng lặp bên ngoài.

## 2. Kiểm tra không thu/phát

Trong PowerShell từ thư mục gốc dự án, dùng Python đã có phụ thuộc của engine và nhóm `pc-bridge` (`sounddevice`, `av`/PyAV, `numpy`; WS dùng `websockets` của engine):

```powershell
cd .\engine
py -3.14 -B -m livevoice_engine.pc_bridge --list-devices
```

`IN`/`OUT` là số kênh tối đa, không phải ID. Ghi lại **bốn ID khác nhau** theo bảng trên, hai thiết bị thu phải có `IN` > 0, hai thiết bị phát có `OUT` > 0. Một thiết bị có thể xuất hiện ở MME, DirectSound, WASAPI… Kiểm tra lại sau khi cắm/rút thiết bị. Không lấy ID của `CABLE-A Output` hay `CABLE-B Input` cho cầu.

Thay bốn ký hiệu `ID_…` bằng số vừa đọc; đây không phải ID đặt sẵn:

```powershell
py -3.14 -B -m livevoice_engine.pc_bridge --dry-run --mic-in ID_MIC --cable-a-out ID_A --cable-b-in ID_B --headphones-out ID_TAI_NGHE
```

`--validate` hoặc bỏ `--dry-run` có cùng tác dụng. Kiểm tra ID, tên, chiều và khả năng hỗ trợ mono PCM16 16 kHz từng thiết bị; **không** nối WS, không mở luồng, không xác minh được bốn thiết bị chạy đồng thời. Cầu từ chối cả đầu ghép `Speakers/Headphones`. Lỗi định dạng/`PortAudioError`: xem lại ID và API; nếu không có bộ phù hợp thì dừng. Cầu chỉ đổi tần số TTS, không chuyển đổi định dạng phần cứng.

### 2.1. Dùng với ứng dụng khác ngoài Telegram (`--topology custom`)

Mặc định (`--topology cable-ab`) giữ nguyên cặp CABLE-A Input / CABLE-B Output. Với Zalo, Google Meet, Zoom, Teams… dùng `--topology custom`: cầu nhận **hai bus ảo khác nhau cùng họ** (VB-Cable A/B, Voicemeeter VAIO/AUX, BlackHole, hoặc thiết bị ảo có tên chứa `Virtual In/Out/Bus`), miễn là tên bus sau khi bỏ các từ chung (`input`, `output`, `virtual`, `vb`, `cable`, `audio`…) khác nhau. Mic và tai nghe vẫn phải là thiết bị vật lý riêng; cầu vẫn từ chối loa, Stereo Mix, loopback, monitor, đường trộn và ID trùng; vẫn bắt buộc 4 ID khác nhau và mono PCM16 16 kHz.

```powershell
py -3.14 -B -m livevoice_engine.pc_bridge --topology custom --dry-run `
  --mic-in ID_MIC --cable-a-out ID_BUS_1_PHAT --cable-b-in ID_BUS_2_THU --headphones-out ID_TAI_NGHE
```

Chọn đúng thiết bị trong ứng dụng đích: ví dụ Meet/Zalo chọn mic = đầu **thu** của bus 1 (thiết bị cầu phát ra) và loa = đầu **phát** của bus 2 (thiết bị cầu thu vào). Tên và ID không chứng minh được đường dây thực — vẫn kiểm tra bằng một câu thoại ngắn trước khi dùng cho cuộc gọi thật. `--list-devices` liệt kê cả tên lẫn host API để phân biệt các bản trùng của cùng bus.

## 3. Điều kiện trước khi chạy thật (người dùng tự thực hiện)

1. Chỉ sử dụng khi có sự đồng ý của các bên. Kiểm tra sơ đồ, âm lượng tai nghe và chính sách riêng tư. Nút tắt mic trong Telegram **không dừng mic của cầu**.
2. Cần một engine V3 đáng tin cậy đã được chuẩn bị chạy ngoại tuyến trên chính PC. Ví dụ cấu hình phía engine: `LV_STREAMING=1`, `LV_TTS=piper`, `LV_PIPER_VI` và `LV_PIPER_EN` trỏ tới hai tệp `.onnx` có `.onnx.json` đi kèm; nếu dùng Moonshine, `LV_MOONSHINE_VI` và `LV_MOONSHINE_EN` trỏ tới thư mục model tương ứng. Chuẩn bị sẵn cả model ASR dự phòng và MT cho hai chiều. Không dùng dịch vụ đám mây, `hear` hay ghi log nội dung. Nếu không bảo đảm các điều kiện này, không chạy thật.
3. Chạy [engine V3](LIVEVOICE-V3.md) ở cửa sổ riêng. Từ `engine/`, lệnh không bật Moonshine là `py -3.14 -B run_v3.py --glossary glossary.example.tsv`. Cầu chỉ nối `ws://127.0.0.1:8767/ws/session` bằng socket loopback trực tiếp. `--port` chỉ thay số cổng, không đổi máy đích.
4. Chỉ khi `Dry-run OK` và đã kiểm tra đúng hai đầu trong Telegram, chạy lại **chính lệnh đã kiểm tra**, thay `--dry-run` bằng `--run`. Không dùng cả hai cờ. Mặc định `--local-lang vi --remote-lang en`; để đảo chiều ngôn ngữ, dùng `--local-lang en --remote-lang vi` ở cả bước kiểm tra và chạy. Không đảo vai trò cáp.
5. Nhấn **Ctrl+C** để dừng cả hai chiều, bỏ âm thanh đang đợi, đóng thiết bị và thử gửi `session.stop`. Nếu có vọng, tiếng lặp, mất thiết bị hoặc thay đổi định tuyến, dừng ngay rồi kiểm tra lại. Không tự nối lại hay chuyển sang thiết bị mặc định.

## 4. Giới hạn và quyền riêng tư

- Chỉ mở thiết bị sau khi nhận `session.ready` đúng phiên với VAD Energy/Silero, ASR Faster Whisper hoặc Moonshine, MT OPUS-MT (có thể kèm EnViT5) hoặc NLLB, TTS `piper-local`. Cấu hình có `hear`, Google/Edge TTS, provider giả, thiếu hoặc lạ bị từ chối trước khi thu. Xác nhận này không đảm bảo model/giọng nạp được ở câu đầu.
- Cầu không ghi PCM, văn bản hay nội dung lỗi ra tệp hoặc console. Kiểm tra tên provider không xác thực tiến trình ở đầu kia và không kiểm soát việc tải model, log hay lưu dữ liệu của engine khác. Chỉ dùng engine đã kiểm tra ngoại tuyến. **Telegram vẫn là dịch vụ mạng**: tiếng dịch đưa vào cáp A có thể được truyền cho người ở đầu kia; cầu không biến cuộc gọi thành ngoại tuyến.
- Một phiên WS `both`: `sourceLang` là tiếng bên kia, `targetLang` là tiếng của bạn. Mỗi chiều có số thứ tự riêng. Thu mono PCM16 little-endian, 16 kHz, 20 ms (320 mẫu, 640 byte). TTS 8–48 kHz được đổi về 16 kHz; giữ trạng thái theo chiều và câu, phát khi đủ khung, xả phần đuôi khi `isLast=true` kể cả `pcm` rỗng. Không phát lại bản gốc khi hàng đợi rỗng, chỉ phát im lặng.
- Mỗi chiều giới hạn 25 khung thu (500 ms), 750 khung phát (15 giây), không đợi đầy mới phát. Mất WS, lỗi engine, sai phiên/chiều/thứ tự gói hay tràn hàng đợi sẽ dừng cả cầu. Giới hạn này không cam kết độ trễ cuộc gọi.

## 5. Kiểm chứng không dùng thiết bị thật

Từ `engine/`, với `pytest` và `pytest-asyncio`:

```powershell
py -3.14 -B -m pytest -p no:cacheprovider -q tests/test_pc_bridge.py
```

**Đã kiểm tra:** luồng giả hai chiều qua WS loopback, PCM tổng hợp, gói TTS xen kẽ và gói cuối rỗng, đổi tần số, các trường hợp từ chối và đóng luồng giả; `--list-devices` chỉ đọc danh sách trên Windows; hai topology `cable-ab` (mặc định) và `custom` với thiết bị giả (bus ảo khác biệt, chặn chung bus / Stereo Mix / mic-tai nghe trùng bus).

**Chưa kiểm tra:** thu/phát phần cứng, hai cáp thật, mô hình dịch/giọng thật, Telegram Web, cuộc gọi, độ trễ và chất lượng đầu xa. Test không cần tài khoản, driver cáp hay engine đang chạy.
