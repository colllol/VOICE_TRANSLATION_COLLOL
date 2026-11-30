#!/usr/bin/env bash
# Đóng gói bản build Android hiện tại thành một GitHub Release và đính kèm APK.
#
# Vì sao có script này thay vì gõ tay: mỗi bản build cần cùng một quy trình
# (build → tag → push tag → tạo release → đính APK → in checksum). Gõ tay dễ
# quên push tag, dễ đính nhầm APK cũ, và không ai biết bản phát hành ứng với
# commit nào. Script ghi lại đúng số đo đó vào phần mô tả release.
#
# Cách dùng:
#   scripts/release_android.sh                # build lại rồi phát hành
#   scripts/release_android.sh --no-build     # dùng APK đã build sẵn
#   scripts/release_android.sh --build-number 7
#
# Tag có dạng v<versionName>-b<N>, N tự tăng theo tag đã có. Release luôn là
# prerelease: APK ký bằng debug key, chỉ để cài thử, không phải bản phát hành
# cho người dùng cuối.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

RELEASE_BRANCH="${RELEASE_BRANCH:-voice-plugin-v2}"
SKIP_BUILD=0
ALLOW_DIRTY=0
BUILD_NO=""

usage() {
    cat <<'EOF'
Đóng gói bản build Android hiện tại thành một GitHub Release kèm APK.

  scripts/release_android.sh                 build lại rồi phát hành
  scripts/release_android.sh --no-build      dùng APK đã build sẵn
  scripts/release_android.sh --build-number 7
  scripts/release_android.sh --allow-dirty   cho phép working tree bẩn

Tag có dạng v<versionName>-b<N>, N tự tăng theo tag đã có. Release luôn là
prerelease: APK ký bằng debug key, chỉ để cài thử, không phải bản phát hành
cho người dùng cuối.
EOF
}

while [ $# -gt 0 ]; do
    case "$1" in
        --no-build) SKIP_BUILD=1 ;;
        --allow-dirty) ALLOW_DIRTY=1 ;;
        --build-number)
            BUILD_NO="${2:-}"
            [ -n "$BUILD_NO" ] || { echo "LỖI: --build-number cần một số" >&2; exit 2; }
            shift
            ;;
        -h|--help) usage; exit 0 ;;
        *) echo "LỖI: tham số lạ '$1'" >&2; usage; exit 2 ;;
    esac
    shift
done

say() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
die() { printf '\n\033[31mLỖI: %s\033[0m\n' "$*" >&2; exit 1; }

# --------------------------------------------------------------- kiểm tra ----

say "Kiểm tra điều kiện"

command -v gh >/dev/null || die "thiếu gh CLI (https://cli.github.com)"
gh auth status >/dev/null 2>&1 || die "gh chưa đăng nhập — chạy: gh auth login"

REPO="$(gh repo view --json nameWithOwner -q .nameWithOwner)"
echo "repo:            $REPO"
echo "nhánh phát hành: $RELEASE_BRANCH"

# Working tree bẩn nghĩa là APK sắp đóng gói có thể chứa code chưa commit →
# release sẽ trỏ tới commit không chứa đúng thứ đã build. Chặn mặc định.
if [ -n "$(git status --porcelain)" ] && [ "$ALLOW_DIRTY" -eq 0 ]; then
    git status --short
    die "working tree chưa sạch — commit trước, hoặc dùng --allow-dirty nếu chấp nhận"
fi

VERSION="$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' android/app/build.gradle.kts | head -1)"
[ -n "$VERSION" ] || die "không đọc được versionName trong android/app/build.gradle.kts"

# Tag phải trỏ tới commit đã có trên remote, nếu không GitHub sẽ tạo release
# cho một commit mà người khác không thấy trong nhánh.
git fetch -q origin "$RELEASE_BRANCH" 2>/dev/null || true
git rev-parse --verify -q "origin/$RELEASE_BRANCH" >/dev/null \
    || die "không có origin/$RELEASE_BRANCH — push nhánh trước"
git merge-base --is-ancestor HEAD "origin/$RELEASE_BRANCH" \
    || die "HEAD chưa có trên origin/$RELEASE_BRANCH — chạy: git push origin $RELEASE_BRANCH"

if [ -z "$BUILD_NO" ]; then
    # Chưa có tag nào thì `grep` trả 1, và với `pipefail` cả pipeline thất bại —
    # dưới `set -e` là script chết im lặng. Phải cho phép rỗng.
    LAST="$(git tag -l "v${VERSION}-b*" \
        | sed -E "s/^v${VERSION}-b([0-9]+)$/\1/" \
        | grep -E '^[0-9]+$' | sort -n | tail -1 || true)"
    BUILD_NO=$(( ${LAST:-0} + 1 ))
fi

TAG="v${VERSION}-b${BUILD_NO}"
TITLE="LiveVoice ${VERSION} — build ${BUILD_NO}"
APK="android/app/build/outputs/apk/debug/app-debug.apk"

git rev-parse -q --verify "refs/tags/$TAG" >/dev/null && die "tag $TAG đã tồn tại"
echo "tag:             $TAG"

# ------------------------------------------------------------------- build ----

if [ "$SKIP_BUILD" -eq 0 ]; then
    say "Build APK debug"
    ( cd android && ./gradlew :app:assembleDebug )
else
    say "Bỏ qua build (--no-build)"
fi

[ -f "$APK" ] || die "không thấy $APK"
APK_BYTES="$(wc -c < "$APK" | tr -d ' ')"
APK_SHA="$(sha256sum "$APK" | cut -d' ' -f1)"

# Asset phải mang tên có phiên bản: `gh release create file#label` chỉ đặt NHÃN
# hiển thị, file tải về vẫn tên gốc `app-debug.apk` — người dùng tải ba bản về
# sẽ có ba file trùng tên. Phải copy sang tên thật rồi upload.
ASSET_NAME="livevoice-${VERSION}-b${BUILD_NO}-debug.apk"
OUT_DIR="android/build/release"
mkdir -p "$OUT_DIR"
cp "$APK" "$OUT_DIR/$ASSET_NAME"

echo "APK:             $APK"
echo "asset:           $ASSET_NAME"
echo "dung lượng:      $APK_BYTES bytes"
echo "sha256:          $APK_SHA"

# --------------------------------------------------------------- changelog ----

PREV_TAG="$(git describe --tags --abbrev=0 2>/dev/null || true)"
if [ -n "$PREV_TAG" ]; then
    RANGE="${PREV_TAG}..HEAD"
    SINCE_NOTE="Thay đổi so với \`${PREV_TAG}\`:"
else
    RANGE="HEAD"
    SINCE_NOTE="Thay đổi (chưa có tag trước đó):"
fi

NOTES_DIR="android/build"
mkdir -p "$NOTES_DIR"
NOTES="$NOTES_DIR/release-notes-${TAG}.md"

{
    echo "Bản build Android **${VERSION}** (build ${BUILD_NO}), cài thử trên máy thật."
    echo
    echo "| | |"
    echo "|---|---|"
    echo "| Commit | \`$(git rev-parse --short HEAD)\` |"
    echo "| Nhánh | \`${RELEASE_BRANCH}\` |"
    echo "| Ngày build | $(date '+%Y-%m-%d %H:%M %Z') |"
    echo "| APK | \`livevoice-${VERSION}-b${BUILD_NO}-debug.apk\` |"
    echo "| Dung lượng | ${APK_BYTES} bytes |"
    echo "| SHA-256 | \`${APK_SHA}\` |"
    echo "| ABI | arm64-v8a |"
    echo
    echo "> APK ký bằng **debug key**, không phải bản phát hành cho người dùng cuối."
    echo "> Chỉ cài được máy arm64-v8a, Android 8.0 (API 26) trở lên."
    echo
    echo "### Kiểm tra trước khi cài"
    echo
    echo '```bash'
    echo "sha256sum livevoice-${VERSION}-b${BUILD_NO}-debug.apk"
    echo "# phải ra ${APK_SHA}"
    echo '```'
    echo
    echo "### ${SINCE_NOTE}"
    echo
    git --no-pager log --no-merges --pretty=format:'- %s (`%h`)' "$RANGE"
    echo
} > "$NOTES"

# ------------------------------------------------------- tag + release --------

say "Tạo và push tag $TAG"
git tag -a "$TAG" -m "$TITLE"
git push origin "$TAG"

say "Tạo GitHub Release"
# --prerelease: bản build thử, không được GitHub coi là "Latest release".
# --target: không có cờ này GitHub ghi target_commitish = nhánh mặc định (main),
# nên release của nhánh này lại trỏ về main — người xem không tìm ra commit.
gh release create "$TAG" \
    "$OUT_DIR/$ASSET_NAME" \
    --repo "$REPO" \
    --title "$TITLE" \
    --notes-file "$NOTES" \
    --prerelease \
    --target "$RELEASE_BRANCH"

# --------------------------------------------------------------- xác minh ----

say "Xác minh asset đã lên"
gh release view "$TAG" --repo "$REPO" --json url,isPrerelease,assets \
    -q '"url:        \(.url)\nprerelease: \(.isPrerelease)\nasset:      \(.assets[0].name) — \(.assets[0].size) bytes (\(.assets[0].state))"'

# Kiểm cả tên lẫn dung lượng: GitHub có thể nhận file nhưng sai tên, và một
# release sai tên thì người dùng không biết mình đang tải bản nào.
[ "$(gh release view "$TAG" --repo "$REPO" --json assets -q '.assets[0].name')" = "$ASSET_NAME" ] \
    || die "tên asset trên GitHub khác '$ASSET_NAME'"
[ "$(gh release view "$TAG" --repo "$REPO" --json assets -q '.assets[0].size')" = "$APK_BYTES" ] \
    || die "dung lượng asset trên GitHub khác file local — kiểm tra lại"

# Release phải trỏ về đúng nhánh phát hành, không phải nhánh mặc định.
TARGET="$(gh api "repos/$REPO/releases/tags/$TAG" -q .target_commitish)"
[ "$TARGET" = "$RELEASE_BRANCH" ] || die "release trỏ về '$TARGET', không phải '$RELEASE_BRANCH'"

echo
echo "Xong. Tải tại: $(gh release view "$TAG" --repo "$REPO" --json url -q .url)"
