#!/usr/bin/env bash
# protocol/ and tools/ are kept identical in xync-mac (master copy) and xync-android.
# Compares this repo with the sibling checkout next to it; skips when the sibling isn't there.
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
case "$(basename "$here")" in
  xync-mac) other="$here/../xync-android" ;;
  *) other="$here/../xync-mac" ;;
esac
if [ ! -d "$other/protocol" ]; then
  echo "shared check skipped: $(basename "$other") not checked out next to this repo"
  exit 0
fi
if diff -rq -x .venv -x __pycache__ -x '*.pyc' "$here/protocol" "$other/protocol" &&
   diff -rq -x .venv -x __pycache__ -x '*.pyc' "$here/tools" "$other/tools"; then
  echo "shared protocol/ and tools/ match $(basename "$other")"
else
  echo "protocol/ or tools/ differ from $(basename "$other"): edit them in xync-mac, then run xync-mac/scripts/sync-shared.sh"
  exit 1
fi
