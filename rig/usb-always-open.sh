#!/usr/bin/env bash
# Let Trireme open a USB controller without the TV asking "OK?" on every plug-in.
#
# Phones offer an "always" checkbox in that dialog; Android TVs don't. This stores
# the same choice over adb. The Pharos panel has a button for it (Controllers tab,
# while a TV is connected); this is the same thing from a terminal. It covers one
# controller (plugged in now) and Trireme only, and `clear` undoes it. The
# controller must be listed in Trireme's res/xml/device_filter.xml.
#
#   rig/usb-always-open.sh status <tv-ip[:port]> <vid:pid>
#   rig/usb-always-open.sh set    <tv-ip[:port]> <vid:pid>
#   rig/usb-always-open.sh clear  <tv-ip[:port]>       (every controller)
#
# Example (Flydigi Vader 5 Pro): rig/usb-always-open.sh set 192.0.2.10 37d7:2401
set -euo pipefail

usage() { sed -n '10,12p' "$0" >&2; exit 64; }
ACTION="${1:-}"; TV="${2:-}"; ID="${3:-}"
PKG="${TRIREME_PACKAGE:-io.github.cursednumber.trireme}"
[[ "$TV" =~ ^[A-Za-z0-9._-]+(:[0-9]+)?$ && "$PKG" =~ ^[A-Za-z0-9._]+$ ]] || usage
case "$ACTION" in
  status|set) [[ "$ID" =~ ^[0-9A-Fa-f]{4}:[0-9A-Fa-f]{4}$ ]] || usage ;;
  clear) ID="" ;;
  *) usage ;;
esac
[[ "$TV" == *:* ]] || TV="$TV:5555"

adb connect "$TV" >/dev/null
APK="$(adb -s "$TV" shell pm path "$PKG" | tr -d '\r' | sed -n 's/^package://p' | head -1)"
[[ "$APK" =~ ^/[A-Za-z0-9._/=~+-]+$ ]] || { echo "Trireme is not installed on $TV" >&2; exit 1; }
# shellcheck disable=SC2029
adb -s "$TV" shell "CLASSPATH='$APK' app_process / io.github.cursednumber.trireme.UsbAlwaysOpen $ACTION $PKG ${ID,,}"
