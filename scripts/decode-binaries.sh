#!/usr/bin/env bash
# Binary assets are stored as .b64 text (snapshot push is text-only); decode before build.
set -euo pipefail
find . -name '*.b64' -not -path './.git/*' | while read -r f; do
  base64 -d "$f" > "${f%.b64}"
done
echo "decoded $(find . -name '*.b64' -not -path './.git/*' | wc -l) binary files"
