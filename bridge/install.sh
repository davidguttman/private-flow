#!/usr/bin/env bash
# Private Flow bridge installer (Linux, systemd user service).
#
#   ./bridge/install.sh            install/refresh the service, then show a pairing QR code
#   ./bridge/install.sh --dry-run  print what would be done, change nothing
#
# Installs:  ~/.local/bin/private-flow        (wrapper: `private-flow pair`, `private-flow --bind ...`)
#            ~/.config/systemd/user/private-flow-bridge.service
# Binds only to this computer's Tailscale IPv4 address. Never touches Voxtype's own config.
set -euo pipefail

PORT=8767
DRY=0
FORCE=0
SYSTEMCTL=${PRIVATE_FLOW_SYSTEMCTL:-systemctl}
TAILSCALE=${PRIVATE_FLOW_TAILSCALE:-tailscale}
PYTHON=$(command -v "${PRIVATE_FLOW_PYTHON:-python3}" || true)

while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY=1 ;;
    --force) FORCE=1 ;;
    --port) PORT=$2; shift ;;
    -h|--help) sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

say() { printf '  %s\n' "$*"; }
ok() { printf '  \033[32m✓\033[0m %s\n' "$*"; }
fail() { printf '  \033[31m✗\033[0m %s\n' "$*" >&2; exit 1; }
run() { if [ "$DRY" = 1 ]; then say "would run: $*"; else "$@"; fi; }

BRIDGE_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
SERVER="$BRIDGE_DIR/server.py"
BIN_DIR="$HOME/.local/bin"
WRAPPER="$BIN_DIR/private-flow"
UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
UNIT="$UNIT_DIR/private-flow-bridge.service"

echo "Private Flow bridge setup"
[ "$DRY" = 1 ] && say "(dry run: nothing will be changed)"

# 1. Requirements
[ -n "$PYTHON" ] || fail "Python 3.11+ is required"
"$PYTHON" -c 'import sys; sys.exit(sys.version_info < (3, 11))' || fail "Python 3.11+ is required (found $("$PYTHON" -V 2>&1))"
ok "$("$PYTHON" -V 2>&1)"
VOXTYPE=$(command -v voxtype || true)
[ -n "$VOXTYPE" ] || fail "voxtype is not installed. Install Voxtype, then run: voxtype setup model"
ok "voxtype $("$VOXTYPE" --version 2>/dev/null | awk '{print $2}')"
CONFIG="${XDG_CONFIG_HOME:-$HOME/.config}/voxtype/config.toml"
if [ -f "$CONFIG" ]; then ok "Voxtype config: $CONFIG"; else say "No $CONFIG yet. Voxtype defaults will be used. Run 'voxtype setup' to choose a model."; fi
command -v "$TAILSCALE" >/dev/null || fail "Tailscale is not installed. Install it and sign in on this computer and your phone."
IP=$("$TAILSCALE" ip -4 2>/dev/null | head -n1 || true)
[ -n "$IP" ] || fail "Tailscale isn't connected. Run: sudo tailscale up"
"$PYTHON" -c 'import ipaddress,sys; sys.exit(ipaddress.ip_address(sys.argv[1]) not in ipaddress.ip_network("100.64.0.0/10"))' "$IP" \
  || fail "Unexpected Tailscale address: $IP"
ok "Tailscale: $IP"
command -v "$SYSTEMCTL" >/dev/null || fail "systemd is required for the background service. You can still run the bridge by hand: $PYTHON $SERVER --bind $IP --port $PORT"

# 2. Wrapper command
WRAPPER_BODY="#!/bin/sh
# Private Flow bridge (installed by $BRIDGE_DIR/install.sh)
exec $PYTHON $SERVER \"\$@\"
"
if [ "$DRY" = 1 ]; then say "would write $WRAPPER"; else
  mkdir -p "$BIN_DIR"; printf '%s' "$WRAPPER_BODY" > "$WRAPPER"; chmod 755 "$WRAPPER"
fi
ok "Command: $WRAPPER"
case ":$PATH:" in *":$BIN_DIR:"*) ;; *) say "Note: $BIN_DIR is not on your PATH. Add it, or run $WRAPPER directly." ;; esac

# 3. Service (refuses to overwrite a hand-edited unit without --force)
UNIT_BODY="[Unit]
Description=Private Flow dictation bridge (local Voxtype over Tailscale)
After=network-online.target tailscaled.service
Wants=network-online.target

[Service]
WorkingDirectory=$BRIDGE_DIR
ExecStart=$PYTHON $SERVER --bind $IP --port $PORT
Restart=on-failure
RestartSec=5

[Install]
WantedBy=default.target
"
if [ -f "$UNIT" ] && [ "$(cat "$UNIT")" != "$UNIT_BODY" ] && [ "$FORCE" != 1 ]; then
  say "An existing service file differs from what this installer would write:"
  diff -u "$UNIT" <(printf '%s' "$UNIT_BODY") | sed 's/^/    /' || true
  fail "Left it unchanged. Re-run with --force to replace it (a .bak copy is kept)."
fi
if [ "$DRY" = 1 ]; then say "would write $UNIT"; else
  mkdir -p "$UNIT_DIR"
  [ -f "$UNIT" ] && cp "$UNIT" "$UNIT.bak"
  printf '%s' "$UNIT_BODY" > "$UNIT"
fi
run "$SYSTEMCTL" --user daemon-reload
run "$SYSTEMCTL" --user enable private-flow-bridge.service
run "$SYSTEMCTL" --user restart private-flow-bridge.service
ok "Service: private-flow-bridge (http://$IP:$PORT)"

# 4. Pair
if [ "$DRY" = 1 ]; then say "would run: $WRAPPER pair"; exit 0; fi
STATE="$HOME/.local/share/private-flow"
for _ in $(seq 1 20); do [ -f "$STATE/endpoint" ] && grep -q "$IP:$PORT" "$STATE/endpoint" && break; sleep 0.5; done
grep -qs "$IP:$PORT" "$STATE/endpoint" || fail "The service didn't start. Check: journalctl --user -u private-flow-bridge -n 30"
echo
"$WRAPPER" pair
echo
say "Pair more phones later with: private-flow pair"
