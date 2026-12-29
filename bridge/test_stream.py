import array
import contextlib
import io
import json
import socket
import tempfile
import threading
import time
import unittest
import wave
from live import FRAME, LiveRecording, OpusStream, opus_library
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

class EarlyEngine(FakeEngine):
    # Hears speech wherever samples are loud, and records what it was asked.
    def __init__(self):
        super().__init__(); self.partial = []; self.release = threading.Event(); self.release.set(); self.result = 'early words'
    def can_transcribe_early(self): return True
    def early(self, pcm):
        self.partial.append(len(pcm)); self.release.wait(5); return self.result
    def hears_speech(self, pcm): return any(abs(s) > 300 for s in array.array('h', pcm))

def tone(seconds, level): return array.array('h', [level if i % 2 else -level for i in range(int(seconds * 16000))]).tobytes()

class EarlyTranscriptTests(unittest.TestCase):
    def record(self, *parts, engine=None):
        self.engine = engine or EarlyEngine(); live = LiveRecording(self.engine)
        for part in parts:
            for i in range(0, len(part), 4096): live.feed(part[i:i+4096]); time.sleep(.001)
        return live

    def test_used_only_when_nothing_follows_the_pause(self):
        speech, pause = tone(1, 4000), tone(.5, 10)
        self.assertEqual(self.record(speech, pause).early_text(), 'early words')
        self.assertEqual(len(self.engine.partial), 1)
        self.assertIsNone(self.record(speech, pause, tone(.4, 4000)).early_text())
        self.assertIsNone(self.record(speech).early_text())
        self.assertIsNone(self.record(tone(3, 10)).early_text(), 'silence alone is never transcribed early')
        # Too brief for the loudness check, but the speech detector hears it.
        self.assertIsNone(self.record(speech, pause, tone(.05, 4000), pause).early_text())

    def test_a_later_pause_covers_the_whole_recording(self):
        live = self.record(tone(1, 4000), tone(.5, 10), tone(1, 4000), tone(.5, 10))
        self.assertEqual(live.early_text(), 'early words')
        self.assertEqual(len(self.engine.partial), 2); self.assertGreater(self.engine.partial[1], 32000 * 2.5)

    def test_waits_for_an_attempt_in_flight_and_distrusts_failure(self):
        engine = EarlyEngine(); engine.release.clear()
        live = self.record(tone(1, 4000), tone(.5, 10), engine=engine)
        threading.Timer(.1, engine.release.set).start()
        self.assertEqual(live.early_text(), 'early words')
        for result in (None, ''):
            engine = EarlyEngine(); engine.result = result
            self.assertEqual(self.record(tone(1, 4000), tone(.5, 10), engine=engine).early_text(), result)
        engine = EarlyEngine(); engine.hears_speech = lambda pcm: 1 / 0
        self.assertIsNone(self.record(tone(1, 4000), tone(.5, 10), engine=engine).early_text())

    def test_engines_without_a_resident_model_never_transcribe_early(self):
        engine = EarlyEngine(); engine.can_transcribe_early = lambda: False
        self.assertIsNone(self.record(tone(1, 4000), tone(.5, 10), engine=engine).early_text())
        self.assertEqual(engine.partial, [])
        self.assertIsNone(self.record(tone(1, 4000), tone(.5, 10), engine=FakeEngine()).early_text())

@unittest.skipUnless(opus_library(), 'libopus not installed')
class OpusTests(unittest.TestCase):
    # 20 ms of digital silence, a valid mono SILK packet.
    PACKET = b'\x00\x03\x48\x0b\xe4'

    def test_packets_survive_any_split_and_garbage_is_rejected(self):
        for size in (1, 2, 7, 100):
            stream, pcm = OpusStream(), b''
            data = self.PACKET * 5
            for i in range(0, len(data), size): pcm += stream.feed(data[i:i+size])
            stream.finish(); self.assertEqual(len(pcm), 5 * 640)
        for bad in (b'\x00\x00', b'\xff\xff'):
            with self.assertRaises(ValueError): OpusStream().feed(bad)
        stream = OpusStream(); stream.feed(self.PACKET[:3])
        with self.assertRaises(ValueError): stream.finish()

    def test_decoded_length_is_limited(self):
        live = LiveRecording(FakeEngine(), opus=True, limit=6400)
        live.feed(self.PACKET * 10)
        with self.assertRaises(ValueError): live.feed(self.PACKET)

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
        self.assertEqual(self.response(conn), (200, {'text': 'secret words', 'opus': bool(opus_library())}))
        self.assertEqual(self.engine.heard, [audio])
        self.assertRegex(self.output.getvalue(), r'Timing: audio=0\.3s streamed=\d+\.\d\ds codec=pcm transcribe=\d+\.\d\ds\n')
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
