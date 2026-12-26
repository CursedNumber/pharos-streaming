#!/usr/bin/env bash
# Let Trireme open a USB controller without the TV asking "OK?" on every plug-in.
#
# Phones offer an "always" checkbox in that dialog; some TVs (Sony X90J) don't.
# This stores the same choice over adb. It covers one controller (plugged in now)
# and one app, and `clear` undoes it. The controller must be listed in Trireme's
# res/xml/device_filter.xml.
#
#   rig/usb-always-open.sh status <tv-ip[:port]> <vid:pid>
#   rig/usb-always-open.sh set    <tv-ip[:port]> <vid:pid>
#   rig/usb-always-open.sh clear  <tv-ip[:port]>       (every controller)
#
# Example (Flydigi Vader 5 Pro): rig/usb-always-open.sh set 192.0.2.10 37d7:2401
set -euo pipefail
cd "$(dirname "$0")"

usage() { sed -n '9,11p' "$0" >&2; exit 64; }
ACTION="${1:-}"; TV="${2:-}"; ID="${3:-}"
PKG="${TRIREME_PACKAGE:-io.github.cursednumber.trireme}"
[[ "$TV" =~ ^[A-Za-z0-9._-]+(:[0-9]+)?$ && "$PKG" =~ ^[A-Za-z0-9._]+$ ]] || usage
case "$ACTION" in
  status|set) [[ "$ID" =~ ^[0-9A-Fa-f]{4}:[0-9A-Fa-f]{4}$ ]] || usage ;;
  clear) ID="0:0" ;;
  *) usage ;;
esac
[[ "$TV" == *:* ]] || TV="$TV:5555"

export ANDROID_HOME="${ANDROID_HOME:-/opt/android-sdk}"
newest() { printf '%s\n' "$@" | sort -V | tail -1; }
PLATFORM="$(newest "$ANDROID_HOME"/platforms/android-*/android.jar)"
D8="$(newest "$ANDROID_HOME"/build-tools/*/d8)"

TMP="$(mktemp -d)"
REMOTE="/data/local/tmp/usb-always-open.$$.jar"
trap 'rm -rf "$TMP"; adb -s "$TV" shell rm -f "$REMOTE" >/dev/null 2>&1 || true' EXIT
javac -nowarn --release 11 -cp "$PLATFORM" -d "$TMP" usb-always-open/UsbAlwaysOpen.java
"$D8" --min-api 26 --lib "$PLATFORM" --output "$TMP/helper.jar" "$TMP"/*.class

adb connect "$TV" >/dev/null
adb -s "$TV" push "$TMP/helper.jar" "$REMOTE" >/dev/null
adb -s "$TV" shell CLASSPATH="$REMOTE" app_process / UsbAlwaysOpen \
  "$ACTION" "$PKG" "${ID%%:*}" "${ID##*:}"
