# Private Flow

Android floating-bubble dictation, transcribed by Whisper on your own computer (macOS or Linux), never in the cloud.

[Download the latest APK](https://github.com/davidguttman/private-flow/releases/latest) for Android 13+.
**Update the regular Private Flow app in place.** Do not uninstall it: existing Tailscale
pairings and preferences stay active. New users can start with Direct without installing a VPN.

## Direct

Download the source from the same release and extract it on your Mac or Linux computer.
You'll need Python 3.9+ (3.11+ for Voxtype) and Node 22+ with npm to set up the pinned
Bare runtime. No Tailscale account, port forwarding or separate Android app is needed.

- Already have Voxtype or a working Private Flow speech engine? Run `./pear/start.sh` in this checkout.
- New Mac: install whisper.cpp with `brew install whisper-cpp`. On Linux install a
  [whisper.cpp](https://github.com/ggml-org/whisper.cpp) build providing `whisper-cli`.
  Then download a local English model and start the bridge:

```sh
python3 bridge/server.py model download base.en
./pear/start.sh --engine whisper.cpp
```

Leave the terminal open. In Private Flow choose **Scan QR code**, scan the terminal,
compare the short fingerprint and tap **Pair**. Use `--light-terminal` for a light terminal.
The code is private, single-use and expires in 15 minutes. Grant the app permissions,
tap **Try it**, tap the text box, tap the bubble, speak and tap ✓.
Ctrl+C stops the bridge. Restarting creates a new QR but keeps paired phones.
To pair another phone while the bridge is running, use `./pear/start.sh pair` in a
second terminal. For a service manager use `./pear/start.sh --service` instead of
the interactive launch; it runs in the foreground without issuing or logging a code.
Run the pairing command under the same user with the same state directory.

### Switching connections

Already paired? Choose **Your computer → Pair again** and scan the new code.
The app saves one Direct and one [Tailscale](#tailscale) connection. Pairing selects
the new connection and replaces only the saved connection of the same type. Use
the switch under **Your computer** to go back without scanning again. No recording
is automatically retried on another connection.

If you tested the separate **Private Flow Direct** APK, turn off its accessibility
service, turn **Private Flow** back on and pair Direct once in the regular app.
Android keeps the two apps' credentials separate. After checking dictation you
can remove the preview app.

### How Direct works

Direct uses [HyperDHT](https://docs.pears.com/p2p/how-to/connect-to-peers/) and an
end-to-end encrypted Noise stream from the installed app to the computer's pinned key.
Both devices must be online. The public DHT assists discovery; peers and network
infrastructure can observe addresses and traffic timing, not plaintext audio. The bridge
checks the peer identity derived from the 128-bit pairing secret or device credential
before forwarding a request to its own loopback-only Python service. The service still
verifies the one-time code or bearer token. Neither pairing data nor audio goes to the
download site. No automatic HTTP downgrade, cloud transcription or relay fallback:
some carrier networks and firewalls block direct UDP connections. Use the optional
Tailscale setup there.

On the same network, a desktop firewall may drop the phone’s initial LAN packet.
After an authorized handshake, the desktop can also initiate the encrypted stream.
It tries one local HyperDHT ping (UDP 49737, one hop) only for a single matching
private subnet candidate behind the same public IP. The normal connection attempt
continues if there’s no answer. No new firewall rules or Android update are needed.
To check connectivity without sending audio, tap **Check again** under **Your computer**.

For troubleshooting, create an empty `trace-connections` file in the Direct state
directory to print connection stages and network categories to stderr. Remove the
file to stop tracing. It does not log addresses, credentials, audio or transcripts.
The LAN shortcut uses internals of the pinned HyperDHT version. After upgrades,
run `cd pear && npm test && node_modules/.bin/bare test/live-lan.js` to verify
the desktop-first route with disposable peers and public discovery.

Keep `~/.local/share/private-flow-direct/` (or the equivalent under XDG_DATA_HOME)
private. It holds the desktop seed and hashed device tokens, separate from Tailscale.
To revoke all Direct phones, stop Direct, remove only its `devices.json` and restart.
Direct includes [third-party notices](third_party/direct/NOTICE.txt).

## What this version does

- Keeps your existing keyboard.
- Shows a draggable lavender bubble beside eligible focused text fields. Remembers the side and relative vertical position after a completed drag, including across service/process restarts; clamps to the current display. First use defaults to the right side, halfway down the screen.
- Shrinks to an animated small dot after 5 seconds idle; tap or hold starts dictation directly. Shrinking pauses while interacting, recording, or transcribing. The dot keeps a stable touch target of at least 48 dp; opacity changes only the artwork, never the input window.
- Saves bubble size (70%, 85%, 100%, 115%), opacity (20–100%), and idle-shrink preference immediately, with a live preview.
- Tap to record, then ✓ to finish; hold to record and release to finish; X cancels.
- Shows a live microphone waveform and an Android recording notification.
- Replaces Done with a spinner and “Transcribing” immediately after submission; only Cancel remains active until the result arrives.
- Sends 16-kHz mono PCM over an encrypted Direct or Tailscale connection while you speak, so little is left to upload when you tap Done. If the live connection fails, or the bridge is older than 0.12, it sends the whole recording after Done instead. Update both the app and the bridge, then restart the bridge, to get the faster path. Live audio is compressed with Opus (24 kbps, about a tenth of PCM) when the computer has libopus (`brew install opus`, `apt install libopus0`); otherwise it stays uncompressed.
- With the optional [warm Voxtype engine](bridge/systemd/README.md), transcribes everything so far whenever you pause. If a sensitive speech check hears nothing after that pause, the transcript is ready almost as soon as you tap Done. Otherwise the whole recording is transcribed as usual; pieces are never stitched together.
- Transcribes with [whisper.cpp](https://github.com/ggml-org/whisper.cpp) and a Whisper model on your computer. If the computer already uses Voxtype for desktop dictation, the bridge can use that instead, with the host’s existing Voxtype configuration: model, language, local engine, spoken punctuation, word replacements, and configured post-processing command. No separate phone profile is created.
- Removes pause ellipses (`...` / `…`) locally after transcription, without rewriting words or changing ordinary sentence punctuation and paragraph breaks.
- Inserts through Android’s accessibility editing connection at the original selection, preserving actual surrounding text. Placeholder strings exposed as accessibility text are never copied into the editor. Your existing keyboard remains selected; native paste is the fallback when an editing connection is unavailable.
- Every nonblank insertion ends with an ASCII space, with the cursor after it—even before existing whitespace or punctuation. Mid-sentence, only the transcript's first letter is lowercased (including names, acronyms, and “I”); field/paragraph starts and positions after `. ! ?` retain the original case. Punctuation and existing editor contents are preserved. Context is read locally from the real editing connection; unavailable context preserves case, still adding the space. Blank transcripts do nothing.
- If the field, selection, or existing content changes, copies the transcript instead of inserting into an unexpected destination.
- Hides in password, number, date/time, and phone-number fields.
- First-run setup wizard; pairs by scanning a QR code from `./pear/start.sh` or `private-flow pair` (or typing the address and code). Single-use, 15-minute pairing codes and hashed per-device bearer credentials.
- No cloud fallback, analytics, transcript history, or audio persistence after the request completes.

This is an independent implementation, not a patched Wispr APK. The bubble's colors, shapes, and controls use Wispr's official Android demonstration as a visual reference. Complete screen-by-screen or pixel-perfect parity is **not verified**. Local rewriting/polishing, banking-app exclusions, streaming text, and all manufacturer-specific background recovery are not implemented.

## Choose a microphone

Open **Private Flow → Microphone** to add microphones in preference order, then move them up/down or remove them. The first available, usable microphone wins; Android Automatic is always the final fallback (an empty list means Automatic). Disconnected preferences stay remembered. A previous explicit choice migrates to the first preference. If a route fails or disconnects, the app keeps earlier audio and tries the next option without upgrading again during that dictation. Settings and the recording notification distinguish the preference being tried from the actual microphone in use. Grant Nearby devices permission to use Bluetooth preferences; denial skips them rather than blocking dictation. Android does not offer every connected headset: if earbuds are missing while the car is active, select the earbuds in Android Bluetooth settings or disconnect the car, then retry. See [routing notes](docs/microphone-routing.md) for transition gaps, device identity limits, and Bluetooth input/output coupling.

## Build

Requires JDK 21, Android SDK platform 36, build tools 35, NDK 28.2.13676358 and Node 22+ with npm. The Gradle wrapper supplies Gradle 8.13. Set `ANDROID_HOME` to your SDK directory or add `sdk.dir=/path/to/Android/sdk` in an untracked `local.properties`.

```
(cd pear && npm ci --ignore-scripts)
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

The sideloadable APK is at `app/build/outputs/apk/debug/app-debug.apk`. Run `npm --prefix pear test`
for offline protocol tests. To test real discovery, pairing, health, speech and code replay
with two Bare peers on one computer, use `uv run --no-project python scripts/verify_direct.py
/path/to/non-sensitive-speech.wav` (16 kHz mono PCM16). This test contacts the public DHT
and uses a temporary identity. It is not an Android or carrier-network test.

## Tailscale

This is the optional VPN-based setup. Skip it if using [Direct](#direct).

Private Flow transcribes on a computer you control: a Mac (Apple Silicon recommended), a Linux desktop, or a Linux server/VPS (see [Running on a VPS](#running-on-a-vps)). You need:

- **Tailscale** signed in on both the computer and the phone, on the same tailnet (<https://tailscale.com/download>).
- **Python 3.9+**. macOS already has it once the Command Line Tools are installed (`xcode-select --install`).
- On macOS, **Homebrew** (<https://brew.sh>), so the installer can add whisper.cpp.

Then, from this repository:

```
./bridge/install.sh
```

The installer:

1. Checks Python and Tailscale.
2. Installs **whisper.cpp** if needed: `brew install whisper.cpp` on macOS (GPU via Metal), or a pinned source build on Linux (needs git, cmake and a C++ compiler; CUDA is enabled automatically when `nvcc` is present). An existing working `whisper-cli` is reused, and broken ones are skipped.
3. Downloads a Whisper model into `~/.local/share/private-flow/models`, verifies its SHA-256 and can resume an interrupted download. It recommends one for the hardware: `large-v3-turbo` (most accurate, multilingual, 1.6 GB) with Apple Silicon or an NVIDIA GPU; `small.en` (490 MB) on CPU-only machines with 4+ cores; `base.en` (150 MB) on 1–2 cores. `small` is the multilingual version of `small.en`.
4. Installs a `private-flow` command in `~/.local/bin` and a background service bound only to the computer's Tailscale address: launchd on macOS (logs in `~/Library/Logs/private-flow-bridge.log`), a systemd user service on Linux. On Linux it enables lingering (`loginctl enable-linger`) so the service keeps running after you log out or disconnect SSH; if that isn't permitted it prints the `sudo` command to run.
5. Shows a pairing QR code.

Options: `--dry-run` prints the plan without changing anything; `--model NAME`; `--port N` (default 8767); `--yes` skips confirmation prompts. If a hand-edited service file already exists, it is left untouched unless you pass `--force` (a `.bak` copy is kept). `private-flow model list` / `private-flow model download NAME` manage models later; re-run the installer with `--model NAME --force` to switch.

### Running on a VPS

A small Linux server works and is always on, unlike a laptop that sleeps. It has no GPU, though, so model choice matters. Measured with whisper.cpp on a 3.4-second sentence, limited to 2 and 4 cores of a fast desktop CPU (VPS cores are usually slower, so expect longer times):

- `base.en`: about 0.7 s on 2 or 4 cores
- `small.en`: 2.1 s on 2 cores, 1.2 s on 4
- `large-v3-turbo`: 10.8 s on 2 cores, 5.8 s on 4. Too slow for dictation without a GPU

Whisper processes audio in 30-second windows, so short dictations cost about the same as longer ones. For a 4-core VPS, `small.en` is the sweet spot. The setup is the same as anywhere else: install Tailscale on the server and sign in, clone this repository, run `./bridge/install.sh` (it builds whisper.cpp and picks the model), then scan the QR code from the SSH session. Keep the bridge behind Tailscale; don't expose it to the public internet.

The quantized `large-v3-turbo-q5_0` model is deliberately not offered: on CPU it was slower than full precision (10 s vs 5.8 s on 4 cores).

**Already use Voxtype?** If `voxtype` is installed, the installer uses it by default so phone dictation matches your desktop settings (model, replacements, post-processing). Pass `--engine whisper.cpp` to use whisper.cpp instead.

### Pair a phone over Tailscale

1. Install the APK and open Private Flow. The setup wizard opens on first launch.
2. On the computer, run `private-flow pair`. It prints a QR code plus the address and code in text.
3. In the app tap **Scan QR code** (Google Play services provides the scanner, so the app never asks for camera permission). No scanner? Tap **Enter code manually**.
4. Grant the three permissions the wizard walks through, then try a dictation.

Pairing codes are single-use and expire after 15 minutes. Run `private-flow pair` again any time for a new one; it doesn't restart the bridge or affect phones that are already paired. Scanning the QR with the phone's own camera app also works: it opens Private Flow, which asks you to confirm the computer before pairing. A pairing link never pairs on its own. `private-flow pair --light-terminal` inverts the QR for light terminal themes; `--no-qr` prints text only.

Android may require **Allow restricted settings** from the app-info menu before enabling accessibility for a sideloaded APK.

## Run the Tailscale bridge by hand

Requires Python 3.9+ (3.11+ for the Voxtype engine) and no Python packages. QR codes use the vendored, MIT-licensed `bridge/qrcodegen.py`.

```
python3 bridge/server.py --bind YOUR_TAILSCALE_IP --engine whisper.cpp --model ~/.local/share/private-flow/models/ggml-small.en.bin
python3 bridge/server.py pair        # in another terminal, to pair a phone
python3 bridge/server.py model download base.en   # fetch + verify a model
```

`--engine auto` (the default) uses Voxtype when it is installed and no `--model` is given, otherwise whisper.cpp. whisper.cpp options: `--model PATH` (default: the first model in `~/.local/share/private-flow/models`), `--whisper-cli PATH` (default: found on `PATH`), `--language CODE` (default `auto`, or `en` for `.en` models). Each recording runs `whisper-cli` once (a persistent `whisper-server` was measured and only saved about 0.5 s per request). Segment lines are joined and non-speech tags such as `[BLANK_AUDIO]` are dropped.

### Voxtype engine

For faster repeated phone dictation on Linux, see the [optional resident Voxtype worker](bridge/systemd/). Direct and Tailscale can share one warm Whisper model. With voice activity detection enabled, a recording Voxtype identifies as silence returns empty text instead of an error, even without the worker.

By default the bridge reads `$XDG_CONFIG_HOME/voxtype/config.toml` (normally `~/.config/voxtype/config.toml`) on every request. Changes to that normal configuration apply to the next phone dictation. `--config /path/to/config.toml` is only an explicit override. The old bridge-only config is now a test fixture, not an application default.

Because Voxtype 0.6.0’s file command skips its daemon text stage, the bridge applies the configured spoken punctuation, explicit replacement dictionary, and `output.post_process` command before the requested pause-ellipsis cleanup. Desktop typing, clipboard delivery, hotkeys, and pre/post-output hooks are not run on the computer; text is returned to the phone. Configured post-processing commands run as configured, so keep those commands local for private processing. Remote transcription backends are rejected rather than silently sending phone audio elsewhere.

The bridge only accepts loopback or Tailscale CGNAT bind addresses. Do not expose this HTTP endpoint via public forwarding: transport encryption for this HTTP setup is provided by Tailscale. The Android app rejects ordinary unencrypted public/LAN endpoints and does not follow redirects. HTTP is allowed only for literal Tailscale CGNAT IPv4 addresses (`100.64.0.0/10`) and the local verification endpoints `127.0.0.1`, `localhost`, and `10.0.2.2`; DNS names require HTTPS. The same rule applies to addresses inside scanned QR codes and pairing links.

Pairing state lives in `~/.local/share/private-flow/` (mode 0700): `pairing.json` (current single-use code and expiry), `endpoint` (written at startup so `pair` knows the address), and `devices.json` (hashed device credentials). To invalidate all paired devices, remove `devices.json` while the bridge is not running, then relaunch it.

## Privacy boundary

Only captured audio goes to the bridge; existing editor text stays on Android. Audio is sent while you speak. If you cancel, the bridge has already received part of the recording; it keeps that only in memory and discards it. With early transcripts, that part may already have been transcribed on your computer; the text is discarded too, and never logged or sent to the phone. The bridge logs durations (audio length, upload and transcription time), never audio, text, addresses or device identity. The bridge processes audio in a private temporary directory (RAM-backed `/dev/shm` on Linux; the per-user temporary folder on macOS) and removes it after completion, timeout, or failure. Cancellation prevents insertion but an already-uploaded request may finish on the computer before its temporary files are removed. The receiving app controls text after insertion; native paste / clipboard fallback follows Android clipboard handling. Tailscale may relay encrypted packets; no external service receives plaintext audio through this implementation.

## Verification

`python3 -m unittest test_pairing` (run inside `bridge/`) covers QR pairing: code rotation by `pair` without a restart, single use, expiry, case-insensitive entry, private file modes, link format, and that the terminal QR (dark and light variants) decodes back to the exact link (needs `zbarimg`; skipped otherwise). `PairingLinkTest` covers the Android side of the link format and its endpoint safety rules.

Run the insertion-formatting, endpoint-validation, and bubble-position preference JVM tests (no emulator required) and portable-script prerequisite tests with:

```
./gradlew :app:testDebugUnitTest
uv run python -m unittest discover -s scripts -v
```

The Android UI scripts discover `adb` from `ANDROID_HOME`, then `ANDROID_SDK_ROOT`, then `PATH`. Set `ANDROID_SERIAL` to select the test emulator (default `emulator-5556`). They expect an already-running API-35 Pixel-7-sized emulator, installed debug APK, microphone/notification/overlay/accessibility permissions, and the normal keyboard enabled. Touch and insertion scripts expect the app's saved connection to point to `http://127.0.0.1:8768` with a test token; their local transcript fixtures do not authenticate. Use a disposable test emulator, not a personal device: these scripts change accessibility settings, install APKs, edit fields, and save ignored local evidence.

For placeholder regression, set `PRIVATE_FLOW_BASELINE_APK` to an existing **0.2.1 debug APK** signed with the same key as the current debug APK. The script fails before starting its fixture if this prerequisite is missing. Build the current app and editor fixture with `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest`, and install the fixture APK from `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` before running. The baseline is an explicitly supplied local artifact, not downloaded or bundled. The touch/appearance scripts additionally require Pillow (for example, `uv run --with pillow python scripts/verify_touch_regression.py`).

`./gradlew :app:assembleDebugAndroidTest` builds a separate editor-fixture APK, never bundled into the shipped app. `scripts/verify_placeholder_insertion.py` first reproduces the old unmarked-Message-placeholder append using 0.2.1, then verifies empty fields, unmarked hints with/without hint metadata, actual typed Message, middle insertion, and selected-text replacement against the current APK. It uses real Android editing/microphone capture with a loopback transcript fixture and checks that the normal keyboard remains unchanged.

`uv run python scripts/verify_insertion_formatting.py` checks exact text **and cursor** using the current editor fixture APK, real microphone WAV capture, and a loopback text-response fixture (no Voxtype inference or baseline APK). It covers sequential dictations, keyboard input immediately afterward, sentence/paragraph starts, intentionally lowercased names/acronyms/“I”, selection replacement, insertion before whitespace/punctuation, unmarked hints, blank transcripts, and unavailable/short context. Use the already-running disposable emulator and saved loopback connection described above; install both current APKs first. Results are saved under ignored `evidence/insertion-formatting/`. Cursor observation and unavailable-context simulation exist only in the separate androidTest APK, not the shipped app.

`python -m unittest discover -s bridge -v` checks the whisper.cpp engine (output cleanup, model/binary discovery, engine selection, resumable SHA-256-verified model downloads, and with `PRIVATE_FLOW_WHISPER_CLI`, `PRIVATE_FLOW_WHISPER_MODEL` and `PRIVATE_FLOW_TEST_WAV` set, a real HTTP → whisper.cpp transcription), plus authentication, code reuse rejection, hashed credential storage, malformed WAV rejection, inherited config / live config changes / text processing, private temporary-config cleanup, remote-backend rejection, and pause formatting. Set `PRIVATE_FLOW_TEST_WAV` to a spoken WAV fixture for real Voxtype integration; `PRIVATE_FLOW_EXPECTED_TEXT` sets its expected phrase.

`uv run python scripts/verify_bubble_position.py` checks first-run placement, real drags to both sides, saved preference wiring, accessibility-service rebinds, app process restarts, idle touch-window stability, and off-screen position clamping. It requires the debug app and editor-fixture APKs above, refuses non-emulator devices, and restores the original position keys and accessibility service settings on exit without replacing unrelated preferences. It does not record audio or need a bridge. Run the existing touch regression separately for recording/tap/shrink coverage.

`scripts/verify_touch_regression.py` (also available through `scripts/verify_appearance.py`) exercises actual bubble/dot taps across opacity and size settings, stable minimum hit targets, and Done-to-progress behavior against a deliberately delayed local HTTP fixture. It checks that repeated Done-area presses submit only once and that the returned text is inserted. This fixture tests Android interactions, not Voxtype inference.

`scripts/verify_emulator.py` additionally exercises actual Android pairing, overlay controls, foreground microphone capture, emulator microphone injection, Voxtype transcription, and field insertion. It requires `PRIVATE_FLOW_TEST_WAV`, working local Voxtype, `grpcio` and `protobuf`, and Python bindings generated from the installed Android emulator's gRPC protos (`emulator_controller_pb2.py`, `emulator_controller_pb2_grpc.py`, and their imports). Put the bindings on `PYTHONPATH` or set `PRIVATE_FLOW_EMULATOR_PROTO_DIR` to their directory. Set `PRIVATE_FLOW_EMULATOR_GRPC` if the local authenticated gRPC endpoint differs from `localhost:8556`. Set `PRIVATE_FLOW_EMULATOR_INI` to that emulator's running `pid*.ini` token file; otherwise the script requires exactly one such file under `$XDG_RUNTIME_DIR/avd/running` (Linux fallback: `/run/user/<current uid>/avd/running`). These settings must all identify the same emulator. The token is read locally, never committed. These prerequisites and the spoken fixture are local test infrastructure, not APK runtime dependencies.

## UI reference

https://wisprflow.ai/android

https://docs.wisprflow.ai/articles/5906198129-starting-your-first-dictation-on-android

`references/contact-sheet.jpg` is extracted from Wispr's publicly hosted Android demonstration for local visual comparison, not bundled into the APK.

## License

Private Flow's own code, including the Android app and the transcription bridge, is licensed under the [GNU Affero General Public License, version 3 only](LICENSE) (`AGPL-3.0-only`). The Android app has a [limited exception for Google's QR scanner](app/SCANNER-EXCEPTION.md).

Third-party components retain their own licenses, including [Inter](third_party/fonts/Inter-OFL.txt) and [Literata](third_party/fonts/Literata-OFL.txt) (SIL OFL 1.1), [Nayuki's QR code generator](bridge/qrcodegen.py) (MIT), and the [Gradle wrapper](gradlew) (Apache 2.0).
