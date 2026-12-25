#!/usr/bin/env bash
# Put what scripts/build-apk.sh made on the release page, where every installed
# app finds it. Run it only after a yes to that version.
#
#   scripts/publish-apk.sh <commit that it was built from>
set -euo pipefail
cd "$(dirname "$0")/.."
COMMIT="${1:?which commit was it built from?}"
MANIFEST="$(ls dist/*.json)"
NAME="$(basename "$MANIFEST" .json)"
VERSION="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["versionName"])' "$MANIFEST")"
NOTES="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["notes"])' "$MANIFEST")"
FLAGS=(); TITLE="HonLib $VERSION"
# "Latest" on the page is always the real app.
if [ "$NAME" = honlib-test ]; then FLAGS=(--prerelease); TITLE="HonLib Test $VERSION"; fi
gh release create "$NAME-$VERSION" "dist/$NAME-$VERSION.apk" "$MANIFEST" --repo east35/lib-sdk \
  --target "$COMMIT" --title "$TITLE" --notes "$NOTES" "${FLAGS[@]}"
