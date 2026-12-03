#!/usr/bin/env bash
set -euo pipefail
apk="${1:?Usage: prepare-release.sh path/to/app.apk [output-directory]}"
dist="${2:-dist}"
sdk="${ANDROID_HOME:-/usr/local/lib/android/sdk}"
badging="$("$sdk/build-tools/35.0.0/aapt" dump badging "$apk" | sed -n '1p')"
version="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<< "$badging")"
code="$(sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" <<< "$badging")"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
[[ "$code" =~ ^[1-9][0-9]*$ ]]
test -s "android/releases/$version.md"
asset="ChimePort-android-$code.apk"
mkdir -p "$dist"
cp "$apk" "$dist/$asset"
(cd "$dist" && sha256sum "$asset" > SHA256SUMS.txt && sha256sum --check SHA256SUMS.txt)
if [[ -n "${GITHUB_ENV:-}" ]]; then
    printf 'APK_VERSION=%s\nAPK_CODE=%s\nAPK_ASSET=%s\n' "$version" "$code" "$asset" >> "$GITHUB_ENV"
fi
