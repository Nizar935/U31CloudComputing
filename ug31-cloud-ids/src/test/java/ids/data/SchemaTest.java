package ids.data;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SchemaTest {
    @Test
    void parsesTheOddValuesFoundInUnswNb15() {
        assertEquals(0, Schema.parseNumeric(""));
        assertEquals(0, Schema.parseNumeric(" "));
        assertEquals(0, Schema.parseNumeric("-"));
        assertEquals(0xcc09, Schema.parseNumeric("0xcc09"));
        assertEquals(1.5, Schema.parseNumeric(" 1.5 "));
    }

    @Test
    void nominalCodesAreFixedAfterLoadingAndUnseenValuesBecomeMinusOne() {
        Schema s = new Schema(new String[]{"proto", "sbytes"}, new boolean[]{true, false});
        assertEquals(0, s.learn(0, "tcp"));
        assertEquals(1, s.learn(0, "udp"));
        assertEquals(0, s.learn(0, " tcp "));
        assertArrayEquals(new double[]{1, 42}, s.encode(Map.of("proto", "udp", "sbytes", "42")));
        assertArrayEquals(new double[]{-1, 0}, s.encode(Map.of("proto", "sctp")), "unseen text -> -1, missing number -> 0");
    }
}
