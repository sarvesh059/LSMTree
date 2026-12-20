package lsmtree;

import compaction.CompactStrategyImpl.FullCompactStrategy;
import compaction.MergeStrategyImpl.FullLoadMergeStrategy;
import constants.FileConstants;
import core.Segment;
import core.key.KeyCodec;
import core.key.KeyCodecImpl.IntegerKeyCodec;
import manifest.Manifest;
import memTable.MemTable;
import org.junit.jupiter.api.io.TempDir;
import registrator.SegmentRegistrar;
import sstable.SSTable;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
abstract class RecoveryTestBase {
    static final int SAMPLE_EVERY = 5;
    static final int NEVER_FLUSHES = 1_000_000;
    static final int RECORD_CRC_OFFSET = 8;
    static final int RECORD_SEQUENCE_OFFSET = 12;
    static final int RECORD_LENGTH_OFFSET = 20;
    static final int RECORD_HEADER_SIZE = 24;

    @TempDir
    Path dir;

    Manifest openManifest() throws IOException {
        return Manifest.initialiseManifestFile(manifest().toFile()).manifest();
    }

    List<String> replayedLiveSegments() throws IOException {
        Path replayDir = Files.createTempDirectory("replay");
        try {
            Path manifestCopy = replayDir.resolve(FileConstants.MANIFEST_FILE_NAME);
            Files.copy(manifest(), manifestCopy);
            SegmentRegistrar<Integer> registrar = SegmentRegistrar.open(manifestCopy.toFile(),
                    new MemTable<>(NEVER_FLUSHES, new IntegerKeyCodec()), (segmentId, directory) -> {
                        @SuppressWarnings("unchecked")
                        Segment<Integer> segment = mock(Segment.class);
                        when(segment.getDataFile()).thenReturn(directory.resolve(segmentId).toFile());
                        return segment;
                    });
            return registrar.getCurrentVersion().segments().stream().map(segment -> segment.getDataFile().getName()).toList();
        } finally {
            try (Stream<Path> files = Files.walk(replayDir)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    LSMTree<Integer> openTree() throws IOException {
        return openTree(new IntegerKeyCodec());
    }

    LSMTree<Integer> openTree(KeyCodec<Integer> keyCodec) throws IOException {
        return new LSMTree<>(keyCodec, dir, SAMPLE_EVERY, NEVER_FLUSHES, new FullCompactStrategy<>(1000), new FullLoadMergeStrategy<>(keyCodec));
    }

    List<Path> flushOneSegment(int key) throws IOException{
        try(LSMTree<Integer> tree = openTree()){
            tree.put(key, value(key));
            tree.flush();
            return filesOf(tree.segments().getLast());
        }
    }

    static byte[] value(int i){
        return new byte[]{(byte) i};
    }

    static List<Path> filesOf(Segment<Integer> segment){
        return List.of(segment.getDataFile().toPath(), segment.getIndexFile().toPath(), segment.getBloomFilterFile().toPath());
    }

    static void failSegmentWrite(IntegerKeyCodec codec, RuntimeException failure){
        doAnswer(invocation -> {
            boolean insideSegmentWrite = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame -> frame.getClassName().equals(SSTable.class.getName()) && frame.getMethodName().equals("write")));
            if(insideSegmentWrite) throw failure;
            return invocation.callRealMethod();
        }).when(codec).encodeKey(any());
    }

    List<Path> plantSegmentFiles(String uuid) throws IOException{
        List<Path> files = List.of(
                dir.resolve(FileConstants.DATA_FILE_PREFIX + uuid),
                dir.resolve(FileConstants.INDEX_FILE_PREFIX + uuid),
                dir.resolve(FileConstants.BLOOM_FILTER_FILE_PREFIX + uuid)
        );
        for(Path file: files) Files.write(file, new byte[]{1,2,3});
        return files;
    }

    List<String> segmentFilesNames() throws IOException{
        try(var files = Files.list(dir)){
            return files.map(path -> path.getFileName().toString())
                    .filter(name -> name.startsWith(FileConstants.DATA_FILE_PREFIX)
                    || name.startsWith(FileConstants.INDEX_FILE_PREFIX)
                    || name.startsWith(FileConstants.BLOOM_FILTER_FILE_PREFIX))
                    .sorted()
                    .toList();
        }
    }

    Path manifest(){
        return dir.resolve(FileConstants.MANIFEST_FILE_NAME);
    }

    static int indexOf(byte[] haystack, byte[] needle, int from){
        outer:
        for(int i = from; i <= haystack.length - needle.length; i++){
            for(int j = 0; j < needle.length; j++){
                if(haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    void assertRefusedTwiceAndNothingDeleted(List<Path> segmentFiles, String damage) throws IOException{
        byte[] damagedManifest = Files.readAllBytes(manifest());
        for(int open = 1; open <= 2; open++){
            final int attempt = open;
            assertThrows(IOException.class, this::openTree, () -> damage + ": the open must be refused (open " + attempt + ")");
            assertAll(
                    () -> assertAllExist(segmentFiles, damage + ": a refused open must not delete any segment (open " + attempt + ")"),
                    () -> assertArrayEquals(damagedManifest, Files.readAllBytes(manifest()), damage + ": a refused open must leave the manifest byte-identical, or the evidence is lost (open " + attempt + ")")
            );
        }
    }

    static void assertAllExist(List<Path> paths, String message){
        for(Path path: paths) assertTrue(Files.exists(path), () -> message + ":missing "+ path.getFileName());
    }

    static void assertNoneExist(List<Path> paths, String message){
        for(Path path: paths) assertFalse(Files.exists(path), () -> message + ": still present "+ path.getFileName());
    }

    static List<Integer> recordStarts(byte[] manifestBytes){
        List<Integer> starts = new ArrayList<>();
        int position = FileConstants.MANIFEST_FILE_START_LINE.getBytes(StandardCharsets.UTF_8).length;
        while(position < manifestBytes.length){
            starts.add(position);
            position += RECORD_HEADER_SIZE + ByteBuffer.wrap(manifestBytes).getInt(position + RECORD_LENGTH_OFFSET);
        }
        return starts;
    }

    static long sequenceAt(byte[] manifestBytes, int recordStart){
        return ByteBuffer.wrap(manifestBytes).getLong(recordStart + RECORD_SEQUENCE_OFFSET);
    }

    // Renumbers one record and recomputes its CRC, so the record is intact and only its number is wrong.
    static void renumber(byte[] manifestBytes, int recordStart, long sequenceNumber){
        int recordEnd = recordStart + RECORD_HEADER_SIZE + ByteBuffer.wrap(manifestBytes).getInt(recordStart + RECORD_LENGTH_OFFSET);
        ByteBuffer.wrap(manifestBytes).putLong(recordStart + RECORD_SEQUENCE_OFFSET, sequenceNumber);
        CRC32C crc = new CRC32C();
        crc.update(manifestBytes, recordStart + RECORD_SEQUENCE_OFFSET, recordEnd - (recordStart + RECORD_SEQUENCE_OFFSET));
        ByteBuffer.wrap(manifestBytes).putInt(recordStart + RECORD_CRC_OFFSET, (int) crc.getValue());
    }

    List<Path> flushThreeSegments() throws IOException{
        List<Path> segmentFiles = new ArrayList<>();
        try(LSMTree<Integer> tree = openTree()){
            for(int key = 1; key <= 3; key++){
                tree.put(key, value(key));
                tree.flush();
            }
            tree.segments().forEach(segment -> segmentFiles.addAll(filesOf(segment)));
        }
        return segmentFiles;
    }

    record CompactedManifest(byte[] beforeCompaction, byte[] afterCompaction, List<Path> segmentFiles, List<String> removedNames) {}

    // Flushes A and B, then compacts them into one segment, so the manifest ends with a compaction record:
    // [add output, remove A, remove B]. A crash during that append happens before the inputs are cleaned up,
    // so the inputs' files are put back to match. Returns the manifest's bytes before and after the record,
    // every segment file on disk (inputs and output), and the data-file names of the compacted inputs.
    CompactedManifest compactTwoSegments() throws IOException{
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
            tree.put(2, value(2));
            tree.flush();
            byte[] before = Files.readAllBytes(manifest());
            List<String> inputNames = tree.segments().stream().map(segment -> segment.getDataFile().getName()).toList();
            Map<Path, byte[]> inputFiles = new LinkedHashMap<>();
            for(Segment<Integer> segment: tree.segments()){
                for(Path file: filesOf(segment)) inputFiles.put(file, Files.readAllBytes(file));
            }

            tree.sharedCompactionLogic(tree.segments());
            byte[] after = Files.readAllBytes(manifest());

            List<Path> segmentFiles = new ArrayList<>(inputFiles.keySet());
            tree.segments().forEach(segment -> segmentFiles.addAll(filesOf(segment)));
            for(Map.Entry<Path, byte[]> input: inputFiles.entrySet()){
                if(!Files.exists(input.getKey())) Files.write(input.getKey(), input.getValue());
            }
            return new CompactedManifest(before, after, segmentFiles, inputNames);
        }
    }

    static List<String> dataFileNames(LSMTree<Integer> tree){
        return tree.segments().stream().map(segment -> segment.getDataFile().getName()).toList();
    }

    // One payload entry as ManifestPayload writes it: [name len 4][name][action len 4][action].
    static void writeEntry(DataOutputStream out, String segmentName, String action) throws IOException{
        byte[] name = segmentName.getBytes(StandardCharsets.UTF_8);
        out.writeInt(name.length);
        out.write(name);
        byte[] actionBytes = action.getBytes(StandardCharsets.UTF_8);
        out.writeInt(actionBytes.length);
        out.write(actionBytes);
    }

    // Replaces the payload of the manifest's last record, keeping its sequence number and recomputing its
    // length and CRC, so the record is intact as far as the frame can tell and only the payload is wrong.
    static byte[] withLastPayload(byte[] manifestBytes, byte[] payload){
        int lastStart = recordStarts(manifestBytes).getLast();
        ByteBuffer record = ByteBuffer.allocate(RECORD_HEADER_SIZE + payload.length);
        record.put(Arrays.copyOfRange(manifestBytes, lastStart, lastStart + RECORD_CRC_OFFSET));
        record.putInt(0);
        record.putLong(sequenceAt(manifestBytes, lastStart));
        record.putInt(payload.length);
        record.put(payload);
        byte[] recordBytes = record.array();
        CRC32C crc = new CRC32C();
        crc.update(recordBytes, RECORD_SEQUENCE_OFFSET, recordBytes.length - RECORD_SEQUENCE_OFFSET);
        ByteBuffer.wrap(recordBytes).putInt(RECORD_CRC_OFFSET, (int) crc.getValue());

        byte[] result = Arrays.copyOf(manifestBytes, lastStart + recordBytes.length);
        System.arraycopy(recordBytes, 0, result, lastStart, recordBytes.length);
        return result;
    }
}
