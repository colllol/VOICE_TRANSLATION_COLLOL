#!/usr/bin/env bash
# Đẩy model + fixture lên máy và chạy harness ASR on-device (OD-2).
#
#   bash scripts/asr_bench.sh vi base tiny      # chạy với tiếng Việt, 2 model
#   bash scripts/asr_bench.sh en base
#
# Cần: adb đã thấy đúng 1 thiết bị, APK debug đã cài (./gradlew :app:installDebug).
set -euo pipefail

LANG_ARG="${1:-vi}"
shift || true
WANT=("$@")
[ ${#WANT[@]} -eq 0 ] && WANT=(base)

# adb là chương trình native Windows: nó không hiểu đường dẫn MSYS kiểu /d/...
# nên mọi đường dẫn phía máy tính phải đổi sang dạng D:/... trước khi truyền vào.
winpath() {
  if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else printf '%s' "$1"; fi
}

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODEL_DIR="${MODEL_DIR:-/d/Android/models/whisper}"
PKG="com.livevoice.app"
REMOTE="/sdcard/Android/data/$PKG/files/bench"
THREADS="${THREADS:-0}"

# Serial của ADB không dây có thể chứa dấu cách ("adb-XXXX (2)._adb-tls-connect._tcp"),
# nên không được lấy $1; cắt đuôi "\tdevice" của cả dòng.
mapfile -t DEVICES < <(adb devices | awk 'NR>1 && /[ \t]device$/ {sub(/[ \t]+device[ \t]*$/, ""); print}')
if [ ${#DEVICES[@]} -ne 1 ]; then
  echo "LỖI: cần đúng 1 thiết bị ở trạng thái device, đang thấy ${#DEVICES[@]}." >&2
  adb devices -l >&2
  exit 1
fi
echo "Thiết bị: ${DEVICES[0]}"

MODELS=()
for w in "${WANT[@]}"; do
  case "$w" in
    tiny) f="$MODEL_DIR/ggml-tiny-q5_1.bin" ;;
    base) f="$MODEL_DIR/ggml-base-q5_1.bin" ;;
    *)    f="$MODEL_DIR/ggml-$w.bin" ;;
  esac
  [ -f "$f" ] || { echo "LỖI: không thấy $f" >&2; exit 1; }
  MODELS+=("$f")
done

adb shell mkdir -p "$REMOTE/models" "$REMOTE/wav"

for f in "${MODELS[@]}"; do
  echo "Đẩy $(basename "$f") ($(du -h "$f" | cut -f1)) ..."
  adb push -q "$(winpath "$f")" "$REMOTE/models/$(basename "$f")"
done

for f in "$ROOT"/test/fixtures/wav/*.wav; do
  adb push -q "$(winpath "$f")" "$REMOTE/wav/$(basename "$f")"
done

REMOTE_MODELS=$(printf '%s,' "${MODELS[@]/#/$REMOTE/models/}")
REMOTE_MODELS="${REMOTE_MODELS%,}"

echo "Chạy bench (language=$LANG_ARG, threads=$THREADS) ..."
adb shell am start -W -n "$PKG/.bench.AsrBenchActivity" \
  --es model "$REMOTE_MODELS" \
  --es wavdir "$REMOTE/wav" \
  --es language "$LANG_ARG" \
  --ei threads "$THREADS" \
  --es out "$REMOTE/asr_bench_${LANG_ARG}.json" >/dev/null

# Activity tự finish khi xong; chờ file kết quả xuất hiện rồi pull.
for _ in $(seq 1 60); do
  if adb shell "test -s $REMOTE/asr_bench_${LANG_ARG}.json" 2>/dev/null; then break; fi
  sleep 2
done

OUT_LOCAL="$ROOT/test/quality/asr_ondevice_${LANG_ARG}.json"
mkdir -p "$(dirname "$OUT_LOCAL")"
adb pull -q "$REMOTE/asr_bench_${LANG_ARG}.json" "$(winpath "$OUT_LOCAL")"
echo "Kết quả: $OUT_LOCAL"