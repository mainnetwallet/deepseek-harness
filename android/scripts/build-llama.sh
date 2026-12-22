#!/usr/bin/env bash
# Builds llama.cpp's llama-server for Android arm64 into jniLibs (run after fetch-proot.sh, which empties it).
# The CPU flags (dotprod, i8mm) target 2021+ flagship chips such as Snapdragon 8 Gen 2.
set -euo pipefail
android="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ndk="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:?set ANDROID_NDK_ROOT}}"
tag="${LLAMA_TAG:-b13633}"
src="$(mktemp -d)"
git clone -q --depth 1 --branch "$tag" https://github.com/ggml-org/llama.cpp "$src"
cmake -S "$src" -B "$src/build" \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DCMAKE_BUILD_TYPE=Release \
  -DBUILD_SHARED_LIBS=OFF -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF \
  -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+i8mm+fp16 \
  -DLLAMA_CURL=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_BUILD_WEBUI=OFF \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=ON -DLLAMA_BUILD_SERVER=ON
cmake --build "$src/build" --target llama-server -j "$(nproc)"
out="$android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$out"
cp "$src/build/bin/llama-server" "$out/libllama-server.so"
"$ndk"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip "$out/libllama-server.so"
ls -lh "$out"
