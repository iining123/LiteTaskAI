#!/usr/bin/env bash
set -euo pipefail
export PYTHONUTF8=1
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec "${PYTHON:-python3}" "$SCRIPT_DIR/ai_demo.py" smoke "$@"
