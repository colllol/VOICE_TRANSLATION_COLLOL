#!/usr/bin/env bash
# Lấy whisper.cpp đúng commit đã ghim (xem third_party/README.md).
# Không dùng tag trôi: tag có thể bị force-push, commit SHA thì không.
set -euo pipefail

REPO="https://github.com/ggml-org/whisper.cpp"
COMMIT="96ec4d9823e9d0211944172da35f9f29134af990"
DEST="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/third_party/whisper.cpp"

if [ -d "$DEST/.git" ]; then
  HAVE="$(git -C "$DEST" rev-parse HEAD)"
  if [ "$HAVE" = "$COMMIT" ]; then
    echo "whisper.cpp đã đúng commit $COMMIT — không làm gì."
    exit 0
  fi
  echo "LỖI: $DEST đang ở commit $HAVE, cần $COMMIT." >&2
  echo "     Xoá thư mục đó rồi chạy lại nếu muốn đổi phiên bản." >&2
  exit 1
fi

if [ -e "$DEST" ]; then
  echo "LỖI: $DEST tồn tại nhưng không phải git repo. Kiểm tra tay trước khi xoá." >&2
  exit 1
fi

mkdir -p "$(dirname "$DEST")"
echo "Đang clone whisper.cpp @ $COMMIT ..."
git init -q "$DEST"
git -C "$DEST" remote add origin "$REPO"
git -C "$DEST" fetch -q --depth 1 origin "$COMMIT"
git -C "$DEST" checkout -q FETCH_HEAD

echo "Xong: $DEST ($(git -C "$DEST" rev-parse --short HEAD))"