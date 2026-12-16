#!/bin/sh
# By default only verify the local signed build. --publish requires a pushed tag.
set -eu
repo=minxiangnan/tailscale-android
out=${MONITE_OUTPUT:-"$HOME/Documents/Monite-Link"}
apk="$out/Monite-Link-release.apk"
tools="${ANDROID_HOME:-$HOME/Library/Android/sdk}/build-tools/37.0.0"
cd "$(dirname "$0")/../../.."
"$tools/apksigner" verify --print-certs "$apk"
manifest=$("$tools/aapt2" dump badging "$apk")
code=$(printf '%s\n' "$manifest" | sed -n "s/^package: name='top[.]monite[.]link' versionCode='\([1-9][0-9]*\)'.*/\1/p")
if [ -z "$code" ]; then
  echo 'Expected a top.monite.link APK with a positive versionCode' >&2
  exit 1
fi
tag="monite-$code"
shasum -a 256 "$apk"
printf 'Release %s/%s\n' "$repo" "$tag"
if [ "$#" -eq 0 ]; then exit 0; fi
if [ "$#" -ne 2 ] || [ "$1" != --publish ] || [ ! -s "$2" ]; then
  echo 'Usage: sh server/deploy/scripts/release-apk.sh [--publish NOTES_FILE]' >&2
  exit 2
fi
gh release create "$tag" "$apk" --repo "$repo" --verify-tag --title "Monite Link $code" --notes-file "$2"
