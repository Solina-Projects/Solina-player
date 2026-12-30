#!/usr/bin/env bash
# Builds libsolina_core.so for every ABI the app ships (armeabi-v7a, arm64-v8a)
# and stages them into app/src/main/jniLibs. Universal APKs bundle both.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CRATE="$ROOT/rust/solina-core"
JNILIBS="$ROOT/app/src/main/jniLibs"
API=26

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
  NDK="$(ls -d "$ANDROID_HOME"/ndk/* | sort -V | tail -n 1)"
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "error: Android NDK not found (set ANDROID_NDK_HOME or ANDROID_HOME)" >&2
  exit 1
fi

HOST_TAG="linux-x86_64"
case "$(uname -s)" in
  Darwin) HOST_TAG="darwin-x86_64" ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
export PATH="$HOME/.cargo/bin:$PATH"

build_target() {
  local target="$1" abi="$2" clang_prefix="$3"
  export "CARGO_TARGET_$(echo "$target" | tr 'a-z-' 'A-Z_')_LINKER=$TOOLCHAIN/${clang_prefix}${API}-clang"
  export "CC_${target//-/_}=$TOOLCHAIN/${clang_prefix}${API}-clang"
  export "AR_${target//-/_}=$TOOLCHAIN/llvm-ar"
  cargo build --manifest-path "$CRATE/Cargo.toml" --release --target "$target"
  mkdir -p "$JNILIBS/$abi"
  cp "$CRATE/target/$target/release/libsolina_core.so" "$JNILIBS/$abi/libsolina_core.so"
  echo "staged $abi: $(stat -c%s "$JNILIBS/$abi/libsolina_core.so" 2>/dev/null || stat -f%z "$JNILIBS/$abi/libsolina_core.so") bytes"
}

build_target aarch64-linux-android arm64-v8a aarch64-linux-android
build_target armv7-linux-androideabi armeabi-v7a armv7a-linux-androideabi
