"""Private Flow Direct for macOS and Linux. Run ./pear/start.sh pair for a new code."""
import argparse
from contextlib import contextmanager, suppress
import fcntl
import os
from pathlib import Path
import re
import secrets
import select
import signal
import socket
import socketserver
import stat
import subprocess
import sys
import threading
import time

from engines import EngineError, make_engine
from server import (BridgeServer, add_engine_arguments, clear_pairing_code,
                    new_pairing_code, pairing_link, render_qr)

PEAR = Path(__file__).resolve().parents[1] / 'pear'


def data_home():
    return Path(os.environ.get('XDG_DATA_HOME') or Path.home() / '.local/share')


def add_pairing_options(parser):
    parser.add_argument('--state-dir', type=Path, default=data_home() / 'private-flow-direct',
                        help='Dedicated private directory for the Direct identity and paired phones')
    parser.add_argument('--no-qr', action='store_true', help='Print only the address and code')
    parser.add_argument('--light-terminal', action='store_true', help='Invert the QR for light backgrounds')


def arguments(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    add_pairing_options(parser)
    parser.add_argument('--service', action='store_true',
                        help='Do not issue or print a pairing code on startup. Run ./pear/start.sh pair separately.')
    add_engine_arguments(parser)
    return parser.parse_args(argv)


def check_location(state, *, create=False):
    if state == (data_home() / 'private-flow').resolve() or (state / 'endpoint').exists():
        raise RuntimeError('Use a separate state directory, not the normal Private Flow bridge.')
    if create:
        state.mkdir(parents=True, mode=0o700, exist_ok=True)
    elif not state.exists():
        raise RuntimeError('Direct is not running. Start ./pear/start.sh first.')
    info = state.stat()
    if info.st_uid != os.getuid() or info.st_mode & 0o077:
        raise RuntimeError('Direct needs a private directory owned by you (permissions 700).')


@contextmanager
def private_state(state):
    """Only one supervisor may issue codes or update paired phones for this identity."""
    check_location(state, create=True)
    with (state / 'direct.lock').open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise RuntimeError('Direct is already running for this directory.') from None
        seed = state / 'seed'
        if not seed.exists():
            if (state / 'devices.json').exists():
                raise RuntimeError('Missing Direct seed. Restore it or use a fresh state directory.')
            with os.fdopen(os.open(seed, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as out:
                out.write(secrets.token_bytes(32))
        info = seed.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or stat.S_IMODE(info.st_mode) != 0o600 or info.st_size != 32):
            raise RuntimeError('Expected a private 32-byte Direct seed file (permissions 600).')
        yield


def show_pairing(args, key, code):
    endpoint = 'pear://' + key
    print(f'Confirm this computer on your phone: {key[:8]}…{key[-8:]}')
    if not args.no_qr:
        print('Open Private Flow and tap "Scan QR code".')
        print(render_qr(pairing_link(endpoint, code), args.light_terminal))
    print(f'Manual pairing:  address {endpoint}   code {code}')
    print('Single use, expires in 15 minutes. Run ./pear/start.sh pair for a new code.')


def pair_command(argv):
    parser = argparse.ArgumentParser(prog='./pear/start.sh pair', description='Pair with a running Direct bridge.')
    add_pairing_options(parser)
    args = parser.parse_args(argv)
    state = args.state_dir.expanduser().resolve()
    check_location(state)
    try:
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(5)
            client.connect(str(state / 'pair.sock'))
            with client.makefile('rb') as stream:
                reply = stream.readline(99)
    except OSError as exc:
        raise RuntimeError('Direct is not running or not ready. Start ./pear/start.sh first.') from exc
    if not re.fullmatch(rb'[0-9a-f]{64} [0-9a-f]{32}\n', reply):
        raise RuntimeError('Invalid pairing response from Direct.')
    show_pairing(args, *reply.decode('ascii').split())


@contextmanager
def pairing_listener(state, bridge, key):
    """Only the user who owns the 0700 directory can request a code. No TCP listener."""
    class IssueCode(socketserver.BaseRequestHandler):
        def handle(self):
            with bridge.lock:  # serialize rotations with the HTTP handler consuming the code
                code = new_pairing_code(state, nbytes=16)
            self.request.sendall(f'{key} {code}\n'.encode('ascii'))

    path = state / 'pair.sock'
    if path.is_socket():  # stale after a crash; the supervisor already owns direct.lock
        path.unlink()
    with socketserver.UnixStreamServer(str(path), IssueCode) as listener:
        thread = threading.Thread(target=listener.serve_forever, daemon=True)
        thread.start()
        try:
            yield
        finally:
            listener.shutdown()
            thread.join()
            path.unlink(missing_ok=True)


def read_key(stream, timeout=45):
    # A partial line cannot block startup past the deadline.
    deadline = time.monotonic() + timeout
    line = b''
    while len(line) < 65 and b'\n' not in line:
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([stream], [], [], remaining)[0]:
            raise RuntimeError('Direct timed out. Check your connection and whether UDP is allowed.')
        chunk = os.read(stream.fileno(), 65 - len(line))
        if not chunk:
            break
        line += chunk
    if not re.fullmatch(rb'[0-9a-f]{64}\n', line):
        raise RuntimeError('Direct did not announce a valid public key. Check the Bare runtime and network.')
    return line[:-1].decode('ascii')


@contextmanager
def host(state, port):
    command = [PEAR / 'node_modules/.bin/bare', PEAR / 'host.js', state, str(port)]
    # The npm CLI wrapper starts the actual Bare binary and ignores SIGTERM.
    # Give these two processes a separate group so we can close just this host.
    with subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, start_new_session=True) as child:
        try:
            yield child
        finally:
            if child.poll() is None:
                with suppress(ProcessLookupError):
                    os.killpg(child.pid, signal.SIGTERM)
                try:
                    child.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    with suppress(ProcessLookupError):
                        os.killpg(child.pid, signal.SIGKILL)


def run(args, engine):
    state = args.state_dir.expanduser().resolve()
    with private_state(state):
        try:
            with BridgeServer(('127.0.0.1', 0), state, engine=engine,
                              direct=True, issue_code=not args.service) as bridge:
                worker = threading.Thread(target=bridge.serve_forever, daemon=True)
                worker.start()
                try:
                    print(f'Private Flow Direct · {engine.describe()}\nConnecting…', flush=True)
                    with host(state, bridge.server_port) as child:
                        key = read_key(child.stdout)
                        with pairing_listener(state, bridge, key):
                            if args.service:
                                print('Direct ready. Run ./pear/start.sh pair to pair a phone.', flush=True)
                            else:
                                show_pairing(args, key, bridge.pair_code)
                                print('Leave this window open while dictating. Press Ctrl+C to stop.', flush=True)
                            status = child.wait()
                        raise RuntimeError(f'Direct host exited (status {status}). Restart ./pear/start.sh.')
                finally:
                    bridge.shutdown()
                    worker.join()
        finally:
            clear_pairing_code(state)


def interrupt(signum, frame):
    raise KeyboardInterrupt


if __name__ == '__main__':
    signal.signal(signal.SIGTERM, interrupt)
    signal.signal(signal.SIGHUP, interrupt)
    try:
        if sys.argv[1:2] == ['pair']:
            pair_command(sys.argv[2:])
        else:
            args = arguments(sys.argv[1:])
            run(args, make_engine(args.engine, args.config, args.model, args.whisper_cli, args.language))
    except KeyboardInterrupt:
        pass
    except (EngineError, OSError, RuntimeError, ValueError) as error:
        sys.exit(f'Private Flow Direct: {error}')
