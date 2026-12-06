package lsmtree;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
public class ManifestSequenceTest extends RecoveryTestBase {
    @Test
    void aGapInTheSequenceNumbersRefusesToOpen() throws IOException{
        List<Path> segmentFiles = flushThreeSegments();
        byte[] manifestBytes = Files.readAllBytes(manifest());
        List<Integer> starts = recordStarts(manifestBytes);
        assertEquals(4, starts.size(), "precondition: the open's snapshot plus one record per flush");

        // Shift the middle record and every record after it up by one: the only fault is the skipped number.
        for(int i = 2; i < starts.size(); i++){
            renumber(manifestBytes, starts.get(i), sequenceAt(manifestBytes, starts.get(i)) + 1);
        }
        Files.write(manifest(), manifestBytes);

        assertRefusedTwiceAndNothingDeleted(segmentFiles, "intact records from the middle on, numbered one too high");
    }

    @Test
    void aSequenceNumberThatDoesNotIncreaseRefusesToOpen() throws IOException{
        List<Path> segmentFiles = flushThreeSegments();
        byte[] manifestBytes = Files.readAllBytes(manifest());
        List<Integer> starts = recordStarts(manifestBytes);
        assertEquals(4, starts.size(), "precondition: the open's snapshot plus one record per flush");

        // Shift the middle record and every record after it down by one: the only fault is the repeated number.
        for(int i = 2; i < starts.size(); i++){
            renumber(manifestBytes, starts.get(i), sequenceAt(manifestBytes, starts.get(i)) - 1);
        }
        Files.write(manifest(), manifestBytes);

        assertRefusedTwiceAndNothingDeleted(segmentFiles, "intact records from the middle on, numbered one too low");
    }

    @Test
    void sequenceNumbersContinueAcrossTheSnapshotAtOpen() throws IOException{
        flushThreeSegments();
        byte[] before = Files.readAllBytes(manifest());
        List<Integer> startsBefore = recordStarts(before);
        long lastBefore = sequenceAt(before, startsBefore.getLast());

        try(LSMTree<Integer> tree = openTree()){
            tree.put(4, value(4));
            tree.flush();
        }

        byte[] after = Files.readAllBytes(manifest());
        List<Long> numbersAfter = recordStarts(after).stream().map(start -> sequenceAt(after, start)).toList();
        assertEquals(List.of(lastBefore + 1, lastBefore + 2), numbersAfter,
                "the snapshot takes the next number after the old file's last, and the flush the one after that");
    }
}
