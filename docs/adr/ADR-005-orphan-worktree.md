# ADR-005 — Nhánh orphan + worktree isolation cho agent

Ngày: 2026-11-25 · Trạng thái: Accepted

## Bối cảnh
Prototype cũ (VT-001..034) nằm trên `dev-mobile`/`DEV`. Yêu cầu: viết lại từ đầu trên
"nhánh trống rỗng mới", nhiều agent làm song song, merge phải có backup.

## Quyết định
- Nhánh **orphan** `voice-plugin-v2`, checkout tại worktree riêng
  `D:/Documents/GitHub/VOICE_TRANSLATION_PLUGIN` — không ảnh hưởng checkout chính.
- Agent làm việc trong worktree isolation riêng (nhánh con), Manager merge về
  `voice-plugin-v2`. Trước mỗi merge: `git bundle create backups/<ref>.bundle <ref>`.

## Lý do
- Orphan branch = lịch sử sạch, không kéo 5.900 LOC prototype.
- Worktree tách biệt giúp `git status` của mỗi agent sạch, tránh xung đột ghi.

## Hệ quả
- Hai thư mục trên đĩa: repo chính (dev-mobile) và worktree v2.
- Nhánh cũ không bị xoá; prototype vẫn tra cứu được.
