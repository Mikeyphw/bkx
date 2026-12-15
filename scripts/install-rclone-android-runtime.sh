#!/usr/bin/env bash
set -euo pipefail

# Build the latest stable release published by the official bclone fork instead of
# packaging a Linux binary or rclone's upstream Android testbuild. The release tag is
# resolved at build time, then locked to the exact Git commit advertised by the bclone
# repository for the duration of this invocation. Go dependencies remain constrained by
# that release's go.mod/go.sum and are verified before the Android/arm64 build.

readonly BCLONE_REPOSITORY="https://github.com/BenjiThatFoxGuy/bclone.git"
readonly BCLONE_LATEST_RELEASE_URL="https://github.com/BenjiThatFoxGuy/bclone/releases/latest"
readonly RCLONE_ANDROID_API="24"

readonly BKX_ANDROID_PAGE_SIZE="16384"
readonly BKX_REQUIRED_NDK_REVISION="29.0.14206865"

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
# shellcheck source=scripts/rclone-runtime-contract.sh
source "$script_dir/rclone-runtime-contract.sh"
readonly native_page_verifier="$script_dir/verify-native-page-size.go"

fail() {
    local code=$1
    local stage=$2
    shift 2
    printf 'BKX bclone runtime install failed [%s]: %s\n' "$stage" "$*" >&2
    exit "$code"
}

run_native_page_verifier() {
    env GOTOOLCHAIN=local go run "$native_page_verifier" "$@"
}

if [[ $# -lt 1 || $# -gt 4 ]]; then
    echo "usage: $0 <jni-output-directory> [ndk-directory] [provenance-output-directory] [abi]" >&2
    exit 64
fi

output_root=$1
ndk_root=${2:-${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}}
provenance_output_root=${3:-}
abi=${4:-arm64-v8a}
case "$abi" in
    arm64-v8a) RCLONE_ANDROID_ARCH=arm64; target_prefix=aarch64 ;;
    x86_64)
        [[ ${BKX_INSTRUMENTATION_ONLY:-0} == 1 && ${BKX_UNSIGNED_CI_RELEASE:-0} != 1 ]] || fail 64 abi 'x86_64 is instrumentation-only'
        [[ ${BKX_RCLONE_REQUIRE_LOCK:-0} == 1 && -n ${BKX_RCLONE_SOURCE_LOCK:-} ]] || fail 65 lock 'x86_64 requires reviewed source lock'
        cmp -s "$BKX_RCLONE_SOURCE_LOCK" "$script_dir/../config/bclone-android-source.lock" || fail 65 lock 'instrumentation must use the repository reviewed source lock'
        [[ -z ${BKX_RCLONE_CC:-} && -z ${BKX_RCLONE_CXX:-} ]] || fail 64 toolchain 'instrumentation refuses compiler overrides'
        RCLONE_ANDROID_ARCH=amd64; target_prefix=x86_64 ;;
    *) fail 64 abi 'unsupported Android ABI' ;;
esac
readonly RCLONE_ANDROID_ARCH target_prefix
[[ ! -e "$output_root/arm64-v8a" || "$abi" == arm64-v8a ]] && [[ ! -e "$output_root/x86_64" || "$abi" == x86_64 ]] || fail 64 abi 'mixed ABI output directory refused'
output_dir="$output_root/$abi"
target="$output_dir/libbkxrclone_exec.so"
tmp_target="$target.tmp.$$"
packaged_provenance=""
if [[ -n "$provenance_output_root" ]]; then
    packaged_provenance="$provenance_output_root/bkx-rclone-runtime.properties"
fi
mkdir -p "$output_dir"
[[ -z "$provenance_output_root" ]] || mkdir -p "$provenance_output_root"
[[ -z "$packaged_provenance" ]] || rm -f "$packaged_provenance"
trap 'rm -f "$tmp_target"' EXIT HUP INT TERM

fetch_text() {
    local url=$1
    if command -v curl >/dev/null 2>&1; then
        curl --fail --location --retry 3 --retry-delay 2 --silent --show-error "$url"
    elif command -v wget >/dev/null 2>&1; then
        wget --tries=3 --timeout=30 --quiet --output-document=- "$url"
    else
        fail 69 fetch 'curl or wget is required to resolve the latest bclone release'
    fi
}

resolve_latest_release_marker() {
    if command -v curl >/dev/null 2>&1; then
        # GitHub redirects /releases/latest to the current non-draft,
        # non-prerelease release. Parsing the effective URL avoids an API token
        # or unauthenticated API rate-limit dependency.
        curl --fail --location --retry 3 --retry-delay 2 --silent --show-error \
            --output /dev/null --write-out '%{url_effective}' "$BCLONE_LATEST_RELEASE_URL"
    else
        # wget does not expose curl's url_effective primitive portably; parsing
        # the redirected release HTML title is the compatibility fallback.
        fetch_text "$BCLONE_LATEST_RELEASE_URL"
    fi
}

BCLONE_TAG=""
BCLONE_COMMIT=""
BCLONE_SHORT_COMMIT=""
RCLONE_VERSION=""
cache_root=""
cached_runtime=""
provenance_file=""
module_cache=""
build_cache=""

resolve_latest_bclone_release() {
    local latest_text refs direct peeled
    latest_text=$(resolve_latest_release_marker) ||
        fail 69 resolve 'could not resolve the latest bclone GitHub release'
    BCLONE_TAG=$(bkx_bclone_extract_release_tag "$latest_text") ||
        fail 65 resolve 'bclone latest release page did not contain a stable vX.Y.Z tag'
    RCLONE_VERSION=${BCLONE_TAG#v}

    command -v git >/dev/null 2>&1 || fail 69 resolve 'git is required to resolve the latest bclone release commit'
    refs=$(git ls-remote --tags "$BCLONE_REPOSITORY" \
        "refs/tags/$BCLONE_TAG" "refs/tags/$BCLONE_TAG^{}") || \
        fail 69 resolve "could not resolve bclone tag $BCLONE_TAG"
    peeled=$(awk '$2 ~ /\^\{\}$/ {print $1; exit}' <<<"$refs")
    direct=$(awk -v ref="refs/tags/$BCLONE_TAG" '$2 == ref {print $1; exit}' <<<"$refs")
    BCLONE_COMMIT=${peeled:-$direct}
    [[ "$BCLONE_COMMIT" =~ ^[0-9a-fA-F]{40}$ ]] || \
        fail 65 resolve "bclone tag $BCLONE_TAG did not resolve to a Git commit"
    BCLONE_COMMIT=${BCLONE_COMMIT,,}
    BCLONE_SHORT_COMMIT=${BCLONE_COMMIT:0:12}

    local cache_base
    cache_base="${BKX_RCLONE_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/bkx/rclone}"
    cache_root="$cache_base/bclone/${BCLONE_TAG}-${BCLONE_SHORT_COMMIT}/android-${RCLONE_ANDROID_API}-${RCLONE_ANDROID_ARCH}-16k"
    cached_runtime="$cache_root/libbkxrclone_exec.so"
    provenance_file="$cache_root/bclone-provenance.txt"
    module_cache="$cache_base/go-module-cache"
    build_cache="$cache_base/go-build-cache"
    [[ "$abi" != x86_64 ]] || build_cache="$cache_base/go-build-cache-instrumentation-amd64"
    mkdir -p "$cache_root" "$module_cache" "$build_cache"

    printf 'BKX rclone-compatible runtime: latest bclone release %s (%s)\n' \
        "$BCLONE_TAG" "$BCLONE_COMMIT" >&2
}

validate_provenance() {
    [[ -s "$provenance_file" ]] || return 1
    grep -Fqx "repository=$BCLONE_REPOSITORY" "$provenance_file" &&
        grep -Fqx "tag=$BCLONE_TAG" "$provenance_file" &&
        grep -Fqx "commit=$BCLONE_COMMIT" "$provenance_file" &&
        grep -Fqx "resolution=$BCLONE_RESOLUTION" "$provenance_file" &&
        grep -Fqx "android_arch=$RCLONE_ANDROID_ARCH" "$provenance_file" &&
        { [[ "$BCLONE_RESOLUTION" != "reviewed-source-lock" ]] || {
            grep -Fqx "go_toolchain=$BCLONE_GO_TOOLCHAIN" "$provenance_file" &&
            grep -Fqx "ndk_revision=$BCLONE_NDK_REVISION" "$provenance_file";
        }; }
}

publish_provenance() {
    [[ -z "$packaged_provenance" ]] && return 0
    local tmp="$packaged_provenance.tmp.$$"
    cp -f "$provenance_file" "$tmp"
    chmod 0644 "$tmp"
    mv -f "$tmp" "$packaged_provenance"
}

validate_runtime() {
    local runtime=$1
    local build_info version_output
    [[ -s "$runtime" ]] || return 1
    validate_provenance || return 1
    run_native_page_verifier runtime --abi "$abi" --version "$RCLONE_VERSION" --min-page-size "$BKX_ANDROID_PAGE_SIZE" "$runtime" >/dev/null || return 1
    python3 "$script_dir/verify-bkx-go-android-executable.py" "$runtime" --abi "$abi" >/dev/null || return 1
    build_info=$(go version -m "$runtime" 2>&1) || return 1
    bkx_rclone_validate_build_info "$build_info" "$BCLONE_COMMIT" "$RCLONE_ANDROID_ARCH" || return 1
    # On the Android/Termux host we can execute the exact runtime as an additional
    # dynamic-linker/API proof. Cross-host validation retains the static proofs.
    if [[ -d /system && -e /system/bin/linker64 && ( "$abi" == arm64-v8a && $(uname -m) == aarch64 || "$abi" == x86_64 && $(uname -m) == x86_64 ) ]]; then
        version_output=$("$runtime" version 2>&1) || return 1
        bkx_rclone_validate_version_output "$version_output" "$RCLONE_VERSION" "$RCLONE_ANDROID_ARCH" || return 1
    fi
}

# A qualified hosted release is forbidden from resolving the mutable latest pointer.
# The lock is source-controlled; GitHub also verifies the tag has not been moved.
BCLONE_RESOLUTION="github-latest-stable-release"
BCLONE_GO_TOOLCHAIN=""
BCLONE_NDK_REVISION=""
resolve_reviewed_bclone_release() {
    local lock=$1
    local validator="$script_dir/verify-bclone-source-lock.py"
    [[ -f "$lock" && ! -L "$lock" ]] || fail 65 lock 'reviewed bclone lock is absent or a symlink'
    python3 "$validator" "$lock" >/dev/null || fail 65 lock 'reviewed bclone source lock is invalid'
    BCLONE_TAG=$(python3 "$validator" "$lock" --field tag) || fail 65 lock 'missing tag'
    BCLONE_COMMIT=$(python3 "$validator" "$lock" --field commit) || fail 65 lock 'missing commit'
    BCLONE_GO_TOOLCHAIN=$(python3 "$validator" "$lock" --field go_version) || fail 65 lock 'missing Go toolchain'
    BCLONE_NDK_REVISION=$(python3 "$validator" "$lock" --field ndk_revision) || fail 65 lock 'missing NDK revision'
    BCLONE_RESOLUTION="reviewed-source-lock"
    RCLONE_VERSION=${BCLONE_TAG#v}
    BCLONE_SHORT_COMMIT=${BCLONE_COMMIT:0:12}
    [[ "$(go env GOVERSION)" == "$BCLONE_GO_TOOLCHAIN" ]] ||
        fail 65 toolchain "bclone lock requires $BCLONE_GO_TOOLCHAIN"
    local revision
    [[ -f "$ndk_root/source.properties" ]] || fail 65 toolchain 'reviewed build needs a local NDK source.properties'
    revision=$(sed -n 's/^[[:space:]]*Pkg\.Revision[[:space:]]*=[[:space:]]*//p' "$ndk_root/source.properties" | head -n1)
    [[ "$revision" == "$BCLONE_NDK_REVISION" ]] ||
        fail 65 toolchain "bclone lock requires NDK $BCLONE_NDK_REVISION, found $revision"
    local refs actual peeled direct
    refs=$(git ls-remote --tags "$BCLONE_REPOSITORY" "refs/tags/$BCLONE_TAG" "refs/tags/$BCLONE_TAG^{}") ||
        fail 69 lock 'could not verify upstream reviewed bclone tag'
    peeled=$(awk '$2 ~ /\^\{\}$/ {print $1; exit}' <<<"$refs")
    direct=$(awk -v ref="refs/tags/$BCLONE_TAG" '$2 == ref {print $1; exit}' <<<"$refs")
    actual=${peeled:-$direct}
    [[ "${actual,,}" == "$BCLONE_COMMIT" ]] || fail 65 lock 'upstream bclone tag changed after review'
    local cache_base
    cache_base="${BKX_RCLONE_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/bkx/rclone}"
    cache_root="$cache_base/bclone/${BCLONE_TAG}-${BCLONE_SHORT_COMMIT}/${BCLONE_GO_TOOLCHAIN}-${BCLONE_NDK_REVISION}/android-${RCLONE_ANDROID_API}-${RCLONE_ANDROID_ARCH}-16k"
    cached_runtime="$cache_root/libbkxrclone_exec.so"
    provenance_file="$cache_root/bclone-provenance.txt"
    module_cache="$cache_base/go-module-cache"
    build_cache="$cache_base/go-build-cache"
    [[ "$abi" != x86_64 ]] || build_cache="$cache_base/go-build-cache-instrumentation-amd64"
    mkdir -p "$cache_root" "$module_cache" "$build_cache"
    printf 'BKX runtime: reviewed bclone %s %s (Go %s, NDK %s)\n' "$BCLONE_TAG" "$BCLONE_COMMIT" "$BCLONE_GO_TOOLCHAIN" "$BCLONE_NDK_REVISION" >&2
}

if [[ "${BKX_RCLONE_REQUIRE_LOCK:-0}" == 1 ]]; then
    [[ -n "${BKX_RCLONE_SOURCE_LOCK:-}" ]] || fail 65 lock 'qualified release requires BKX_RCLONE_SOURCE_LOCK'
    resolve_reviewed_bclone_release "$BKX_RCLONE_SOURCE_LOCK"
elif [[ -n "${BKX_RCLONE_SOURCE_LOCK:-}" ]]; then
    resolve_reviewed_bclone_release "$BKX_RCLONE_SOURCE_LOCK"
else
    resolve_latest_bclone_release
fi

if [[ "$abi" == arm64-v8a ]] && validate_runtime "$cached_runtime"; then
    printf 'BKX rclone-compatible runtime: using verified bclone cache %s\n' "$cached_runtime" >&2
    cp -f "$cached_runtime" "$tmp_target"
    chmod 0755 "$tmp_target"
    mv -f "$tmp_target" "$target"
    publish_provenance
    trap - EXIT HUP INT TERM
    printf 'BKX rclone-compatible runtime: packaged cached bclone %s (%s) -> %s\n' \
        "$BCLONE_TAG" "$BCLONE_SHORT_COMMIT" "$target" >&2
    exit 0
fi
if [[ "$abi" == arm64-v8a ]]; then rm -f "$cached_runtime" "$provenance_file"; fi

toolchain_cc=""
toolchain_cxx=""
toolchain_lane=""
shim_paths=()
work_dir=""

# A shell can hide an execve(ENOENT) from a script with an unusable shebang,
# so --version alone is not authoritative on Termux. Every candidate lane is
# accepted only after Go/cgo itself compiles and externally links an Android PIE.
compiler_exec_without_termux_exec() {
    local compiler=$1
    env -u LD_PRELOAD "$compiler" --version >/dev/null 2>&1
}

make_bash_script_shim() {
    local actual=$1
    local label=$2
    local bash_bin shim_dir shim tmp key
    bash_bin=$(command -v bash) || return 1
    shim_dir="$cache_root/toolchain-shims"
    mkdir -p "$shim_dir"
    key=$(printf '%s' "$actual" | sha256sum | awk '{print substr($1,1,16)}')
    shim="$shim_dir/${label}-${key}.sh"
    tmp="$shim.tmp.$$"
    {
        printf '#!%s\n' "$bash_bin"
        printf 'exec %q %q "$@"\n' "$bash_bin" "$actual"
    } > "$tmp"
    chmod 0700 "$tmp"
    mv -f "$tmp" "$shim"
    shim_paths+=("$shim")
    printf '%s\n' "$shim"
}

# On an Android/Termux host the NDK host clang binary can exist but be
# unlaunchable because its glibc interpreter is unavailable. In that case use
# Termux's native clang (a real Android executable) while keeping the NDK r29
# target triple + sysroot. This preserves Android API/ABI linkage without asking
# cgo to execute a glibc-hosted NDK compiler.
make_termux_ndk_sysroot_shim() {
    local native_compiler=$1
    local sysroot=$2
    local label=$3
    local bash_bin shim_dir shim tmp key target_triple
    bash_bin=$(command -v bash) || return 1
    target_triple="${target_prefix}-linux-android${RCLONE_ANDROID_API}"
    shim_dir="$cache_root/toolchain-shims"
    mkdir -p "$shim_dir"
    key=$(printf '%s|%s|%s' "$native_compiler" "$sysroot" "$target_triple" | sha256sum | awk '{print substr($1,1,16)}')
    shim="$shim_dir/${label}-${key}.sh"
    tmp="$shim.tmp.$$"
    {
        printf '#!%s\n' "$bash_bin"
        printf 'exec %q --target=%q --sysroot=%q "$@"\n' "$native_compiler" "$target_triple" "$sysroot"
    } > "$tmp"
    chmod 0700 "$tmp"
    mv -f "$tmp" "$shim"
    shim_paths+=("$shim")
    printf '%s\n' "$shim"
}

probe_root=$(mktemp -d "${TMPDIR:-$cache_root}/bkx-rclone-cgo-probes.XXXXXX")
cleanup() {
    rm -f "$tmp_target"
    rm -rf "$probe_root"
    [[ -z "$work_dir" ]] || rm -rf "$work_dir"
}
trap cleanup EXIT HUP INT TERM

cat > "$probe_root/probe.go" <<'GO'
package main
/*
static int bkx_add(int a, int b) { return a + b; }
*/
import "C"
func main() { _ = C.bkx_add(20, 22) }
GO

probe_toolchain_candidate() {
    local candidate_cc=$1
    local candidate_cxx=$2
    local lane=$3
    local safe_lane probe_out probe_log probe_ldflags

    safe_lane=$(printf '%s' "$lane" | tr -c 'A-Za-z0-9._-' '_')
    probe_out="$probe_root/${safe_lane}.elf"
    probe_log="$probe_root/${safe_lane}.log"
    rm -f "$probe_out" "$probe_log"

    printf 'BKX rclone runtime: probing compiler lane %s\n' "$lane" >&2
    printf 'BKX rclone runtime: probe compiler %s\n' "$candidate_cc" >&2

    probe_ldflags="-s -w -linkmode=external -extldflags=-Wl,-z,max-page-size=${BKX_ANDROID_PAGE_SIZE},-z,common-page-size=${BKX_ANDROID_PAGE_SIZE}"
    if (
        cd "$probe_root"
        export GOOS=android GOARCH="$RCLONE_ANDROID_ARCH" CGO_ENABLED=1 GOTOOLCHAIN=local
        if [[ "$abi" == x86_64 ]]; then
            mkdir -p "$probe_root/gocache"
            export GOAMD64=v1 GOCACHE="$probe_root/gocache" GOENV=off GOEXPERIMENT= GOWORK=off GOFLAGS=
        fi
        export CC="$candidate_cc" CC_FOR_TARGET="$candidate_cc"
        if [[ -n "$candidate_cxx" ]]; then
            export CXX="$candidate_cxx"
        else
            unset CXX || true
        fi
        export CGO_CFLAGS="-O2 -fPIC"
        export CGO_LDFLAGS="-fuse-ld=lld -Wl,-z,max-page-size=${BKX_ANDROID_PAGE_SIZE} -Wl,-z,common-page-size=${BKX_ANDROID_PAGE_SIZE}"
        env -u LD_PRELOAD go build \
            -trimpath \
            -buildvcs=false \
            -buildmode=pie \
            -ldflags "$probe_ldflags" \
            -o "$probe_out" \
            "$probe_root/probe.go"
    ) >"$probe_log" 2>&1 && \
        python3 "$script_dir/verify-bkx-go-android-executable.py" "$probe_out" --abi "$abi" >/dev/null 2>&1
    then
        toolchain_cc=$candidate_cc
        toolchain_cxx=$candidate_cxx
        toolchain_lane=$lane
        printf 'BKX rclone runtime: compiler lane %s accepted by Go/cgo + 16 KiB probe\n' "$lane" >&2
        return 0
    fi

    printf 'BKX rclone runtime: compiler lane %s rejected by Go/cgo + 16 KiB probe; trying next candidate\n' "$lane" >&2
    if [[ -s "$probe_log" ]]; then
        printf '%s\n' '--- compiler probe tail ---' >&2
        tail -n 12 "$probe_log" >&2 || true
        printf '%s\n' '--- end compiler probe tail ---' >&2
    fi
    return 1
}

try_candidate() {
    local candidate_cc=$1
    local candidate_cxx=${2:-}
    local lane=$3
    [[ -e "$candidate_cc" ]] || return 1
    probe_toolchain_candidate "$candidate_cc" "$candidate_cxx" "$lane"
}

select_toolchain() {
    local candidate candidate_cxx shim shim_cxx triple sysroot native_cc native_cxx

    if [[ "$abi" == x86_64 ]]; then
        candidate="$ndk_root/toolchains/llvm/prebuilt/linux-x86_64/bin/x86_64-linux-android${RCLONE_ANDROID_API}-clang"
        candidate_cxx="${candidate%-clang}-clang++"
        [[ -x "$candidate" && -x "$candidate_cxx" ]] || return 1
        try_candidate "$candidate" "$candidate_cxx" "ndk-instrumentation-direct"
        return $?
    fi
    if [[ -n "${BKX_RCLONE_CC:-}" ]]; then
        candidate=$BKX_RCLONE_CC
        if command -v "$candidate" >/dev/null 2>&1; then
            candidate=$(command -v "$candidate")
        fi
        candidate_cxx="${BKX_RCLONE_CXX:-}"
        if [[ -n "$candidate_cxx" ]] && command -v "$candidate_cxx" >/dev/null 2>&1; then
            candidate_cxx=$(command -v "$candidate_cxx")
        fi
        if try_candidate "$candidate" "$candidate_cxx" "override-direct"; then
            return 0
        fi
        shim=$(make_bash_script_shim "$candidate" "override-cc") || shim=""
        shim_cxx=""
        if [[ -n "$candidate_cxx" && -e "$candidate_cxx" ]]; then
            shim_cxx=$(make_bash_script_shim "$candidate_cxx" "override-cxx") || shim_cxx=""
        fi
        if [[ -n "$shim" ]] && try_candidate "$shim" "$shim_cxx" "override-bash-shim"; then
            return 0
        fi
        printf 'BKX rclone runtime: BKX_RCLONE_CC override was unusable; continuing with managed candidates\n' >&2
    fi

    if [[ -n "$ndk_root" && -d "$ndk_root" ]]; then
        local revision=""
        if [[ -f "$ndk_root/source.properties" ]]; then
            revision=$(sed -n 's/^[[:space:]]*Pkg\.Revision[[:space:]]*=[[:space:]]*//p' "$ndk_root/source.properties" | head -n1)
        fi
        if [[ -n "$revision" && "$revision" != "$BKX_REQUIRED_NDK_REVISION" ]]; then
            printf 'BKX rclone runtime: Gradle supplied NDK %s; expected %s\n' "$revision" "$BKX_REQUIRED_NDK_REVISION" >&2
        fi

        while IFS= read -r candidate; do
            [[ -e "$candidate" ]] || continue
            candidate_cxx="${candidate%-clang}-clang++"
            [[ -e "$candidate_cxx" ]] || candidate_cxx=""
            if try_candidate "$candidate" "$candidate_cxx" "ndk-direct"; then
                return 0
            fi

            # Feed NDK shell wrappers to Termux Bash as data. If the wrapper then
            # reaches an unlaunchable glibc clang binary, the Go/cgo probe rejects
            # this lane and selection continues instead of aborting.
            shim=$(make_bash_script_shim "$candidate" "ndk-cc") || shim=""
            shim_cxx=""
            if [[ -n "$candidate_cxx" ]]; then
                shim_cxx=$(make_bash_script_shim "$candidate_cxx" "ndk-cxx") || shim_cxx=""
            fi
            if [[ -n "$shim" ]] && try_candidate "$shim" "$shim_cxx" "ndk-termux-bash-shim"; then
                return 0
            fi
        done < <(find "$ndk_root/toolchains/llvm/prebuilt" \( -type f -o -type l \) -name "${target_prefix}-linux-android${RCLONE_ANDROID_API}-clang" 2>/dev/null | sort)

        # Preferred Termux fallback: execute the native Termux clang but point it
        # at the exact Gradle-selected NDK sysroot and Android API target.
        native_cc=$(command -v clang 2>/dev/null || true)
        native_cxx=$(command -v clang++ 2>/dev/null || true)
        if [[ -n "$native_cc" ]]; then
            while IFS= read -r sysroot; do
                [[ -d "$sysroot" ]] || continue
                shim=$(make_termux_ndk_sysroot_shim "$native_cc" "$sysroot" "termux-ndk-cc") || shim=""
                shim_cxx=""
                if [[ -n "$native_cxx" ]]; then
                    shim_cxx=$(make_termux_ndk_sysroot_shim "$native_cxx" "$sysroot" "termux-ndk-cxx") || shim_cxx=""
                fi
                if [[ -n "$shim" ]] && try_candidate "$shim" "$shim_cxx" "termux-native-clang-ndk-sysroot"; then
                    return 0
                fi
            done < <(find "$ndk_root/toolchains/llvm/prebuilt" -mindepth 2 -maxdepth 2 -type d -name sysroot 2>/dev/null | sort)
        fi
    fi

    # Final fallback: Termux clang already targets Android/aarch64. It is accepted
    # only if the same real CGO + PIE + 16 KiB probe succeeds.
    if command -v clang >/dev/null 2>&1; then
        candidate=$(command -v clang)
        triple=$(env -u LD_PRELOAD "$candidate" -dumpmachine 2>/dev/null || true)
        if [[ "$triple" == "$target_prefix"* && "$triple" == *android* ]]; then
            candidate_cxx=$(command -v clang++ 2>/dev/null || true)
            if try_candidate "$candidate" "$candidate_cxx" "termux-native-clang"; then
                return 0
            fi
        fi
    fi
    return 1
}

select_toolchain || fail 69 toolchain \
    'no compiler lane passed the Go/cgo Android ABI + 16 KiB execution probe'
cc=$toolchain_cc
cxx=$toolchain_cxx
printf 'BKX rclone runtime: selected compiler lane %s\n' "$toolchain_lane" >&2
printf 'BKX rclone runtime: selected compiler %s\n' "$cc" >&2
rm -rf "$probe_root"
probe_root=""

work_dir=$(mktemp -d "${TMPDIR:-$cache_root}/bkx-bclone-source-build.XXXXXX")
if [[ "$abi" == x86_64 ]]; then
    # Never reuse an x86_64 compiled cache across external compiler inputs.
    build_cache="$work_dir/go-build-cache"
    mkdir -p "$build_cache"
    provenance_file="$work_dir/bclone-provenance.txt"
fi
source_dir="$work_dir/bclone"
printf 'BKX rclone-compatible runtime: fetching exact bclone source %s (%s)\n' \
    "$BCLONE_TAG" "$BCLONE_COMMIT" >&2
git init --quiet "$source_dir" || fail 69 source 'could not initialize bclone source checkout'
git -C "$source_dir" remote add origin "$BCLONE_REPOSITORY" || \
    fail 69 source 'could not configure bclone source remote'
git -C "$source_dir" fetch --quiet --depth=1 --no-tags origin "refs/tags/$BCLONE_TAG" || \
    fail 69 source "could not fetch bclone tag $BCLONE_TAG"
source_commit=$(git -C "$source_dir" rev-parse 'FETCH_HEAD^{commit}') || \
    fail 65 source 'could not resolve fetched bclone commit'
source_commit=${source_commit,,}
[[ "$source_commit" == "$BCLONE_COMMIT" ]] || \
    fail 65 source "bclone tag moved while resolving latest release (expected $BCLONE_COMMIT, fetched $source_commit)"
git -C "$source_dir" checkout --quiet --detach "$BCLONE_COMMIT" || \
    fail 69 source 'could not checkout resolved bclone release commit'
[[ -f "$source_dir/go.mod" && -f "$source_dir/go.sum" ]] || \
    fail 65 source 'bclone source checkout is missing go.mod/go.sum'
grep -Fqx 'module github.com/rclone/rclone' "$source_dir/go.mod" || \
    fail 65 source 'bclone source no longer preserves the rclone module identity'
BCLONE_TREE=$(git -C "$source_dir" rev-parse 'HEAD^{tree}') || \
    fail 65 source 'could not resolve bclone source tree identity'

jobs=${BKX_RCLONE_BUILD_JOBS:-1}
[[ "$jobs" =~ ^[1-9][0-9]*$ ]] || fail 64 build 'BKX_RCLONE_BUILD_JOBS must be a positive integer'
ldflags="-s -w -X github.com/rclone/rclone/fs.Version=v${RCLONE_VERSION} -linkmode=external -extldflags=-Wl,-z,max-page-size=${BKX_ANDROID_PAGE_SIZE},-z,common-page-size=${BKX_ANDROID_PAGE_SIZE}"

printf 'BKX rclone-compatible runtime: verifying bclone Go dependencies for %s\n' "$BCLONE_TAG" >&2
(
    cd "$source_dir"
    export GOTOOLCHAIN=local
    export GOMODCACHE="$module_cache"
    if [[ "$abi" == x86_64 ]]; then export GOENV=off GOEXPERIMENT= GOWORK=off GOFLAGS=; fi
    env -u LD_PRELOAD go mod download
    env -u LD_PRELOAD go mod verify
) || fail 69 dependencies 'bclone Go dependency download/verification failed'

git -C "$source_dir" diff --quiet --exit-code && \
    [[ -z "$(git -C "$source_dir" status --porcelain --untracked-files=no)" ]] || \
    fail 65 source 'bclone source checkout changed before compilation'

printf 'BKX rclone-compatible runtime: building bclone %s (%s) for android/%s (16 KiB)\n' \
    "$BCLONE_TAG" "$BCLONE_SHORT_COMMIT" "$RCLONE_ANDROID_ARCH" >&2
(
    cd "$source_dir"
    export GOOS=android
    [[ "$abi" != x86_64 ]] || export GOAMD64=v1
    export GOARCH="$RCLONE_ANDROID_ARCH"
    export CGO_ENABLED=1
    export GOTOOLCHAIN=local
    export CC="$cc"
    export CC_FOR_TARGET="$cc"
    if [[ -n "$cxx" ]]; then
        export CXX="$cxx"
    else
        unset CXX || true
    fi
    export CGO_CFLAGS="-O2 -fPIC"
    export CGO_LDFLAGS="-fuse-ld=lld -Wl,-z,max-page-size=${BKX_ANDROID_PAGE_SIZE} -Wl,-z,common-page-size=${BKX_ANDROID_PAGE_SIZE}"
    if [[ "$abi" == x86_64 ]]; then export GOENV=off GOEXPERIMENT= GOWORK=off GOFLAGS=; fi
    export GOCACHE="$build_cache"
    export GOMODCACHE="$module_cache"
    go build -mod=readonly -p "$jobs" -tags "android noselfupdate" \
        -trimpath -buildvcs=true -buildmode=pie \
        -ldflags "$ldflags" -o "$tmp_target" .
) || fail 70 build 'bclone Android source build failed'
chmod 0755 "$tmp_target"

printf 'BKX rclone-compatible runtime: validating Android PIE, bclone provenance and 16 KiB PT_LOAD alignment\n' >&2
run_native_page_verifier runtime --abi "$abi" --min-page-size "$BKX_ANDROID_PAGE_SIZE"     --version "$RCLONE_VERSION"     "$tmp_target" || fail 65 elf 'bclone runtime failed ELF/version/16 KiB validation'
python3 "$script_dir/verify-bkx-go-android-executable.py" "$tmp_target" --abi "$abi" >/dev/null || fail 65 elf "unexpected Android interpreter or ABI"
build_info=$(go version -m "$tmp_target" 2>&1) || {
    printf '%s\n' "$build_info" >&2
    fail 66 build-info 'could not inspect bclone Go build metadata'
}
if ! bkx_rclone_validate_build_info "$build_info" "$BCLONE_COMMIT" "$RCLONE_ANDROID_ARCH"; then
    printf '%s\n' "$build_info" >&2
    fail 65 build-info 'bclone runtime build metadata is not the required Android/ABI/CGO/revision shape'
fi

if [[ -d /system && -e /system/bin/linker64 && ( "$abi" == arm64-v8a && $(uname -m) == aarch64 || "$abi" == x86_64 && $(uname -m) == x86_64 ) ]]; then
    printf 'BKX rclone-compatible runtime: executing on-host version smoke test\n' >&2
    version_output=$("$tmp_target" version 2>&1) || {
        printf '%s\n' "$version_output" >&2
        fail 66 execute 'bclone Android runtime failed its on-host version smoke test'
    }
    if ! bkx_rclone_validate_version_output "$version_output" "$RCLONE_VERSION" "$RCLONE_ANDROID_ARCH"; then
        printf '%s\n' "$version_output" >&2
        fail 65 identity 'unexpected bclone/rclone-compatible Android version output'
    fi
fi

provenance_tmp="$provenance_file.tmp.$$"
{
    printf 'provider=bclone\n'
    printf 'resolution=%s\n' "$BCLONE_RESOLUTION"
    printf 'repository=%s\n' "$BCLONE_REPOSITORY"
    printf 'tag=%s\n' "$BCLONE_TAG"
    printf 'version=%s\n' "$RCLONE_VERSION"
    printf 'commit=%s\n' "$BCLONE_COMMIT"
    printf 'tree=%s\n' "$BCLONE_TREE"
    if [[ "$BCLONE_RESOLUTION" == "reviewed-source-lock" ]]; then
        printf 'go_toolchain=%s\n' "$BCLONE_GO_TOOLCHAIN"
        printf 'ndk_revision=%s\n' "$BCLONE_NDK_REVISION"
    fi
    printf 'go_module=github.com/rclone/rclone\n'
    printf 'android_api=%s\n' "$RCLONE_ANDROID_API"
    printf 'android_arch=%s\n' "$RCLONE_ANDROID_ARCH"
    printf 'page_size=%s\n' "$BKX_ANDROID_PAGE_SIZE"
    if [[ "$abi" == x86_64 ]]; then
        printf 'instrumentation_only=true\n'
        printf 'runtime_sha256=%s\n' "$(sha256sum "$tmp_target" | cut -d ' ' -f1)"
        printf 'source_lock_sha256=%s\n' "$(sha256sum "$BKX_RCLONE_SOURCE_LOCK" | cut -d ' ' -f1)"
    fi
} > "$provenance_tmp"
mv -f "$provenance_tmp" "$provenance_file"
publish_provenance

if [[ "$abi" == arm64-v8a ]]; then
    cp -f "$tmp_target" "$cached_runtime"
    chmod 0755 "$cached_runtime"
fi
mv -f "$tmp_target" "$target"
rm -rf "$work_dir"
work_dir=""
trap - EXIT HUP INT TERM
printf 'BKX rclone-compatible runtime: packaged latest bclone %s (%s) -> %s\n' \
    "$BCLONE_TAG" "$BCLONE_SHORT_COMMIT" "$target" >&2
printf 'BKX rclone-compatible runtime: provenance %s\n' "$provenance_file" >&2
