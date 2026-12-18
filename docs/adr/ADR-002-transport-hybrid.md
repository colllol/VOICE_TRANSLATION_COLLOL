# ADR-002 — Transport hybrid: SIP kiểm soát + overlay best-effort

Ngày: 2026-11-25 · Trạng thái: Accepted

## Bối cảnh
Yêu cầu "demo được trên messenger/zalo/zoom/meet/discord/điện thoại". Android không có
API công khai để chèn audio vào luồng mic/loa của app khác khi chưa root. App gọi điện
thường set `ALLOW_CAPTURE_BY_NONE`, chặn cả `AudioPlaybackCapture`.

## Quyết định
Ba chế độ vận hành, sản phẩm ưu tiên theo thứ tự:
1. **`mode=sip`** — VoIP do dự án kiểm soát (A là endpoint). Full-duplex, chất lượng tối đa.
2. **`mode=overlay`** — app bên thứ ba: chỉ dịch chiều vào (B→A) qua
   `AudioPlaybackCapture` nếu app cho phép; chiều ra dùng relay loa→mic (chất lượng hạn chế,
   ghi rõ trong UI).
3. **`mode=loopback`** — phòng lab: nói → dịch → phát lại chính mình.

## Lý do
- Trung thực về giới hạn nền tảng; không hứa điều Android không cho phép.
- Overlay vẫn có giá trị cho app media cho phép capture (YouTube, một số meeting app).

## Hệ quả
- UI overlay phải hiện cảnh báo khi app đích chặn capture.
- Chỉ tiêu "80%" đo trên `mode=sip` + `loopback`, không đo trên app chặn capture.
