#!/usr/bin/env bash
# 탈퇴 문서 삭제 기한 확인·자동 삭제 Lambda 패키지(ZIP)를 결정적으로 만들고 해시·manifest를 쓴다 (RPL-633, build 단계 전용).
# 배포하지 않는다. 업로드·Lambda 갱신·일정 켜기는 이 스크립트 밖의 승인된 단계가 맡는다.
#
# 사용법: scripts/dev_ai_withdrawal_package.sh --out <zip 경로> --manifest <txt 경로>
#   --out       zip을 쓸 경로. 이미 있으면 덮어쓰지 않고 중단한다.
#   --manifest  manifest를 쓸 경로. 이미 있으면 중단한다.
# 출력(stdout): manifest 줄. 모든 검사가 끝난 뒤 마지막에만 출력한다(이 줄이 나왔다는 것이 성공의 근거).
#
# 계약
# - AWS 호출·토큰·비밀값을 쓰지 않는다. 계정 번호·버킷 이름·ARN도 manifest에 넣지 않는다.
# - 입력은 git HEAD에 추적되는 세 파일뿐이다(git show HEAD:<path>). 입력에 커밋되지 않은 변경이나
#   추적되지 않은 파일이 있으면 중단한다. ZIP은 커밋된 HEAD에만 묶는다.
# - ZIP 루트에 세 파일을 평면으로 둔다. 두 처리기가 dev_ai_account_erasure를 같은 디렉터리에서 import한다.
#   처리기: dev_ai_withdrawal_deadline_check.handler(읽기만), dev_ai_withdrawal_hub_erase.handler(기본은 점검만).
# - 같은 HEAD면 같은 ZIP(같은 SHA-256)이 나온다. 고정 값: TZ=UTC, LC_ALL=C, mtime epoch 0,
#   파일 644, 항목 이름 C locale 정렬, 디렉터리 항목 없음(-D), 추가 속성 없음(-X).
# - manifest 키(각각 한 번씩):
#     head_sha                      원본 커밋 전체 SHA
#     package_zip                   ZIP 파일 이름
#     package_sha256                ZIP의 SHA-256 16진수
#     package_source_code_hash      같은 해시를 base64로 적은 값 (Terraform source_code_hash 형식)
#     package_bytes                 ZIP 크기
#     source_sha256_<파일 이름>      ZIP에 든 각 파일의 SHA-256
set -euo pipefail
export TZ=UTC LC_ALL=C
umask 022
# zip은 ZIPOPT 환경변수로 옵션을 더 받는다. 호출자 환경이 결과를 바꾸지 못하게 지운다.
unset ZIPOPT

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

# 패키지에 들어가는 파일(저장소 경로). 바꾸면 Terraform 모듈의 zip 구성 설명도 함께 고친다.
PACKAGE_FILES=(dev_ai_account_erasure.py dev_ai_withdrawal_deadline_check.py dev_ai_withdrawal_hub_erase.py)

OUT=""
MANIFEST=""

log() { printf '%s\n' "$*" >&2; }
die() { printf '중단: %s\n' "$*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --out) [ $# -ge 2 ] || die "--out 값이 없습니다."; OUT="$2"; shift 2 ;;
    --manifest) [ $# -ge 2 ] || die "--manifest 값이 없습니다."; MANIFEST="$2"; shift 2 ;;
    -h|--help) sed -n '2,6p' "$0" >&2; exit 0 ;;
    *) die "알 수 없는 옵션: $1" ;;
  esac
done

[ -n "$OUT" ] || die "--out이 없습니다."
[ -n "$MANIFEST" ] || die "--manifest가 없습니다."
case "$OUT" in /*) ;; *) OUT="$PWD/$OUT" ;; esac
case "$MANIFEST" in /*) ;; *) MANIFEST="$PWD/$MANIFEST" ;; esac
case "$OUT" in *.zip) ;; *) die "--out 파일 이름은 .zip으로 끝나야 합니다: $OUT" ;; esac
for target in "$OUT" "$MANIFEST"; do
  if [ -e "$target" ] || [ -L "$target" ]; then
    die "$target 파일이 이미 있어 중단합니다. 기존 파일은 덮어쓰지 않습니다."
  fi
done

command -v git >/dev/null 2>&1 || die "git이 필요합니다."
command -v zip >/dev/null 2>&1 || die "zip이 필요합니다."
command -v unzip >/dev/null 2>&1 || die "unzip이 필요합니다(zip 검사용)."
command -v sha256sum >/dev/null 2>&1 || die "sha256sum이 필요합니다."
command -v python3 >/dev/null 2>&1 || die "python3이 필요합니다(base64 변환용)."

PATHS=()
for name in "${PACKAGE_FILES[@]}"; do PATHS+=("scripts/$name"); done

HEAD_SHA="$(git -C "$REPO_DIR" rev-parse --verify HEAD)" || die "HEAD를 읽지 못했습니다."
dirty="$(git -C "$REPO_DIR" status --porcelain --untracked-files=all -- "${PATHS[@]}")" \
  || die "git 상태를 확인하지 못했습니다."
if [ -n "$dirty" ]; then
  printf '%s\n' "$dirty" >&2
  die "패키지 입력에 커밋되지 않은 변경이나 추적되지 않은 파일이 있어 중단합니다. ZIP은 커밋된 HEAD에만 묶습니다."
fi

WORK="$(mktemp -d "${TMPDIR:-/tmp}/rh-withdrawal-zip.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
STAGE="$WORK/stage"
mkdir -p "$STAGE" "$(dirname "$OUT")" "$(dirname "$MANIFEST")"

# 추적 중인 blob을 HEAD의 트리 항목에서 직접 꺼낸다(작업 트리 파일의 시각·권한과 무관).
# 모드는 일반 파일(100644·100755)만 받는다. 심볼릭 링크(120000)·서브모듈(160000)이면 중단한다.
for name in "${PACKAGE_FILES[@]}"; do
  entry="$(git -C "$REPO_DIR" ls-tree HEAD -- "scripts/$name")" || die "HEAD 트리를 읽지 못했습니다."
  mode="$(printf '%s\n' "$entry" | awk '{print $1}')"
  type="$(printf '%s\n' "$entry" | awk '{print $2}')"
  blob="$(printf '%s\n' "$entry" | awk '{print $3}')"
  case "$mode" in
    100644|100755) ;;
    *) die "scripts/$name 의 모드가 일반 파일이 아닙니다(${mode:-없음}). 심볼릭 링크·서브모듈은 패키지에 넣지 않습니다." ;;
  esac
  [ "$type" = blob ] || die "scripts/$name 이 파일(blob)이 아닙니다."
  git -C "$REPO_DIR" cat-file blob "$blob" > "$STAGE/$name" || die "HEAD에서 $name 내용을 읽지 못했습니다."
done
find "$STAGE" -exec touch -h -d @0 {} +
find "$STAGE" -type f -exec chmod 644 {} +

# 결정적 ZIP: 항목 이름을 C locale로 정렬하고, 디렉터리 항목(-D)과 추가 속성(-X)을 뺀다.
# 무압축(-0)이라 압축 구현의 영향을 받지 않는다. Info-ZIP 3.0에서 확인했다.
# 다른 zip 버전은 헤더가 달라 해시가 다를 수 있다. 이 스크립트의 해시는 zip 3.0 기준이다.
SORTED_NAMES="$(printf '%s\n' "${PACKAGE_FILES[@]}" | LC_ALL=C sort)"
( cd "$STAGE" && printf '%s\n' "$SORTED_NAMES" | zip -X -D -0 -q -@ "$OUT" ) || die "zip 생성에 실패했습니다."

# 만든 ZIP 검사: 무결성, 항목이 정확히 세 파일인지. 실패하면 만든 ZIP을 지운다.
if ! unzip -tqq "$OUT" >/dev/null 2>&1; then
  rm -f "$OUT"
  die "ZIP 무결성 검사에 실패했습니다(zip은 삭제했습니다)."
fi
LIST="$(unzip -Z1 "$OUT")" || { rm -f "$OUT"; die "ZIP 목록을 읽지 못했습니다(zip은 삭제했습니다)."; }
if [ "$LIST" != "$SORTED_NAMES" ]; then
  rm -f "$OUT"
  die "ZIP 항목이 기대한 세 파일과 다릅니다(zip은 삭제했습니다): $LIST"
fi

PACKAGE_SHA256="$(sha256sum "$OUT" | awk '{print $1}')"
[[ "$PACKAGE_SHA256" =~ ^[0-9a-f]{64}$ ]] || die "SHA-256을 계산하지 못했습니다."
SOURCE_CODE_HASH="$(python3 -I -c 'import base64, sys; print(base64.b64encode(bytes.fromhex(sys.argv[1])).decode())' "$PACKAGE_SHA256")"
PACKAGE_BYTES="$(stat -c %s "$OUT")"

{
  printf 'head_sha=%s\n' "$HEAD_SHA"
  printf 'package_zip=%s\n' "$(basename "$OUT")"
  printf 'package_sha256=%s\n' "$PACKAGE_SHA256"
  printf 'package_source_code_hash=%s\n' "$SOURCE_CODE_HASH"
  printf 'package_bytes=%s\n' "$PACKAGE_BYTES"
  for name in "${PACKAGE_FILES[@]}"; do
    printf 'source_sha256_%s=%s\n' "$name" "$(sha256sum "$STAGE/$name" | awk '{print $1}')"
  done
} > "$MANIFEST"

log "ZIP 생성 완료: 항목 ${PACKAGE_FILES[*]}, 크기 $PACKAGE_BYTES 바이트"
cat "$MANIFEST"
