package lsmtree;

import constants.FileConstants;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
public class OrphanReclamationTest extends RecoveryTestBase {
    @Test
    void orphanSegmentFilesAreReclaimedOnOpen() throws IOException{
        List<Path> live = flushOneSegment(1);
        List<Path> orphan = plantSegmentFiles(UUID.randomUUID().toString());

        try(LSMTree<Integer> tree = openTree()){
            assertArrayEquals(value(1), tree.get(1), "the live segment must still serve reads");
        }

        assertNoneExist(orphan, "segment files whose uuid the manifest does not name live are garbage");
        assertAllExist(live, "the live segment's files must be untouched");
    }

    @Test
    void orphanSiblingFilesWithoutADataFileAreReclaimed() throws IOException{
        List<Path> live = flushOneSegment(1);
        List<Path> orphan = plantSegmentFiles(UUID.randomUUID().toString());
        Files.delete(orphan.getFirst());
        List<Path> siblings = orphan.subList(1,3);

        try(LSMTree<Integer> tree = openTree()){
            assertArrayEquals(value(1), tree.get(1));
        }

        assertNoneExist(siblings, "an index or bloom file with no data file is still garbage");
        assertAllExist(live, "the live segment's files must be untouched");
    }

    @Test
    void scanNeverTouchesNonSegmentFiles() throws IOException{
        flushOneSegment(1);
        Path notes = Files.writeString(dir.resolve("notes.txt"), "operator notes");
        Path backup = Files.writeString(dir.resolve("backup-"+ FileConstants.DATA_FILE_PREFIX + UUID.randomUUID()), "x");

        try(LSMTree<Integer> tree = openTree()){
            assertArrayEquals(value(1), tree.get(1));
        }

        assertAllExist(List.of(notes, backup, dir.resolve(FileConstants.WAL_FILE_NAME), manifest()), "only names that begin with a segment prefix are candidates");
    }

    @Test
    void unparseableSegmentNamesAreSkippedNotDeleted() throws IOException{
        flushOneSegment(1);
        List<Path> foreign = List.of(
                Files.writeString(dir.resolve(FileConstants.DATA_FILE_PREFIX+"not-a-uuid"), "x"),
                Files.writeString(dir.resolve(FileConstants.DATA_FILE_PREFIX+"1-1-1-1-1"), "x"),
                Files.writeString(dir.resolve(FileConstants.INDEX_FILE_PREFIX+ UUID.randomUUID().toString().toUpperCase()), "x")
        );

        try(LSMTree<Integer> tree = openTree()){
            assertArrayEquals(value(1), tree.get(1));
        }

        assertAllExist(foreign, "a prefix match whose uuid does not round-trip is foreign, not ours to delete");
    }

    @Test
    void refusedOpenDeletesNothing() throws IOException {
        List<Path> live = flushOneSegment(1);
        Files.delete(live.get(1));
        List<Path> orphan = plantSegmentFiles(UUID.randomUUID().toString());

        assertThrows(IOException.class, this::openTree, "a live segment with a missing index file must refuse the open");
        assertAllExist(orphan, "a refused open must delete nothing: the scan runs after the live-set check");
        assertAllExist(List.of(live.get(0), live.get(2)),"the incomplete live segment's remaining files must stay");
    }

    @Test
    void readOnlyDirectoryWIthAnOrphanStillOpens() throws IOException{
        flushOneSegment(1);
        List<Path> orphan = plantSegmentFiles(UUID.randomUUID().toString());
        assertTrue(dir.toFile().setWritable(false), "precondition: could not make the directory read-only");

        try{
            assumeFalse(Files.isWritable(dir), "running as root: directory permissions are not enforced");

            try(LSMTree<Integer> tree = openTree()){
                assertArrayEquals(value(1), tree.get(1), "reclamation is housekeeping; it must never fail open");
            }
            assertAllExist(orphan, "the delete failed, so the orphan remains for a later open");
        } finally {
            dir.toFile().setWritable(true);
        }
    }

    @Test
    void orphanWithABlockedFileStillHasEveryOtherFileReclaimed() throws IOException{
        flushOneSegment(1);
        String uuid = UUID.randomUUID().toString();
        List<Path> filesOfB = plantSegmentFiles(uuid);
        Path dataOfB = filesOfB.get(0);
        Path indexOfB = filesOfB.get(1);
        Path bloomOfB = filesOfB.get(2);

        // delete indexOfB file then recreate it as directory with blocker inside it
        // so deleteIfExists on indexOfB throws DirectoryNotEmptyException
        Files.delete(indexOfB);
        Files.createDirectories(indexOfB.resolve("blocker"));

        try(LSMTree<Integer> tree = openTree()){
            assertArrayEquals(value(1), tree.get(1), "a failed delete must not fail the open");
        }
        assertAll(
                () -> assertFalse(Files.exists(dataOfB), "the data file must still be deleted"),
                () -> assertFalse(Files.exists(bloomOfB), "every file must be attempted, not only those before the one that failed"),
                () -> assertTrue(Files.exists(indexOfB), "sanity: the blocked file is still there")
        );
    }
}
