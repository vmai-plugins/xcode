#!/usr/bin/env bash
# Compare an installable release with the actual APK currently served by App Hub.
set -euo pipefail
apk=${1:?candidate APK required}
case ${2:?app required} in
  x-codes) package=digital.vmstudio.code; alias=xcodes-latest.apk ;;
  x-server) package=digital.vmstudio.xserver; alias=xserver-latest.apk ;;
  *) exit 2 ;;
esac
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
tools=$(dirname "$(ls "$ANDROID_HOME"/build-tools/*/apksigner | sort -V | tail -1)")
curl -fsSL --proto '=https' --retry 2 "https://apps.vmstudio.digital/$2/$alias" -o "$work/current.apk"
inspect() {
  unzip -tq "$1" >/dev/null
  "$tools/apksigner" verify --print-certs "$1" | awk '/certificate SHA-256 digest:/{print $NF}' > "$work/$2.cert"
  test "$(cat "$work/$2.cert")" = 4939d12c955c64205dcd33aa725728081490a7a50cb033bb684c6b980335ce3c
  "$tools/aapt" dump badging "$1" > "$work/$2.info"
  grep -Fq "package: name='$package' " "$work/$2.info"
  awk -F"'" '/^package:/{print $4}' "$work/$2.info" > "$work/$2.code"
  grep -Exq '[0-9]+' "$work/$2.code"
}
inspect "$work/current.apk" current
inspect "$apk" candidate
if [ "$(cat "$work/candidate.code")" -le "$(cat "$work/current.code")" ]; then
  echo '::error::Candidate versionCode must exceed live versionCode.'
  exit 1
fi
if grep -Eq '^application-debuggable|^uses-split:|^package: .* split=' "$work/candidate.info"; then
  echo '::error::Expected a standalone non-debuggable release.'
  exit 1
fi
grep '^package:' "$work/candidate.info"
sha256sum "$apk"
