package lsmtree;

import constants.FileConstants;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
public class ManifestDamageTest extends RecoveryTestBase {
    @Test
    void emptyManifestWithoutHeaderRefusesEveryOpen() throws IOException {
        List<Path> segmentFiles = flushOneSegment(1);
        Files.write(manifest(), new byte[0]);

        assertThrows(IOException.class, this::openTree,
                "a manifest without its header is not one this store wrote");
        assertEquals(0, Files.size(manifest()),
                "a refused open must leave the manifest exactly as it found it");
        assertThrows(IOException.class, this::openTree,
                "the refusal must hold on every open, not only the first");

        assertAllExist(segmentFiles, "an empty manifest beside segment files is untrustworthy, so nothing is reclaimed");
    }

    @Test
    void manifestDamagedMidFileRefusesToOpen() throws IOException{
        List<Path> segmentFiles = new ArrayList<>();
        String dataFileOfA;
        String dataFileOfB;
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
            dataFileOfA = tree.segments().getFirst().getDataFile().getName();
            tree.put(2, value(2));
            tree.flush();
            dataFileOfB = tree.segments().getLast().getDataFile().getName();
            tree.segments().forEach(segment -> segmentFiles.addAll(filesOf(segment)));
        }

        byte[] bytes = Files.readAllBytes(manifest());
        int nameOfA = indexOf(bytes, dataFileOfA.getBytes(StandardCharsets.UTF_8), 0);
        int nameOfB = indexOf(bytes, dataFileOfB.getBytes(StandardCharsets.UTF_8), 0);
        assertTrue(nameOfA >= 0 && nameOfB > nameOfA, "precondition: A's record must exist and be followed by B's");

        bytes[nameOfA + dataFileOfA.length() / 2] ^= 0x01;
        Files.write(manifest(), bytes);

        assertRefusedTwiceAndNothingDeleted(segmentFiles, "a bit flip in A's name with B's valid record after it");
    }

    @Test
    void anIntactRecordWhosePayloadDoesNotDecodeRefusesToOpen() throws IOException{
        List<Path> segmentFiles = flushOneSegment(1);
        String liveName = segmentFiles.getFirst().getFileName().toString();
        byte[] intact = Files.readAllBytes(manifest());

        // Each payload names a segment whose files exist, so accepting it by mistake would let the open succeed.
        Map<String, byte[]> undecodable = new LinkedHashMap<>();

        ByteArrayOutputStream trailing = new ByteArrayOutputStream();
        DataOutputStream trailingOut = new DataOutputStream(trailing);
        trailingOut.writeInt(1);
        writeEntry(trailingOut, liveName, "ADDED");
        trailingOut.writeInt(7);
        undecodable.put("bytes left over after the last entry", trailing.toByteArray());

        ByteArrayOutputStream unknownAction = new ByteArrayOutputStream();
        DataOutputStream unknownActionOut = new DataOutputStream(unknownAction);
        unknownActionOut.writeInt(1);
        writeEntry(unknownActionOut, liveName, "MOVED");
        undecodable.put("an action no constant declares", unknownAction.toByteArray());

        ByteArrayOutputStream shortCount = new ByteArrayOutputStream();
        DataOutputStream shortCountOut = new DataOutputStream(shortCount);
        shortCountOut.writeInt(2);
        writeEntry(shortCountOut, liveName, "ADDED");
        undecodable.put("a count promising more entries than follow", shortCount.toByteArray());

        for(Map.Entry<String, byte[]> payload: undecodable.entrySet()){
            byte[] damaged = withLastPayload(intact, payload.getValue());
            Files.write(manifest(), damaged);
            for(int open = 1; open <= 2; open++){
                final int attempt = open;
                // Any exception counts: the rule is that such a record refuses the open, not which type says so.
                assertThrows(Exception.class, this::openTree,
                        () -> payload.getKey() + ": the open must be refused (open " + attempt + ")");
                assertAll(
                        () -> assertAllExist(segmentFiles, payload.getKey() + ": a refused open must not delete any segment (open " + attempt + ")"),
                        () -> assertArrayEquals(damaged, Files.readAllBytes(manifest()), payload.getKey() + ": a refused open must leave the manifest byte-identical (open " + attempt + ")")
                );
            }
        }
    }

    @Test
    void tornFinalFlushRecordIsDroppedAndItsKeysReplayFromTheWal() throws IOException{
        Path wal = dir.resolve(FileConstants.WAL_FILE_NAME);
        List<Path> filesOfA;
        String dataFileOfA;
        byte[] beforeB;
        byte[] walHoldingKey2;
        byte[] afterB;
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
            filesOfA = filesOf(tree.segments().getFirst());
            dataFileOfA = tree.segments().getFirst().getDataFile().getName();
            beforeB = Files.readAllBytes(manifest());
            tree.put(2, value(2));
            walHoldingKey2 = Files.readAllBytes(wal);
            tree.flush();
            afterB = Files.readAllBytes(manifest());
        }
        assertTrue(afterB.length > beforeB.length + 1, "precondition: B's flush must have appended a record");
        assertTrue(walHoldingKey2.length > 0, "precondition: key 2 must be in the WAL before B's flush resets it");

        // A crash inside B's append: B's files are on disk, its record is cut short, and wal.reset() never ran.
        Map<String, byte[]> crashes = new LinkedHashMap<>();
        for(int length = beforeB.length + 1; length < afterB.length; length++){
            crashes.put("B's record torn to " + (length - beforeB.length) + " bytes", Arrays.copyOf(afterB, length));
        }
        byte[] zeroTail = afterB.clone();
        Arrays.fill(zeroTail, beforeB.length, zeroTail.length, (byte) 0);
        crashes.put("B's record zero-filled at full length", zeroTail);

        for(Map.Entry<String, byte[]> crash: crashes.entrySet()){
            Files.write(manifest(), crash.getValue());
            Files.write(wal, walHoldingKey2);
            for(int open = 1; open <= 2; open++){
                final String context = crash.getKey() + " (open " + open + ")";
                try(LSMTree<Integer> tree = openTree()){
                    assertArrayEquals(value(1), tree.get(1), () -> context + ": A's record is intact, so key 1 must be served from A");
                    assertArrayEquals(value(2), tree.get(2), () -> context + ": B's record never committed, so key 2 must replay from the WAL");
                }
                assertEquals(List.of(dataFileOfA), replayedLiveSegments(), () -> context + ": the torn record is dropped and only A is live");
                assertAllExist(filesOfA, context + ": dropping the torn tail must not touch A's files");
            }
        }
    }

    @Test
    void everySingleBitFlipAnywhereInTheManifestRefusesToOpen() throws IOException{
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
            tree.put(2, value(2));
            tree.flush();
        }
        byte[] intact = Files.readAllBytes(manifest());

        for(int bit = 0; bit < intact.length * 8; bit++){
            byte[] flipped = intact.clone();
            flipped[bit / 8] ^= (byte) (1 << (bit % 8));
            Files.write(manifest(), flipped);
            final int flippedBit = bit;
            assertThrows(IOException.class, () -> openManifest().readPayloads(),
                    () -> "bit " + flippedBit + " (byte " + flippedBit / 8 + ") flipped, yet the manifest was accepted");
        }
    }

    @Test
    void everySingleBitFlipInATrailingCompactionRecordRefusesToOpen() throws IOException{
        CompactedManifest compacted = compactTwoSegments();
        byte[] intact = compacted.afterCompaction();
        int recordStart = compacted.beforeCompaction().length;
        assertTrue(intact.length > recordStart + 1, "precondition: the compaction must have appended a record");

        for(int bit = recordStart * 8; bit < intact.length * 8; bit++){
            byte[] flipped = intact.clone();
            flipped[bit / 8] ^= (byte) (1 << (bit % 8));
            Files.write(manifest(), flipped);
            final int flippedBit = bit;
            assertThrows(IOException.class, () -> openManifest().readPayloads(),
                    () -> "bit " + flippedBit + " (byte " + (flippedBit / 8 - recordStart) + " of the compaction record) flipped, yet the manifest was accepted");
        }

        // A flip inside a removed name is the dangerous one: misread, it would keep a compacted input live beside the output.
        byte[] removedName = compacted.removedNames().getFirst().getBytes(StandardCharsets.UTF_8);
        int removedEntry = indexOf(intact, removedName, recordStart);
        assertTrue(removedEntry > 0, "precondition: the compaction record must name the compacted input it removes");
        byte[] flippedRemove = intact.clone();
        flippedRemove[removedEntry + removedName.length - 1] ^= 0x01;
        Files.write(manifest(), flippedRemove);
        assertRefusedTwiceAndNothingDeleted(compacted.segmentFiles(), "a bit flipped in a removed name of the committed compaction record");
    }

    @Test
    void tornCompactionRecordRollsBackToItsInputs() throws IOException{
        CompactedManifest compacted = compactTwoSegments();
        byte[] before = compacted.beforeCompaction();
        byte[] after = compacted.afterCompaction();
        assertTrue(after.length > before.length + 1, "precondition: the compaction must have appended a record");
        List<Path> inputFiles = compacted.segmentFiles().subList(0, 6);

        // A crash inside the append: the inputs are not yet cleaned up, so their files are still on disk.
        Map<String, byte[]> crashes = new LinkedHashMap<>();
        for(int length = before.length + 1; length < after.length; length++){
            crashes.put("the compaction record torn to " + (length - before.length) + " bytes", Arrays.copyOf(after, length));
        }
        byte[] zeroTail = after.clone();
        Arrays.fill(zeroTail, before.length, zeroTail.length, (byte) 0);
        crashes.put("the compaction record zero-filled at full length", zeroTail);

        for(Map.Entry<String, byte[]> crash: crashes.entrySet()){
            Files.write(manifest(), crash.getValue());
            for(int open = 1; open <= 2; open++){
                final String context = crash.getKey() + " (open " + open + ")";
                try(LSMTree<Integer> tree = openTree()){
                    assertEquals(compacted.removedNames(), dataFileNames(tree), () -> context + ": the compaction never committed, so its inputs are live again");
                    assertArrayEquals(value(1), tree.get(1), () -> context + ": key 1 must be served from the inputs");
                    assertArrayEquals(value(2), tree.get(2), () -> context + ": key 2 must be served from the inputs");
                }
                assertAllExist(inputFiles, context + ": rolling back must keep the inputs' files");
            }
        }
    }

    @Test
    void aFlippedLengthInTheFirstOfThreeRecordsRefusesToOpen() throws IOException{
        List<Path> segmentFiles = flushThreeSegments();
        byte[] intact = Files.readAllBytes(manifest());
        List<Integer> starts = recordStarts(intact);
        assertEquals(4, starts.size(), "precondition: the open's snapshot plus one record per flush");
        int lengthOfA = starts.get(1) + RECORD_LENGTH_OFFSET;

        Map<String, Integer> flips = new LinkedHashMap<>();
        flips.put("A's length flipped to run past EOF", 0x40000000);
        flips.put("A's length flipped negative", 0x80000000);
        for(Map.Entry<String, Integer> flip: flips.entrySet()){
            byte[] damaged = intact.clone();
            ByteBuffer.wrap(damaged).putInt(lengthOfA, ByteBuffer.wrap(damaged).getInt(lengthOfA) | flip.getValue());
            Files.write(manifest(), damaged);
            assertRefusedTwiceAndNothingDeleted(segmentFiles, flip.getKey() + ", with B and C valid after it");
        }
    }

    @Test
    void damageSpanningTwoRecordsWithAValidRecordAfterItRefusesToOpen() throws IOException{
        List<Path> segmentFiles = flushThreeSegments();
        byte[] intact = Files.readAllBytes(manifest());
        List<Integer> starts = recordStarts(intact);
        assertEquals(4, starts.size(), "precondition: the open's snapshot plus one record per flush");
        int recordA = starts.get(1);
        int recordB = starts.get(2);
        int recordC = starts.get(3);

        Map<String, byte[]> shapes = new LinkedHashMap<>();
        byte[] bothFlipped = intact.clone();
        bothFlipped[recordA + RECORD_HEADER_SIZE + 16] ^= 0x01;
        bothFlipped[recordB + RECORD_HEADER_SIZE + 16] ^= 0x01;
        shapes.put("a payload bit flipped in A and in B", bothFlipped);

        byte[] zeroed = intact.clone();
        Arrays.fill(zeroed, recordA, recordB, (byte) 0);
        Arrays.fill(zeroed, recordB + RECORD_CRC_OFFSET, recordC, (byte) 0);
        shapes.put("A zero-filled, B zero-filled after its brand", zeroed);

        for(Map.Entry<String, byte[]> shape: shapes.entrySet()){
            Files.write(manifest(), shape.getValue());
            assertRefusedTwiceAndNothingDeleted(segmentFiles, shape.getKey() + ", with C valid after it");
        }
    }

    @Test
    void anIntactRecordAfterTheDamageRefusesEvenIfItsPayloadDoesNotDecode() throws IOException{
        List<Path> segmentFiles = flushThreeSegments();
        String nameOfC = segmentFiles.get(6).getFileName().toString();
        byte[] intact = Files.readAllBytes(manifest());
        int recordB = recordStarts(intact).get(2);

        Map<String, byte[]> undecodable = new LinkedHashMap<>();
        ByteArrayOutputStream unknownAction = new ByteArrayOutputStream();
        DataOutputStream unknownActionOut = new DataOutputStream(unknownAction);
        unknownActionOut.writeInt(1);
        writeEntry(unknownActionOut, nameOfC, "MOVED");
        undecodable.put("an action no constant declares", unknownAction.toByteArray());

        ByteArrayOutputStream shortCount = new ByteArrayOutputStream();
        DataOutputStream shortCountOut = new DataOutputStream(shortCount);
        shortCountOut.writeInt(2);
        writeEntry(shortCountOut, nameOfC, "ADDED");
        undecodable.put("a count promising more entries than follow", shortCount.toByteArray());

        ByteArrayOutputStream hugeCount = new ByteArrayOutputStream();
        new DataOutputStream(hugeCount).writeInt(Integer.MAX_VALUE);
        undecodable.put("a count with nothing after it", hugeCount.toByteArray());

        for(Map.Entry<String, byte[]> payload: undecodable.entrySet()){
            byte[] damaged = withLastPayload(intact, payload.getValue());
            damaged[recordB + RECORD_HEADER_SIZE + 16] ^= 0x01;
            Files.write(manifest(), damaged);
            assertRefusedTwiceAndNothingDeleted(segmentFiles, "B damaged, then C intact but with " + payload.getKey());
        }
    }

    @Test
    void damageInTheLastTwoRecordsRefusesEvenWithNothingValidAfterIt() throws IOException{
        List<Path> segmentFiles = flushThreeSegments();
        byte[] intact = Files.readAllBytes(manifest());
        List<Integer> starts = recordStarts(intact);
        int recordB = starts.get(2);
        int recordC = starts.get(3);

        Map<String, byte[]> shapes = new LinkedHashMap<>();
        byte[] bothFlipped = intact.clone();
        bothFlipped[recordB + RECORD_HEADER_SIZE + 16] ^= 0x01;
        bothFlipped[recordC + RECORD_HEADER_SIZE + 16] ^= 0x01;
        shapes.put("a payload bit flipped in B and in C", bothFlipped);

        byte[] shortC = Arrays.copyOf(intact, recordC + 10);
        shortC[recordB + RECORD_HEADER_SIZE + 16] ^= 0x01;
        shapes.put("B flipped, C cut to its brand and two bytes", shortC);

        for(Map.Entry<String, byte[]> shape: shapes.entrySet()){
            Files.write(manifest(), shape.getValue());
            assertRefusedTwiceAndNothingDeleted(segmentFiles, shape.getKey() + ", with nothing valid after it");
        }
    }
}
