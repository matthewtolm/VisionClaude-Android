#!/usr/bin/env bash
# Build the on-device translation engine (Mozilla Bergamot, docs/translation-engine.md).
#
#   scripts/build_translation_native.sh android <out-dir>   # arm64-v8a libvc_bergamot.so + static smoke binary
#   scripts/build_translation_native.sh host <out-dir>      # x86-64 Linux smoke binary (model/format checks)
#
# Sources: mozilla/translations at a pinned commit plus the submodule commits recorded in that commit
# (fetched by SHA, so the tree is fully determined by MOZ_TRANSLATIONS_COMMIT). Nothing is vendored here.
# Env: ANDROID_NDK_HOME (android mode), VC_TRANSLATION_SRC (checkout cache, default ~/.cache/vc-translation-src),
#      VC_TRANSLATION_BUILD (build tree, default <src>-build-<mode>), JAVA_HOME (host mode: also build the JNI lib),
#      JOBS (default: nproc).
set -euo pipefail

MOZ_TRANSLATIONS_REPO=https://github.com/mozilla/translations.git
MOZ_TRANSLATIONS_COMMIT=69c16b73f5e907466799d79e14b8df2241479c41   # 2026-11-18, inference/BERGAMOT_VERSION v0.6.0
SUBMODULES=(
  inference/3rd_party/ssplit-cpp
  inference/marian-fork/src/3rd_party/sentencepiece
  inference/marian-fork/src/3rd_party/intgemm
  inference/marian-fork/src/3rd_party/ruy
  inference/marian-fork/src/3rd_party/simd_utils
)
# ssplit-cpp would otherwise download this tarball unverified at configure time; fetch it here with a pinned hash.
PCRE2_URL=https://github.com/PhilipHazel/pcre2/releases/download/pcre2-10.39/pcre2-10.39.tar.gz
PCRE2_SHA256=0781bd2536ef5279b1943471fdcdbd9961a2845e1d2c9ad849b9bd98ba1a9bd4
ANDROID_ABI=arm64-v8a
ANDROID_PLATFORM=android-31   # A11yGlass minSdk

mode=${1:?usage: $0 android|host <out-dir>}
out=$(mkdir -p "${2:?usage: $0 android|host <out-dir>}" && cd "$2" && pwd)
here=$(cd "$(dirname "$0")/.." && pwd)
src=${VC_TRANSLATION_SRC:-$HOME/.cache/vc-translation-src}
jobs=${JOBS:-$(nproc)}
export CMAKE_POLICY_VERSION_MINIMUM=3.5   # old cmake_minimum_required() in sentencepiece/pcre2 vs CMake >= 4

if [ ! -d "$src/.git" ]; then
  git init -q "$src"
  git -C "$src" remote add origin "$MOZ_TRANSLATIONS_REPO"
fi
if [ "$(git -C "$src" rev-parse -q --verify HEAD 2>/dev/null || true)" != "$MOZ_TRANSLATIONS_COMMIT" ]; then
  git -C "$src" fetch -q --depth 1 origin "$MOZ_TRANSLATIONS_COMMIT"
  git -C "$src" checkout -q --detach FETCH_HEAD
fi
test "$(git -C "$src" rev-parse HEAD)" = "$MOZ_TRANSLATIONS_COMMIT"

# Marian's CMakeLists.txt runs `git submodule update --init --recursive` at configure time, which would clone
# every submodule of mozilla/translations (marian-dev, fbgemm, emsdk, kenlm, ...). Mark everything we do not use
# as update=none, so only the pinned set below is ever fetched. Submodule commits come from the pinned tree.
keep_only() {  # keep_only <repo> [<submodule path>...]
  local repo=$1 key path name k keep
  shift
  [ -f "$repo/.gitmodules" ] || return 0
  git -C "$repo" config -f .gitmodules --get-regexp '\.path$' | while read -r key path; do
    name=${key#submodule.}; name=${name%.path}; keep=0
    for k in "$@"; do [ "$k" = "$path" ] && keep=1; done
    [ "$keep" = 1 ] || git -C "$repo" config "submodule.$name.update" none
  done
}
keep_only "$src" "${SUBMODULES[@]}"
git -C "$src" submodule update -q --init --depth 1 "${SUBMODULES[@]}"
ruy="$src/inference/marian-fork/src/3rd_party/ruy"
keep_only "$ruy" third_party/cpuinfo
git -C "$ruy" submodule update -q --init --depth 1 third_party/cpuinfo
for sub in "${SUBMODULES[@]}"; do
  [ "$sub" = inference/marian-fork/src/3rd_party/ruy ] || keep_only "$src/$sub"
done

pcre_dir="$src/inference/3rd_party/ssplit-cpp/src/3rd-party/pcre2-10.39"
if [ ! -f "$pcre_dir/configure" ]; then
  tmp=$(mktemp -d)
  curl -fsSL --proto '=https' --tlsv1.2 -o "$tmp/pcre2.tar.gz" "$PCRE2_URL"
  echo "$PCRE2_SHA256  $tmp/pcre2.tar.gz" | sha256sum -c --quiet -
  rm -rf "$pcre_dir"
  tar -xzf "$tmp/pcre2.tar.gz" --no-same-owner --no-same-permissions -C "$(dirname "$pcre_dir")" pcre2-10.39/
  rm -rf "$tmp"
fi

build=${VC_TRANSLATION_BUILD:-${src%/}-build-$mode}   # one build tree per source cache and mode
common=(-S "$here/translation-native" -B "$build" -G Ninja -DCMAKE_BUILD_TYPE=Release
        -DBERGAMOT_SOURCE_DIR="$src/inference" -Wno-dev)
case "$mode" in
  android)
    ndk=${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME}
    cmake "${common[@]}" -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI=$ANDROID_ABI -DANDROID_PLATFORM=$ANDROID_PLATFORM -DANDROID_STL=c++_static
    cmake --build "$build" -j "$jobs" --target vc_bergamot vc-bergamot-smoke
    cp "$build/libvc_bergamot.so" "$out/libvc_bergamot.so"
    cp "$build/vc-bergamot-smoke" "$out/vc-bergamot-smoke-$ANDROID_ABI"
    ;;
  host)
    # Generic x86-64-v2 (SSE4.2) build; ruy SGEMM so no system BLAS is needed (as on ARM).
    # With JAVA_HOME set, also build the JNI library for the host JVM checks (TranslationChecks.kt).
    jni=OFF; targets=(vc-bergamot-smoke)
    if [ -n "${JAVA_HOME:-}" ]; then jni=ON; targets+=(vc_bergamot); fi
    cmake "${common[@]}" -DBUILD_ARCH=x86-64-v2 -DUSE_RUY=ON -DUSE_RUY_SGEMM=ON -DVC_HOST_JNI=$jni
    cmake --build "$build" -j "$jobs" --target "${targets[@]}"
    cp "$build/vc-bergamot-smoke" "$out/vc-bergamot-smoke-host"
    if [ "$jni" = ON ]; then cp "$build/libvc_bergamot.so" "$out/libvc_bergamot.so"; fi
    ;;
  *) echo "unknown mode $mode" >&2; exit 2 ;;
esac
rm -f "$out/SHA256SUMS"
(cd "$out" && sha256sum ./*vc* | tee SHA256SUMS)
echo "MOZ_TRANSLATIONS_COMMIT=$MOZ_TRANSLATIONS_COMMIT" > "$out/SOURCE"
