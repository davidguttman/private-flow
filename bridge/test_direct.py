"""Direct preview tests. Use a dummy subprocess, never the public DHT."""
import contextlib
import hashlib
import http.client
import io
import json
import os
from pathlib import Path
import socket
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

import direct
import server

KEY = '12345678' + 'a' * 48 + '90abcdef'


class DirectTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.data = Path(directory.name).resolve()
        self.state = self.data / 'private-flow-direct'
        self.engine = type('Engine', (), {'describe': lambda self: 'test engine'})()

    def test_separate_state_lock_and_persistent_seed(self):
        with patch.dict(os.environ, {'XDG_DATA_HOME': str(self.data)}):
            self.assertEqual(direct.arguments([]).state_dir, self.state)
            with self.assertRaises(RuntimeError):
                with direct.private_state(self.data / 'private-flow'):
                    self.fail('Used the normal bridge state')
            self.assertFalse((self.data / 'private-flow').exists())
        with direct.private_state(self.state):
            path = self.state / 'seed'
            seed = path.read_bytes()
            self.assertEqual(len(seed), 32)
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
            self.assertEqual(stat.S_IMODE(self.state.stat().st_mode), 0o700)
            with self.assertRaisesRegex(RuntimeError, 'already running'):
                with direct.private_state(self.state):
                    self.fail('Second process changed the pairing state')
        with direct.private_state(self.state):
            self.assertEqual(path.read_bytes(), seed)
        path.write_bytes(b'truncated')
        with self.assertRaisesRegex(RuntimeError, 'seed'):
            with direct.private_state(self.state):
                self.fail('Silently rotated the Direct identity')
        self.assertEqual(path.read_bytes(), b'truncated')

    def fake_host(self, program, interrupt=False):
        class Peer(subprocess.Popen):
            def wait(self, timeout=None):
                if interrupt and timeout is None and self.poll() is None:
                    raise KeyboardInterrupt
                return super().wait(timeout)

        def spawn(command, **kwargs):
            self.assertEqual([Path(arg) for arg in command[:-1]], [
                direct.PEAR / 'node_modules/.bin/bare', direct.PEAR / 'host.js', self.state])
            self.port = int(command[-1])
            self.child = Peer([sys.executable, '-c', program], **kwargs)
            return self.child

        return patch.object(direct.subprocess, 'Popen', side_effect=spawn)

    def run_direct(self):
        direct.run(direct.arguments(['--state-dir', str(self.state)]), self.engine)

    def assert_stopped(self):
        self.assertIsNotNone(self.child.poll())
        self.assertFalse((self.state / 'pairing.json').exists())
        with self.assertRaises(OSError):
            socket.create_connection(('127.0.0.1', self.port), timeout=1).close()

    def test_direct_pairing_and_interrupt(self):
        def scan(link, light_terminal):
            code = server.read_pairing_code(self.state)
            self.assertRegex(code, '^[a-f0-9]{32}$')
            self.assertEqual(link, server.pairing_link('pear://' + KEY, code))
            expiry = json.loads((self.state / 'pairing.json').read_text())['expires']
            self.assertTrue(0 < expiry - time.time() <= server.PAIRING_SECONDS)
            self.assertFalse((self.state / 'endpoint').exists())
            for expected in [200, 403]:
                with contextlib.closing(http.client.HTTPConnection('127.0.0.1', self.port, timeout=3)) as client:
                    client.request('POST', '/pair', json.dumps({'code': code.upper()}))
                    response = client.getresponse()
                    self.assertEqual(response.status, expected)
                    if expected == 200:
                        token = json.load(response)['token']
                        stored = json.loads((self.state / 'devices.json').read_text())
                        self.assertEqual(stored, [hashlib.sha256(token.encode()).hexdigest()])
            return 'QR here'

        output = io.StringIO()
        with self.fake_host(f'import time; print("{KEY}", flush=True); time.sleep(15)', interrupt=True), \
                patch.object(direct, 'render_qr', side_effect=scan), \
                contextlib.redirect_stdout(output), self.assertRaises(KeyboardInterrupt):
            self.run_direct()
        self.assertIn('QR here', output.getvalue())
        self.assertIn('12345678…90abcdef', output.getvalue())
        self.assertIn('pear://' + KEY, output.getvalue())
        self.assertNotIn('http://', output.getvalue())
        self.assert_stopped()

    def test_invalid_startup_never_shows_code(self):
        with self.fake_host('print("not a public key")'), \
                patch.object(direct, 'render_qr') as qr, contextlib.redirect_stdout(io.StringIO()), \
                self.assertRaisesRegex(RuntimeError, 'Direct'):
            self.run_direct()
        qr.assert_not_called()
        self.assert_stopped()

    def test_partial_stdout_has_deadline(self):
        reader, writer = os.pipe()
        with os.fdopen(reader, 'rb') as data, os.fdopen(writer, 'wb') as producer:
            producer.write(b'12345')
            producer.flush()
            with self.assertRaisesRegex(RuntimeError, 'timed out'):
                direct.read_key(data, timeout=0.02)


if __name__ == '__main__':
    unittest.main()
