package com.example;

import com.example.core.InputPacket;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class InputPacketTest {

    @Test
    public void touchPacketEncodesAndDecodesExact12Bytes() {
        InputPacket original = InputPacket.touch(InputPacket.TYPE_MOVE, 1, 0.42f, 0.78f);
        ByteBuffer buffer = original.encode();
        assertEquals(InputPacket.PACKET_SIZE, buffer.remaining());
        assertTrue(original.isFastLane());

        InputPacket decoded = InputPacket.decode(buffer);
        assertNotNull(decoded);
        assertEquals(InputPacket.PROTOCOL_VERSION, decoded.version);
        assertEquals(InputPacket.TYPE_MOVE, decoded.type);
        assertEquals(1, decoded.code);
        assertEquals(0.42f, decoded.x, 0.0001f);
        assertEquals(0.78f, decoded.y, 0.0001f);
    }

    @Test
    public void globalActionUsesSafeLane() {
        byte[] actions = {
                InputPacket.ACTION_BACK,
                InputPacket.ACTION_HOME,
                InputPacket.ACTION_RECENTS,
                InputPacket.ACTION_NOTIFICATIONS,
                InputPacket.ACTION_QUICK_SETTINGS
        };
        for (byte action : actions) {
            InputPacket packet = InputPacket.globalAction(action);
            assertFalse(packet.isFastLane());
            InputPacket decoded = InputPacket.decode(packet.encode());
            assertNotNull(decoded);
            assertEquals(InputPacket.TYPE_GLOBAL_ACTION, decoded.type);
            assertEquals(action, decoded.code);
        }
    }

    @Test
    public void pingPongPreservesMonotonicTimestamp() {
        long[] timestamps = {0L, 12345L, 98765432101L, 0x0000FFFF_FFFFFFFFL};
        for (long ts : timestamps) {
            InputPacket ping = InputPacket.ping(ts);
            InputPacket pong = InputPacket.pongFromPing(ping);
            InputPacket decoded = InputPacket.decode(pong.encode());
            assertNotNull(decoded);
            assertEquals(InputPacket.TYPE_PONG, decoded.type);
            assertEquals(ts, decoded.extractTimestampMillis());
        }
    }

    @Test
    public void rejectsMalformedNaNInfinityVersionAndType() {
        assertNull(InputPacket.decode(null));
        assertNull(InputPacket.decode(ByteBuffer.allocate(4)));
        assertNull(InputPacket.decode(ByteBuffer.allocate(16)));

        // Wrong protocol version
        ByteBuffer badVer = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        badVer.put((byte) 99).put(InputPacket.TYPE_TAP).put((byte) 0).put((byte) 0)
                .putFloat(0.5f).putFloat(0.5f).flip();
        assertNull(InputPacket.decode(badVer));

        // Invalid event type
        ByteBuffer badType = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        badType.put(InputPacket.PROTOCOL_VERSION).put((byte) 42).put((byte) 0).put((byte) 0)
                .putFloat(0.5f).putFloat(0.5f).flip();
        assertNull(InputPacket.decode(badType));

        // NaN and Infinity coordinates must be rejected
        ByteBuffer nanBuf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        nanBuf.put(InputPacket.PROTOCOL_VERSION).put(InputPacket.TYPE_TAP).put((byte) 0).put((byte) 0)
                .putFloat(Float.NaN).putFloat(0.5f).flip();
        assertNull(InputPacket.decode(nanBuf));

        ByteBuffer infBuf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
        infBuf.put(InputPacket.PROTOCOL_VERSION).put(InputPacket.TYPE_MOVE).put((byte) 0).put((byte) 0)
                .putFloat(0.5f).putFloat(Float.POSITIVE_INFINITY).flip();
        assertNull(InputPacket.decode(infBuf));
    }

    @Test
    public void clampsOutOfBoundsCoordsAndPointerIdsAndSupportsZeroAllocEncode() {
        InputPacket low = InputPacket.touch(InputPacket.TYPE_DOWN, -5, -2.5f, -0.01f);
        assertEquals(0, low.code);
        assertEquals(0.0f, low.x, 0.0001f);
        assertEquals(0.0f, low.y, 0.0001f);

        InputPacket high = InputPacket.touch(InputPacket.TYPE_UP, 99, 3.8f, 1.01f);
        assertEquals(15, high.code);
        assertEquals(1.0f, high.x, 0.0001f);
        assertEquals(1.0f, high.y, 0.0001f);

        // Zero-allocation encodeInto reuse
        ByteBuffer reusable = ByteBuffer.allocateDirect(InputPacket.PACKET_SIZE);
        high.encodeInto(reusable);
        reusable.flip();
        InputPacket decoded = InputPacket.decode(reusable);
        assertNotNull(decoded);
        assertEquals(InputPacket.TYPE_UP, decoded.type);
        assertEquals(15, decoded.code);
        assertEquals(1.0f, decoded.x, 0.0001f);
    }
}
