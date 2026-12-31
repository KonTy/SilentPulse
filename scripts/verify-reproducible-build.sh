#!/usr/bin/env bash
# Prove the SilentPulse release build is reproducible.
#
#   scripts/verify-reproducible-build.sh <git-url-or-path> <commit-ish> <work-dir>
#
# Clones the commit twice into differently named directories under <work-dir>,
# builds :presentation:assembleNoAnalyticsRelease unsigned in each with no
# daemon and no build cache, and compares the APKs. Prints the SHA-256 of both
# and exits non-zero if they differ (listing the differing ZIP entries).
# Signing is disabled: SILENTPULSE_SIGNING_PROPERTIES=none overrides the
# local default key store.
set -euo pipefail

SRC=${1:?usage: $0 <git-url-or-path> <commit-ish> <work-dir>}
REV=${2:?usage: $0 <git-url-or-path> <commit-ish> <work-dir>}
WORK=${3:?usage: $0 <git-url-or-path> <commit-ish> <work-dir>}

SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
[ -d "$SDK" ] || { echo "Android SDK not found; set ANDROID_HOME" >&2; exit 1; }

mkdir -p "$WORK"
APKS=()
for name in build-a build-second-path; do
  dir="$WORK/$name"
  rm -rf "$dir"
  # Full (non-shallow) clones: ggml derives its build number from git history.
  git clone --quiet "$SRC" "$dir"
  git -C "$dir" checkout --quiet --detach "$REV"
  git -C "$dir" submodule update --init --recursive --quiet -- whisper_cpp transcribe_cpp
  echo "sdk.dir=$SDK" > "$dir/local.properties"
  (
    cd "$dir"
    SILENTPULSE_SIGNING_PROPERTIES=none \
      ./gradlew --no-daemon --no-build-cache --quiet :presentation:assembleNoAnalyticsRelease
  )
  apk=$(ls "$dir"/presentation/build/outputs/apk/noAnalytics/release/*-unsigned.apk)
  APKS+=("$apk")
done

sha256sum "${APKS[@]}"
if cmp -s "${APKS[0]}" "${APKS[1]}"; then
  echo "REPRODUCIBLE: unsigned APKs are byte-identical"
  exit 0
fi

echo "NOT REPRODUCIBLE: differing entries:" >&2
entries() { unzip -lv "$1" | awk '$7 ~ /^[0-9a-f]{8}$/ { print $7, $8 }' | sort -k2; }
diff <(entries "${APKS[0]}") <(entries "${APKS[1]}") >&2 || true
command -v diffoscope >/dev/null && diffoscope "${APKS[@]}" >&2 || true
exit 1
