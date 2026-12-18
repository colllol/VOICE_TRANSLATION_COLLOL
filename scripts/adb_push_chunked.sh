#!/usr/bin/env bash
# Đẩy một file lớn lên máy Android theo từng khối, có thử lại.
#
# Wi-Fi ADB trên máy này rớt kết nối giữa lúc push file 182 MB
# ("65544-byte write failed: No error" rồi thiết bị thành offline).
# Chia nhỏ + retry từng khối + ghép lại bằng cat trên máy, rồi so md5.
#
#   bash scripts/adb_push_chunked.sh <local> <remote-dir> [chunk-MB]
set -euo pipefail

SRC="$1"
DST_DIR="$2"
CHUNK_MB="${3:-8}"

winpath() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

[ -f "$SRC" ] || { echo "LỖI: không thấy $SRC" >&2; exit 1; }
NAME="$(basename "$SRC")"
TOTAL=$(wc -c < "$SRC" | tr -d ' ')
CHUNK=$((CHUNK_MB * 1024 * 1024))
PARTS=$(( (TOTAL + CHUNK - 1) / CHUNK ))
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
split -b "${CHUNK_MB}m" -d -a 3 --numeric-suffixes=1 "$SRC" "$WORK/$NAME.part"

echo "Đẩy $NAME ($TOTAL B) thành $PARTS khối ${CHUNK_MB} MB"
adb shell mkdir -p "$DST_DIR/_parts"
adb shell "rm -f \"$DST_DIR/_parts/${NAME}.part\"*" || true

i=0
for part in "$WORK/$NAME.part"*; do
  i=$((i + 1))
  base="$(basename "$part")"
  want=$(wc -c < "$part" | tr -d ' ')
  ok=0
  for attempt in 1 2 3 4 5 6; do
    if adb push -q "$(winpath "$part")" "$DST_DIR/_parts/$base" 2>/dev/null; then
      got=$(adb shell "stat -c %s \"$DST_DIR/_parts/$base\"" 2>/dev/null | tr -d '\r\n ')
      if [ "$got" = "$want" ]; then ok=1; break; fi
    fi
    echo "  khối $i/$PARTS lỗi (lần $attempt), thử lại sau 5s..."
    sleep 5
  done
  [ "$ok" = 1 ] || { echo "LỖI: khối $i không lên được sau 6 lần" >&2; exit 1; }
  echo "  khối $i/$PARTS ok ($want B)"
done

echo "Ghép lại trên máy..."
adb shell "cd \"$DST_DIR/_parts\" && cat ${NAME}.part* > \"$DST_DIR/$NAME\" && rm -f ${NAME}.part*"

local_md5=$(md5sum "$SRC" | cut -d' ' -f1)
remote_md5=$(adb shell "md5sum \"$DST_DIR/$NAME\"" | tr -d '\r' | cut -d' ' -f1)
echo "md5 local=$local_md5 remote=$remote_md5"
[ "$local_md5" = "$remote_md5" ] || { echo "LỖI: md5 không khớp" >&2; exit 1; }
echo "OK: $DST_DIR/$NAME"
