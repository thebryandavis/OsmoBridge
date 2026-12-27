import com.osmobridge.om8.DumlParser;
import com.osmobridge.om8.OsmoEvent;

import java.util.ArrayList;
import java.util.List;

public final class DumlParserTest {
    private static byte[] stickPayload(int joyX, int joyY, int flags0, int flags1) {
        return new byte[] {
            (byte) (joyX & 0xFF), (byte) ((joyX >>> 8) & 0xFF),
            (byte) (joyY & 0xFF), (byte) ((joyY >>> 8) & 0xFF),
            (byte) (flags0 & 0xFF), (byte) ((flags0 >>> 8) & 0xFF),
            (byte) (flags1 & 0xFF), (byte) ((flags1 >>> 8) & 0xFF)
        };
    }

    private static byte[] stickFrame(int joyX, int joyY, int flags0, int flags1) {
        return DumlParser.buildFrame(0x09, 0x04, 0x0001, 0x00,
                DumlParser.CMD_SET_GIMBAL, DumlParser.CMD_ID_HANDHELD_STICK_STATE,
                stickPayload(joyX, joyY, flags0, flags1));
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " — expected: " + expected + ", actual: " + actual);
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    public static void main(String[] args) {
        List<OsmoEvent> events = new ArrayList<>();
        int[] lastStick = new int[4];
        DumlParser parser = new DumlParser(new DumlParser.Listener() {
            @Override
            public void onButtonEvent(OsmoEvent event) {
                events.add(event);
            }

            @Override
            public void onStickUpdate(int joyX, int joyY, int flags0, int flags1) {
                lastStick[0] = joyX;
                lastStick[1] = joyY;
                lastStick[2] = flags0;
                lastStick[3] = flags1;
            }
        });

        // 1. Idle frame: 00 00 00 00 01 00 00 00
        byte[] idle = stickFrame(0, 0, 0x0001, 0x0000);
        assertEq(21, idle.length, "DUML idle frame length");
        parser.feed(idle);
        assertEq(0, events.size(), "Idle frame must emit 0 events");
        assertEq(0, lastStick[0], "Idle joyX");
        assertEq(0, lastStick[1], "Idle joyY");
        assertEq(1, lastStick[2], "Idle flags0");
        assertEq(0, lastStick[3], "Idle flags1");

        // 2. Signed joystick values (-660 Left, +660 Up)
        parser.feed(stickFrame(-660, 660, 0x0001, 0x0000));
        assertEq(-660, lastStick[0], "joyX -660");
        assertEq(660, lastStick[1], "joyY +660");
        assertEq(0, events.size(), "Joystick only must emit 0 events");

        // 3. Garbage + corrupt CRC8 + corrupt CRC16 + valid frame
        byte[] validSwitch1x = stickFrame(0, 0, 0x0001 | (1 << 13), 0);
        byte[] badCrc8 = validSwitch1x.clone();
        badCrc8[3] ^= 0x5A;
        byte[] badCrc16 = validSwitch1x.clone();
        badCrc16[badCrc16.length - 1] ^= 0xFF;

        parser.feed(new byte[] { 0x01, 0x02, 0x03, (byte) 0xFF });
        parser.feed(badCrc8);
        parser.feed(badCrc16);
        assertEq(0, events.size(), "Corrupt frames must not emit events");
        assertTrue(parser.getCrcErrorCount() >= 2, "Expected CRC error count >= 2");

        // 4. Byte-by-byte streaming + edge-triggering on sideE=1
        for (byte b : validSwitch1x) {
            parser.feed(new byte[] { b });
        }
        assertEq(List.of(OsmoEvent.SWITCH_1X), events, "Switch 1x byte-by-byte");

        // Holding sideE=1 across 3 frames must NOT re-emit
        parser.feed(validSwitch1x);
        parser.feed(validSwitch1x);
        parser.feed(validSwitch1x);
        assertEq(1, events.size(), "Held sideE=1 must not re-fire");

        // Return to idle then press again -> fires a second time
        parser.feed(idle);
        parser.feed(validSwitch1x);
        assertEq(2, events.size(), "Second press after release must fire");

        // 5. All button bitfields
        events.clear();
        int[] funcCodes = { 1, 2, 3 };
        OsmoEvent[] funcExpected = { OsmoEvent.M_1X, OsmoEvent.M_2X, OsmoEvent.M_3X };
        for (int i = 0; i < funcCodes.length; i++) {
            parser.feed(idle);
            parser.feed(stickFrame(0, 0, 0x0001 | (funcCodes[i] << 1), 0));
            assertEq(funcExpected[i], events.get(events.size() - 1), "funcA=" + funcCodes[i]);
        }

        int[] trigCodes = { 1, 2, 3, 6 };
        OsmoEvent[] trigExpected = {
            OsmoEvent.TRIGGER_1X, OsmoEvent.TRIGGER_2X, OsmoEvent.TRIGGER_3X, OsmoEvent.TRIGGER_HOLD
        };
        for (int i = 0; i < trigCodes.length; i++) {
            parser.feed(idle);
            parser.feed(stickFrame(0, 0, 0x0001 | (trigCodes[i] << 4), 0));
            assertEq(trigExpected[i], events.get(events.size() - 1), "trigB=" + trigCodes[i]);
        }

        int[] sideCodes = { 1, 2, 3 };
        OsmoEvent[] sideExpected = { OsmoEvent.SWITCH_1X, OsmoEvent.SWITCH_2X, OsmoEvent.SWITCH_3X };
        for (int i = 0; i < sideCodes.length; i++) {
            parser.feed(idle);
            parser.feed(stickFrame(0, 0, 0x0001 | (sideCodes[i] << 13), 0));
            assertEq(sideExpected[i], events.get(events.size() - 1), "sideE=" + sideCodes[i]);
        }

        parser.feed(idle);
        parser.feed(stickFrame(0, 0, 0x0001, 2));
        assertEq(OsmoEvent.WHEEL_2X, events.get(events.size() - 1), "wheelF=2");

        int[] recCodes = { 1, 2, 6, 7 };
        OsmoEvent[] recExpected = {
            OsmoEvent.SHUTTER_1X, OsmoEvent.SHUTTER_2X,
            OsmoEvent.SHUTTER_HOLD_START, OsmoEvent.SHUTTER_HOLD_RELEASE
        };
        for (int i = 0; i < recCodes.length; i++) {
            parser.feed(idle);
            parser.feed(stickFrame(0, 0, 0x0001, recCodes[i] << 3));
            assertEq(recExpected[i], events.get(events.size() - 1), "recordG=" + recCodes[i]);
        }

        // 6. Split chunk boundary across two notifications
        events.clear();
        parser.feed(idle);
        byte[] switch3x = stickFrame(0, 0, 0x0001 | (3 << 13), 0);
        parser.feed(switch3x, 0, 7);
        assertEq(0, events.size(), "Partial chunk must not emit");
        parser.feed(switch3x, 7, switch3x.length - 7);
        assertEq(List.of(OsmoEvent.SWITCH_3X), events, "Split chunk Switch 3x");

        System.out.println("PASS: DumlParserTest (validFrames=" + parser.getValidFrameCount()
                + ", stickFrames=" + parser.getStickFrameCount()
                + ", crcErrors=" + parser.getCrcErrorCount() + ")");
    }
}
