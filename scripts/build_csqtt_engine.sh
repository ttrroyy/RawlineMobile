#!/usr/bin/env bash
# A CSQTT engine for one ABI, prepared by Rawline's script at THRONE_QWDTT_REF: csqtt26 (Sanity) or csqttr3 (csqttr 3.1).
set -euo pipefail
ENGINE=${1:?Engine is required}
ABI=${2:?Android ABI is required}
ROOT=$(pwd)
REF=$(sed -n 's/^THRONE_QWDTT_REF=//p' nb4a.properties | tr -d '\r[:space:]')
[[ "$REF" =~ ^[0-9a-f]{40}$ ]]
case "$ENGINE" in
  csqtt26) NAME=Sanity; URL=https://github.com/SanityProtocol/csqtt.git; PIN=2f2b8554effc9ca076aa5fa37bea84dcd21f5f7d; PREPARE=prepare_csqtt.py ;;
  csqttr3) NAME='csqttr 3.1'; URL=https://github.com/Afteroid/csqttr.git; PIN=7ec0635c5e351e4954d28dea8478fc70f357cfeb; PREPARE=prepare_csqttr3.py ;;
  *) exit 2 ;;
esac
SOURCE=$(mktemp -d "${RUNNER_TEMP:?}/$ENGINE.XXXXXX")
OUT="$ROOT/deployment/$ENGINE/$ABI"
mkdir -p "$OUT"
fetch_source() {
  git init -q "$1"
  git -C "$1" fetch -q --depth=1 "$2" "$3"
  git -C "$1" checkout -q --detach FETCH_HEAD
  test "$(git -C "$1" rev-parse HEAD)" = "$3"
}
fetch_source "$SOURCE/csqtt" "$URL" "$PIN"
fetch_source "$SOURCE/desktop" https://github.com/ttrroyy/Rawline.git "$REF"
python3 "$SOURCE/desktop/script/$PREPARE" "$SOURCE/csqtt"
if [[ "$ENGINE" == csqttr3 ]]; then
  # Its receiver lives in a file of its own.
  mkdir -p "$SOURCE/private/rust-client"
  cp "$SOURCE/csqtt/rust-client/tun_android.rs" "$SOURCE/private/rust-client/tun.rs"
  python3 scripts/prepare_private_csqtt.py "$SOURCE/private"
  cp "$SOURCE/private/rust-client/tun.rs" "$SOURCE/csqtt/rust-client/tun_android.rs"
else
  python3 scripts/prepare_private_csqtt.py "$SOURCE/csqtt"
fi
rustup toolchain install 1.97.1 --profile minimal
# The host tests do not depend on the ABI.
if [[ "$ABI" == arm64-v8a ]]; then (cd "$SOURCE/csqtt/rust-client"; cargo +1.97.1 test --locked -- --test-threads=1); fi
case "$ABI" in
  arm64-v8a) export GOARCH=arm64; CLANG=aarch64-linux-android; RUST=aarch64-linux-android ;;
  armeabi-v7a) export GOARCH=arm GOARM=7; CLANG=armv7a-linux-androideabi; RUST=armv7-linux-androideabi ;;
  x86_64) export GOARCH=amd64; CLANG=x86_64-linux-android; RUST=x86_64-linux-android ;;
  *) exit 2 ;;
esac
export GOOS=android CGO_ENABLED=1
export CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/${CLANG}24-clang"
test -x "$CC"
if [[ "$ABI" == armeabi-v7a || "$ABI" == arm64-v8a ]]; then
  builtins=$("$CC" --print-libgcc-file-name)
  test -f "$builtins"
  llvm_nm="$(dirname "$CC")/llvm-nm"
  "$llvm_nm" --defined-only "$builtins" | grep ' __clear_cache$'
  if [[ "$ABI" == arm64-v8a ]]; then
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=$builtins"
  else
    export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="-C link-arg=$builtins"
  fi
fi
rustup target add --toolchain 1.97.1 "$RUST"
cargo +1.97.1 install cargo-ndk --version 4.1.2 --locked --root "$RUNNER_TEMP/rawline-cargo-tools"
export PATH="$RUNNER_TEMP/rawline-cargo-tools/bin:$PATH"
export CARGO_TARGET_DIR="$SOURCE/rust-build"
(cd "$SOURCE/csqtt/rust-client"; cargo +1.97.1 ndk -t "$ABI" -P 24 build --release --locked)
LIBRARY="lib$ENGINE.so"
LICENSE="${ENGINE^^}-LICENSE"
cp "$CARGO_TARGET_DIR/$RUST/release/client" "$OUT/$LIBRARY"
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -h "$OUT/$LIBRARY" | grep 'Type:.*DYN' > /dev/null
if [[ "$ENGINE" == csqttr3 ]]; then
  # The 3.0.0 source names its licence (PolyForm Noncommercial) without the text: it is the one of 2.5.3.
  grep -q PolyForm-Noncommercial "$SOURCE/csqtt/rust-client/Cargo.toml"
  cp "native/licenses/$ABI/CSQTTR-LICENSE" "$OUT/$LICENSE"
else
  { cat "$SOURCE/csqtt/LICENSE"; printf '\n'; cat "$SOURCE/csqtt/NOTICE"; } > "$OUT/$LICENSE"
fi
printf '%s %s\nRawline %s\nAndroid ABI %s\n' "$NAME" "$PIN" "$REF" "$ABI" > "$OUT/SOURCES.txt"
(cd "$OUT"; sha256sum "$LIBRARY" "$LICENSE" SOURCES.txt > SHA256SUMS)
