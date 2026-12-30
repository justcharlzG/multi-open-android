#!/usr/bin/env bash
# Fetch the pinned sing-box Android arm64 binary and place it as
# app/src/main/jniLibs/arm64-v8a/libsingbox.so so Android extracts it to
# nativeLibraryDir where it can be executed.
# Integrity: SHA-256 from the GitHub release asset digest (API), verified
# before extraction. Fails closed on any mismatch or missing digest.
set -euo pipefail

VERSION="1.14.12"
ASSET="sing-box-${VERSION}-android-arm64.tar.gz"
API_URL="https://api.github.com/repos/SagerNet/sing-box/releases/tags/v${VERSION}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST_DIR="$ROOT/app/src/main/jniLibs/arm64-v8a"
DEST="$DEST_DIR/libsingbox.so"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "Fetching release metadata for sing-box v${VERSION}..."
curl -fsSL ${GITHUB_TOKEN:+-H "Authorization: Bearer $GITHUB_TOKEN"} \
  -H "Accept: application/vnd.github+json" "$API_URL" -o "$TMP/release.json"

read -r DOWNLOAD_URL EXPECTED_SHA < <(python3 - "$TMP/release.json" "$ASSET" <<'PY'
import json, sys
data = json.load(open(sys.argv[1]))
for asset in data.get("assets", []):
    if asset.get("name") == sys.argv[2]:
        digest = asset.get("digest") or ""
        if not digest.startswith("sha256:"):
            sys.exit("asset digest missing or not sha256, refusing to continue")
        print(asset["browser_download_url"], digest[len("sha256:"):])
        break
else:
    sys.exit(f"asset {sys.argv[2]} not found in release")
PY
)

echo "Downloading $ASSET..."
curl -fsSL "$DOWNLOAD_URL" -o "$TMP/$ASSET"
echo "$EXPECTED_SHA  $TMP/$ASSET" | sha256sum -c -

mkdir -p "$TMP/extract" "$DEST_DIR"
tar -xzf "$TMP/$ASSET" -C "$TMP/extract"
BIN="$(find "$TMP/extract" -type f -name sing-box | head -1)"
if [ -z "$BIN" ]; then
  echo "sing-box binary not found inside $ASSET" >&2
  exit 1
fi
cp "$BIN" "$DEST"
chmod 755 "$DEST"
echo "Installed $DEST ($(stat -c%s "$DEST") bytes), sha256 of archive verified: $EXPECTED_SHA"
