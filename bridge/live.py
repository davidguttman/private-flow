"""A recording that is still being made: Opus decoding and an early transcript.

Early transcript: when the speaker pauses, transcribe everything so far. If nothing more is said
before Done, that is already the answer. It always covers the whole recording in one pass, never
stitched pieces, and any doubt means transcribing the complete recording as usual.
"""
import array
import ctypes
import ctypes.util
import functools
import math
import os
import sys
import threading
import time

FRAME = 512  # samples (32 ms at 16 kHz)
MAX_PACKET = 1276

@functools.lru_cache(maxsize=None)
def opus_library():
    """The system libopus, or None: then phones keep sending uncompressed audio."""
    names = [ctypes.util.find_library('opus'), 'libopus.so.0', '/opt/homebrew/lib/libopus.dylib', '/usr/local/lib/libopus.dylib']
    for name in filter(None, names):
        try:
            lib = ctypes.CDLL(name)
            lib.opus_decoder_create.restype = ctypes.c_void_p
            lib.opus_decoder_create.argtypes = [ctypes.c_int32, ctypes.c_int, ctypes.POINTER(ctypes.c_int)]
            lib.opus_decode.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_int32,
                                        ctypes.POINTER(ctypes.c_int16), ctypes.c_int, ctypes.c_int]
            lib.opus_decoder_destroy.argtypes = [ctypes.c_void_p]
            lib.opus_decoder_destroy.restype = None
            return lib
        except (OSError, AttributeError):
            continue
    return None

class OpusStream:
    """[big-endian u16 length][packet]... in arbitrary pieces, to 16 kHz mono PCM16."""
    def __init__(self):
        self.lib = opus_library()
        error = ctypes.c_int()
        self.decoder = self.lib and self.lib.opus_decoder_create(16000, 1, ctypes.byref(error))
        if not self.decoder:
            raise ValueError('Compressed audio is not supported on this computer')
        self.pending = bytearray()
        self.output = (ctypes.c_int16 * 1920)()  # 120 ms, the longest Opus packet

    def feed(self, data):
        self.pending += data
        pcm = bytearray()
        while len(self.pending) >= 2:
            size = int.from_bytes(self.pending[:2], 'big')
            if not 0 < size <= MAX_PACKET:
                raise ValueError('Invalid compressed audio')
            if len(self.pending) < 2 + size:
                break
            packet = bytes(self.pending[2:2 + size])
            del self.pending[:2 + size]
            samples = self.lib.opus_decode(self.decoder, packet, size, self.output, 1920, 0)
            if samples <= 0:
                raise ValueError('Invalid compressed audio')
            pcm += ctypes.string_at(self.output, samples * 2)
        return bytes(pcm)

    def finish(self):
        if self.pending:
            raise ValueError('Incomplete upload')

    def __del__(self):
        if getattr(self, 'decoder', None):
            self.lib.opus_decoder_destroy(self.decoder)
            self.decoder = None

def frame_levels(pcm):
    samples = array.array('h', pcm)
    if sys.byteorder == 'big':
        samples.byteswap()
    return [math.sqrt(math.sumprod(part, part) / FRAME) if hasattr(math, 'sumprod')
            else math.sqrt(sum(s * s for s in part) / FRAME)
            for part in (samples[i:i + FRAME] for i in range(0, len(samples) - FRAME + 1, FRAME))]

class LiveRecording:
    PAUSE = 7        # quiet frames (~0.22 s) that start an early transcript
    SLOW_PAUSE = 16  # ~0.5 s once the recording is long enough that a wasted attempt is costly
    CLICKS = 3       # loud frames tolerated after the pause: tapping Done makes a noise

    def __init__(self, engine, opus=False, limit=16000 * 2 * 300):
        self.engine = engine
        self.decoder = OpusStream() if opus else None
        self.limit = limit
        self.pcm = bytearray()
        self.levels = []
        self.early = getattr(engine, 'early', None)
        if self.early and not engine.can_transcribe_early():
            self.early = None
        self.attempt = None  # the latest: {'end': bytes covered, 'done': Event, 'text': str or None}
        self.closed = False

    def feed(self, data):
        self.pcm += self.decoder.feed(data) if self.decoder else data
        if len(self.pcm) > self.limit:
            raise ValueError('Invalid or oversized upload')
        if self.early:
            start = len(self.levels) * FRAME * 2
            end = start + (len(self.pcm) - start) // (FRAME * 2) * FRAME * 2
            self.levels += frame_levels(bytes(self.pcm[start:end]))
            self.consider()

    def quiet_level(self):
        """Just above this room's background noise, judged from the last ~10 seconds."""
        recent = sorted(self.levels[-320:])
        return max(80.0, 3 * recent[len(recent) // 10])

    def consider(self):
        attempt = self.attempt
        if len(self.levels) < 20 or (attempt and not attempt['done'].is_set()):
            return
        need = self.PAUSE if len(self.levels) < 940 else self.SLOW_PAUSE  # 30 s
        quiet = self.quiet_level()
        if any(level > quiet for level in self.levels[-need:]):
            return
        covered = attempt['end'] // (FRAME * 2) if attempt else 0
        if sum(level > quiet for level in self.levels[covered:]) <= self.CLICKS:
            return  # nothing new was said
        attempt = self.attempt = {'end': len(self.levels) * FRAME * 2, 'done': threading.Event(), 'text': None}
        threading.Thread(target=self.run, args=(attempt, bytes(self.pcm[:attempt['end']])), daemon=True).start()

    def run(self, attempt, pcm):
        try:
            if not self.closed:
                attempt['text'] = self.early(pcm)
        except Exception:
            pass  # only ever an optimization
        finally:
            attempt['done'].set()

    def finish(self):
        if self.decoder:
            self.decoder.finish()
        return bytes(self.pcm)

    def discard(self):
        self.closed = True

    def early_text(self, timeout=30):
        """The transcript if it is certain nothing was said after it, otherwise None."""
        attempt = self.attempt
        if not attempt:
            return None
        tail = bytes(self.pcm[attempt['end']:])
        quiet = self.quiet_level()
        if sum(level > quiet for level in frame_levels(tail)) > self.CLICKS:
            return None
        if not attempt['done'].wait(timeout) or attempt['text'] is None:
            return None
        try:
            return None if tail and self.engine.hears_speech(tail) else attempt['text']
        except Exception:
            return None
