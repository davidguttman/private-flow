import contextlib
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest.mock import patch
import urllib.request
import engines
from engines import WhisperCppEngine, EngineError, clean_whisper_output, make_engine

class WhisperOutputTests(unittest.TestCase):
    def test_joins_segments_and_drops_non_speech(self):
        out = '\n [BLANK_AUDIO]\n Please send the report.\n (music)\n\n And call Maria.\n'
        self.assertEqual(clean_whisper_output(out), 'Please send the report. And call Maria.')
    def test_keeps_parentheses_inside_speech(self):
        self.assertEqual(clean_whisper_output(' Use the (new) build.\n'), 'Use the (new) build.')
    def test_only_non_speech_is_blank(self):
        self.assertEqual(clean_whisper_output('[BLANK_AUDIO]\n'), '')

class WhisperDiscoveryTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.env = patch.dict(os.environ, {'XDG_DATA_HOME': self.temp.name}); self.env.start()
        self.models = engines.models_dir(); self.models.mkdir(parents=True)
        self.cli = Path(self.temp.name)/'whisper-cli'; self.cli.write_text('#!/bin/sh\n'); self.cli.chmod(0o755)
    def tearDown(self):
        self.env.stop(); self.temp.cleanup()
    def test_prefers_recommended_model_and_language(self):
        (self.models/'ggml-base.en.bin').write_bytes(b'x')
        engine = WhisperCppEngine(binary=str(self.cli))
        self.assertEqual((engine.model.name, engine.language), ('ggml-base.en.bin', 'en'))
        (self.models/'ggml-large-v3-turbo-q5_0.bin').write_bytes(b'x')
        engine = WhisperCppEngine(binary=str(self.cli))
        self.assertEqual((engine.model.name, engine.language), ('ggml-large-v3-turbo-q5_0.bin', 'auto'))
        self.assertEqual(WhisperCppEngine(binary=str(self.cli), language='de').language, 'de')
    def test_clear_errors(self):
        with self.assertRaisesRegex(EngineError, 'No Whisper model'):
            WhisperCppEngine(binary=str(self.cli))
        with self.assertRaisesRegex(EngineError, 'not found'):
            WhisperCppEngine(model=str(self.models/'missing.bin'), binary=str(self.cli))
        with patch('shutil.which', return_value=None), self.assertRaisesRegex(EngineError, 'whisper.cpp is not installed'):
            engines.find_whisper_cli()
    def test_auto_engine_choice(self):
        (self.models/'ggml-base.en.bin').write_bytes(b'x')
        with patch('engines.find_whisper_cli', return_value=str(self.cli)):
            with patch('shutil.which', return_value=None):  # no voxtype -> whisper.cpp
                self.assertEqual(make_engine('auto').name, 'whisper.cpp')
            # explicit --model means whisper.cpp even when voxtype is installed
            self.assertEqual(make_engine('auto', model=str(self.models/'ggml-base.en.bin')).name, 'whisper.cpp')
        with self.assertRaises(EngineError):
            make_engine('nope')

class ModelDownloadTests(unittest.TestCase):
    """Serves a fake model over local HTTP (with Range support) and checks resume + verification."""
    def setUp(self):
        import hashlib, http.server
        self.temp = tempfile.TemporaryDirectory(); root = Path(self.temp.name)
        self.payload = os.urandom(300_000)
        (root/'srv').mkdir(); (root/'srv'/'ggml-test.bin').write_bytes(self.payload)
        self.orig = dict(engines.MODELS)
        engines.MODELS['test'] = ('ggml-test.bin', len(self.payload), hashlib.sha256(self.payload).hexdigest(), 'test')
        payload = self.payload
        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *a): pass
            def do_GET(self):
                start = int(self.headers.get('Range', 'bytes=0-')[6:].rstrip('-') or 0)
                body = payload[start:]
                self.send_response(206 if start else 200); self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)
        self.httpd = http.server.HTTPServer(('127.0.0.1', 0), Handler)
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()
        self.url = f'http://127.0.0.1:{self.httpd.server_port}/{{}}'
        self.dest = root/'models'
    def tearDown(self):
        self.httpd.shutdown(); self.httpd.server_close(); engines.MODELS.clear(); engines.MODELS.update(self.orig); self.temp.cleanup()
    def test_resumes_and_verifies(self):
        self.dest.mkdir(); (self.dest/'ggml-test.bin.part').write_bytes(self.payload[:100_000])
        path = engines.download_model('test', url_template=self.url, directory=self.dest)
        self.assertEqual(path.read_bytes(), self.payload)
        self.assertFalse((self.dest/'ggml-test.bin.part').exists())
    def test_corrupt_download_is_deleted(self):
        self.dest.mkdir(); (self.dest/'ggml-test.bin.part').write_bytes(b'X' * 100_000)  # wrong prefix
        with self.assertRaisesRegex(EngineError, 'failed verification'):
            engines.download_model('test', url_template=self.url, directory=self.dest)
        self.assertFalse((self.dest/'ggml-test.bin').exists())
        self.assertFalse((self.dest/'ggml-test.bin.part').exists())
    def test_pinned_models_are_well_formed(self):
        for key, (filename, size, sha, about) in self.orig.items():
            self.assertRegex(filename, r'^ggml-[\w.-]+\.bin$'); self.assertGreater(size, 10_000_000); self.assertRegex(sha, r'^[0-9a-f]{64}$')

CLI = os.environ.get('PRIVATE_FLOW_WHISPER_CLI'); MODEL = os.environ.get('PRIVATE_FLOW_WHISPER_MODEL'); WAV = os.environ.get('PRIVATE_FLOW_TEST_WAV')

@unittest.skipUnless(CLI and MODEL and WAV, 'set PRIVATE_FLOW_WHISPER_CLI, PRIVATE_FLOW_WHISPER_MODEL, PRIVATE_FLOW_TEST_WAV')
class WhisperIntegrationTest(unittest.TestCase):
    def test_http_transcription_through_whisper_cpp(self):
        from server import BridgeServer
        with tempfile.TemporaryDirectory() as state:
            with contextlib.redirect_stdout(io.StringIO()):
                server = BridgeServer(('127.0.0.1', 0), state, engine=WhisperCppEngine(MODEL, CLI))
            threading.Thread(target=server.serve_forever, daemon=True).start()
            base = f'http://127.0.0.1:{server.server_port}'
            try:
                req = urllib.request.Request(base+'/pair', data=json.dumps({'code': server.pair_code}).encode())
                with urllib.request.urlopen(req) as r: token = json.load(r)['token']
                req = urllib.request.Request(base+'/health', headers={'Authorization': 'Bearer '+token})
                with urllib.request.urlopen(req) as r: self.assertEqual(json.load(r)['engine'], 'whisper.cpp')
                req = urllib.request.Request(base+'/transcribe', data=Path(WAV).read_bytes(), headers={'Content-Type': 'audio/wav', 'Authorization': 'Bearer '+token})
                with urllib.request.urlopen(req, timeout=120) as r: text = json.load(r)['text']
                self.assertEqual(text, os.environ.get('PRIVATE_FLOW_EXPECTED_TEXT', text))
                print('whisper.cpp transcript:', text)
            finally:
                server.shutdown(); server.server_close()

if __name__ == '__main__':
    unittest.main()
