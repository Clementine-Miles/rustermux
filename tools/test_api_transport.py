#!/usr/bin/env python3
"""Host regression test for the real native CLI with an Activity Manager fixture."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SOURCE = (Path(__file__).resolve().parent.parent
          / "app/src/main/cpp/termux-api/termux-api.c")
AM = """
import os
import socket
import sys

args = sys.argv[1:]
data = {args[i + 1]: args[i + 2] for i in range(len(args) - 2)
        if args[i] == '--es'}
method = data['api_method']

def endpoint(kind):
    stream = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    stream.connect(chr(0) + data['socket_' + kind])
    return stream

if method == 'Copy':
    with endpoint('input') as stream:
        incoming = stream.makefile('rb').read()
    assert data['literal'] == 'two words "雪" &'
else:
    incoming = b'{"error":"Unsupported API method"}\\n'

with endpoint('output') as stream:
    stream.sendall(incoming)
if method == 'DropStatus':
    sys.exit(0)
with endpoint('status') as stream:
    stream.sendall(b'0' if method == 'Copy' else b'1')
"""


class TransportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        directory = Path(cls.directory.name)
        bin_dir = directory / "bin"
        bin_dir.mkdir()
        am = bin_dir / "am"
        am.write_text("#!" + sys.executable + "\n" + AM, encoding="utf-8")
        am.chmod(0o700)
        cls.client = directory / "termux-api"
        subprocess.run([os.getenv("CC", "cc"), "-std=c11", "-pthread", "-Wall", "-Wextra",
                        "-Werror", f'-DPREFIX="{directory}"', str(SOURCE),
                        "-o", str(cls.client)], check=True)

    def call(self, method, *options, stdin=b""):
        env = {**os.environ, "TERMUX_API_TIMEOUT": "1",
               "TERMUX_APP__AM_SOCKET_SERVER_ENABLED": "false"}
        return subprocess.run([str(self.client), method, *options], input=stdin,
                              capture_output=True, timeout=5, env=env)

    def test_preserves_binary_stream_and_argument_boundaries(self):
        payload = bytes(range(256)) * 1024
        result = self.call("Copy", "--es", "literal", 'two words "雪" &',
                           "--es", "api_method", "Override",
                           "--es", "socket_output", "Override", stdin=payload)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, payload)

    def test_unsupported_method_keeps_json_and_signals_failure(self):
        result = self.call("RetiredMethod")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, b'{"error":"Unsupported API method"}\n')

    def test_eof_without_completion_cannot_signal_success(self):
        result = self.call("DropStatus")
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"completion status", result.stderr)

    def test_stdin_read_error_cannot_signal_success(self):
        env = {**os.environ, "TERMUX_API_TIMEOUT": "1",
               "TERMUX_APP__AM_SOCKET_SERVER_ENABLED": "false"}
        directory = os.open(self.directory.name, os.O_RDONLY | os.O_DIRECTORY)
        try:
            result = subprocess.run([str(self.client), "Copy", "--es", "literal", 'two words "雪" &'],
                                    stdin=directory, capture_output=True, timeout=5, env=env)
        finally:
            os.close(directory)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"forwarding stdin", result.stderr)


if __name__ == "__main__":
    unittest.main()
