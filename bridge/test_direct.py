"""Direct tests. Use a dummy subprocess, never the public DHT."""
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

    def fake_host(self, program, interrupt=False, on_ready=None):
        class Peer(subprocess.Popen):
            def wait(self, timeout=None):
                if interrupt and timeout is None and self.poll() is None:
                    if on_ready:
                        on_ready()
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
        self.assertFalse((self.state / 'pair.sock').exists())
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

    def test_service_issues_codes_only_on_request(self):
        self.state.mkdir(mode=0o700)
        previous_code = server.new_pairing_code(self.state, nbytes=16)
        service_output = io.StringIO()
        codes = []

        def check_service():
            self.assertFalse((self.state / 'pairing.json').exists())
            self.assertFalse((self.state / 'endpoint').exists())
            for options in (['--no-qr'], ['--light-terminal']):
                result = io.StringIO()
                with contextlib.redirect_stdout(result), patch.object(direct, 'render_qr', return_value='QR') as qr:
                    direct.pair_command(['--state-dir', str(self.state), *options])
                code = server.read_pairing_code(self.state)
                self.assertRegex(code, '^[0-9a-f]{32}$')
                self.assertNotIn(code, [previous_code, *codes])
                codes.append(code)
                self.assertIn('pear://' + KEY, result.getvalue())
                self.assertIn(code, result.getvalue())
                self.assertIn('12345678…90abcdef', result.getvalue())
                if '--no-qr' in options:
                    qr.assert_not_called()
                else:
                    qr.assert_called_once_with(server.pairing_link('pear://' + KEY, code), True)
            for code, expected in [(previous_code, 403), (codes[0], 403), (codes[1], 200), (codes[1], 403)]:
                with contextlib.closing(http.client.HTTPConnection('127.0.0.1', self.port, timeout=3)) as client:
                    client.request('POST', '/pair', json.dumps({'code': code}))
                    self.assertEqual(client.getresponse().status, expected)

        args = direct.arguments(['--state-dir', str(self.state), '--service'])
        with self.fake_host(f'import time; print("{KEY}", flush=True); time.sleep(15)', True, check_service), \
                contextlib.redirect_stdout(service_output), self.assertRaises(KeyboardInterrupt):
            direct.run(args, self.engine)
        self.assertEqual(len(codes), 2)
        for secret in [previous_code, *codes, KEY, 'Manual pairing:']:
            self.assertNotIn(secret, service_output.getvalue())
        self.assert_stopped()
        with self.assertRaisesRegex(RuntimeError, 'not running'):
            direct.pair_command(['--state-dir', str(self.state)])
        self.assertFalse((self.state / 'pairing.json').exists())

    def test_pair_without_running_direct_never_changes_state(self):
        with self.assertRaises(RuntimeError):
            direct.pair_command(['--state-dir', str(self.state)])
        self.assertFalse(self.state.exists())
        normal = self.data / 'private-flow'
        normal.mkdir(mode=0o700)
        (normal / 'endpoint').write_text('http://127.0.0.1:8767')
        code = server.new_pairing_code(normal)
        with self.assertRaises(RuntimeError):
            direct.pair_command(['--state-dir', str(normal)])
        self.assertEqual(server.read_pairing_code(normal), code)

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
