package ids.data;

import org.junit.jupiter.api.Test;

import java.util.List;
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
    void textNumberingIsLearnedOnlyFromTheTrainingRows() {
        Schema s = new Schema(new String[]{"proto", "sbytes"}, new boolean[]{true, false});
        String[][] text = {{"udp", "tcp", " tcp ", "sctp"}, null};
        s.fit(text, new int[]{0, 1, 2});                  // row 3 (sctp) plays the test row
        assertEquals(List.of("tcp", "udp"), s.categories(0), "alphabetical, spaces trimmed, sctp not learned");

        double[][] x = new double[4][2];
        s.encodeInto(x, text);
        assertEquals(1, x[0][0]);   // udp
        assertEquals(0, x[1][0]);   // tcp
        assertEquals(-1, x[3][0], "a value seen only outside the training rows gets no number of its own");

        assertArrayEquals(new double[]{1, 42}, s.encode(Map.of("proto", "udp", "sbytes", "42")));
        assertArrayEquals(new double[]{-1, 0}, s.encode(Map.of("proto", "icmp")), "unseen text -> -1, missing number -> 0");
    }

    @Test
    void usingTheSchemaBeforeFittingIsAnError() {
        Schema s = new Schema(new String[]{"proto"}, new boolean[]{true});
        assertThrows(IllegalStateException.class, () -> s.encode(Map.of("proto", "tcp")));
        assertTrue(Schema.numeric(new String[]{"a"}).isFitted(), "all-numeric schemas need no fitting");
    }
}
