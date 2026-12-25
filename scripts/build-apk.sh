#!/usr/bin/env bash
# Build a signed HonLib APK, and the file that tells the app about it.
#
#   scripts/build-apk.sh test       HonLib Test, which only talks to a test copy
#   scripts/build-apk.sh release    HonLib
#
# NOTES="What changed." is shown with the update. Everything after the first
# argument goes to Gradle. The results are in dist/. Nothing is published:
# scripts/publish-apk.sh does that.
#
# HonLib has to be checked out next to this project, with its submodules. The
# signing key stays on the computer that builds: ~/.keystores/honlib-release.jks
# with its password in honlib-release.pass, or wherever HONLIB_KEYS points.
set -euo pipefail
cd "$(dirname "$0")/.."

case "${1:-}" in
  test) NAME=honlib-test; ID=com.readershell.honlib.test; EXTRA=(-PidSuffix=.test) ;;
  release) NAME=honlib; ID=com.readershell.honlib; EXTRA=() ;;
  *) sed -n '2,15p' "$0"; exit 1 ;;
esac
shift
KEYS="${HONLIB_KEYS:-$HOME/.keystores}"
SIGNER=714b60cde0d58bf719c1984c982d58807839e8a0ac59c7800b574cb57e0a11d3
TOOLS="$ANDROID_HOME/build-tools/34.0.0"
[ -f ../HonLib/static/vendor/foliate-js/view.js ] || { echo "HonLib's submodules are missing" >&2; exit 1; }

# Through the environment, because other users can read a command line.
ORG_GRADLE_PROJECT_honlibStoreFile="$KEYS/honlib-release.jks" \
ORG_GRADLE_PROJECT_honlibStorePassword="$(cat "$KEYS/honlib-release.pass")" \
ORG_GRADLE_PROJECT_honlibKeyPassword="$(cat "$KEYS/honlib-release.pass")" \
  ./gradlew --no-daemon --console=plain -q :honlib:clean :honlib:assembleRelease "${EXTRA[@]}" "$@"

APK=honlib/build/outputs/apk/release/honlib-release.apk
"$TOOLS/apksigner" verify --print-certs "$APK" | grep -q "SHA-256 digest: $SIGNER" || { echo "not signed with HonLib's key" >&2; exit 1; }
BADGING="$("$TOOLS/aapt2" dump badging "$APK")"
rm -rf dist; mkdir dist
BADGING="$BADGING" NAME="$NAME" ID="$ID" APK="$APK" python3 - <<'PY'
import hashlib, json, os, re, shutil
badging = os.environ["BADGING"]
app, code, version = re.search(r"name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging).groups()
assert app == os.environ["ID"], app
assert "application-debuggable" not in badging
data = open(os.environ["APK"], "rb").read()
name = f"{os.environ['NAME']}-{version}.apk"
shutil.copyfile(os.environ["APK"], f"dist/{name}")
json.dump({
    "versionCode": int(code), "versionName": version, "apk": name, "size": len(data),
    "sha256": hashlib.sha256(data).hexdigest(), "minSdk": int(re.search(r"(?:minSdkVersion|sdkVersion):'(\d+)'", badging)[1]),
    "notes": os.environ.get("NOTES", ""),
}, open(f"dist/{os.environ['NAME']}.json", "w"), indent=2)
print(f"dist/{name}")
PY
