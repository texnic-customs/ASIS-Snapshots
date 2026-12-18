#!/usr/bin/env bash
set -euo pipefail
export ICED_BACKEND=tiny-skia
"$1" --preview search-history &
pid=$!
trap 'kill "$pid" 2>/dev/null || true' EXIT
timeout 35s xdotool search --sync --onlyvisible --pid "$pid" >/dev/null
kill -0 "$pid"
