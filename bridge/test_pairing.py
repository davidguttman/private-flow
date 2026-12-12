import contextlib
import io
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
import server
from server import BridgeServer

HERE = Path(__file__).parent

class PairingTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.state = Path(self.temp.name)
        with contextlib.redirect_stdout(io.StringIO()):
            self.server = BridgeServer(('127.0.0.1', 0), self.temp.name, str(HERE/'testdata'/'voxtype.toml'))
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f'http://127.0.0.1:{self.server.server_port}'

    def tearDown(self):
        self.server.shutdown(); self.server.server_close(); self.temp.cleanup()

    def pair(self, code):
        req = urllib.request.Request(self.url+'/pair', data=json.dumps({'code': code}).encode(), headers={'Content-Type': 'application/json'})
        try:
            with urllib.request.urlopen(req, timeout=10) as r: return r.status
        except urllib.error.HTTPError as e:
            e.close(); return e.code

    def cli(self, *args):
        return subprocess.run([sys.executable, str(HERE/'server.py'), 'pair', '--state-dir', self.temp.name, *args], capture_output=True, text=True, timeout=30)

    def test_startup_writes_private_endpoint_and_code(self):
        self.assertEqual((self.state/'endpoint').read_text(), self.url)
        for name in ('endpoint', 'pairing.json'):
            self.assertEqual(stat.S_IMODE((self.state/name).stat().st_mode), 0o600, name)
        self.assertEqual(server.read_pairing_code(self.state), self.server.pair_code)

    def test_pair_command_rotates_code_without_restart(self):
        old = self.server.pair_code
        result = self.cli('--no-qr')
        self.assertEqual(result.returncode, 0, result.stderr)
        new = server.read_pairing_code(self.state)
        self.assertNotEqual(old, new)
        self.assertIn(f'address {self.url}', result.stdout)
        self.assertIn(f'code {new}', result.stdout)
        self.assertEqual(self.pair(old), 403)       # replaced code no longer works
        self.assertEqual(self.pair(new.upper()), 200)  # case-insensitive for hand entry
        self.assertEqual(self.pair(new), 403)       # single use
        self.assertFalse((self.state/'pairing.json').exists())

    def test_expired_code_rejected(self):
        code = server.new_pairing_code(self.state)
        data = json.loads((self.state/'pairing.json').read_text()); data['expires'] = time.time() - 1
        (self.state/'pairing.json').write_text(json.dumps(data))
        self.assertEqual(self.pair(code), 403)

    def test_pair_command_without_running_bridge(self):
        (self.state/'endpoint').unlink()
        result = self.cli()
        self.assertEqual(result.returncode, 1)
        self.assertIn('has not started yet', result.stderr)

    def test_link_format(self):
        link = server.pairing_link('http://100.64.1.2:8767', 'ab12cd34')
        parsed = urllib.parse.urlparse(link)
        self.assertEqual((parsed.scheme, parsed.netloc), ('privateflow', 'pair'))
        self.assertEqual(urllib.parse.parse_qs(parsed.query), {'url': ['http://100.64.1.2:8767'], 'code': ['ab12cd34']})

    @unittest.skipUnless(shutil.which('zbarimg'), 'zbarimg not installed')
    def test_terminal_qr_decodes_to_link(self):
        # Rasterize the half-block output exactly as a terminal would draw it and decode it.
        link = server.pairing_link('http://100.101.102.103:8767', 'deadbeef')
        for light in (False, True):
            text = server.render_qr(link, light)
            rows = []
            for line in text.split('\n'):
                top = []; bottom = []
                for ch in line:
                    # glyph -> (top lit, bottom lit) where lit = foreground drawn
                    t, b = {'█': (1, 1), '▀': (1, 0), '▄': (0, 1), ' ': (0, 0)}[ch]
                    top.append(t); bottom.append(b)
                rows += [top, bottom]
            fg, bg = ((0, 0, 0), (255, 255, 255)) if light else ((235, 235, 235), (18, 17, 16))
            scale = 8; h = len(rows); w = len(rows[0])
            pixels = bytearray()
            for row in rows:
                line = b''.join(bytes(fg if lit else bg) * scale for lit in row)
                pixels += line * scale
            with tempfile.NamedTemporaryFile(suffix='.ppm', delete=False) as f:
                f.write(f'P6 {w*scale} {h*scale} 255\n'.encode() + bytes(pixels)); path = f.name
            try:
                out = subprocess.run(['zbarimg', '-q', '--raw', path], capture_output=True, text=True, timeout=30)
                self.assertEqual(out.stdout.strip(), link, f'light_terminal={light}')
            finally:
                os.unlink(path)

if __name__ == '__main__':
    unittest.main()
