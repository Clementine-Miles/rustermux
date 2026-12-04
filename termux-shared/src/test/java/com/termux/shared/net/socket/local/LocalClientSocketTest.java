package com.termux.shared.net.socket.local;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class LocalClientSocketTest {
    @Test
    public void preservesUtf8SplitAcrossReadsAndStopsAtTerminator() throws IOException {
        byte[] source = "broadcast '雪'\0".getBytes(StandardCharsets.UTF_8);
        var input = new ByteArrayInputStream(source);
        var calls = new AtomicInteger();
        String request = LocalClientSocket.readRequest(chunk -> {
            calls.incrementAndGet();
            // Split the UTF-8 code point across multiple native reads.
            return input.read(chunk, 0, 1);
        });
        assertEquals("broadcast '雪'", request);
        assertEquals(source.length, calls.get());
    }

    @Test
    public void acceptsEndOfStreamFraming() throws IOException {
        var input = new ByteArrayInputStream("to-uri".getBytes(StandardCharsets.UTF_8));
        assertEquals("to-uri", LocalClientSocket.readRequest(chunk -> Math.max(input.read(chunk), 0)));
    }

    @Test
    public void rejectsMalformedUtf8BeforeTheTerminator() {
        var input = new ByteArrayInputStream(new byte[]{(byte) 0xc2, 0, 'x'});
        assertThrows(IOException.class, () ->
            LocalClientSocket.readRequest(chunk -> Math.max(input.read(chunk), 0)));
    }

    @Test
    public void ignoresBytesFollowingTheFirstTerminator() throws IOException {
        var input = new ByteArrayInputStream(new byte[]{'x', 0, (byte) 0xff});
        assertEquals("x", LocalClientSocket.readRequest(chunk -> Math.max(input.read(chunk), 0)));
    }

    @Test
    public void rejectsRequestsAboveTheBinderBudget() {
        assertThrows(IOException.class, () -> LocalClientSocket.readRequest(chunk -> {
            Arrays.fill(chunk, (byte) 'a');
            return chunk.length;
        }));
    }
}
