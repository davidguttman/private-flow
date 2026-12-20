import hashlib
import os
from pathlib import Path
import socket
import struct
import subprocess
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch
import wave

from engines import EngineError, VoxtypeEngine
from voxtype_settings import SettingsError

PREAMBLE = ('Loading audio file: "audio.wav"\nAudio format: 16000 Hz, 1 channel(s), Int\n'
            'Processing 16000 samples (1.00s)...\nVAD: 0.00s speech (0.0% of audio)\n')
SKIPPED = 'No speech detected, skipping transcription.'
PCM = b'\x01\x02' * 16000


class EngineFixture(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.config = self.root/'host.toml'
        self.config.write_text('[whisper]\ninitial_prompt = "Tailscale"\n')
        self.wav = self.root/'audio.wav'
        with wave.open(str(self.wav), 'wb') as audio:
            audio.setparams((1, 2, 16000, 0, 'NONE', 'not compressed'))
            audio.writeframes(PCM)
        with patch('shutil.which', return_value='/bin/voxtype'):
            self.engine = VoxtypeEngine(self.config)
        self.enterContext(patch.dict(os.environ, PRIVATE_FLOW_VOXTYPE_SOCKET=''))
        os.environ.pop('VOXTYPE_MODEL', None)
        self.cli = self.enterContext(patch('subprocess.run', return_value=subprocess.CompletedProcess(
            [], 0, stdout=PREAMBLE + '\nCLI text\n')))

    def transcribe(self):
        return self.engine.transcribe(self.wav, self.root)


class VoxtypeTests(EngineFixture):
    def test_cli_vad_silence_skips_postprocessing_but_spoken_message_survives(self):
        self.cli.return_value.stdout = PREAMBLE + SKIPPED + '\n'
        with patch('voxtype_settings.apply_text_settings') as process:
            self.assertEqual(self.transcribe(), '')
            process.assert_not_called()
        self.cli.return_value.stdout = PREAMBLE + '\n' + SKIPPED + '\n'
        self.assertEqual(self.transcribe(), SKIPPED)

    def test_cli_errors_are_not_silence(self):
        for status, stdout in [(1, PREAMBLE + SKIPPED), (0, SKIPPED), (0, PREAMBLE),
                               (0, PREAMBLE + SKIPPED + '\nUnknown error')]:
            self.cli.return_value = subprocess.CompletedProcess([], status, stdout=stdout)
            with self.assertRaises(EngineError):
                self.transcribe()


@unittest.skipUnless(sys.platform == 'linux', 'Linux worker socket')
class WorkerTests(EngineFixture):
    def setUp(self):
        super().setUp()
        self.path = self.root/'worker.sock'
        self.listener = self.enterContext(socket.socket(socket.AF_UNIX))
        self.listener.bind(str(self.path))
        self.path.chmod(0o600)
        self.listener.listen()
        self.listener.settimeout(2)
        os.environ['PRIVATE_FLOW_VOXTYPE_SOCKET'] = str(self.path)

    def request(self, reply):
        def respond():
            conn, _ = self.listener.accept()
            with conn, conn.makefile('rb') as data:
                conn.settimeout(2)
                self.assertEqual(data.read(32), hashlib.sha256(self.config.read_bytes()).digest())
                self.assertEqual(data.read(4), struct.pack('<I', len(PCM)))
                self.assertEqual(data.read(len(PCM)), PCM)
                conn.sendall(reply)
        with ThreadPoolExecutor(1) as pool:
            worker = pool.submit(respond)
            result = self.transcribe()
            worker.result()
            return result

    def test_worker_receives_validated_snapshot_digest_and_pcm_and_returns_text(self):
        with patch('voxtype_settings.apply_text_settings', return_value='processed') as process:
            self.assertEqual(self.request(b'OK\n' + struct.pack('<I', 7) + b'  test\n'), 'processed')
            process.assert_called_once_with('test', {'whisper': {'initial_prompt': 'Tailscale'}})
            self.config.write_bytes(b'[whisper]\r\ninitial_prompt = "Clawkie"\r\n')
            self.assertEqual(self.request(b'OK\n' + struct.pack('<I', 0)), '')
            process.assert_called_once()
        self.cli.assert_not_called()
        self.assertFalse((self.root/'voxtype.toml').exists())

    def test_worker_failure_uses_local_cli(self):
        for reply in [b'', b'failed', b'OK\n', b'OK\n' + struct.pack('<I', 1) + b'\xff',
                      b'OK\n' + struct.pack('<I', 10) + b'partial',
                      b'OK\n' + struct.pack('<I', 0) + b'junk']:
            self.assertEqual(self.request(reply), 'CLI text')
        self.path.unlink()
        self.assertEqual(self.transcribe(), 'CLI text')

    def test_never_connects_for_remote_or_incompatible_config_or_unsafe_socket(self):
        with patch.object(socket.socket, 'connect') as connect:
            self.config.write_text('[whisper]\nmode="remote"')
            with self.assertRaises(SettingsError):
                self.transcribe()
            self.cli.assert_not_called()
            for source in ['engine = "parakeet"', '[whisper]\non_demand_loading = true',
                           '[whisper]\ngpu_isolation = true']:
                self.config.write_text(source)
                self.assertEqual(self.transcribe(), 'CLI text')
            self.config.write_text('[whisper]')
            self.path.chmod(0o660)
            self.assertEqual(self.transcribe(), 'CLI text')
            self.path.chmod(0o600)
            link = self.root/'link'
            link.symlink_to(self.path)
            os.environ['PRIVATE_FLOW_VOXTYPE_SOCKET'] = str(link)
            self.assertEqual(self.transcribe(), 'CLI text')
            connect.assert_not_called()

    def test_environment_model_override_stays_on_cli(self):
        with patch.dict(os.environ, VOXTYPE_MODEL='base.en'), patch.object(socket.socket, 'connect') as connect:
            self.assertEqual(self.transcribe(), 'CLI text')
            connect.assert_not_called()
            self.cli.assert_called_once()

    def test_wrong_peer_gets_no_audio_and_timeout_does_not_repeat_inference(self):
        with patch('socket.socket') as sock:
            peer = sock.return_value.__enter__.return_value
            peer.getsockopt.return_value = struct.pack('iII', 1, os.getuid()+1, 0)
            self.assertEqual(self.transcribe(), 'CLI text')
            peer.sendall.assert_not_called()
            peer.getsockopt.return_value = struct.pack('iII', 1, os.getuid(), 0)
            peer.recv.side_effect = TimeoutError
            with self.assertRaises(subprocess.TimeoutExpired):
                self.transcribe()
            self.cli.assert_called_once()
