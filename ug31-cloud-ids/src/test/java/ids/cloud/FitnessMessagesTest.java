package ids.cloud;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FitnessMessagesTest {

    @Test
    void dataFileKeepsEveryValueExactly() throws IOException {
        double[][] xTr = {{0.0, 1.0, Math.PI}, {1e-300, -2.5, 0.123456789012345}};
        int[] yTr = {3, 0};
        double[][] xVal = {{0.5, 0.25, 0.125}};
        int[] yVal = {1};
        FitnessData back = FitnessData.decode(new ByteArrayInputStream(FitnessData.encode(new FitnessData(xTr, yTr, xVal, yVal))));
        assertArrayEquals(xTr[0], back.xTrain()[0], 0.0);
        assertArrayEquals(xTr[1], back.xTrain()[1], 0.0);
        assertArrayEquals(yTr, back.yTrain());
        assertArrayEquals(xVal[0], back.xVal()[0], 0.0);
        assertArrayEquals(yVal, back.yVal());
        assertEquals(3, back.features());
    }

    @Test
    void notADataFileIsRejected() {
        assertThrows(IOException.class, () -> FitnessData.decode(new ByteArrayInputStream("hello".getBytes())));
    }

    @Test
    void jobRoundTrip() {
        FitnessJob.Job j = new FitnessJob.Job("goaga-1", 3, 7, "goaga/goaga-1/data.bin.gz", "0110", 0.01, "smile", 10, 42L);
        assertEquals(j, FitnessJob.parseJob(FitnessJob.toJson(j)));
    }

    @Test
    void resultRoundTrip() {
        FitnessJob.Result r = new FitnessJob.Result("goaga-1", 3, 7, 0.981, 0.975, 4.25, "ip-10-0-0-1");
        assertEquals(r, FitnessJob.parseResult(FitnessJob.toJson(r)));
    }

    @Test
    void brokenJobsAreRejected() {
        for (String bad : List.of("not json", "[]", "{\"run\":\"r\",\"data\":\"d\",\"model\":\"smile\"}",
                "{\"run\":\"r\",\"data\":\"d\",\"model\":\"smile\",\"mask\":\"01x\"}")) {
            assertThrows(IllegalArgumentException.class, () -> FitnessJob.parseJob(bad), bad);
        }
    }

    @Test
    void idealSpeedupFollowsTheBatchSizes() {
        List<Integer> batches = List.of(15, 3, 1, 1);           // 20 subsets
        assertEquals(1.0, CloudFitness.idealSpeedup(batches, 1), 1e-9);
        assertEquals(20.0 / 12, CloudFitness.idealSpeedup(batches, 2), 1e-9); // 8 + 2 + 1 + 1 rounds
        assertEquals(20.0 / 5, CloudFitness.idealSpeedup(batches, 8), 1e-9);  // 2 + 1 + 1 + 1 rounds
    }

    @Test
    void accountIsReadFromTheQueueUrl() {
        assertEquals("685574073060", CloudFitness.accountFromQueueUrl("https://sqs.us-east-1.amazonaws.com/685574073060/ug31-fitness-jobs"));
    }
}
