package com.micatechnologies.minecraft.mcmcp.client.tools;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** The bytes of a hand-made mod packet, as a caller writes them (#224). */
class ClientPayloadToolsTest {

    @Test
    void aPayloadIsTakenExactlyAsGivenInBase64OrHex() {
        byte[] expected = {0x00, 0x2a, (byte) 0xff};
        assertArrayEquals(expected, ClientPayloadTools.payloadOf("ACr/", null));
        assertArrayEquals(expected, ClientPayloadTools.payloadOf(null, "00 2a FF"));
        assertArrayEquals(expected, ClientPayloadTools.payloadOf(null, "0x002aff"));
        assertArrayEquals(new byte[0], ClientPayloadTools.payloadOf(null, ""), "an empty packet is a packet");
        assertNull(ClientPayloadTools.payloadOf(null, null), "no bytes: only listen");
    }

    @Test
    void aMalformedPayloadIsRefusedBeforeAnythingIsSent() {
        assertThrows(IllegalArgumentException.class, () -> ClientPayloadTools.payloadOf(null, "0g"));
        assertThrows(IllegalArgumentException.class, () -> ClientPayloadTools.payloadOf(null, "abc"));
        assertThrows(IllegalArgumentException.class, () -> ClientPayloadTools.payloadOf("***", null));
        assertThrows(IllegalArgumentException.class, () -> ClientPayloadTools.payloadOf("AA==", "00"));
    }
}
