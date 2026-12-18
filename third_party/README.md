# third_party — mã nguồn bên thứ ba (không commit)

Thư mục này **không chứa** mã nguồn bên thứ ba trong git. `third_party/whisper.cpp/`
bị `.gitignore` chặn; chỉ `README.md` này được commit.

Lý do: whisper.cpp + ggml là ~2200 file. Commit toàn bộ sẽ làm mọi diff sau này không
đọc được, và ta không cần fork nó — chỉ cần ghim một commit.

## whisper.cpp

| | |
|---|---|
| Repo | https://github.com/ggml-org/whisper.cpp |
| Tag | `v1.9.6` |
| Commit | `96ec4d9823e9d0211944172da35f9f29134af990` |
| License | MIT (`third_party/whisper.cpp/LICENSE`) |
| Vai trò | ASR runtime on-device (ADR-007) |

Lấy về:

```bash
bash scripts/fetch_whisper_cpp.sh
```

Script này clone đúng commit trên, không lấy tag `master`. Nếu máy đã có sẵn thư mục
với commit khác, script báo lỗi thay vì ghi đè — để tránh build ra binary không rõ nguồn.

## Cách build dùng nó

`android/app/src/main/cpp/CMakeLists.txt` gọi `add_subdirectory(third_party/whisper.cpp)`
với các option tắt example/test/server, static link, không OpenMP. Nếu thư mục chưa có,
CMake dừng ngay với thông báo trỏ về script trên — không build ra APK thiếu ASR mà không báo.