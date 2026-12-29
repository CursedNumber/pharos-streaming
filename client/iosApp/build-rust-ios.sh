#!/usr/bin/env bash
#
# Build the Pharos Rust core for iOS and assemble an XCFramework + Swift
# bindings for the Trireme iOS app.
#
# MUST run on macOS with Xcode. One-time setup:
#   rustup target add aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios
#
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"   # repo root
cd "$ROOT"

if [ "$(uname -s)" != Darwin ]; then
  echo "error: this needs macOS with Xcode (CI does it: .github/workflows/apple.yml)" >&2
  exit 1
fi

# Keep in step with deploymentTarget in project.yml. Unset, C dependencies
# (ring) are built for the SDK's newest iOS and the linker warns or fails.
export IPHONEOS_DEPLOYMENT_TARGET=16.0

OUT="client/shared/generated/swift"
XCF="client/iosApp/CoreFFI.xcframework"
TARGET_DIR="${CARGO_TARGET_DIR:-target}"

echo "==> building static libs (device + simulator)"
# staticlib only: the crate's cdylib is for Android and isn't wanted here.
for t in aarch64-apple-ios aarch64-apple-ios-sim x86_64-apple-ios; do
  cargo rustc -p core-ffi --lib --crate-type staticlib --release --locked --target "$t"
done

echo "==> fat simulator lib (arm64 + x86_64)"
mkdir -p "$TARGET_DIR/ios-sim"
lipo -create \
  "$TARGET_DIR/aarch64-apple-ios-sim/release/libcore_ffi.a" \
  "$TARGET_DIR/x86_64-apple-ios/release/libcore_ffi.a" \
  -output "$TARGET_DIR/ios-sim/libcore_ffi.a"

echo "==> swift bindings"
cargo run -p core-ffi --bin uniffi-bindgen --locked -- generate \
  --library "$TARGET_DIR/aarch64-apple-ios/release/libcore_ffi.a" \
  --language swift --out-dir "$OUT"
# uniffi emits a `*FFI.modulemap`; XCFramework wants it named `module.modulemap`.
HEADERS="$(mktemp -d)"
trap 'rm -rf "$HEADERS"' EXIT
cp "$OUT"/core_ffiFFI.h "$HEADERS"/
cp "$OUT"/core_ffiFFI.modulemap "$HEADERS"/module.modulemap

echo "==> XCFramework"
rm -rf "$XCF"
xcodebuild -create-xcframework \
  -library "$TARGET_DIR/aarch64-apple-ios/release/libcore_ffi.a" -headers "$HEADERS" \
  -library "$TARGET_DIR/ios-sim/libcore_ffi.a" -headers "$HEADERS" \
  -output "$XCF"

echo "done. Next: cd client/iosApp && xcodegen generate && open Trireme.xcodeproj"
