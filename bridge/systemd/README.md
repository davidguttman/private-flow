# Optional warm Voxtype engine (Linux, systemd user services)

Voxtype 0.6.0's file command loads Whisper for each request. Its desktop daemon
cannot accept an arbitrary WAV. This optional worker uses the same version of
the [Voxtype library](https://github.com/peteonrails/voxtype/tree/v0.6.0),
including its VAD and local Whisper code, but never records, types or copies text.
Direct and Tailscale share **one additional model**. The first request starts
the worker; subsequent requests reuse its model, not previous dictations.
Allow memory for another copy of the weights and inference buffers.

Keep the normal Voxtype CLI installed. These examples assume its normal config
at `~/.config/voxtype/config.toml` and a working local Whisper model.
Merge the options into your existing sections (don't duplicate them):

```toml
[whisper]
on_demand_loading = false
initial_prompt = "Private Flow, Voxtype, Tailscale."

[vad]
enabled = true
backend = "energy"
```

For neural speech detection instead, install the Silero model with Voxtype's
`setup vad`, then set `backend = "whisper"` under `[vad]`. For a non-default
location, set `model` in that section to its absolute path. Test a spoken WAV
and a silent WAV with `voxtype transcribe FILE.wav` before enabling it. Restart
desktop Voxtype when idle for changes to apply there. Phone requests re-read
the file; a config change also invalidates the worker's cache.

## Install

From the repository root, with Rust/Cargo, CMake, clang/libclang, pkg-config
and ALSA development files installed:

```sh
(cd bridge/voxtype-worker && cargo build --release --locked)
install -Dm755 bridge/voxtype-worker/target/release/private-flow-voxtype \
  ~/.local/libexec/private-flow-voxtype
install -Dm644 -t ~/.config/systemd/user bridge/systemd/private-flow-voxtype.{socket,service}
systemctl --user daemon-reload
systemctl --user enable --now private-flow-voxtype.socket
```

The default build is CPU-only. For a ROCm build, replace the cargo command
inside `bridge/voxtype-worker` with the following (adjust the architecture and
ROCm location for your GPU):

```sh
WHISPER_DONT_GENERATE_BINDINGS=1 HIP_PATH=/opt/rocm \
AMDGPU_TARGETS=gfx1151 CMAKE_PREFIX_PATH=/opt/rocm ROCM_PATH=/opt/rocm \
LIBRARY_PATH=/opt/rocm/lib cargo build --release --locked --features gpu-hipblas
```

Opt in only for bridges running `--engine voxtype` (or auto-selecting Voxtype).
For a foreground run, set
`PRIVATE_FLOW_VOXTYPE_SOCKET="$XDG_RUNTIME_DIR/private-flow-voxtype.sock"`
in that command's environment. For an existing user service, e.g. Direct:

```sh
install -Dm644 bridge/systemd/voxtype-worker.conf \
  ~/.config/systemd/user/private-flow-direct.service.d/voxtype-worker.conf
systemctl --user daemon-reload
systemctl --user restart private-flow-direct.service
```

For Tailscale repeat with `private-flow-bridge.service`. If using a non-default
config path, change the service's config argument too. Check
`systemctl --user status private-flow-voxtype.service` after speaking.
The service is socket-activated, not separately enabled. After replacing
its binary restart the worker service if active.

An active service alone doesn't prove that inference succeeded. From the repo
root, run this against a non-sensitive 16 kHz mono PCM16 spoken sample. This
disables CLI fallback for the test only; both requests must return text.

```sh
PRIVATE_FLOW_VOXTYPE_SOCKET="$XDG_RUNTIME_DIR/private-flow-voxtype.sock" \
PYTHONPATH=bridge python3 - /path/to/speech.wav <<'PY'
from engines import VoxtypeEngine
import sys, tempfile, time
engine = VoxtypeEngine()
engine.binary = '/bin/false'
for _ in range(2):
    with tempfile.TemporaryDirectory() as scratch:
        start = time.monotonic()
        if not engine.transcribe(sys.argv[1], scratch):
            raise SystemExit("No speech detected")
        print(f"Worker returned text in {time.monotonic() - start:.3f}s")
PY
```

## Early transcripts

With this worker and `[vad]` enabled, the bridge transcribes a live recording each time the
speaker pauses. On Done it asks the worker whether the audio after that pause contains any
speech, using a more sensitive version of your VAD settings. Only a clear "no" uses the early
transcript. Anything else, including VAD being off, transcribes the complete recording. The
neural `whisper` VAD backend is recommended. Rebuild and reinstall the worker when updating:
an older worker can't answer the question, so it does the early work without any benefit.

## Privacy, fallback, and rollback

The socket is per user, not TCP. Each request sends the validated config's
SHA-256 digest and 16 kHz mono PCM16, not a filename, settings or a command.
The worker checks its own config against the digest, runs local Whisper only,
and processes one recording at a time. The bridge still applies configured
text transformations once; no-speech results bypass them and return empty text.
Keep post-processing commands local. A missing worker, differing config,
an explicit `VOXTYPE_MODEL` environment override, GPU isolation, on-demand
loading, or another local engine uses the normal CLI. Restart the worker after
switching away from resident mode to release the cached model. A worker
timeout fails the request rather than submitting it twice.

To disable, remove only the worker drop-ins you installed (or unset the socket
variable), reload systemd, restart those bridges, then disable the socket with
`systemctl --user disable --now private-flow-voxtype.socket`. The service
requires the socket and stops with it. No phone update or pairing change is
needed.
