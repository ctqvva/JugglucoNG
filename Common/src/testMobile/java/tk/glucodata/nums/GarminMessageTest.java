package tk.glucodata.nums;

import com.garmin.android.connectiq.ConnectIQ.IQMessageStatus;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

import static consts.consts.*;
import static org.junit.Assert.*;

public class GarminMessageTest {
    private Object sent;
    private final AllData data = new AllData() {
        @Override public boolean realsendmessage(Object message) {
            sent = message;
            return true;
        }
        @Override int currentTail(int base) { return 49; }
        @Override boolean validRange(int base, int start, int end, int firstTime) {
            return end <= 1000 && (start == 0 || firstTime == 0 || firstTime >= 100);
        }
        @Override boolean validReference(int label, int meal) { return label < 4 && meal < 10; }
    };

    private void receive(Object... entries) {
        data.new IQlisten().onMessageReceived(null, null, Arrays.asList(entries), IQMessageStatus.SUCCESS);
    }

    @Test public void rejectsBadCommandsAndReleasesQueueWithoutRecordingActivity() {
        data.setSending(true);
        receive(null, true, List.of(), List.of(false), List.of(STRING), List.of(STRING, 1),
                List.of(START, 1), List.of(SENDERROR, true), List.of(SETENDNUM, true, 1),
                List.of(DELETE, 2, 0), List.of(DELETE, -1, 0), List.of(DELETE, 0, -1),
                List.of(SETENDNUM, 1, Integer.MAX_VALUE), List.of(NOMORENUMS, 0, 1L),
                List.of(GOTNUMS, 1, 5, 4), List.of(DELETED, 0, 1, false), List.of(999));
        assertEquals(0, data.receivedmessage);
        assertFalse(data.isSending());
        assertEquals("", data.infostr);
    }

    @Test public void acknowledgementAfterTailDeletionFinishesChunkedSend() {
        data.usewatch = true;
        data.sendgoal[1] = 100;
        data.setSending(true);
        data.deletelast(1, 49, 100);
        assertNull(sent);
        receive(List.of(GOTNUMS, 1, 0, 50));
        assertTrue(data.receivedmessage > 0);
        assertEquals(0, data.sendgoal[1]);
        assertEquals(List.of(DELETE, 1, 49, 100), sent);
        receive(List.of(DELETED, 1, 49, 100));
        assertFalse(data.isSending());
        assertFalse(data.validCommand(List.of(GOTNUMS, 1, 0, 1001)));
        assertFalse(data.validCommand(List.of(DELETED, 1, 49, 1001)));
    }

    @Test public void rejectsNonpositiveTimesEvenAtTheFirstPosition() {
        for (int time : new int[]{Integer.MIN_VALUE, -1, 0}) {
            assertFalse(data.validCommand(List.of(NUMS, 1, 1, 1, List.of(List.of(time, 1f, 0)))));
        }
    }

    @Test public void laterCommandsSurviveMalformedInputAndUnexpectedRuntimeExceptions() {
        List<Object> broken = new AbstractList<>() {
            @Override public Object get(int index) { throw new IllegalStateException(); }
            @Override public int size() { return 1; }
        };
        receive(List.of(true), broken, List.of(STRING, "ok"));
        assertEquals("ok", data.infostr);
        assertTrue(data.receivedmessage > 0);
        assertFalse(data.isSending());
    }

    @Test public void emptyResponsesAndQueueFailuresDoNotLeaveSendingLatched() {
        data.setSending(true);
        data.new IQlisten().onMessageReceived(null, null, null, IQMessageStatus.SUCCESS);
        assertFalse(data.isSending());
        AllData failing = new AllData() {
            @Override public void nextmessage() {
                setSending(true);
                throw new IllegalStateException();
            }
        };
        failing.new IQlisten().onMessageReceived(null, null, List.of(), IQMessageStatus.SUCCESS);
        assertFalse(failing.isSending());
    }

    @Test public void acceptsBooleanStartAndTreatmentWireFormatIncludingDeletionMarkers() {
        assertTrue(data.validCommand(List.of(START)));
        assertTrue(data.validCommand(List.of(START, false)));
        assertTrue(data.validCommand(List.of(START, true)));
        assertTrue(data.validCommand(List.of(SETENDNUM, 1, 1000)));
        var rows = Arrays.asList(List.of(100, 1f, 0), null, List.of(101, 2f, 1, 3));
        assertTrue(data.validCommand(List.of(NUMS, 0, 3, 1000, rows)));
        assertTrue(data.validCommand(List.of(HAVENUMS, 1, 3, 3, rows)));
    }

    @Test public void badLaterRowRejectsWholeBatchBeforeAnyNativeWrite() {
        var first = List.of(100, 1f, 0);
        for (Object bad : List.of(true, List.of(), List.of(101, 1f), List.of(101, 1, 0),
                List.of(101, Float.NaN, 0), List.of(101, Float.POSITIVE_INFINITY, 0),
                List.of(99, 1f, 0), List.of(101, 1f, true), List.of(101, 1f, 4),
                List.of(101, 1f, 0, true), List.of(101, 1f, 0, 10), List.of(101, 1f, 0, 1, 2))) {
            receive(List.of(NUMS, 0, 2, 2, List.of(first, bad)));
        }
        receive(List.of(NUMS, 0, 1, 2, List.of(List.of(99, 1f, 0))),
                List.of(NUMS, 0, 1, 0, List.of(first)), List.of(NUMS, 1, 2, 2, List.of(first)),
                List.of(HAVENUMS, 0, 1, 1001, List.of(first)), List.of(NUMS, 1, 1, 1, true));
        assertEquals(0, data.receivedmessage);
    }
}
