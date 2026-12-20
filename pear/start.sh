#!/usr/bin/env bash
# Private Flow Direct: no Tailscale setup required.
set -euo pipefail
HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
if command -v uv >/dev/null; then
  python=(uv run --no-project python)
elif command -v python3 >/dev/null; then
  python=(python3)
else
  echo 'Install Python 3.9+ or uv to start Private Flow Direct.' >&2
  exit 1
fi
if [[ "${1:-}" != pair && "${1:-}" != --help && "${1:-}" != -h ]]; then
  if ! command -v node >/dev/null || ! command -v npm >/dev/null; then
    echo 'Install Node.js with npm to set up the Bare runtime.' >&2
    exit 1
  fi
  if [[ ! -x "$HERE/node_modules/.bin/bare" || "$HERE/package-lock.json" -nt "$HERE/node_modules/.package-lock.json" ]]; then
    (cd "$HERE" && npm ci --ignore-scripts)
  fi
fi
exec "${python[@]}" "$HERE/../bridge/direct.py" "$@"
