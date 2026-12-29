#!/usr/bin/env python3
"""Private, bounded Voxtype HTTP bridge. Bind only loopback or a Tailscale IP."""
import argparse
import hashlib
import hmac
import io
import ipaddress
import json
import os
import re
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from voxtype_settings import SettingsError
from engines import EngineError, make_engine
from live import LiveRecording, opus_library

MAX_PCM = 16000 * 2 * 300
MAX_AUDIO = MAX_PCM + 4096

# Mechanical formatting only: remove pause ellipses, never rewrite words or
# infer sentence boundaries. Preserve line breaks and punctuation outside them.
_PAUSE_ELLIPSES = re.compile(r"[ \t]*(?:\.{3,}|…)(?:[ \t]*(?:\.{3,}|…))*[ \t]*")

def clean_pause_ellipses(text):
    def replacement(match):
        left = text[match.start()-1] if match.start() else ""
        right = text[match.end()] if match.end() < len(text) else ""
        if not left or not right or left in "\r\n([{“" or right in "\r\n,.;:!?)]}”":
            return ""
        return " "
    return _PAUSE_ELLIPSES.sub(replacement, text)

PAIRING_SECONDS = 900

def write_private(path, text):
    temporary = path.with_name(path.name + '.tmp')
    temporary.write_text(text)
    os.chmod(temporary, 0o600)
    temporary.replace(path)

def new_pairing_code(state_dir, *, nbytes=4):
    """Issue a fresh single-use code, replacing any previous one. Shared through the
    state directory so `server.py pair` can rotate it without restarting the bridge."""
    state_dir = Path(state_dir)
    state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
    code = secrets.token_hex(nbytes)
    write_private(state_dir / 'pairing.json', json.dumps({'code': code, 'expires': time.time() + PAIRING_SECONDS}))
    (state_dir / 'pairing-code').unlink(missing_ok=True)  # pre-0.6 location
    return code

def read_pairing_code(state_dir):
    try:
        data = json.loads((Path(state_dir) / 'pairing.json').read_text())
        if isinstance(data.get('code'), str) and float(data.get('expires', 0)) > time.time():
            return data['code']
    except (OSError, ValueError, TypeError, AttributeError):
        pass
    return None

def clear_pairing_code(state_dir):
    (Path(state_dir) / 'pairing.json').unlink(missing_ok=True)

def pairing_link(endpoint, code):
    return 'privateflow://pair?' + urllib.parse.urlencode({'url': endpoint, 'code': code})

def render_qr(text, light_terminal=False):
    """Terminal QR using half-block characters (two modules per character row)."""
    from qrcodegen import QrCode
    qr = QrCode.encode_text(text, QrCode.Ecc.MEDIUM)
    border = 2
    size = qr.get_size()
    dark = lambda x, y: 0 <= x < size and 0 <= y < size and qr.get_module(x, y)
    lines = []
    for y in range(-border, size + border, 2):
        row = ''
        for x in range(-border, size + border):
            top, bottom = dark(x, y) != light_terminal, dark(x, y + 1) != light_terminal
            # Light-on-dark terminals are the norm; draw light modules so scanners see dark-on-light.
            row += {(False, False): '\u2588', (True, False): '\u2584', (False, True): '\u2580', (True, True): ' '}[(top, bottom)]
        lines.append(row)
    return '\n'.join(lines)

def pair_command(argv):
    parser = argparse.ArgumentParser(prog='server.py pair', description='Show a QR code to pair a phone with the running bridge.')
    parser.add_argument('--state-dir', default=str(Path(os.environ.get('XDG_DATA_HOME') or Path.home()/'.local'/'share')/'private-flow'))
    parser.add_argument('--no-qr', action='store_true', help='Print only the address and code')
    parser.add_argument('--light-terminal', action='store_true', help='Use if your terminal has a light background')
    args = parser.parse_args(argv)
    state_dir = Path(args.state_dir)
    try:
        endpoint = (state_dir / 'endpoint').read_text().strip()
    except OSError:
        parser.exit(1, 'The bridge has not started yet. Start it first (see README), then run this again.\n')
    code = new_pairing_code(state_dir)
    if not args.no_qr:
        print(render_qr(pairing_link(endpoint, code), args.light_terminal))
        print()
    print('Open Private Flow on your phone and tap "Scan QR code".')
    print(f'Or enter it by hand:  address {endpoint}   code {code}')
    print('Single use, expires in 15 minutes. Run this again for a new code.')

class BridgeServer(ThreadingHTTPServer):
    daemon_threads = True
    def __init__(self, address, state_dir, config=None, engine=None, *, direct=False, issue_code=True):
        self.state_dir = Path(state_dir)
        self.state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        os.chmod(self.state_dir, 0o700)
        self.tokens_file = self.state_dir / 'devices.json'
        self.tokens = json.loads(self.tokens_file.read_text()) if self.tokens_file.exists() else []
        if direct and not issue_code:
            clear_pairing_code(self.state_dir)
            self.pair_code = ''
        else:
            self.pair_code = new_pairing_code(self.state_dir, nbytes=16 if direct else 4)
        self.pair_attempts = {}
        self.lock = threading.Lock()
        self.transcription = threading.BoundedSemaphore(1)
        self.engine = engine or make_engine('auto', config)
        super().__init__(address, Handler)
        self.endpoint = f'http://{address[0]}:{self.server_port}'
        if direct:
            # The Direct supervisor advertises only its public key, never this internal port.
            return
        write_private(self.state_dir / 'endpoint', self.endpoint)
        print(f'Private Flow bridge: {self.endpoint}', flush=True)
        print(f'Transcription: {self.engine.describe()}', flush=True)
        print(f'Pairing code (15 minutes, single use): {self.pair_code}', flush=True)
        command = 'private-flow pair' if shutil.which('private-flow') else f'{sys.executable} {Path(__file__).resolve()} pair'
        print(f'To pair a phone with a QR code, run: {command}', flush=True)

    def authorize(self, token):
        digest = hashlib.sha256(token.encode()).hexdigest()
        with self.lock:
            return any(hmac.compare_digest(digest, value) for value in self.tokens)

class Handler(BaseHTTPRequestHandler):
    server: BridgeServer
    def log_message(self, *args):
        pass  # Do not log transcripts, credentials, or request paths.

    def setup(self):
        super().setup()
        self.connection.settimeout(20)

    def reply(self, status, payload):
        data = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(data)))
        self.send_header('Cache-Control', 'no-store')
        self.send_header('Connection', 'close')
        self.close_connection = True
        try:
            self.end_headers()
            self.wfile.write(data)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def authorized(self):
        value = self.headers.get('Authorization', '')
        return value.startswith('Bearer ') and self.server.authorize(value[7:])

    def body(self, limit):
        if self.headers.get('Transfer-Encoding'):
            raise ValueError('Chunked uploads are not supported')
        try:
            size = int(self.headers.get('Content-Length', '-1'))
        except ValueError:
            raise ValueError('Content-Length is required')
        if not 0 < size <= limit:
            raise ValueError('Invalid or oversized upload')
        result = self.rfile.read(size)
        if len(result) != size:
            raise ValueError('Incomplete upload')
        return result

    def chunked_body(self, limit, feed):
        """A chunked upload sent while the user is still talking. Only the final empty chunk makes it
        a recording: a cancelled or dropped one ends early and is discarded."""
        if self.headers.get('Transfer-Encoding', '').strip().lower() != 'chunked':
            raise ValueError('Send a chunked recording')
        total = 0
        while True:
            line = self.rfile.readline(20)
            if not re.fullmatch(rb'[0-9a-fA-F]{1,8}\r?\n', line):
                raise ValueError('Incomplete upload')
            size = int(line, 16)
            if size > limit - total:
                raise ValueError('Invalid or oversized upload')
            chunk = self.rfile.read(size)
            if len(chunk) != size or self.rfile.readline(3) not in (b'\r\n', b'\n'):
                raise ValueError('Incomplete upload')
            if not size:
                return
            total += size
            feed(chunk)

    def do_GET(self):
        if self.path != '/health':
            return self.reply(404, {'error': 'Not found'})
        if not self.authorized():
            return self.reply(401, {'error': 'Pair this device first'})
        self.reply(200, {'status': 'ok', 'engine': self.server.engine.name, 'processing': 'local', 'opus': bool(opus_library())})

    def do_POST(self):
        if self.path == '/pair':
            return self.pair()
        if self.path not in ('/transcribe', '/transcribe-stream'):
            return self.reply(404, {'error': 'Not found'})
        if not self.authorized():
            return self.reply(401, {'error': 'Pair this device first'})
        if self.path == '/transcribe-stream':
            return self.transcribe_stream()
        if not self.server.transcription.acquire(blocking=False):
            return self.reply(429, {'error': 'Computer is transcribing another recording. Try again.'})
        try:
            if self.headers.get('Content-Type', '').split(';')[0] != 'audio/wav':
                raise ValueError('Send a WAV recording')
            started = time.monotonic()
            data = self.body(MAX_AUDIO)
            uploaded = time.monotonic() - started
            with wave.open(io.BytesIO(data), 'rb') as audio:
                if (audio.getnchannels(), audio.getsampwidth(), audio.getframerate(), audio.getcomptype()) != (1,2,16000,'NONE'):
                    raise ValueError('Audio must be 16-kHz mono PCM16 WAV')
                frames = audio.getnframes()
                if not 1600 <= frames <= 16000 * 300:
                    raise ValueError('Recording must be between 0.1 seconds and 5 minutes')
                if len(audio.readframes(frames)) != frames * 2:
                    raise ValueError('Truncated WAV recording')
            self.transcribe(data, frames / 16000, f'upload={uploaded:.2f}s')
        except (SettingsError, EngineError) as error:
            self.reply(503, {'error': str(error)})
        except (ValueError, wave.Error, EOFError) as error:
            self.reply(400, {'error': str(error)})
        except subprocess.TimeoutExpired:
            self.reply(504, {'error': 'Local transcription timed out'})
        except (OSError, TimeoutError):
            self.reply(503, {'error': 'Local transcription could not finish'})
        finally:
            self.server.transcription.release()

    def transcribe_stream(self):
        started = time.monotonic()
        recording = None
        try:
            opus = self.headers.get('Content-Type', '') == 'audio/x-private-flow-opus'
            recording = LiveRecording(self.server.engine, opus, MAX_PCM)
            self.chunked_body(MAX_PCM, recording.feed)
            pcm = recording.finish()
            seconds = len(pcm) / 32000
            if len(pcm) % 2 or seconds < 0.1:
                raise ValueError('Recording must be between 0.1 seconds and 5 minutes')
        except (OSError, ValueError) as error:  # includes the idle timeout and a phone that hung up
            if recording:
                recording.discard()
            return self.reply(400, {'error': str(error) if isinstance(error, ValueError) else 'Incomplete upload'})
        received = time.monotonic() - started
        # Wait for the whole recording before taking the engine: talking must not block another phone.
        if not self.server.transcription.acquire(blocking=False):
            return self.reply(429, {'error': 'Computer is transcribing another recording. Try again.'})
        sent = f"streamed={received:.2f}s codec={'opus' if opus else 'pcm'}"
        try:
            waiting = time.monotonic()
            text = recording.early_text()
            if text is not None:
                return self.transcript(text, seconds, f'{sent} early', time.monotonic() - waiting)
            wav = io.BytesIO()
            with wave.open(wav, 'wb') as audio:
                audio.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
                audio.writeframes(pcm)
            self.transcribe(wav.getvalue(), seconds, sent, waiting)
        except (SettingsError, EngineError) as error:
            self.reply(503, {'error': str(error)})
        except subprocess.TimeoutExpired:
            self.reply(504, {'error': 'Local transcription timed out'})
        except OSError:
            self.reply(503, {'error': 'Local transcription could not finish'})
        finally:
            self.server.transcription.release()

    def transcribe(self, wav, seconds, received, started=None):
        started = started or time.monotonic()
        # Private RAM-backed scratch file, removed on every exit path.
        scratch = '/dev/shm' if Path('/dev/shm').is_dir() else None
        with tempfile.TemporaryDirectory(prefix='private-flow-', dir=scratch) as directory:
            source = Path(directory) / 'audio.wav'
            source.write_bytes(wav)
            os.chmod(source, 0o600)
            text = self.server.engine.transcribe(source, directory)
        self.transcript(text, seconds, received, time.monotonic() - started)

    def transcript(self, text, seconds, received, took):
        # Durations only: never text, audio, addresses or device identity.
        print(f'Timing: audio={seconds:.1f}s {received} transcribe={took:.2f}s', flush=True)
        self.reply(200, {'text': clean_pause_ellipses(text.strip()), 'opus': bool(opus_library())})

    def pair(self):
        try:
            payload = json.loads(self.body(1024))
            code = payload.get('code', '')
            if not isinstance(code, str):
                raise ValueError('Invalid pairing code')
        except (ValueError, TypeError, AttributeError):
            return self.reply(400, {'error': 'Invalid pairing request'})
        with self.server.lock:
            now = time.monotonic()
            address = self.client_address[0]
            history = [t for t in self.server.pair_attempts.get(address, []) if t > now - 60]
            history.append(now)
            self.server.pair_attempts[address] = history
            if len(history) > 5:
                return self.reply(429, {'error': 'Too many pairing attempts. Wait one minute.'})
            current = read_pairing_code(self.server.state_dir)
            if not current or not hmac.compare_digest(code.strip().lower(), current):
                return self.reply(403, {'error': 'Pairing code expired or incorrect'})
            token = secrets.token_urlsafe(32)
            self.server.tokens.append(hashlib.sha256(token.encode()).hexdigest())
            temporary = self.server.tokens_file.with_suffix('.tmp')
            temporary.write_text(json.dumps(self.server.tokens))
            os.chmod(temporary, 0o600)
            temporary.replace(self.server.tokens_file)
            self.server.pair_code = ''
            clear_pairing_code(self.server.state_dir)
        self.reply(200, {'token': token})

def add_engine_arguments(parser):
    parser.add_argument('--engine', choices=['auto', 'whisper.cpp', 'voxtype'], default='auto',
                        help='auto: Voxtype if installed, otherwise whisper.cpp')
    parser.add_argument('--model', help='whisper.cpp model file (default: first model in ~/.local/share/private-flow/models)')
    parser.add_argument('--whisper-cli', help='Path to whisper-cli (default: found on PATH)')
    parser.add_argument('--language', help="whisper.cpp language code, or 'auto' (default: auto; 'en' for .en models)")
    parser.add_argument('--config', help='Voxtype only: override the config path (default: your normal Voxtype configuration)')

if __name__ == '__main__':
    if sys.argv[1:2] == ['pair']:
        pair_command(sys.argv[2:])
        sys.exit(0)
    if sys.argv[1:2] == ['model']:
        from engines import model_command
        model_command(sys.argv[2:])
        sys.exit(0)
    parser = argparse.ArgumentParser()
    parser.add_argument('--bind', default='127.0.0.1')
    parser.add_argument('--port', type=int, default=8767)
    parser.add_argument('--state-dir', default=str(Path(os.environ.get('XDG_DATA_HOME') or Path.home()/'.local'/'share')/'private-flow'))
    add_engine_arguments(parser)
    args = parser.parse_args()
    address = ipaddress.ip_address(args.bind)
    if not address.is_loopback and address not in ipaddress.ip_network('100.64.0.0/10'):
        parser.error('Bind only to loopback or your encrypted Tailscale IP')
    try:
        engine = make_engine(args.engine, args.config, args.model, args.whisper_cli, args.language)
    except EngineError as error:
        parser.exit(1, f'Cannot start: {error}\n')
    BridgeServer((args.bind, args.port), args.state_dir, engine=engine).serve_forever()
