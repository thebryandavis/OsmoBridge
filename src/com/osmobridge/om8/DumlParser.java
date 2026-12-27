package com.osmobridge.om8;

/**
 * Pure-Java streaming parser for DJI DUML v1 packets over BLE GATT (0xfff0/0xfff4).
 * Zero Android dependencies so it can be unit-tested directly on a host JVM.
 */
public final class DumlParser {
    public static final int SOF = 0x55;
    public static final int MIN_FRAME_LEN = 13;
    public static final int MAX_FRAME_LEN = 512;
    public static final int CMD_SET_GIMBAL = 0x04;
    public static final int CMD_ID_HANDHELD_STICK_STATE = 0x57;

    private static final int CRC8_INIT = 0x77;
    private static final int CRC8_POLY_REFLECTED = 0x8C;
    private static final int CRC16_INIT = 0x3692;
    private static final int CRC16_POLY_REFLECTED = 0x8408;

    private static final int[] CRC8_TABLE = new int[256];
    private static final int[] CRC16_TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int c8 = i;
            for (int b = 0; b < 8; b++) {
                if ((c8 & 1) != 0) {
                    c8 = (c8 >>> 1) ^ CRC8_POLY_REFLECTED;
                } else {
                    c8 = (c8 >>> 1);
                }
            }
            CRC8_TABLE[i] = c8 & 0xFF;

            int c16 = i;
            for (int b = 0; b < 8; b++) {
                if ((c16 & 1) != 0) {
                    c16 = (c16 >>> 1) ^ CRC16_POLY_REFLECTED;
                } else {
                    c16 = (c16 >>> 1);
                }
            }
            CRC16_TABLE[i] = c16 & 0xFFFF;
        }
    }

    public interface Listener {
        void onButtonEvent(OsmoEvent event);

        default void onStickUpdate(int joyX, int joyY, int flags0, int flags1) {
        }

        default void onRawFrame(int cmdSet, int cmdId, byte[] payload) {
        }

        default void onFrameError(String reason) {
        }
    }

    private final Listener listener;
    private final byte[] buf = new byte[2048];
    private int bufLen = 0;

    private int prevFuncA = 0;
    private int prevTrigB = 0;
    private int prevSideE = 0;
    private int prevWheelF = 0;
    private int prevRecordG = 0;

    private long validFrameCount = 0;
    private long stickFrameCount = 0;
    private long crcErrorCount = 0;

    public DumlParser(Listener listener) {
        this.listener = listener;
    }

    public void reset() {
        bufLen = 0;
        prevFuncA = 0;
        prevTrigB = 0;
        prevSideE = 0;
        prevWheelF = 0;
        prevRecordG = 0;
    }

    public long getValidFrameCount() {
        return validFrameCount;
    }

    public long getStickFrameCount() {
        return stickFrameCount;
    }

    public long getCrcErrorCount() {
        return crcErrorCount;
    }

    public static int computeCrc8(byte[] data, int offset, int length) {
        int crc = CRC8_INIT;
        for (int i = 0; i < length; i++) {
            crc = CRC8_TABLE[(crc ^ (data[offset + i] & 0xFF)) & 0xFF];
        }
        return crc & 0xFF;
    }

    public static int computeCrc16(byte[] data, int offset, int length) {
        int crc = CRC16_INIT;
        for (int i = 0; i < length; i++) {
            int b = data[offset + i] & 0xFF;
            crc = ((crc >>> 8) ^ CRC16_TABLE[(crc ^ b) & 0xFF]) & 0xFFFF;
        }
        return crc & 0xFFFF;
    }

    /**
     * Builds a valid DUML v1 frame for testing or outbound commands.
     */
    public static byte[] buildFrame(int sender, int receiver, int seq, int cmdType,
                                    int cmdSet, int cmdId, byte[] payload) {
        int payloadLen = payload == null ? 0 : payload.length;
        int totalLen = 13 + payloadLen;
        byte[] frame = new byte[totalLen];
        frame[0] = (byte) SOF;
        frame[1] = (byte) (totalLen & 0xFF);
        frame[2] = (byte) (((totalLen >>> 8) & 0x03) | (1 << 2));
        frame[3] = (byte) computeCrc8(frame, 0, 3);
        frame[4] = (byte) (sender & 0xFF);
        frame[5] = (byte) (receiver & 0xFF);
        frame[6] = (byte) (seq & 0xFF);
        frame[7] = (byte) ((seq >>> 8) & 0xFF);
        frame[8] = (byte) (cmdType & 0xFF);
        frame[9] = (byte) (cmdSet & 0xFF);
        frame[10] = (byte) (cmdId & 0xFF);
        if (payloadLen > 0) {
            System.arraycopy(payload, 0, frame, 11, payloadLen);
        }
        int crc16 = computeCrc16(frame, 0, totalLen - 2);
        frame[totalLen - 2] = (byte) (crc16 & 0xFF);
        frame[totalLen - 1] = (byte) ((crc16 >>> 8) & 0xFF);
        return frame;
    }

    public void feed(byte[] data) {
        if (data != null && data.length > 0) {
            feed(data, 0, data.length);
        }
    }

    public void feed(byte[] data, int offset, int length) {
        if (data == null || length <= 0) {
            return;
        }
        int pos = offset;
        int remaining = length;
        while (remaining > 0) {
            int space = buf.length - bufLen;
            if (space == 0) {
                // Buffer saturated with garbage; discard oldest half.
                consume(bufLen / 2);
                space = buf.length - bufLen;
            }
            int toCopy = Math.min(remaining, space);
            System.arraycopy(data, pos, buf, bufLen, toCopy);
            bufLen += toCopy;
            pos += toCopy;
            remaining -= toCopy;
            parseBuffer();
        }
    }

    private void parseBuffer() {
        while (bufLen > 0) {
            int sofIdx = -1;
            for (int i = 0; i < bufLen; i++) {
                if ((buf[i] & 0xFF) == SOF) {
                    sofIdx = i;
                    break;
                }
            }
            if (sofIdx < 0) {
                bufLen = 0;
                return;
            }
            if (sofIdx > 0) {
                consume(sofIdx);
            }
            if (bufLen < 4) {
                return;
            }

            int frameLen = (buf[1] & 0xFF) | ((buf[2] & 0x03) << 8);
            int version = (buf[2] >>> 2) & 0x3F;
            if (version != 1 || frameLen < MIN_FRAME_LEN || frameLen > MAX_FRAME_LEN) {
                consume(1);
                continue;
            }

            int expectedCrc8 = computeCrc8(buf, 0, 3);
            int actualCrc8 = buf[3] & 0xFF;
            if (expectedCrc8 != actualCrc8) {
                crcErrorCount++;
                if (listener != null) {
                    listener.onFrameError("CRC8 mismatch");
                }
                consume(1);
                continue;
            }

            if (bufLen < frameLen) {
                return;
            }

            int expectedCrc16 = computeCrc16(buf, 0, frameLen - 2);
            int actualCrc16 = (buf[frameLen - 2] & 0xFF) | ((buf[frameLen - 1] & 0xFF) << 8);
            if (expectedCrc16 != actualCrc16) {
                crcErrorCount++;
                if (listener != null) {
                    listener.onFrameError("CRC16 mismatch");
                }
                consume(1);
                continue;
            }

            validFrameCount++;
            int cmdSet = buf[9] & 0xFF;
            int cmdId = buf[10] & 0xFF;
            int payloadLen = frameLen - 13;
            byte[] payload = new byte[payloadLen];
            if (payloadLen > 0) {
                System.arraycopy(buf, 11, payload, 0, payloadLen);
            }

            consume(frameLen);
            dispatchFrame(cmdSet, cmdId, payload);
        }
    }

    private void dispatchFrame(int cmdSet, int cmdId, byte[] payload) {
        if (listener != null) {
            listener.onRawFrame(cmdSet, cmdId, payload);
        }
        if (cmdSet == CMD_SET_GIMBAL && cmdId == CMD_ID_HANDHELD_STICK_STATE && payload.length >= 8) {
            stickFrameCount++;
            decodeStickState(payload);
        }
    }

    private void decodeStickState(byte[] p) {
        int joyX = (short) ((p[0] & 0xFF) | ((p[1] & 0xFF) << 8));
        int joyY = (short) ((p[2] & 0xFF) | ((p[3] & 0xFF) << 8));
        int flags0 = (p[4] & 0xFF) | ((p[5] & 0xFF) << 8);
        int flags1 = (p[6] & 0xFF) | ((p[7] & 0xFF) << 8);

        if (listener != null) {
            listener.onStickUpdate(joyX, joyY, flags0, flags1);
        }

        int funcA = (flags0 >>> 1) & 0x07;
        int trigB = (flags0 >>> 4) & 0x07;
        int sideE = (flags0 >>> 13) & 0x07;
        int wheelF = flags1 & 0x07;
        int recordG = (flags1 >>> 3) & 0x07;

        if (funcA != prevFuncA) {
            prevFuncA = funcA;
            if (funcA == 1) emit(OsmoEvent.M_1X);
            else if (funcA == 2) emit(OsmoEvent.M_2X);
            else if (funcA == 3) emit(OsmoEvent.M_3X);
        }

        if (trigB != prevTrigB) {
            prevTrigB = trigB;
            if (trigB == 1) emit(OsmoEvent.TRIGGER_1X);
            else if (trigB == 2) emit(OsmoEvent.TRIGGER_2X);
            else if (trigB == 3) emit(OsmoEvent.TRIGGER_3X);
            else if (trigB == 6) emit(OsmoEvent.TRIGGER_HOLD);
        }

        if (sideE != prevSideE) {
            prevSideE = sideE;
            if (sideE == 1) emit(OsmoEvent.SWITCH_1X);
            else if (sideE == 2) emit(OsmoEvent.SWITCH_2X);
            else if (sideE == 3) emit(OsmoEvent.SWITCH_3X);
        }

        if (wheelF != prevWheelF) {
            prevWheelF = wheelF;
            if (wheelF == 2) emit(OsmoEvent.WHEEL_2X);
        }

        if (recordG != prevRecordG) {
            prevRecordG = recordG;
            if (recordG == 1) emit(OsmoEvent.SHUTTER_1X);
            else if (recordG == 2) emit(OsmoEvent.SHUTTER_2X);
            else if (recordG == 6) emit(OsmoEvent.SHUTTER_HOLD_START);
            else if (recordG == 7) emit(OsmoEvent.SHUTTER_HOLD_RELEASE);
        }
    }

    private void emit(OsmoEvent event) {
        if (listener != null) {
            listener.onButtonEvent(event);
        }
    }

    private void consume(int count) {
        if (count >= bufLen) {
            bufLen = 0;
            return;
        }
        System.arraycopy(buf, count, buf, 0, bufLen - count);
        bufLen -= count;
    }
}
