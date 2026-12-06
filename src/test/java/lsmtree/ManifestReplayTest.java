package lsmtree;

import core.Segment;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
public class ManifestReplayTest extends RecoveryTestBase {
    @Test
    void aCompactionAppendsExactlyOneRecordAndKeepsTheOldBytes() throws IOException{
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
            tree.put(2, value(2));
            tree.flush();
            byte[] before = Files.readAllBytes(manifest());

            tree.sharedCompactionLogic(tree.segments());
            byte[] after = Files.readAllBytes(manifest());

            assertArrayEquals(before, Arrays.copyOf(after, before.length),
                    "a compaction must append, leaving every byte already written untouched");
            assertEquals(recordStarts(before).size() + 1, recordStarts(after).size(),
                    "one logical change is one record, however many segments it removes and adds");
            assertEquals(tree.segments().stream().map(segment -> segment.getDataFile().getName()).toList(),
                    openManifest().readAll(),
                    "replaying the manifest must give exactly the segments live in memory");
        }
    }

    @Test
    void aCompactedStoreReopensWithTheMergedSegmentOnly() throws IOException{
        // A holds 1 and an old 2; B holds the newer 2. After compacting A and B, only the merged output is live.
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(10));
            tree.put(2, value(20));
            tree.flush();
            tree.put(2, value(21));
            tree.flush();
            assertEquals(2, tree.segmentCount(), "precondition: two segments to compact");

            tree.sharedCompactionLogic(tree.segments());
            assertEquals(1, tree.segmentCount(), "precondition: the compaction merged them into one");
        }

        try(LSMTree<Integer> tree = openTree()){
            assertEquals(1, tree.segmentCount(), "reopen must not bring back the compacted inputs");
            assertArrayEquals(value(10), tree.get(1));
            assertArrayEquals(value(21), tree.get(2), "the newer value must win after reopen");
        }
    }

    @Test
    void replayingTheManifestGivesTheSegmentsLiveInMemory() throws IOException{
        // A fixed seed keeps the sequence of flushes and compactions the same on every run.
        Random random = new Random(20261126L);
        Map<Integer, byte[]> expected = new HashMap<>();
        LSMTree<Integer> tree = openTree();
        try{
            for(int step = 1; step <= 60; step++){
                List<Segment<Integer>> live = tree.segments();
                if(live.size() >= 2 && random.nextInt(10) < 4){
                    // Compact a random subset of at least two live segments, not necessarily adjacent ones.
                    List<Segment<Integer>> shuffled = new ArrayList<>(live);
                    Collections.shuffle(shuffled, random);
                    tree.sharedCompactionLogic(shuffled.subList(0, 2 + random.nextInt(shuffled.size() - 1)));
                }else{
                    for(int write = 0; write < 1 + random.nextInt(3); write++){
                        int key = random.nextInt(20);
                        byte[] value = value(step * 10 + write);
                        tree.put(key, value);
                        expected.put(key, value);
                    }
                    tree.flush();
                }

                final int completedStep = step;
                assertEquals(dataFileNames(tree), openManifest().readAll(),
                        () -> "after step " + completedStep + ", replaying the manifest must give exactly the segments live in memory, in order");

                if(step % 15 == 0){
                    // Reopen mid-sequence, so the replay also runs across the open's snapshot and later appends.
                    List<String> beforeClose = dataFileNames(tree);
                    tree.close();
                    tree = openTree();
                    assertEquals(beforeClose, dataFileNames(tree),
                            () -> "after the reopen at step " + completedStep + ", the live segments must be those live before close");
                }
            }

            for(Map.Entry<Integer, byte[]> entry: expected.entrySet()){
                assertArrayEquals(entry.getValue(), tree.get(entry.getKey()), "key " + entry.getKey() + " must keep its latest value");
            }
        } finally {
            tree.close();
        }
    }
}
