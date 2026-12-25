#!/usr/bin/env bash
# Preflight and optional release runner for ssmcp-android dual-ABI APK builds.
# Keeps secrets out of stdout and validates version gates before invoking build.sh.
set -euo pipefail

cd "$(dirname "$0")/.."

MODE=check
if [[ ${1:-} == --build ]]; then
  MODE=build
elif [[ -n ${1:-} && ${1:-} != --check ]]; then
  echo "Usage: bash scripts/preflight-release.sh [--check|--build]" >&2
  exit 2
fi

export ANDROID_HOME=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/27.1.12297006}
export SSMCP_KEYSTORE=${SSMCP_KEYSTORE:-$HOME/.local/share/ssmcp-android/release.p12}
export SSMCP_STORE_PASS_FILE=${SSMCP_STORE_PASS_FILE:-$HOME/.config/ssmcp-android/release.pass}
export SSMCP_SIGNING_LINEAGE=${SSMCP_SIGNING_LINEAGE:-$HOME/.local/share/ssmcp-android/signing.lineage}

SSMCP_REPO=${SSMCP_REPO:-$HOME/Documents/GITHUB/ssmcp}
if [[ -n ${SSMCP_TARGET_DIR:-} ]]; then
  TARGET_DIR=$SSMCP_TARGET_DIR
elif [[ -d /var/tmp/project-z-cargo-target/aarch64-linux-android/release ]]; then
  TARGET_DIR=/var/tmp/project-z-cargo-target
else
  TARGET_DIR=$SSMCP_REPO/target
fi
export SSMCP_ANDROID_CLI=${SSMCP_ANDROID_CLI:-$TARGET_DIR/aarch64-linux-android/release/ssmcp}
export SSMCP_ANDROID_X86_CLI=${SSMCP_ANDROID_X86_CLI:-$TARGET_DIR/x86_64-linux-android/release/ssmcp}

fail() { echo "[FAIL] $*" >&2; exit 1; }
ok()   { echo "[OK]   $*" >&2; }

# 1. SDK / NDK / signing material
[[ -r "$ANDROID_HOME/platforms/android-36/android.jar" ]] || fail "Missing android-36 platform jar under $ANDROID_HOME"
[[ -x "$ANDROID_HOME/build-tools/${BUILD_TOOLS:-36.0.0}/aapt2" ]] || fail "Missing build-tools aapt2 under $ANDROID_HOME"
[[ -d "$ANDROID_NDK_HOME" ]] || fail "Missing ANDROID_NDK_HOME: $ANDROID_NDK_HOME"
[[ -r "$SSMCP_KEYSTORE" ]] || fail "Missing release keystore: $SSMCP_KEYSTORE"
[[ -r "$SSMCP_STORE_PASS_FILE" ]] || fail "Missing store pass file: $SSMCP_STORE_PASS_FILE"
[[ -r "$SSMCP_SIGNING_LINEAGE" ]] || fail "Missing signing lineage: $SSMCP_SIGNING_LINEAGE"
ok "SDK, NDK, and signing files present (password not printed)"

# 2. Internal version gate alignment
app_code=$(sed -n 's/.*android:versionCode="\([0-9][0-9]*\)".*/\1/p' AndroidManifest.xml | head -n1)
app_name=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml | head -n1)
ext_code=$(sed -n 's/.*android:versionCode="\([0-9][0-9]*\)".*/\1/p' extension/AndroidManifest.xml | head -n1)
ext_name=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' extension/AndroidManifest.xml | head -n1)
gate_code=$(sed -n 's/^[[:space:]]*static final long VERSION_CODE=\([0-9][0-9]*\);$/\1/p' src/app/ssmcp/relay/ServiceApk.java | head -n1)
core_ver=$(sed -n 's/.*CLI_VERSION="\([^"]*\)".*/\1/p' extension/src/app/ssmcp/publisher/Publisher.java | head -n1)

[[ -n $app_code && -n $app_name ]] || fail "Could not parse AndroidManifest.xml version"
[[ -n $ext_code && $ext_code == "$gate_code" ]] || fail "extension versionCode ($ext_code) != ServiceApk.VERSION_CODE ($gate_code)"
[[ $ext_name == "$core_ver."* ]] || fail "extension versionName ($ext_name) does not match CLI_VERSION ($core_ver)"
ok "Version gates aligned: app=$app_name ($app_code), ext=$ext_name ($ext_code), core=$core_ver"

# 3. Dual-ABI CLI ELF + version + SHA-256 verification
check_bin() {
  local label=$1 arch=$2 path=$3 elf sha
  [[ -f "$path" ]] || fail "Missing $label binary: $path"
  elf=$(LC_ALL=C readelf -Whl "$path")
  [[ $elf =~ Class:[[:space:]]+ELF64 && $elf =~ Machine:[[:space:]]+$arch &&
     $elf =~ Type:[[:space:]]+DYN && $elf == *'Requesting program interpreter: /system/bin/linker64]'* ]] \
    || fail "$label ELF check failed ($path)"
  LC_ALL=C grep -aEq "ssmcp ${core_ver//./\\.}$" "$path" \
    || fail "$label binary version string does not contain 'ssmcp $core_ver' ($path)"
  sha=$(sha256sum "$path" | awk '{print $1}')
  ok "$label verified ($core_ver) path=$path sha256=$sha"
  printf '%s\n' "$sha"
}

sha_arm=$(check_bin arm64-v8a AArch64 "$SSMCP_ANDROID_CLI")
sha_x86=$(check_bin x86_64 'Advanced Micro Devices X86-64' "$SSMCP_ANDROID_X86_CLI")
export SSMCP_CORE_VERSION="$core_ver"
export SSMCP_ANDROID_CLI_SHA256="$sha_arm"
export SSMCP_ANDROID_X86_CLI_SHA256="$sha_x86"

if [[ $MODE == check ]]; then
  ok "Preflight passed. Ready for: bash scripts/preflight-release.sh --build"
  exit 0
fi

# 4. Run official signed build
bash ./build.sh --release
apk=build/ssmcp-android.apk
[[ -f "$apk" ]] || fail "Expected APK not produced: $apk"
apk_size=$(stat -c%s "$apk")
apk_sha=$(sha256sum "$apk" | awk '{print $1}')
ok "Built $apk size=$apk_size sha256=$apk_sha"

# 5. Print update.json snippet check
echo "[INFO] Expected update.json fields:"
printf '  "tag": "android-v%s",\n  "versionCode": %s,\n  "versionName": "%s",\n  "size": %s,\n  "sha256": "%s"\n' \
  "$app_name" "$app_code" "$app_name" "$apk_size" "$apk_sha"
