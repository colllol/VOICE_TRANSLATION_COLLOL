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
# Toàn bộ (model, wav, JSON kết quả) nằm trong filesDir nội bộ của app.
# Lý do, đã gặp thật trên Android 16 và không đoán:
#  - /sdcard là scoped storage: app không đọc được đường dẫn do shell tạo (EACCES).
#  - /sdcard/Android/data/<pkg>/files do `adb shell` tạo thì thuộc shell:ext_data_rw
#    (0770) và FUSE không cấp cho app -> listFiles() trả rỗng, load model thất bại.
#  - run-as ở đây chạy với context runas_app:s0, đọc /sdcard cũng bị từ chối.
# Nên đẩy qua /data/local/tmp (trung gian shell ghi được) rồi `run-as cp` vào filesDir.
TMP="/data/local/tmp/lv-asr"
INTERNAL_BENCH="files/bench"
REMOTE_MODELS_DIR="/data/data/$PKG/files/bench/models"
# FIXTURE_DIR cho phép bench trên bộ audio khác fixture TTS (ví dụ VIVOS giọng thật).
# Khi đổi, đẩy vào thư mục con riêng để không trộn file của hai bộ đo vào một lần chạy.
FIXTURE_DIR="${FIXTURE_DIR:-$ROOT/test/fixtures/wav}"
FIXTURE_TAG=""
if [ "$FIXTURE_DIR" != "$ROOT/test/fixtures/wav" ]; then
  FIXTURE_TAG="_$(basename "$FIXTURE_DIR")"
fi
REMOTE_WAV_DIR="/data/data/$PKG/files/bench/wav$FIXTURE_TAG"
THREADS="${THREADS:-0}"

# Serial của ADB không dây có thể chứa dấu cách ("adb-XXXX (2)._adb-tls-connect._tcp"),
# nên không được lấy $1; cắt đuôi "\tdevice" của cả dòng.
# Cùng một máy hay hiện hai lần (IP:port trực tiếp + endpoint mDNS), nên khi biết chắc
# serial thì chỉ đếm/kiểm đúng serial đó thay vì đòi "toàn hệ thống có 1 thiết bị".
mapfile -t DEVICES < <(adb devices | awk -v want="${ANDROID_SERIAL:-}" 'NR>1 && /[ \t]device$/ {
  sub(/[ \t]+device[ \t]*$/, "");
  if (want == "" || $0 == want) print}')
if [ ${#DEVICES[@]} -ne 1 ]; then
  echo "LỖI: cần đúng 1 thiết bị ở trạng thái device, đang thấy ${#DEVICES[@]}." >&2
  [ -n "${ANDROID_SERIAL:-}" ] && echo "LỖI: ANDROID_SERIAL=$ANDROID_SERIAL không khớp thiết bị nào." >&2
  adb devices -l >&2
  exit 1
fi
echo "Thiết bị: ${DEVICES[0]}"

MODELS=()
AUTO=0
for w in "${WANT[@]}"; do
  case "$w" in
    tiny) f="$MODEL_DIR/ggml-tiny-q5_1.bin" ;;
    base) f="$MODEL_DIR/ggml-base-q5_1.bin" ;;
    small) f="$MODEL_DIR/ggml-small-q5_1.bin" ;;
    # Fine-tune tiếng Việt: cùng cỡ base ở q5_1 nhưng WER 9,96 % so 30,28 % trên VIVOS.
    pho|phowhisper) f="$MODEL_DIR/ggml-PhoWhisper-base-q5_1.bin" ;;
    # auto: để harness tự chọn model theo ngôn ngữ từng file (đường chạy thật của app),
    # nên phải có cả hai file trong thư mục model trên máy.
    auto)
      AUTO=1
      for need in ggml-base-q5_1.bin ggml-PhoWhisper-base-q5_1.bin; do
        [ -f "$MODEL_DIR/$need" ] || { echo "LỖI: không thấy $MODEL_DIR/$need" >&2; exit 1; }
        MODELS+=("$MODEL_DIR/$need")
      done
      continue
      ;;
    *)    f="$MODEL_DIR/ggml-$w.bin" ;;
  esac
  [ -f "$f" ] || { echo "LỖI: không thấy $f" >&2; exit 1; }
  MODELS+=("$f")
done

adb shell mkdir -p "$TMP/models" "$TMP/wav"
adb shell run-as "$PKG" mkdir -p "$INTERNAL_BENCH/models" "$REMOTE_WAV_DIR"

for f in "${MODELS[@]}"; do
  base="$(basename "$f")"
  local_size=$(wc -c < "$f" | tr -d ' ')
  # Đẩy lại 57 MB mỗi lần rất phí: nếu file trên máy đã đúng kích thước thì bỏ qua.
  remote_size=$(adb shell "run-as $PKG stat -c %s \"$REMOTE_MODELS_DIR/$base\" 2>/dev/null" | tr -d '\r\n ' || true)
  if [ "$remote_size" = "$local_size" ]; then
    echo "Bỏ qua $base (đã có trên máy, $local_size B)"
    continue
  fi
  echo "Đẩy $base ($(du -h "$f" | cut -f1)) ..."
  # File lớn (>32 MB) hay làm rớt Wi-Fi ADB giữa đường; đẩy theo khối có retry.
  local_size_mb=$(( local_size / 1024 / 1024 ))
  if [ "$local_size_mb" -gt 32 ]; then
    bash "$(dirname "$0")/adb_push_chunked.sh" "$f" "$TMP/models" 8
  else
    adb push -q "$(winpath "$f")" "$TMP/models/$base"
  fi
  adb shell run-as "$PKG" cp "$TMP/models/$base" "$REMOTE_MODELS_DIR/"
done

for f in "$FIXTURE_DIR"/*.wav; do
  adb push -q "$(winpath "$f")" "$TMP/wav/$(basename "$f")"
  adb shell run-as "$PKG" cp "$TMP/wav/$(basename "$f")" "$REMOTE_WAV_DIR/"
done

# Chỉ lấy TÊN FILE: MODELS là đường dẫn nguồn trên máy dev, không phải path trên máy.
# Phải ghép thư mục cho TỪNG model: ghép một lần quanh cả danh sách thì model thứ 2
# trở đi chỉ còn tên trần (không có thư mục) và harness báo load_failed/exists=false.
REMOTE_MODELS=""
if [ "$AUTO" = 1 ]; then
  REMOTE_MODELS="auto"
else
  for f in "${MODELS[@]}"; do
    REMOTE_MODELS+="$REMOTE_MODELS_DIR/${f##*/},"
  done
  REMOTE_MODELS="${REMOTE_MODELS%,}"
fi

# Xoá output cũ: nếu còn file của lần chạy trước, vòng poll bên dưới thấy file
# "đã tồn tại" và kéo về JSON cũ ngay trong khi bench mới còn đang chạy.
adb shell run-as "$PKG" rm -f "$INTERNAL_BENCH/asr_bench_${LANG_ARG}.json"

echo "Chạy bench (language=$LANG_ARG, model=$REMOTE_MODELS, threads=$THREADS) ..."
EXTRA_ARGS=()
if [ "$AUTO" = 1 ]; then EXTRA_ARGS=(--es modeldir "$REMOTE_MODELS_DIR"); fi
adb shell am start -W -n "$PKG/.bench.AsrBenchActivity" \
  --es model "$REMOTE_MODELS" \
  --es wavdir "$REMOTE_WAV_DIR" \
  --es language "$LANG_ARG" \
  --ei threads "$THREADS" \
  "${EXTRA_ARGS[@]}" \
  --es out "/data/data/$PKG/files/bench/asr_bench_${LANG_ARG}.json" >/dev/null

# Activity tự finish khi xong; chờ file kết quả xuất hiện rồi pull.
READY=0
for _ in $(seq 1 120); do
  if ! adb get-state >/dev/null 2>&1; then
    echo "LỖI: thiết bị rơi khỏi adb khi đang chờ kết quả" >&2
    exit 1
  fi
  if adb shell "run-as $PKG test -s files/bench/asr_bench_${LANG_ARG}.json" 2>/dev/null; then
    READY=1
    break
  fi
  sleep 3
done
[ "$READY" = 1 ] || { echo "LỖI: hết thời gian chờ, không thấy file kết quả trên máy" >&2; exit 1; }

# Pull vào file tạm rồi mới thay file đích: nếu adb rớt giữa chừng thì `>` vào file
# đích sẽ truncate nó về 0 byte và xoá mất kết quả của lần chạy trước.
# OUT_NAME cho phép giữ riêng kết quả của một cấu hình (ví dụ bản định tuyến tự động)
# mà không ghi đè file JSON đã dùng để công bố số trong tài liệu.
OUT_LOCAL="$ROOT/test/quality/${OUT_NAME:-asr_ondevice_${LANG_ARG}}.json"
OUT_TMP="$OUT_LOCAL.part"
mkdir -p "$(dirname "$OUT_LOCAL")"
rm -f "$OUT_TMP"
adb exec-out run-as "$PKG" cat "files/bench/asr_bench_${LANG_ARG}.json" > "$OUT_TMP"

# `python` ở đây là bản Windows gốc, nó không hiểu đường dẫn kiểu MSYS (`/d/...`),
# nên phải đổi sang dạng `D:/...` trước khi truyền vào.
to_native() { cygpath -m "$1" 2>/dev/null || printf '%s' "$1"; }

if ! VALIDATE_ERR=$(python -c "import json,sys; json.load(open(sys.argv[1],encoding='utf-8'))" \
      "$(to_native "$OUT_TMP")" 2>&1); then
  echo "LỖI: kéo về không phải JSON hợp lệ ($(wc -c < "$OUT_TMP") byte): $VALIDATE_ERR" >&2
  echo "LỖI: giữ nguyên file cũ" >&2
  rm -f "$OUT_TMP"
  exit 1
fi

mv -f "$OUT_TMP" "$OUT_LOCAL"
echo "Kết quả: $OUT_LOCAL"

python - "$(to_native "$OUT_LOCAL")" <<'PY'
import json, sys
d = json.load(open(sys.argv[1], encoding="utf-8"))
print(f"\nthreads={d.get('threads')} cpu={d.get('cpu_count')} whisper={d.get('whisper_version')}")
print(f"{'model':22} {'file':10} {'lang':6} {'audio':>7} {'asr':>8} {'RTF':>6}  text")
for r in d.get("runs", []):
    if r.get("error"):
        print(f"{r.get('model','?'):22} {'-':10} {'-':6} {'-':>7} {'-':>8} {'-':>6}  {r['error']} "
              f"(exists={r.get('exists')} bytes={r.get('bytes')})")
        continue
    audio, asr = r.get("audio_ms", 0), r.get("asr_ms", 0)
    rtf = asr / audio if audio else 0
    print(f"{r['model']:22} {r['file']:10} {r.get('language',''):6} "
          f"{audio/1000:6.2f}s {asr/1000:7.2f}s {rtf:6.2f}  {r.get('text','')}")
PY
