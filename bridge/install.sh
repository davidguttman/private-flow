#!/usr/bin/env bash
# Private Flow bridge installer for macOS and Linux.
#
#   ./bridge/install.sh              set up transcription + background service, then show a pairing QR code
#   ./bridge/install.sh --dry-run    print what would happen, change nothing
#
# Options:
#   --engine whisper.cpp|voxtype     default: voxtype if installed (uses your Voxtype settings), else whisper.cpp
#   --model NAME                     whisper.cpp model: large-v3-turbo, small.en, small, base.en
#                                    (default: picked for this hardware; servers without a GPU get small.en)
#   --port N                         default 8767
#   --yes                            don't ask before installing whisper.cpp or downloading a model
#   --force                          replace a service file that was edited by hand (a .bak copy is kept)
#
# Installs ~/.local/bin/private-flow, models in ~/.local/share/private-flow/models, and a user service
# (systemd on Linux, launchd on macOS) bound only to this computer's Tailscale address.
set -euo pipefail

PORT=8767; DRY=0; FORCE=0; YES=0; ENGINE=""; MODEL_KEY=""
WHISPER_TAG=v1.9.6
OS=${PRIVATE_FLOW_OS:-$(uname -s)}
SYSTEMCTL=${PRIVATE_FLOW_SYSTEMCTL:-systemctl}
LAUNCHCTL=${PRIVATE_FLOW_LAUNCHCTL:-launchctl}
LOGINCTL=${PRIVATE_FLOW_LOGINCTL:-loginctl}
ARCH=${PRIVATE_FLOW_ARCH:-$(uname -m)}
CPUS=${PRIVATE_FLOW_CPUS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)}
BREW=${PRIVATE_FLOW_BREW:-brew}

while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY=1 ;;
    --force) FORCE=1 ;;
    --yes|-y) YES=1 ;;
    --port) PORT=$2; shift ;;
    --engine) ENGINE=$2; shift ;;
    --model) MODEL_KEY=$2; shift ;;
    -h|--help) sed -n '2,16p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $1 (see --help)" >&2; exit 2 ;;
  esac
  shift
done

say() { printf '  %s\n' "$*"; }
ok() { printf '  \033[32m✓\033[0m %s\n' "$*"; }
fail() { printf '  \033[31m✗\033[0m %s\n' "$*" >&2; exit 1; }
run() { if [ "$DRY" = 1 ]; then say "would run: $*"; else "$@"; fi; }
confirm() {  # confirm "question" -> 0 if yes
  [ "$YES" = 1 ] && return 0
  [ -t 0 ] || fail "$1 Re-run with --yes to allow this non-interactively."
  printf '  %s [Y/n] ' "$1"; read -r answer; case "$answer" in ""|y|Y|yes) return 0 ;; *) return 1 ;; esac
}

BRIDGE_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
SERVER="$BRIDGE_DIR/server.py"
DATA="${XDG_DATA_HOME:-$HOME/.local/share}/private-flow"
BIN_DIR="$HOME/.local/bin"
WRAPPER="$BIN_DIR/private-flow"

echo "Private Flow bridge setup"
[ "$DRY" = 1 ] && say "(dry run: nothing will be changed)"
case "$OS" in Darwin|Linux) ;; *) fail "Unsupported system: $OS. Run the bridge by hand (see README)." ;; esac

# ---- Python
PYTHON=$(command -v "${PRIVATE_FLOW_PYTHON:-python3}" || true)
[ -n "$PYTHON" ] || fail "Python 3 is required. On macOS: xcode-select --install"
"$PYTHON" -c 'import sys; sys.exit(sys.version_info < (3, 9))' || fail "Python 3.9+ is required (found $("$PYTHON" -V 2>&1))"
ok "$("$PYTHON" -V 2>&1)"

# ---- Tailscale
TAILSCALE=${PRIVATE_FLOW_TAILSCALE:-$(command -v tailscale || true)}
if [ -z "$TAILSCALE" ] && [ -x /Applications/Tailscale.app/Contents/MacOS/Tailscale ]; then TAILSCALE=/Applications/Tailscale.app/Contents/MacOS/Tailscale; fi
[ -n "$TAILSCALE" ] || fail "Tailscale is not installed. Install it on this computer and your phone and sign in to both: https://tailscale.com/download"
IP=$("$TAILSCALE" ip -4 2>/dev/null | head -n1 || true)
[ -n "$IP" ] || fail "Tailscale isn't connected. Open Tailscale and sign in (Linux: sudo tailscale up)."
"$PYTHON" -c 'import ipaddress,sys; sys.exit(ipaddress.ip_address(sys.argv[1]) not in ipaddress.ip_network("100.64.0.0/10"))' "$IP" \
  || fail "Unexpected Tailscale address: $IP"
ok "Tailscale: $IP"

# ---- Engine
if [ -z "$ENGINE" ]; then
  if command -v voxtype >/dev/null && [ -z "$MODEL_KEY" ]; then ENGINE=voxtype; else ENGINE=whisper.cpp; fi
fi
ENGINE_ARGS=()
case "$ENGINE" in
  voxtype)
    command -v voxtype >/dev/null || fail "voxtype is not installed. Use --engine whisper.cpp instead."
    ok "Engine: Voxtype $(voxtype --version 2>/dev/null | awk '{print $2}') with your existing settings (use --engine whisper.cpp to switch)"
    ENGINE_ARGS=(--engine voxtype)
    ENGINE_BIN_DIR=$(dirname "$(command -v voxtype)")
    ;;
  whisper.cpp|whisper)
    works() { [ -n "$1" ] && "$1" --help >/dev/null 2>&1; }  # catches broken installs (e.g. missing libwhisper)
    LOCAL_BUILD="$DATA/whisper.cpp/build/bin/whisper-cli"
    WHISPER_CLI=""
    for candidate in "$(command -v whisper-cli || true)" "$(command -v whisper-cpp || true)" "$LOCAL_BUILD"; do
      [ -n "$candidate" ] && [ -e "$candidate" ] || continue
      if works "$candidate"; then WHISPER_CLI=$candidate; break; fi
      say "Ignoring $candidate: it doesn't run (broken install?)"
    done
    if [ -z "$WHISPER_CLI" ]; then
      if [ "$OS" = Darwin ]; then
        command -v "$BREW" >/dev/null || fail "whisper.cpp is needed. Install Homebrew (https://brew.sh), then re-run this script."
        confirm "Install whisper.cpp with Homebrew (brew install whisper.cpp)?" || fail "whisper.cpp is required."
        run "$BREW" install whisper.cpp
        WHISPER_CLI=$(command -v whisper-cli || true)
        [ "$DRY" = 1 ] && WHISPER_CLI=${WHISPER_CLI:-/opt/homebrew/bin/whisper-cli}
        [ "$DRY" = 1 ] || works "$WHISPER_CLI" || fail "whisper.cpp installed but whisper-cli doesn't run. Try: brew reinstall whisper.cpp"
      else
        for tool in git cmake c++; do command -v $tool >/dev/null || fail "whisper.cpp isn't installed and building it needs $tool. Install git, cmake and a C++ compiler (or a whisper.cpp package), then re-run."; done
        confirm "Build whisper.cpp $WHISPER_TAG from source into $DATA/whisper.cpp? (a few minutes)" || fail "whisper.cpp is required."
        if [ "$DRY" = 1 ]; then say "would build whisper.cpp $WHISPER_TAG"; else
          rm -rf "$DATA/whisper.cpp.tmp"; mkdir -p "$DATA"
          git -c advice.detachedHead=false clone -q --depth 1 --branch "$WHISPER_TAG" https://github.com/ggml-org/whisper.cpp "$DATA/whisper.cpp.tmp" 2>&1 | grep -v "is not a commit" || true
          GPU_FLAGS=(); if command -v nvcc >/dev/null; then GPU_FLAGS=(-DGGML_CUDA=ON); say "NVIDIA CUDA found: building with GPU support"; fi
          cmake -S "$DATA/whisper.cpp.tmp" -B "$DATA/whisper.cpp.tmp/build" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DWHISPER_BUILD_TESTS=OFF "${GPU_FLAGS[@]}" >/dev/null
          cmake --build "$DATA/whisper.cpp.tmp/build" -j "$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)" --target whisper-cli >/dev/null
          rm -rf "$DATA/whisper.cpp"; mv "$DATA/whisper.cpp.tmp" "$DATA/whisper.cpp"
        fi
        WHISPER_CLI=$LOCAL_BUILD
        [ "$DRY" = 1 ] || works "$WHISPER_CLI" || fail "The whisper.cpp build didn't produce a working whisper-cli."
      fi
    fi
    ok "whisper.cpp: $WHISPER_CLI"
    # Model: recommend from hardware (CPU-only inference of large models is too slow for dictation)
    HAS_GPU=0
    if [ "${PRIVATE_FLOW_GPU:-}" = 1 ]; then HAS_GPU=1
    elif [ "$OS" = Darwin ] && [ "$ARCH" = arm64 ]; then HAS_GPU=1
    elif [ "$OS" = Linux ] && command -v nvidia-smi >/dev/null && nvidia-smi -L >/dev/null 2>&1 && command -v nvcc >/dev/null; then HAS_GPU=1
    fi
    if [ "$HAS_GPU" = 1 ]; then RECOMMENDED=large-v3-turbo; WHY="GPU acceleration available"
    elif [ "$CPUS" -ge 4 ]; then RECOMMENDED=small.en; WHY="no GPU, $CPUS CPU cores"
    else RECOMMENDED=base.en; WHY="no GPU, only $CPUS CPU core(s)"
    fi
    MODEL_PATH=""
    if [ -z "$MODEL_KEY" ]; then
      for f in ggml-large-v3-turbo.bin ggml-small.en.bin ggml-small.bin ggml-base.en.bin; do [ -f "$DATA/models/$f" ] && MODEL_PATH="$DATA/models/$f" && break; done
    fi
    if [ -z "$MODEL_PATH" ]; then
      if [ -z "$MODEL_KEY" ]; then
        MODEL_KEY=$RECOMMENDED
        if [ "$YES" != 1 ] && [ -t 0 ]; then
          say "Choose a speech model (recommended for this computer: $RECOMMENDED; $WHY):"
          say "  1) large-v3-turbo  most accurate, multilingual, 1.6 GB  (needs a GPU or Apple Silicon)"
          say "  2) small.en        good accuracy, English, 490 MB      (CPU-only servers, 4+ cores)"
          say "  3) small           like small.en, multilingual, 490 MB"
          say "  4) base.en         fastest, English, 150 MB            (1-2 core servers)"
          printf '  Model [%s]: ' "$RECOMMENDED"; read -r pick
          case "$pick" in 1) MODEL_KEY=large-v3-turbo ;; 2) MODEL_KEY=small.en ;; 3) MODEL_KEY=small ;; 4) MODEL_KEY=base.en ;; esac
        else
          say "Model: $RECOMMENDED ($WHY). Use --model to choose another."
        fi
      fi
      case "$MODEL_KEY" in large-v3-turbo|small.en|small|base.en) ;; *) fail "Unknown model: $MODEL_KEY (large-v3-turbo, small.en, small, base.en)" ;; esac
      if [ "$HAS_GPU" = 0 ] && [ "$MODEL_KEY" = large-v3-turbo ]; then say "Warning: without a GPU, large-v3-turbo takes several seconds per dictation."; fi
      if [ "$DRY" = 1 ]; then say "would download and verify model $MODEL_KEY"; MODEL_PATH="$DATA/models/ggml-$MODEL_KEY.bin"; else
        say "Downloading $MODEL_KEY (verified with SHA-256; safe to interrupt and re-run)…"
        MODEL_PATH=$(XDG_DATA_HOME="${XDG_DATA_HOME:-$HOME/.local/share}" "$PYTHON" "$SERVER" model download "$MODEL_KEY") || fail "Model download failed. Re-run to resume."
      fi
    fi
    ok "Model: $MODEL_PATH"
    ENGINE_ARGS=(--engine whisper.cpp --model "$MODEL_PATH" --whisper-cli "$WHISPER_CLI")
    ENGINE_BIN_DIR=$(dirname "$WHISPER_CLI")
    ;;
  *) fail "Unknown engine: $ENGINE (use whisper.cpp or voxtype)" ;;
esac

# ---- Wrapper command
if [ "$DRY" = 1 ]; then say "would write $WRAPPER"; else
  mkdir -p "$BIN_DIR"
  printf '#!/bin/sh\n# Private Flow bridge (installed by %s/install.sh)\nexec %s %s "$@"\n' "$BRIDGE_DIR" "$PYTHON" "$SERVER" > "$WRAPPER"
  chmod 755 "$WRAPPER"
fi
ok "Command: private-flow"
case ":$PATH:" in *":$BIN_DIR:"*) ;; *) say "Note: $BIN_DIR is not on your PATH. Add it, or run $WRAPPER directly." ;; esac

ARGS=("$PYTHON" "$SERVER" --bind "$IP" --port "$PORT" "${ENGINE_ARGS[@]}")
# Services don't get your shell's PATH; give them one that includes the engine and its helpers
# (e.g. Voxtype's configured post-processing command).
SERVICE_PATH=""
for d in "${ENGINE_BIN_DIR:-}" "$BIN_DIR" /opt/homebrew/bin /usr/local/bin /usr/bin /bin; do
  [ -n "$d" ] && [ -d "$d" ] || continue
  case ":$SERVICE_PATH:" in *":$d:"*) ;; *) SERVICE_PATH=${SERVICE_PATH:+$SERVICE_PATH:}$d ;; esac
done

# Refuse to clobber a hand-edited service file unless --force.
install_file() {  # install_file path content
  local path=$1 body=$2
  if [ -f "$path" ] && cmp -s "$path" <(printf '%s' "$body"); then return; fi  # unchanged: nothing to do
  if [ -f "$path" ] && [ "$FORCE" != 1 ]; then
    say "An existing service file differs from what this installer would write:"
    diff -u "$path" <(printf '%s' "$body") | sed 's/^/    /' || true
    fail "Left it unchanged. Re-run with --force to replace it (a .bak copy is kept)."
  fi
  if [ -L "$path" ]; then say "Note: $path is a symlink to $(readlink -f "$path"); the installer updates that file."; fi
  if [ "$DRY" = 1 ]; then say "would write $path"; return; fi
  mkdir -p "$(dirname "$path")"; [ -f "$path" ] && cp "$path" "$path.bak"
  printf '%s' "$body" > "$path"
}

# ---- Service
if [ "$OS" = Darwin ]; then
  LABEL=dev.privateflow.bridge
  PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
  LOG="$HOME/Library/Logs/private-flow-bridge.log"
  XML_ARGS=""; for a in "${ARGS[@]}"; do a=${a//&/&amp;}; a=${a//</&lt;}; a=${a//>/&gt;}; XML_ARGS+="    <string>$a</string>
"; done
  BODY="<?xml version=\"1.0\" encoding=\"UTF-8\"?>
<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">
<plist version=\"1.0\">
<dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key>
  <array>
$XML_ARGS  </array>
  <key>WorkingDirectory</key><string>$BRIDGE_DIR</string>
  <key>EnvironmentVariables</key><dict><key>PATH</key><string>$SERVICE_PATH</string></dict>
  <key>Umask</key><integer>63</integer>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
  <key>ThrottleInterval</key><integer>10</integer>
  <key>StandardOutPath</key><string>$LOG</string>
  <key>StandardErrorPath</key><string>$LOG</string>
</dict>
</plist>
"
  install_file "$PLIST" "$BODY"
  run "$LAUNCHCTL" bootout "gui/$(id -u)/$LABEL" 2>/dev/null || true
  run "$LAUNCHCTL" bootstrap "gui/$(id -u)" "$PLIST"
  LOGS_HINT="tail -n 30 $LOG"
else
  command -v "$SYSTEMCTL" >/dev/null || fail "systemd wasn't found. Run the bridge by hand instead: ${ARGS[*]}"
  UNIT="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user/private-flow-bridge.service"
  QUOTED=""; for a in "${ARGS[@]}"; do case "$a" in *[[:space:]]*) QUOTED+=" \"$a\"" ;; *) QUOTED+=" $a" ;; esac; done
  BODY="[Unit]
Description=Private Flow dictation bridge (local transcription over Tailscale)
After=network-online.target tailscaled.service
Wants=network-online.target

[Service]
WorkingDirectory=$BRIDGE_DIR
Environment=PATH=$SERVICE_PATH
ExecStart=${QUOTED# }
UMask=0077
Restart=on-failure
RestartSec=5

[Install]
WantedBy=default.target
"
  install_file "$UNIT" "$BODY"
  # Without lingering, systemd stops user services when the last session ends,
  # e.g. as soon as you disconnect SSH from a server. Keep the bridge running.
  if [ "$($LOGINCTL show-user "$(id -un)" -p Linger --value 2>/dev/null || true)" != yes ]; then
    if [ "$DRY" = 1 ]; then say "would run: $LOGINCTL enable-linger $(id -un)"
    elif "$LOGINCTL" enable-linger "$(id -un)" 2>/dev/null; then ok "Bridge keeps running after you log out (loginctl enable-linger)"
    else say "Warning: couldn't enable lingering, so the bridge stops when you log out. Run: sudo loginctl enable-linger $(id -un)"
    fi
  fi
  run "$SYSTEMCTL" --user daemon-reload
  run "$SYSTEMCTL" --user enable private-flow-bridge.service
  run "$SYSTEMCTL" --user restart private-flow-bridge.service
  LOGS_HINT="journalctl --user -u private-flow-bridge -n 30"
fi
ok "Background service running at http://$IP:$PORT"

# ---- Pair
if [ "$DRY" = 1 ]; then say "would run: private-flow pair"; exit 0; fi
for _ in $(seq 1 40); do grep -qs "$IP:$PORT" "$DATA/endpoint" && break; sleep 0.5; done
grep -qs "$IP:$PORT" "$DATA/endpoint" || fail "The service didn't start. Check: $LOGS_HINT"
echo
"$WRAPPER" pair
echo
say "Pair more phones later with: private-flow pair"
