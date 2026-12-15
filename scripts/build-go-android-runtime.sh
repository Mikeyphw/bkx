#!/usr/bin/env bash
set -euo pipefail
repo="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
out_root="${1:?usage: build-go-android-runtime.sh OUTPUT_JNILIBS_DIR [ABI] [NDK_DIR]}"
abi=${2:-arm64-v8a}
ndk=${3:-}
case "$abi" in
  arm64-v8a) arch=arm64; machine=183 ;;
  x86_64)
    [[ ${BKX_INSTRUMENTATION_ONLY:-0} == 1 && ${BKX_UNSIGNED_CI_RELEASE:-0} != 1 ]] || { echo 'x86_64 is instrumentation-only' >&2; exit 64; }
    arch=amd64; machine=62
    [[ -f "$ndk/source.properties" ]] && grep -Eq '^Pkg\.Revision[[:space:]]*=[[:space:]]*29\.0\.14206865[[:space:]]*$' "$ndk/source.properties" || { echo 'x86_64 instrumentation requires pinned NDK r29' >&2; exit 64; }
    cc="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android24-clang"
    [[ -x "$cc" ]] || { echo 'x86_64 Android NDK compiler unavailable' >&2; exit 64; }
    expected_go=$(python3 "$repo/scripts/verify-bclone-source-lock.py" "$repo/config/bclone-android-source.lock" --field go_version)
    [[ $(GOTOOLCHAIN=local go env GOVERSION) == "$expected_go" ]] || { echo "x86_64 instrumentation requires $expected_go" >&2; exit 64; }
    ;;
  *) echo "Unsupported BKX ABI: $abi" >&2; exit 64 ;;
esac
[[ ! -e "$out_root/arm64-v8a" || "$abi" == arm64-v8a ]] && [[ ! -e "$out_root/x86_64" || "$abi" == x86_64 ]] || { echo 'Mixed ABI output directory refused' >&2; exit 64; }
out="$out_root/$abi/libbkxgo.so"
commit="${BKX_BUILD_COMMIT:-}"
if [[ -z "$commit" ]]; then
  if git -C "$repo" rev-parse --short=12 HEAD >/dev/null 2>&1; then
    commit="$(git -C "$repo" rev-parse --short=12 HEAD)"
  else
    commit="unknown"
  fi
fi
if [[ "$commit" == "dev" || "$commit" == "unknown" ]]; then
  echo "BKX_BUILD_COMMIT must be a real Git revision for Android runtime packaging" >&2
  exit 64
fi
if [[ "$abi" == x86_64 ]]; then
    head=$(git -C "$repo" rev-parse HEAD)
    [[ "$commit" == "$head" || "$commit" == "${head:0:12}" ]] || { echo 'Instrumentation source identity mismatch' >&2; exit 64; }
    [[ -z $(git -C "$repo" status --porcelain --untracked-files=normal) ]] || { echo 'Instrumentation source checkout is not clean' >&2; exit 64; }
fi
mkdir -p "$(dirname -- "$out")"
tmp="$(mktemp "${TMPDIR:-/tmp}/bkx-go-android-runtime.XXXXXX")"
test_cache=""
cleanup() { rm -f "$tmp"; [[ -z "$test_cache" ]] || rm -rf "$test_cache"; }
trap cleanup EXIT HUP INT TERM
if [[ "$abi" == x86_64 ]]; then
    test_cache=$(mktemp -d "${TMPDIR:-/tmp}/bkx-go-amd64-cache.XXXXXX")
fi
(
  cd "$repo"
  if [[ "$abi" == x86_64 ]]; then
    export GOENV=off GOEXPERIMENT=
    export CGO_CFLAGS="-O2 -fPIC" CGO_CPPFLAGS= CGO_CXXFLAGS="-O2 -fPIC" CGO_LDFLAGS="-fuse-ld=lld"
    # Android/amd64 requires external linking; use the actual NDK, not host libc.
    GOTOOLCHAIN=local GOWORK=off GOFLAGS= go mod download
    GOTOOLCHAIN=local GOWORK=off GOFLAGS= go mod verify
    CGO_ENABLED=1 GOOS=android GOARCH=amd64 GOAMD64=v1 CC="$cc" GOTOOLCHAIN=local GOWORK=off GOFLAGS= GOCACHE="$test_cache" \
      go build -mod=readonly -tags netgo,osusergo -trimpath -buildmode=pie -buildvcs=false \
      -ldflags="-buildid= -X bkx/internal/version.Commit=$commit -linkmode=external -extldflags=-Wl,-z,max-page-size=16384,-z,common-page-size=16384" \
      -o "$tmp" ./cmd/bkx
  else
  CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build \
    -trimpath \
    -buildmode=pie \
    -buildvcs=false \
    -ldflags="-buildid= -X bkx/internal/version.Commit=$commit" \
    -o "$tmp" ./cmd/bkx
  fi
)
meta="$(go version -m "$tmp")"
printf '%s\n' "$meta" | grep -Eq '^[[:space:]]*build[[:space:]]+GOOS=android$'
printf '%s\n' "$meta" | grep -Eq "^[[:space:]]*build[[:space:]]+GOARCH=$arch$"
magic="$(od -An -tx1 -N4 "$tmp" | tr -d '[:space:]')"
test "$magic" = 7f454c46 || { echo 'BKX Go Android runtime is not ELF' >&2; exit 1; }
byte_order="$(od -An -tu1 -j5 -N1 "$tmp" | tr -d '[:space:]')"
test "$byte_order" = 1 || { echo 'BKX Go Android runtime must be little-endian ELF' >&2; exit 1; }
actual_machine="$(od -An -tu2 -j18 -N2 "$tmp" | tr -d '[:space:]')"
test "$actual_machine" = "$machine" || { echo "BKX Go Android runtime e_machine=$actual_machine, expected $machine ($abi)" >&2; exit 1; }
python3 "$repo/scripts/verify-bkx-go-android-executable.py" "$tmp" --abi "$abi"
chmod 0755 "$tmp"
mv -f "$tmp" "$out"
cleanup
trap - EXIT HUP INT TERM
printf '%s\n' "$out"
