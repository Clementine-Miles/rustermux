#!/usr/bin/env python3
"""Host regression test for the real native CLI with an Activity Manager fixture."""

import os
import shutil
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


JNI_PROBE = """
package com.termux.shared.net.socket.local;

import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class LocalSocketManager {
    static native int createServerSocket(byte[] path, int backlog);
    static native boolean isStaleFilesystemSocket(byte[] path);
    static native int closeSocket(int fd);
    static native int accept(int fd);
    static native int read(int fd, byte[] data);
    static native int send(int fd, byte[] data);
    static native int setTimeouts(int fd, int millis);
    static native int readPeerCredentials(int fd, int[] credentials);

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        byte[] path = args[1].getBytes(StandardCharsets.UTF_8);
        int server = createServerSocket(path, 8);
        check(server >= 0, "bind");
        try {
            check(createServerSocket(new byte[108], 8) < 0, "reject overlong address");
            check(createServerSocket(path, 0) < 0, "reject invalid backlog");
            check(createServerSocket(path, 8) < 0, "leave existing listener bound");
            check(!isStaleFilesystemSocket(path), "do not unlink live socket");
            int probe = accept(server);
            check(probe >= 0 && closeSocket(probe) == 0, "close liveness probe");

            try (var peer = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                peer.connect(UnixDomainSocketAddress.of(args[1]));
                int client = accept(server);
                check(client >= 0, "accept");
                try {
                    int[] credentials = new int[3];
                    check(readPeerCredentials(client, credentials) == 0 &&
                        credentials[0] == ProcessHandle.current().pid(), "SO_PEERCRED");
                    check(setTimeouts(client, -1) < 0 && setTimeouts(client, 1000) == 0, "timeouts");
                    byte[] bytes = {0, 1, (byte) 0xff};
                    ByteBuffer request = ByteBuffer.wrap(bytes);
                    while (request.hasRemaining()) peer.write(request);
                    byte[] received = new byte[3];
                    int offset = 0;
                    while (offset < received.length) {
                        byte[] chunk = new byte[received.length - offset];
                        int count = read(client, chunk);
                        check(count > 0, "read");
                        System.arraycopy(chunk, 0, received, offset, count);
                        offset += count;
                    }
                    check(Arrays.equals(bytes, received), "request byte boundaries");
                    check(send(client, bytes) == 0, "send");
                    ByteBuffer reply = ByteBuffer.allocate(bytes.length);
                    while (reply.hasRemaining()) check(peer.read(reply) > 0, "read reply");
                    check(Arrays.equals(bytes, reply.array()), "reply byte boundaries");
                    peer.shutdownOutput();
                    check(read(client, received) == 0, "EOF");
                } finally {
                    closeSocket(client);
                }
            }
        } finally {
            closeSocket(server);
        }
        check(isStaleFilesystemSocket(path), "recognize refused stale socket");
    }
}
"""


PTY_PROBE = r"""
package com.termux.process;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

public class JNI {
    static native int spawn(byte[] executable, byte[] cwd, byte[][] argv, byte[][] environment,
                            int[] result, int rows, int cols, int width, int height);
    static native int spawnWithoutTerminal(byte[] executable, byte[] cwd, byte[][] argv, byte[][] environment, int[] result);
    static native void closeMaster(int fd);
    static native int observeExit(int pid);
    static native int reap(int pid, int[] status);
    static native int signal(int pid, int signal);

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    private static void checkMasterCloseKeepsChildWaitable(Path fixtureDirectory) throws Exception {
        Path ready = fixtureDirectory.resolve("pty-child-ready");
        Path release = fixtureDirectory.resolve("pty-child-release");
        byte[][] argv = {bytes("sh"), bytes("-c"),
            bytes("trap '' HUP; : > \"$1\"; while [ ! -e \"$2\" ]; do /bin/sleep 0.01; done; exit 44"),
            bytes("fixture"), bytes(ready.toString()), bytes(release.toString())};
        int[] result = new int[3];
        int[] status = new int[1];
        int descriptor = spawn(bytes("/bin/sh"), bytes("/"), argv, new byte[0][], result, 24, 80, 8, 16);
        check(descriptor >= 0 && result[0] > 0, "spawn child that survives hangup");
        boolean waitConsumed = false;
        try {
            Path master = Path.of("/proc/self/fd", Integer.toString(descriptor));
            check(Files.isSymbolicLink(master), "PTY master descriptor was handed off");
            long started = System.nanoTime();
            while (!Files.exists(ready)) {
                check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(3), "child did not install its hangup handler");
                Thread.sleep(10);
            }
            closeMaster(descriptor);
            descriptor = -1;
            check(!Files.isSymbolicLink(master), "PTY master descriptor closed");
            Files.createFile(release);
            check(observeExit(result[0]) == 0, "master closure must not consume child ownership");
            int waitResult = reap(result[0], status);
            waitConsumed = waitResult == 0 || waitResult == -10;
            check(waitResult == 0 && status[0] == 44, "the child completed independently after PTY closure");
        } finally {
            if (descriptor >= 0) closeMaster(descriptor);
            if (!waitConsumed) {
                signal(result[0], 9);
                reap(result[0], status);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        checkMasterCloseKeepsChildWaitable(Path.of(args[1]).getParent());
        int[] result = new int[3];
        int[] status = new int[1];
        check(signal(0, 9) == -22 && signal(-1, 9) == -22, "reject non-child signal targets");
        byte[][] argv = {
            bytes("custom-shell-name"), bytes("-c"),
            bytes("test -t 0 && test -t 1 && : </dev/tty && " +
                  "test \"$1\" = '' && test \"$2\" = 'two words 雪' && exit 42"),
            bytes("test"), bytes(""), bytes("two words 雪")
        };
        int descriptor = spawn(bytes("/bin/sh"), bytes("/"), argv, new byte[0][], result, 24, 80, 8, 16);
        check(descriptor >= 0 && result[0] > 0, "spawn: " + Arrays.toString(result));
        try {
            check(observeExit(result[0]) == 0, "observeExit");
            check(reap(result[0], status) == 0 && status[0] == 42, "controlling terminal and argv boundaries");
            check(reap(result[0], status) == -10, "the direct child can only be reaped once");
        } finally {
            closeMaster(descriptor);
        }

        check(spawn(bytes("/nonexistent-rustermux-command"), bytes("/"), argv, new byte[0][],
              result, 24, 80, 8, 16) < 0 && result[0] > 0 && result[2] == 2,
              "exec failure reports ENOENT and transfers only child ownership");
        check(reap(result[0], status) == 0 && status[0] == 127, "failed PTY launch has a waitable child");

        byte[][] detached = {bytes("/bin/sh"), bytes("-c"),
            bytes("test ! -t 0 && test ! -t 1 && test ! -t 2 && exit 43")};
        check(spawnWithoutTerminal(bytes("/bin/sh"), bytes("/"), detached, new byte[0][], result) == 0,
            "background launch");
        check(result[0] > 0 && reap(result[0], status) == 0 && status[0] == 43, "background streams have no terminal");

        Path script = Path.of(args[1]).resolveSibling("no-shebang");
        Files.writeString(script, "exit 99");
        check(script.toFile().setExecutable(true), "prepare plain text executable");
        byte[] path = bytes(script.toString());
        check(spawnWithoutTerminal(path, bytes("/"), new byte[][]{path}, new byte[0][], result) < 0 &&
            result[0] > 0 && result[2] == 8, "background execution must report ENOEXEC without shell fallback");
        check(reap(result[0], status) == 0 && status[0] == 127, "failed background launch has a waitable child");

        try {
            spawnWithoutTerminal(bytes("/bin/sh"), bytes("/"), detached, new byte[0][], new int[2]);
            throw new AssertionError("short startup result buffer accepted");
        } catch (IllegalArgumentException expected) {
            // Invalid bridge inputs fail before creating a child.
        }
        try {
            spawnWithoutTerminal(bytes("/bin/sh"), bytes("/"), new byte[][]{bytes("sh\0x")}, new byte[0][], result);
            throw new AssertionError("embedded NUL accepted");
        } catch (IllegalArgumentException expected) {
            // The native bridge also validates direct inputs.
        }
    }
}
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


    def run_jni_probe(self, class_name, fixture_text, relative_source, compiler, standard):
        javac = shutil.which("javac")
        if os.getenv("JAVA_HOME"):
            javac = Path(os.environ["JAVA_HOME"]) / "bin/javac"
        self.assertIsNotNone(javac, "JNI transport tests require a JDK")
        javac = Path(javac).resolve()
        java = javac.with_name("java")
        include = javac.parents[1] / "include"
        source = SOURCE.parents[5] / relative_source
        directory = Path(self.directory.name)
        short_name = class_name.rsplit(".", 1)[1]
        library = directory / f"lib{short_name}.so"
        subprocess.run([compiler, standard, "-Wall", "-Wextra", "-Werror",
                        "-fPIC", "-shared", "-I", str(include), "-I", str(include / "linux"),
                        str(source), "-o", str(library)], check=True)
        fixture = directory / f"{short_name}.java"
        fixture.write_text(fixture_text, encoding="utf-8")
        subprocess.run([str(javac), "-d", str(directory), str(fixture)], check=True)
        subprocess.run([str(java), "--enable-native-access=ALL-UNNAMED", "-cp", str(directory), class_name,
                        str(library), str(directory / "am.sock")], check=True, timeout=10)

    def test_local_socket_jni_errno_and_descriptor_contract(self):
        self.run_jni_probe("com.termux.shared.net.socket.local.LocalSocketManager", JNI_PROBE,
                           "termux-shared/src/main/cpp/local-socket.cpp", os.getenv("CXX", "c++"), "-std=c++17")

    def test_pty_jni_spawn_and_reap_contract(self):
        self.run_jni_probe("com.termux.process.JNI", PTY_PROBE,
                           "process-core/src/main/jni/termux.c", os.getenv("CC", "cc"), "-std=c11")


if __name__ == "__main__":
    unittest.main()
