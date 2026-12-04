#!/usr/bin/env bash
# Protocol checks + Python reference tests. Creates tools/.venv on first run.
set -euo pipefail
cd "$(dirname "$0")"
if [ ! -x .venv/bin/python ]; then
  python3 -m venv .venv
  .venv/bin/pip install -q -r requirements.txt
fi
.venv/bin/python check_protocol.py
.venv/bin/python gen_vectors.py --check
.venv/bin/python -m unittest test_protocol "$@"
