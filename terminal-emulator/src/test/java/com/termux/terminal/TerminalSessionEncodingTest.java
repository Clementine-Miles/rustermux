package com.termux.terminal;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;

public class TerminalSessionEncodingTest {

    @Test
    public void encodesNativeArgumentWithoutChangingItsBoundaries() {
        assertArrayEquals(new byte[]{' ', '\'', '"', '$', ';', (byte) 0xf0, (byte) 0x9f, (byte) 0x98, (byte) 0x80},
            TerminalSession.encodeProcessString(" '\"$;\ud83d\ude00"));
        assertArrayEquals(new byte[0], TerminalSession.encodeProcessString(""));
    }

    @Test
    public void rejectsEmbeddedNulAndUnpairedSurrogates() {
        assertThrows(IllegalArgumentException.class, () -> TerminalSession.encodeProcessString("before\u0000after"));
        assertThrows(IllegalArgumentException.class, () -> TerminalSession.encodeProcessString("\ud83d"));
    }
}
