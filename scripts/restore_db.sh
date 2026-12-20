#!/usr/bin/env bash
# 仅限明确授权的隔离副本。旧参数会失败，不自动选库、停服或清理。
set -euo pipefail
here="$(cd -- "$(dirname -- "$0")" && pwd -P)"
exec python3 -B "$here/pg_rehearsal.py" restore "$@"
