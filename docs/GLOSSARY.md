# Danh sách từ dán trước (`glossary.txt`)

Sửa hậu kỳ bản nhận diện **trước khi dịch**. Mục đích: những chỗ model nghe sai thành một từ
khác **đúng chính tả** — model không có cách nào tự biết mình sai, còn người dùng thì biết trước
tên riêng, tên người, thuật ngữ của mình.

Đây không phải tính năng "làm model thông minh hơn". Nó chỉ sửa đúng những gì bạn khai.

## File ở đâu

`/data/data/com.livevoice.app/files/glossary.txt` (thư mục `files` của app).

App tự tạo file này ở lần chạy đầu, nội dung là chú thích hướng dẫn. **Không bao giờ ghi đè**
file đã có — mất danh sách từ của người dùng là lỗi không sửa được.

Lấy ra / đẩy vào khi máy nối ADB:

```bash
adb -s <serial> exec-out run-as com.livevoice.app cat files/glossary.txt > glossary.txt
adb -s <serial> push glossary.txt /data/local/tmp/glossary.txt
adb -s <serial> shell run-as com.livevoice.app cp /data/local/tmp/glossary.txt files/glossary.txt
```

## Cú pháp

Mỗi dòng một mục. `#` bắt đầu chú thích, dòng trống bỏ qua. Hai cách viết:

```
# cách viết đúng = các cách nghe nhầm, phân tách bằng dấu phẩy
tủ điểm = tủ điểm, tử điểm, tủ điễm

# hoặc cặp sai => đúng
tử điểm => tủ điểm
```

Quy tắc so khớp:

- **Theo cả từ**, không khớp chuỗi con: mục `bàn` không đụng vào `bàn bạc`.
- **Ưu tiên cụm dài**: có cả `quy hoạch` và `hoạch` thì `quy hoạch` thắng ở chỗ khớp được cả hai.
- **Không phân biệt hoa thường** khi so, nhưng giữ hoa thường của bản gốc khi thay. Bản gốc viết
  hoa mọi từ (`Hà Lội`) thì bản thay cũng vậy (`Hà Nội`).
- **Không sửa trong ngoặc kép** — chỗ đang trích dẫn nguyên văn.
- Mục trùng cách viết đúng (khai hai lần) thì giữ mục đầu, mục sau bị bỏ và đếm vào `rejected`.

## Đánh đổi phải biết

Glossary sửa **mù**: nó không biết câu này bạn có ý nói từ nào. Nếu biến thể bạn khai lại là một
từ thật khác trong tiếng Việt, câu đúng sẽ bị sửa thành sai.

Ví dụ thật, lấy từ lần sinh tự động trong `scripts/glossary_gen.py`: mục `xao = xao, sao` biến
mọi `sao` (từ thật, rất phổ biến) thành `xao`. Vì vậy:

- Chỉ khai biến thể **không phải từ thật** (`tử điểm` không phải từ, `sao` là từ).
- Khai **cụm** thay vì âm tiết đơn khi được: `tủ điểm` an toàn hơn `điểm`.
- Danh sách càng hẹp càng tốt. Một file 20 dòng đúng chủ đề có giá trị hơn 500 dòng sinh máy.

## Bản thô luôn được giữ

Mỗi câu, `OnDevicePipeline.Outcome` mang cả `rawText` (model nghe được) và `sourceText` (sau khi
sửa) cùng `glossaryFixes` (số chỗ đã sửa). Service ghi cả hai vào log khi có sửa:

```
glossary sửa 1 chỗ — thô: "tất nhiên hoa đơn tiền nước cũng kèm theo luôn khoản tiền."
```

Không có `rawText` thì một mục từ sai sẽ sửa câu đúng mà không ai truy ra được vì sao.

## "Sửa cả phiên" và undo

Chưa có màn hình sửa hàng loạt. Cách đang dùng:

- **Sửa cả phiên**: thêm dòng vào `glossary.txt`, phiên sau áp cho mọi câu.
- **Undo**: xoá dòng đó khỏi file. Bản thô của các câu đã chạy vẫn nằm trong log, nên đối chiếu
  được trước/sau.

Chưa làm: sửa một từ trên các câu **đã** hiện trong phiên đang chạy, và bảng nhập liệu trong app.
Xem `docs/QUALITY-UPGRADE-PLAN.md` mục P4.
