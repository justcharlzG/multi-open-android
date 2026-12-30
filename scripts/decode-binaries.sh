#!/usr/bin/env bash
# Binary assets are stored as .b64 text (snapshot push is text-only); decode before build,
# then remove the .b64 files so AAPT does not choke on them inside res/.
set -euo pipefail
count=0
while read -r f; do
  base64 -d "$f" > "${f%.b64}"
  rm "$f"
  count=$((count+1))
done < <(find . -name '*.b64' -not -path './.git/*')
echo "decoded $count binary files"
