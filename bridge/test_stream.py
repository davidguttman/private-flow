import contextlib
import io
import json
import socket
import tempfile
import threading
import time
import unittest
import wave
from server import BridgeServer

class FakeEngine:
    name = 'fake'
    def __init__(self): self.heard = []
    def describe(self): return 'fake'
    def transcribe(self, path, directory):
        with wave.open(str(path), 'rb') as audio:
            assert (audio.getnchannels(), audio.getsampwidth(), audio.getframerate()) == (1, 2, 16000)
            self.heard.append(audio.readframes(audio.getnframes()))
        return 'secret words'

class StreamTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.engine = FakeEngine()
        self.output = io.StringIO()
        redirect = contextlib.redirect_stdout(self.output); redirect.__enter__(); self.addCleanup(redirect.__exit__, None, None, None)
        self.server = BridgeServer(('127.0.0.1', 0), self.temp.name, engine=self.engine)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.server_close); self.addCleanup(self.server.shutdown)
        import hashlib
        self.server.tokens.append(hashlib.sha256(b'token').hexdigest())

    def connect(self, token='token', encoding='Transfer-Encoding: chunked'):
        conn = socket.create_connection(('127.0.0.1', self.server.server_port), timeout=10)
        self.addCleanup(conn.close)
        conn.sendall(f'POST /transcribe-stream HTTP/1.1\r\nHost: x\r\nAuthorization: Bearer {token}\r\n{encoding}\r\n\r\n'.encode())
        return conn

    @staticmethod
    def chunk(data): return b'%x\r\n%s\r\n' % (len(data), data)

    def response(self, conn):
        data = b''
        while part := conn.recv(65536): data += part
        head, _, body = data.partition(b'\r\n\r\n')
        return int(head.split()[1]), json.loads(body)

    def test_pieces_become_one_recording_and_only_durations_are_logged(self):
        conn = self.connect(); audio = bytes(range(256)) * 40
        for i in range(0, len(audio), 1000):
            conn.sendall(self.chunk(audio[i:i+1000])); time.sleep(.005)
        self.assertEqual(self.engine.heard, [])
        conn.sendall(b'0\r\n\r\n')
        self.assertEqual(self.response(conn), (200, {'text': 'secret words'}))
        self.assertEqual(self.engine.heard, [audio])
        self.assertRegex(self.output.getvalue(), r'Timing: audio=0\.3s streamed=\d+\.\d\ds transcribe=\d+\.\d\ds\n')
        self.assertNotIn('secret', self.output.getvalue())

    def test_cancelled_recording_is_discarded(self):
        for tail in (b'', b'1000\r\npartial'):
            conn = self.connect(); conn.sendall(self.chunk(b'\0' * 8000) + tail)
            conn.shutdown(socket.SHUT_WR)
            self.assertEqual(self.response(conn)[0], 400)
        self.assertEqual(self.engine.heard, [])

    def test_phone_hanging_up_is_quiet(self):
        import struct
        errors = io.StringIO()
        with contextlib.redirect_stderr(errors):
            conn = self.connect(); conn.sendall(self.chunk(b'\0' * 8000)); time.sleep(.05)
            conn.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack('ii', 1, 0)); conn.close()
            time.sleep(.2)
        self.assertEqual(errors.getvalue(), ''); self.assertEqual(self.engine.heard, [])

    def test_rejects_strangers_bad_framing_and_bad_sizes(self):
        self.assertEqual(self.response(self.connect('wrong'))[0], 401)
        self.assertEqual(self.response(self.connect(encoding='Content-Length: 5'))[0], 400)
        for body in (b'zz\r\n', b'-5\r\n', b'fffffff\r\n', self.chunk(b'\0' * 100) + b'0\r\n\r\n', self.chunk(b'\0' * 4001) + b'0\r\n\r\n'):
            conn = self.connect(); conn.sendall(body)
            self.assertEqual(self.response(conn)[0], 400, body[:20])
        self.assertEqual(self.engine.heard, [])

    def test_talking_does_not_hold_the_engine(self):
        first, second = self.connect(), self.connect()
        first.sendall(self.chunk(b'\1\0' * 4000)); time.sleep(.05)
        second.sendall(self.chunk(b'\2\0' * 4000) + b'0\r\n\r\n')
        self.assertEqual(self.response(second)[0], 200)
        self.server.transcription.acquire()
        first.sendall(b'0\r\n\r\n')
        try: self.assertEqual(self.response(first)[0], 429)
        finally: self.server.transcription.release()

if __name__ == '__main__': unittest.main()
