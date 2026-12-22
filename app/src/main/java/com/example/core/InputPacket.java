package com.example.core;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Compact 12-byte binary remote-control packet matching a flat C++ desktop struct:
 *
 * <pre>
 * struct InputPacket {
 *     uint8_t  version;   // offset 0: protocol version (0x01)
 *     uint8_t  type;      // offset 1: event type (0..8)
 *     uint8_t  code;      // offset 2: pointerId OR global action code
 *     uint8_t  flags;     // offset 3: reserved bitflags
 *     float    x;         // offset 4: normalized X (0.0f..1.0f) OR ping timestamp low bits
 *     float    y;         // offset 8: normalized Y (0.0f..1.0f) OR ping seq / high bits
 * }; // total = 12 bytes, little-endian
 * </pre>
 *
 * No JSON serialization — zero string allocations on the hot touch-forwarding path.
 */
public final class InputPacket {

    public static final int PACKET_SIZE = 12;
    public static final byte PROTOCOL_VERSION = 1;

    // Touch & control event types
    public static final byte TYPE_DOWN = 0;
    public static final byte TYPE_MOVE = 1;
    public static final byte TYPE_UP = 2;
    public static final byte TYPE_CANCEL = 3;
    public static final byte TYPE_TAP = 4;
    public static final byte TYPE_LONG_PRESS = 5;
    public static final byte TYPE_GLOBAL_ACTION = 6;
    public static final byte TYPE_PING = 7;
    public static final byte TYPE_PONG = 8;

    // Global Android navigation action codes (carried in byte 2 when type == TYPE_GLOBAL_ACTION)
    public static final byte ACTION_BACK = 1;
    public static final byte ACTION_HOME = 2;
    public static final byte ACTION_RECENTS = 3;
    public static final byte ACTION_NOTIFICATIONS = 4;
    public static final byte ACTION_QUICK_SETTINGS = 5;

    // Bit flags (byte 3)
    public static final byte FLAG_NONE = 0;
    public static final byte FLAG_CONTROL_ACTIVE = 1;

    public final byte version;
    public final byte type;
    public final byte code;
    public final byte flags;
    public final float x;
    public final float y;

    public InputPacket(byte version, byte type, byte code, byte flags, float x, float y) {
        this.version = version;
        this.type = type;
        this.code = code;
        this.flags = flags;
        this.x = x;
        this.y = y;
    }

    public static InputPacket touch(byte type, int pointerId, float normalizedX, float normalizedY) {
        byte clampedPointer = (byte) Math.max(0, Math.min(15, pointerId));
        return new InputPacket(
                PROTOCOL_VERSION,
                type,
                clampedPointer,
                FLAG_CONTROL_ACTIVE,
                clamp01(normalizedX),
                clamp01(normalizedY)
        );
    }

    public static InputPacket globalAction(byte actionCode) {
        return new InputPacket(
                PROTOCOL_VERSION,
                TYPE_GLOBAL_ACTION,
                actionCode,
                FLAG_CONTROL_ACTIVE,
                0f,
                0f
        );
    }

    public static InputPacket ping(long monotonicMillis) {
        int low = (int) (monotonicMillis & 0xFFFFFFFFL);
        int high = (int) ((monotonicMillis >>> 32) & 0xFFFFFFFFL);
        return new InputPacket(
                PROTOCOL_VERSION,
                TYPE_PING,
                (byte) 0,
                FLAG_NONE,
                Float.intBitsToFloat(low),
                Float.intBitsToFloat(high)
        );
    }

    public static InputPacket pongFromPing(@NonNull InputPacket pingPacket) {
        return new InputPacket(
                PROTOCOL_VERSION,
                TYPE_PONG,
                pingPacket.code,
                FLAG_NONE,
                pingPacket.x,
                pingPacket.y
        );
    }

    public long extractTimestampMillis() {
        long low = Float.floatToRawIntBits(x) & 0xFFFFFFFFL;
        long high = Float.floatToRawIntBits(y) & 0xFFFFFFFFL;
        return (high << 32) | low;
    }

    /**
     * Allocates a fresh 12-byte little-endian ByteBuffer containing this packet.
     */
    @NonNull
    public ByteBuffer encode() {
        ByteBuffer buffer = ByteBuffer.allocateDirect(PACKET_SIZE);
        buffer.order(ByteOrder.LITTLE_ENDIAN);
        encodeInto(buffer);
        buffer.flip();
        return buffer;
    }

    /**
     * Zero-allocation encode into an existing buffer with at least 12 bytes remaining.
     */
    public void encodeInto(@NonNull ByteBuffer target) {
        target.order(ByteOrder.LITTLE_ENDIAN);
        target.put(version);
        target.put(type);
        target.put(code);
        target.put(flags);
        if (isTouchEvent()) {
            target.putFloat(clamp01(x));
            target.putFloat(clamp01(y));
        } else {
            target.putFloat(x);
            target.putFloat(y);
        }
    }

    /**
     * Decodes and validates a 12-byte little-endian packet. Returns null if malformed.
     */
    @Nullable
    public static InputPacket decode(@Nullable ByteBuffer source) {
        if (source == null || source.remaining() != PACKET_SIZE) {
            return null;
        }
        ByteBuffer view = source.slice();
        view.order(ByteOrder.LITTLE_ENDIAN);

        byte version = view.get();
        if (version != PROTOCOL_VERSION) {
            return null;
        }
        byte type = view.get();
        if (type < TYPE_DOWN || type > TYPE_PONG) {
            return null;
        }
        byte code = view.get();
        byte flags = view.get();
        float x = view.getFloat();
        float y = view.getFloat();

        boolean isTouch = type <= TYPE_LONG_PRESS;
        if (isTouch) {
            if (Float.isNaN(x) || Float.isNaN(y) || Float.isInfinite(x) || Float.isInfinite(y)) {
                return null;
            }
            x = clamp01(x);
            y = clamp01(y);
        }
        return new InputPacket(version, type, code, flags, x, y);
    }

    public boolean isFastLane() {
        return type == TYPE_MOVE;
    }

    public boolean isTouchEvent() {
        return type >= TYPE_DOWN && type <= TYPE_LONG_PRESS;
    }

    public static float clamp01(float value) {
        if (Float.isNaN(value) || value < 0f) {
            return 0f;
        }
        return Math.min(value, 1f);
    }
}
