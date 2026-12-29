"""Transcription engines. Both run entirely on this computer.

- whisper.cpp: `whisper-cli` + a ggml model file. Cross-platform (macOS Metal, Linux, Windows).
- voxtype: the user's existing Voxtype install and settings (Linux desktop dictation users).

Each engine is given a private scratch directory holding the request WAV and returns plain text.
"""
import hashlib
import os
from pathlib import Path
import re
import shutil
import socket
import stat
import struct
import subprocess
import sys
import time
import wave

class EngineError(RuntimeError):
    """Configuration/runtime problem the phone should show as 'computer can't transcribe'."""

def models_dir():
    base = os.environ.get('XDG_DATA_HOME') or str(Path.home()/'.local'/'share')
    return Path(base)/'private-flow'/'models'

# Installer-offered models, most accurate first: (file, size bytes, SHA-256 from Hugging Face LFS metadata, description).
# Measured on CPU (3.4 s clip, whisper.cpp 1.9.x): large-v3-turbo 5.8 s / small.en 1.2 s / base.en 0.7 s on 4 cores.
# The q5_0 quantized turbo was *slower* than full precision on CPU (10 s), so it isn't offered.
MODELS = {
    'large-v3-turbo': ('ggml-large-v3-turbo.bin', 1624555275, '1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69', 'Most accurate, multilingual, 1.6 GB. Needs a GPU or Apple Silicon'),
    'small.en': ('ggml-small.en.bin', 487614201, 'c6138d6d58ecc8322097e0f987c32f1be8bb0a18532a3f88f734d1bbf9c41e5d', 'Good accuracy, English, 490 MB. Best for CPU-only servers'),
    'small': ('ggml-small.bin', 487601967, '1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b', 'Like small.en but multilingual, 490 MB'),
    'base.en': ('ggml-base.en.bin', 147964211, 'a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002', 'Fastest, English, 150 MB. For 1-2 core servers'),
}
MODEL_URL = 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/{}'

def find_whisper_cli(explicit=None):
    if explicit:
        path = shutil.which(explicit) or (explicit if Path(explicit).is_file() else None)
        if not path:
            raise EngineError(f'whisper-cli not found at {explicit}')
        return path
    # Homebrew and most packages install `whisper-cli`; older builds called it `whisper-cpp`/`main`.
    for name in ('whisper-cli', 'whisper-cpp'):
        path = shutil.which(name)
        if path:
            return path
    local = models_dir().parent/'whisper.cpp'/'build'/'bin'/'whisper-cli'  # built by install.sh
    if local.is_file():
        return str(local)
    raise EngineError('whisper.cpp is not installed (whisper-cli not found)')

def find_model(explicit=None):
    if explicit:
        path = Path(explicit).expanduser()
        if not path.is_file():
            raise EngineError(f'Whisper model not found: {path}')
        return path
    for name, *_ in MODELS.values():
        path = models_dir()/name
        if path.is_file():
            return path
    found = sorted(models_dir().glob('ggml-*.bin')) if models_dir().is_dir() else []
    if found:
        return found[0]
    raise EngineError(f'No Whisper model found in {models_dir()}. Run bridge/install.sh or pass --model.')

class WhisperCppEngine:
    name = 'whisper.cpp'

    def __init__(self, model=None, binary=None, language=None, threads=None):
        self.binary = find_whisper_cli(binary)
        self.model = find_model(model)
        # English-only models must be told 'en'; multilingual models detect the language.
        self.language = language or ('en' if self.model.name.endswith('.en.bin') else 'auto')
        self.threads = threads or max(1, min(8, (os.cpu_count() or 4)))

    def describe(self):
        return f'{self.name} ({self.model.name}, language {self.language})'

    def transcribe(self, wav_path, directory):
        cmd = [self.binary, '-m', str(self.model), '-f', str(wav_path), '-l', self.language,
               '-t', str(self.threads), '--no-timestamps', '--no-prints']
        result = subprocess.run(cmd, capture_output=True, text=True, timeout=110, cwd=directory)
        if result.returncode:
            raise EngineError('Local Whisper transcription failed')
        return clean_whisper_output(result.stdout)

# whisper.cpp marks non-speech as bracketed/parenthesized tags, e.g. [BLANK_AUDIO], (music).
_NON_SPEECH = re.compile(r'^\s*[\[(][^\])]*[\])]\s*$')

def clean_whisper_output(stdout):
    """Segments arrive one per line; join them into a single dictation and drop non-speech tags."""
    lines = [line.strip() for line in stdout.splitlines()]
    return ' '.join(line for line in lines if line and not _NON_SPEECH.match(line))

def _remaining(deadline):
    seconds = deadline - time.monotonic()
    if seconds <= 0:
        raise subprocess.TimeoutExpired('voxtype', 110)
    return seconds

def read_pcm(wav_path):
    # The HTTP handler has already validated the format and duration.
    with wave.open(str(wav_path), 'rb') as audio:
        return audio.readframes(audio.getnframes())

SPEECH_CHECK = 0x80000000  # flag on the length: only report whether this audio contains any speech

def _worker_request(pcm, config_source, settings, deadline, flags=0):
    """Return text (including silence), or None to use the local CLI instead."""
    path = os.environ.get('PRIVATE_FLOW_VOXTYPE_SOCKET', '')
    whisper = settings.get('whisper', {})
    if (sys.platform != 'linux' or not os.path.isabs(path) or 'VOXTYPE_MODEL' in os.environ
            or settings.get('engine', 'whisper') != 'whisper'
            or whisper.get('on_demand_loading') or whisper.get('gpu_isolation')):
        return None
    try:
        info = os.lstat(path)
        if not stat.S_ISSOCK(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o077:
            return None
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as conn:
            conn.settimeout(_remaining(deadline))
            conn.connect(path)
            # Check the actual peer too: the path could have changed since lstat.
            credentials = conn.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, 12)
            if struct.unpack('iII', credentials)[1] != os.geteuid():
                return None
            digest = hashlib.sha256(config_source.encode('utf-8')).digest()
            conn.settimeout(_remaining(deadline))
            conn.sendall(digest + struct.pack('<I', len(pcm) | flags) + pcm)
            reply = bytearray()
            while len(reply) <= 7 + 1024 * 1024:
                conn.settimeout(_remaining(deadline))
                chunk = conn.recv(65536)
                if not chunk:
                    if (len(reply) >= 7 and reply.startswith(b'OK\n')
                            and struct.unpack_from('<I', reply, 3)[0] == len(reply) - 7):
                        return reply[7:].decode('utf-8')
                    break
                reply.extend(chunk)
    except TimeoutError as error:
        # Work may still be in flight. Don't run inference a second time.
        raise subprocess.TimeoutExpired('voxtype', 110) from error
    except (OSError, UnicodeDecodeError):
        pass  # Worker missing, unsupported config, or malformed reply.
    return None

class VoxtypeEngine:
    name = 'voxtype'

    def __init__(self, config=None):
        from voxtype_settings import default_config_path
        self.binary = shutil.which('voxtype')
        if not self.binary:
            raise EngineError('voxtype is not installed')
        self.config = str(Path(config).expanduser()) if config else str(default_config_path())

    def describe(self):
        return f'{self.name} (settings from {self.config})'

    def transcribe(self, wav_path, directory):
        from voxtype_settings import read_settings
        config_source, settings = read_settings(self.config)
        deadline = time.monotonic() + 110
        text = _worker_request(read_pcm(wav_path), config_source, settings, deadline)
        if text is None:
            text = self._transcribe_cli(wav_path, directory, config_source, deadline)
        return self._finish(text, settings)

    @staticmethod
    def _finish(text, settings):
        from voxtype_settings import apply_text_settings
        text = text.strip()
        return apply_text_settings(text, settings) if text else ''

    def can_transcribe_early(self):
        """Only with the resident worker. Loading a model for every pause would be slower, not faster."""
        return bool(os.environ.get('PRIVATE_FLOW_VOXTYPE_SOCKET'))

    def early(self, pcm):
        """Transcribe a recording in progress, or None if the worker can't. Never uses the CLI."""
        from voxtype_settings import read_settings
        config_source, settings = read_settings(self.config)
        text = _worker_request(pcm, config_source, settings, time.monotonic() + 110)
        return None if text is None else self._finish(text, settings)

    def hears_speech(self, pcm):
        """Deliberately sensitive. True when unsure, including with a worker that can't check."""
        from voxtype_settings import read_settings
        config_source, settings = read_settings(self.config)
        # Speech detection needs a little context; silence before the tail is harmless.
        pcm = bytes(max(0, 16000 - len(pcm))) + pcm
        return _worker_request(pcm, config_source, settings, time.monotonic() + 30, SPEECH_CHECK) != '0'

    def _transcribe_cli(self, wav_path, directory, config_source, deadline):
        # Snapshot the existing settings for this request, not a second profile. This also
        # prevents changes between privacy validation and the Voxtype process reading them.
        snapshot = Path(directory)/'voxtype.toml'
        snapshot.write_text(config_source, encoding='utf-8')
        os.chmod(snapshot, 0o600)
        cmd = [self.binary, '-q', '--config', str(snapshot), 'transcribe', str(wav_path)]
        result = subprocess.run(cmd, capture_output=True, text=True, timeout=_remaining(deadline))
        if result.returncode:
            raise EngineError('Local Voxtype transcription failed')
        preamble, separator, text = result.stdout.partition('\n\n')
        # Voxtype 0.6.0 VAD exits successfully before printing a transcript separator.
        if not separator and re.fullmatch(
                r'Loading audio file: .+\nAudio format: .+\nProcessing .+\n'
                r'VAD: .+\nNo speech detected, skipping transcription\.\n?', preamble):
            return ''
        if not separator or not preamble.startswith('Loading audio file:') or 'Processing ' not in preamble:
            raise EngineError('Unexpected Voxtype output format')
        return text

def make_engine(kind='auto', config=None, model=None, binary=None, language=None):
    """auto = Voxtype if it's installed (keeps existing desktop settings), otherwise whisper.cpp."""
    if kind == 'auto':
        kind = 'voxtype' if shutil.which('voxtype') and not model else 'whisper.cpp'
    if kind == 'voxtype':
        return VoxtypeEngine(config)
    if kind in ('whisper.cpp', 'whisper'):
        return WhisperCppEngine(model, binary, language)
    raise EngineError(f'Unknown engine: {kind}')

def download_model(key, progress=None, url_template=MODEL_URL, directory=None):
    """Download one of MODELS into models_dir(), resuming a partial download, and verify
    size + SHA-256 before it becomes visible under its final name. Returns the path."""
    import hashlib, urllib.request
    filename, size, sha256, _ = MODELS[key]
    directory = Path(directory) if directory else models_dir()
    directory.mkdir(parents=True, exist_ok=True)
    final = directory/filename
    if final.is_file() and final.stat().st_size == size:
        return final
    part = directory/(filename + '.part')
    have = part.stat().st_size if part.exists() else 0
    if have > size:
        part.unlink(); have = 0
    if have < size:
        req = urllib.request.Request(url_template.format(filename), headers={'Range': f'bytes={have}-'} if have else {})
        with urllib.request.urlopen(req, timeout=60) as response:
            if have and response.status != 206:
                have = 0  # server ignored the range; start over
            with open(part, 'ab' if have else 'wb') as out:
                while True:
                    chunk = response.read(1 << 20)
                    if not chunk:
                        break
                    out.write(chunk); have += len(chunk)
                    if progress:
                        progress(have, size)
    digest = hashlib.sha256()
    with open(part, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            digest.update(chunk)
    if part.stat().st_size != size or digest.hexdigest() != sha256:
        part.unlink()
        raise EngineError(f'{filename} failed verification and was deleted. Run the download again.')
    part.replace(final)
    return final

def model_command(argv):
    import argparse, sys
    parser = argparse.ArgumentParser(prog='private-flow model', description='Download a Whisper model for the whisper.cpp engine.')
    sub = parser.add_subparsers(dest='action', required=True)
    sub.add_parser('list', help='Show available and installed models')
    get = sub.add_parser('download', help='Download and verify a model')
    get.add_argument('name', choices=list(MODELS))
    args = parser.parse_args(argv)
    if args.action == 'list':
        for key, (filename, size, _, about) in MODELS.items():
            mark = 'installed' if (models_dir()/filename).is_file() else ''
            print(f'{key:22} {about:52} {mark}')
        print(f'Models live in {models_dir()}')
        return
    def progress(done, total):
        sys.stderr.write(f'\r  {MODELS[args.name][0]}: {done*100//total:3d}% of {total//1_000_000} MB'); sys.stderr.flush()
    try:
        path = download_model(args.name, progress if sys.stderr.isatty() else None)
    except (OSError, EngineError) as error:
        sys.stderr.write('\n'); parser.exit(1, f'Download failed: {error}\n')
    if sys.stderr.isatty():
        sys.stderr.write('\n')
    print(path)
