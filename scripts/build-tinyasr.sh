#!/usr/bin/env bash
# 把 tinyasr (Rust) 交叉编译成 Android arm64-v8a 静态库，供 ime/src/main/cpp/jni 链接。
# 用法: bash scripts/build-tinyasr.sh
# 依赖: rustup/cargo、Android NDK（与 CI 一致：$ANDROID_SDK_ROOT/ndk/28.0.13004108）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="$ROOT/ime/src/main/cpp/jni/prebuilt/arm64-v8a"
TINYASR_REPO="${TINYASR_REPO:-https://github.com/dkaraush/tinyasr.git}"
TINYASR_REF="${TINYASR_REF:-c2e03f26442ab2e4b9e14c3919a85eede2f86d84}"

NDK="${ANDROID_NDK_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}/ndk/28.0.13004108}"
if [ ! -d "$NDK" ]; then
  echo "找不到 NDK: $NDK（设置 ANDROID_NDK_HOME 或 ANDROID_SDK_ROOT）" >&2
  exit 1
fi
HOST_TAG="linux-x86_64"
NDK_BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
API=29

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "==> clone tinyasr @ $TINYASR_REF"
git clone --filter=blob:none "$TINYASR_REPO" "$WORK/tinyasr" >/dev/null 2>&1 || {
  # 网络受限时退回浅克隆并尝试取指定提交
  git clone --depth 1 "$TINYASR_REPO" "$WORK/tinyasr"
}
cd "$WORK/tinyasr"
git checkout -q "$TINYASR_REF" 2>/dev/null || {
  echo "注意：无法 checkout $TINYASR_REF，使用默认分支 HEAD" >&2
}

if ! command -v cargo >/dev/null 2>&1; then
  echo "缺少 cargo/rustup，请先安装 Rust" >&2
  exit 1
fi
rustup target add aarch64-linux-android >/dev/null

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android${API}-clang"
export CC_aarch64_linux_android="$NDK_BIN/aarch64-linux-android${API}-clang"
export CXX_aarch64_linux_android="$NDK_BIN/aarch64-linux-android${API}-clang++"
export AR_aarch64_linux_android="$NDK_BIN/llvm-ar"

echo "==> cargo build (aarch64-linux-android, release)"
cargo build --release --features c-api --target aarch64-linux-android

mkdir -p "$DEST"
cp target/aarch64-linux-android/release/libtinyasr.a "$DEST/libtinyasr.a"
echo "==> done: $DEST/libtinyasr.a"
ls -lh "$DEST/libtinyasr.a"
