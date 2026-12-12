#!/bin/bash
# Complete build & package script for PGR2 Android APK with SDL3 & Vulkan 1.3
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-/home/arce/android-tools/android-ndk-r27c}"
SDK="${ANDROID_SDK_ROOT:-/home/arce/android-tools/sdk}"
API="35"
TARGET="aarch64-linux-android"
CXX="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/${TARGET}${API}-clang++"
AAPT2="$SDK/build-tools/35.0.0/aapt2"
D8="$SDK/build-tools/35.0.0/d8"
ZIPALIGN="$SDK/build-tools/35.0.0/zipalign"
APKSIGNER="$SDK/build-tools/35.0.0/apksigner"
ANDROID_JAR="$SDK/platforms/android-35/android.jar"
find_tool() {
    if command -v "$1" >/dev/null 2>&1; then command -v "$1"; return; fi
    for p in /home/arce/jdk/*/bin/"$1" /home/arce/.jdks/*/bin/"$1" /nix/store/*openjdk*/bin/"$1"; do
        [ -x "$p" ] && { echo "$p"; return; }
    done
    echo "$1"
}
JAVAC="${JAVAC:-$(find_tool javac)}"
KEYTOOL="${KEYTOOL:-$(find_tool keytool)}"

JOBS=$(nproc)
GEN="$REPO/generated/game"
RT="$REPO/sdk/runtime"
H="$REPO/sdk/harness"
BUILD_DIR="$REPO/android/app/build"
INTER="$BUILD_DIR/intermediates"
OUT="$BUILD_DIR/outputs/apk"

mkdir -p "$INTER/classes" "$INTER/dex" "$INTER/lib/arm64-v8a" "$INTER/res" "$OUT"

echo "=== [1/5] Compiling Generated Game Objects for ARM64 ==="
GEN_OBJ="$INTER/gen"
mkdir -p "$GEN_OBJ"
BASE="-std=c++20 -target aarch64-linux-android35 -march=armv8.2-a+crypto+fp16+rcpc+dotprod -fno-strict-aliasing -fPIC"
HOST="$BASE -O2 -g -I$REPO/src -I$RT -I$GEN -I$H -I$H/compat -I$REPO/.deps/SDL3/include -I$NDK/sources/third_party/shaderc/include -DXBE_RAW_VERTICES=0 -DXBE_RENDER_THREAD=0"

export CXX BASE RT GEN GEN_OBJ
ls "$GEN"/x86_recomp.*.cpp "$GEN"/x86_func_mapping.cpp | xargs -P "$JOBS" -I{} sh -c '
    o="$GEN_OBJ/$(basename {} .cpp).o"; [ "$o" -nt {} ] && exit 0
    $CXX $BASE -O1 -g0 -w -I"$RT" -I"$GEN" -c {} -o "$o.tmp" && mv "$o.tmp" "$o"'

echo "=== [2/5] Compiling Runtime and Shared Library (libmain.so) ==="
SRC=$(ls "$RT"/*/*.cpp | grep -Ev "/runtime/app/|/gpu/render_thread.cpp|/gpu/d3d12.cpp|/gpu/d3d11.cpp|/gpu/d3d_common.cpp|/audio/xaudio2.cpp")
SRC="$SRC $(ls "$REPO"/src/*/*.cpp || true)"
# Harness: use SDL main instead of headless test harness
SRC="$SRC $H/main_android_sdl.cpp $H/render_thread_stub.cpp $H/reference_renderer.cpp $H/null_backend.cpp $H/audit.cpp"

stamp=$(echo "$HOST" | md5sum | cut -c1-8)
objs=()
mkdir -p "$INTER/host"
for f in $SRC; do
    o=$INTER/host/$(echo "${f#/}" | tr / _ | sed "s/\.cpp$/.$stamp.o/"); objs+=("$o")
    [ "$o" -nt "$f" ] && continue
    echo "  compile $(basename "$f")"
    rm -f "$o"
    $CXX $HOST -c "$f" -o "$o" &
    [ "$(jobs -r | wc -l)" -ge "$JOBS" ] && wait -n
done
wait

echo "  linking libmain.so..."
$CXX $BASE -shared -Wl,--no-undefined -O2 -o "$INTER/lib/arm64-v8a/libmain.so" \
    "${objs[@]}" "$GEN_OBJ"/*.o \
    "$REPO/.deps/SDL3/build-arm64/libSDL3.a" \
    "$NDK/sources/third_party/shaderc/libs/c++_static/arm64-v8a/libshaderc.a" \
    -lvulkan -landroid -llog -lOpenSLES -static-libstdc++

echo "=== [3/5] Compiling Java Sources and Generating DEX ==="
"$JAVAC" -encoding UTF-8 -cp "$ANDROID_JAR" -d "$INTER/classes" \
    "$REPO/android/app/src/main/java/org/libsdl/app"/*.java \
    "$REPO/android/app/src/main/java/org/recomp/pgr2"/*.java

"$D8" --output "$INTER/dex" --lib "$ANDROID_JAR" "$INTER/classes"/org/libsdl/app/*.class "$INTER/classes"/org/recomp/pgr2/*.class

echo "=== [4/5] Packaging Resources with AAPT2 ==="
"$AAPT2" compile --dir "$REPO/android/app/src/main/res" -o "$INTER/res.zip"
"$AAPT2" link -I "$ANDROID_JAR" \
    --manifest "$REPO/android/app/src/main/AndroidManifest.xml" \
    -o "$INTER/unaligned.apk" \
    "$INTER/res.zip"

# Add classes.dex and native libraries into APK zip
cd "$INTER/dex" && zip -q -u "$INTER/unaligned.apk" classes.dex
cd "$INTER" && zip -q -u -r "$INTER/unaligned.apk" lib/arm64-v8a/libmain.so

echo "=== [5/5] Aligning (16 KB pages) and Signing APK ==="
KEYSTORE="$BUILD_DIR/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
    "$KEYTOOL" -genkey -v -keystore "$KEYSTORE" -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

"$ZIPALIGN" -p -f 4 "$INTER/unaligned.apk" "$OUT/pgr2-aligned.apk"
"$APKSIGNER" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android --out "$OUT/PGR2_android.apk" "$OUT/pgr2-aligned.apk"

echo "=========================================================="
echo "SUCCESS! Built $OUT/PGR2_android.apk"
ls -lh "$OUT/PGR2_android.apk"
echo "=========================================================="
