"""Live HyperDHT smoke using an isolated profile, real desktop engine and two Bare peers."""
import argparse
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'bridge'))
from server import BridgeServer, add_engine_arguments
from direct import PEAR, host, private_state, read_key
from engines import make_engine


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('wav', type=Path, help='A non-sensitive spoken 16 kHz mono PCM16 WAV fixture')
    add_engine_arguments(parser)
    args = parser.parse_args()
    engine = make_engine(args.engine, args.config, args.model, args.whisper_cli, args.language)
    with tempfile.TemporaryDirectory() as directory, private_state(Path(directory)):
        state = Path(directory)
        with BridgeServer(('127.0.0.1', 0), state, engine=engine, direct=True) as bridge:
            threading.Thread(target=bridge.serve_forever, daemon=True).start()
            try:
                with host(state, bridge.server_port) as child:
                    (state / 'key').write_text(read_key(child.stdout))
                    subprocess.run([PEAR / 'node_modules/.bin/bare', PEAR / 'test/live.js', state,
                                    args.wav.resolve(strict=True)], check=True, timeout=220)
                    if (state / 'pairing.json').exists():
                        raise RuntimeError('Pairing code was not consumed')
            finally:
                bridge.shutdown()


if __name__ == '__main__':
    main()
