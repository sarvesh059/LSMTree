package lsmtree;

import constants.FileConstants;
import manifest.Manifest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ManifestTailTruncationTest extends RecoveryTestBase{
    private final Logger manifestLog = Logger.getLogger(Manifest.class.getName());
    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    enum Tail{
        TEN_ZERO_BYTES,  FORTY_ZERO_BYTES, HALF_A_RECORD, PART_OF_A_HEADER;

        byte[] bytes(byte[] lastRecord){
            return switch (this){
                case TEN_ZERO_BYTES -> new byte[10];
                case FORTY_ZERO_BYTES -> new byte[40];
                case HALF_A_RECORD -> Arrays.copyOf(lastRecord, lastRecord.length/2);
                case PART_OF_A_HEADER -> Arrays.copyOf(lastRecord, RECORD_HEADER_SIZE/2);
            };
        }
    }

    @BeforeEach
    void captureManifestLog(){
        manifestLog.addHandler(capture);
    }

    @AfterEach
    void releaseManifestLog(){
        manifestLog.removeHandler(capture);
    }

    @ParameterizedTest
    @EnumSource(Tail.class)
    void aTailDroppedAtOpenIsCutBeforeTheNextAppendSoTheStoreReopensWithEveryKey(Tail tail) throws IOException {
        byte[] good = manifestAfterFlushingKeyOne();
        appendToManifest(tail.bytes(lastRecordOf(good)));
        Path snapshotBlocker = blockTheSnapshot();

        try(LSMTree<Integer> tree = openTree()){
            assertArrayEquals(good, Files.readAllBytes(manifest()),
                    tail + ": the open must cut the manifest back to its last whole record before anything appends");
            assertArrayEquals(value(1), tree.get(1), tail + ": the dropped tail must not cost a committed key");
            tree.put(2, value(2));
            tree.flush();
        }
        Files.delete(snapshotBlocker);

        try(LSMTree<Integer> tree = openTree()){
            assertAll(
                    () -> assertArrayEquals(value(1), tree.get(1), tail + ": key 1 after the reopen"),
                    () -> assertArrayEquals(value(2), tree.get(2), tail + ": key 2, flushed after the cut, after the reopen")
            );
        }
    }

    @Test
    void aCleanManifestWithoutWritePermissionStillOpens() throws IOException{
        manifestAfterFlushingKeyOne();
        Files.setPosixFilePermissions(manifest(), PosixFilePermissions.fromString("r--r--r--"));

        try(LSMTree<Integer> tree = openTree()){
            assertArrayEquals(value(1), tree.get(1), "a manifest with nothing to cut must not need to be opened for writing");
        }
    }

    @Test
    void aDroppedTailIsLoggedOnceWithThePathAndBothLengths() throws IOException{
        byte[] good = manifestAfterFlushingKeyOne();
        appendToManifest(new byte[10]);
        logged.clear();

        try(LSMTree<Integer> tree = openTree()){
            tree.get(1);
        }

        List<LogRecord> warnings = logged.stream().filter(record -> record.getLevel() == Level.WARNING).toList();
        assertEquals(1, warnings.size(), "one dropped tail is logged once");
        String message = warnings.getFirst().getMessage();
        assertAll(
                () -> assertTrue(message.contains(manifest().toFile().getAbsolutePath()),() -> "the log names the manifest: "+ message),
                () -> assertTrue(message.contains(String.valueOf(good.length+10)), () -> "the log gives the size before the cut: "+ message),
                () -> assertTrue(message.contains(String.valueOf(good.length)), () -> "the log give the valid end: "+ message)
        );
    }

    @Test
    void aCleanOpenLogsNothingAboutTheManifest() throws IOException{
        manifestAfterFlushingKeyOne();
        logged.clear();

        try(LSMTree<Integer> tree = openTree()){
            tree.get(1);
        }

        assertEquals(List.of(), logged.stream().map(LogRecord::getMessage).toList(), "nothing was dropped, so nothing is logged");
    }

    private byte[] manifestAfterFlushingKeyOne() throws IOException{
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
        }
        return Files.readAllBytes(manifest());
    }

    private void appendToManifest(byte[] tail) throws IOException{
        byte[] current = Files.readAllBytes(manifest());
        byte[] withTail = Arrays.copyOf(current, current.length + tail.length);
        System.arraycopy(tail, 0, withTail, current.length, tail.length);
        Files.write(manifest(), withTail);
    }

    private static byte[] lastRecordOf(byte[] manifestBytes){
        return Arrays.copyOfRange(manifestBytes, recordStarts(manifestBytes).getLast(), manifestBytes.length);
    }

    private Path blockTheSnapshot() throws IOException{
        return Files.createDirectory(dir.resolve(FileConstants.MANIFEST_FILE_NAME+".tmp"));
    }
}
