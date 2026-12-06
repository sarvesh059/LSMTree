package lsmtree;

import constants.FileConstants;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

public class ManifestSequenceTest extends RecoveryTestBase {
    @Test
    void aGapInTheSequenceNumbersOpens() throws IOException{
        List<Path> segmentFiles = flushThreeSegments();
        byte[] manifestBytes = Files.readAllBytes(manifest());
        List<Integer> starts = recordStarts(manifestBytes);
        assertEquals(4, starts.size(), "precondition: the open's snapshot plus one record per flush");

        // Shift the middle record and every record after it up by one: the only fault is the skipped number.
        for(int i = 2; i < starts.size(); i++){
            renumber(manifestBytes, starts.get(i), sequenceAt(manifestBytes, starts.get(i)) + 1);
        }
        Files.write(manifest(), manifestBytes);
        long highest = sequenceAt(manifestBytes, starts.getLast());

        try(LSMTree<Integer> tree = openTree()){
            for(int key = 1; key <= 3; key++){
                assertArrayEquals(value(key), tree.get(key), "key " + key + ": a gap is not damage, so every record must replay");
            }
        }
        assertAllExist(segmentFiles, "a gap must not cost any segment its files");
        byte[] snapshot = Files.readAllBytes(manifest());
        assertEquals(List.of(highest + 1), recordStarts(snapshot).stream().map(start -> sequenceAt(snapshot, start)).toList(),
                "the snapshot at open must number on from the highest record, not from the gap");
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

    @Test
    void aSnapshotThatFailsAfterTakingItsNumberStillLeavesAStoreThatReopens() throws IOException{
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
        }

        Files.write(dir.resolve(FileConstants.MANIFEST_FILE_NAME + ".tmp"), new byte[0]);
        assertTrue(dir.toFile().setWritable(false), "precondition: could not make the directory read-only");
        LSMTree<Integer> tree;
        try{
            assumeFalse(Files.isWritable(dir), "running as root: directory permissions are not enforced");
            tree = openTree();
        }finally{
            dir.toFile().setWritable(true);
        }

        try(tree){
            tree.put(2, value(2));
            tree.flush();
        }

        try(LSMTree<Integer> reopened = openTree()){
            assertArrayEquals(value(1), reopened.get(1), "key 1 was committed before the failed snapshot");
            assertArrayEquals(value(2), reopened.get(2), "key 2's record follows a number the failed snapshot used up, and must still be accepted");
        }
    }
}
