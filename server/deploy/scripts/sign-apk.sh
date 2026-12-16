#!/bin/sh
set -eu
umask 077
cd "$(dirname "$0")/../../.."
out=${MONITE_OUTPUT:-"$HOME/Documents/Monite-Link"}
mkdir -p "$out/private"
keys="$out/private"
tools="${ANDROID_HOME:-$HOME/Library/Android/sdk}/build-tools/37.0.0"
if [ ! -f "$keys/link.p12" ]; then
  openssl rand -hex 32 > "$keys/store.pass"
  keytool -genkeypair -keystore "$keys/link.p12" -storepass:file "$keys/store.pass" -alias link -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Monite Link'
fi
apk="$out/Monite-Link-release.apk"
"$tools/apksigner" sign --ks "$keys/link.p12" --ks-pass "file:$keys/store.pass" --out "$apk" android/build/outputs/apk/monite/android-monite-unsigned.apk
"$tools/apksigner" verify -v "$apk"
shasum -a 256 "$apk" > "$out/SHA256.txt"
