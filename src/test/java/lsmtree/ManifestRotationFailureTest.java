package lsmtree;

import constants.FileConstants;
import core.FileUtils;
import exception.DirectoryFsyncException;
import exception.ReadOnlyStoreException;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import registrator.SegmentRegistrar;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

class ManifestRotationFailureTest extends RecoveryTestBase{

    private Path oldManifestInode(){
        return dir.resolve("manifest-before-rotation");
    }

    private Path snapshotBlocker(){
        return dir.resolve(FileConstants.MANIFEST_FILE_NAME+".tmp");
    }

    private Path wal(){
        return dir.resolve(FileConstants.WAL_FILE_NAME);
    }

    private static void rotateOnNextCommit(LSMTree<Integer> tree) throws ReflectiveOperationException{
        Field registrarField = LSMTree.class.getDeclaredField("segmentRegistrar");
        registrarField.setAccessible(true);
        Object registrar = registrarField.get(tree);
        Field trigger = SegmentRegistrar.class.getDeclaredField("snapshotTriggerSize");
        trigger.setAccessible(true);
        trigger.setLong(registrar, 0L);
    }

    private static MockedStatic<FileUtils> failDirectoryFsyncAfterTheMove(){
        MockedStatic<FileUtils> fileUtils = mockStatic(FileUtils.class, CALLS_REAL_METHODS);
        fileUtils.when(() -> FileUtils.fsyncDirectory(any(Path.class))).thenAnswer(invocation -> {
            boolean insideRewrite = StackWalker.getInstance().walk(frames -> frames.anyMatch(frame -> frame.getClassName().equals("manifest.ManifestWriter") && frame.getMethodName().equals("rewrite")));
            if(insideRewrite) throw new DirectoryFsyncException("injected directory fsync failure after the move");
            return invocation.callRealMethod();
        });
        return fileUtils;
    }

    private void revertTheDirectoryEntry() throws IOException{
        Files.move(oldManifestInode(), manifest(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix){
        return bytes.length >= prefix.length && Arrays.equals(Arrays.copyOf(bytes, prefix.length), prefix);
    }

    @Test
    void aRotationThatFailsAfterTheMoveMakesTheStoreReadOnlyAndLosesNoAcknowledgedFlushWhenTheRenameReverts() throws Exception{
        try(LSMTree<Integer> tree = openTree()){
            tree.put(1, value(1));
            tree.flush();
            rotateOnNextCommit(tree);
            Files.createLink(oldManifestInode(), manifest());

            try(MockedStatic<FileUtils> ignored = failDirectoryFsyncAfterTheMove()){
                tree.put(2, value(2));
                tree.flush();
            }

            assertAll(
                    () -> assertFalse(Files.isSameFile(oldManifestInode(), manifest()), "the rotation's move must have landed, or this test proves nothing"),
                    () -> assertEquals(0, Files.size(wal()), "the triggering flush was acknowledged and reset the WAL, so its segment is the only copy"),
                    () -> assertThrows(ReadOnlyStoreException.class, () -> tree.put(3, value(3)), "an in-doubt rotation must stop further writes"),
                    () -> assertArrayEquals(value(1), tree.get(1), "reads are still  served"),
                    () -> assertArrayEquals(value(2), tree.get(2), "reads are still  served")
            );
        }

        revertTheDirectoryEntry();

        try(LSMTree<Integer> tree = openTree()){
            assertAll(
                    () -> assertArrayEquals(value(1), tree.get(1)),
                    () -> assertArrayEquals(value(2), tree.get(2), "the triggering flush's record reached the old manifest before the rotation, so it survives the revert"),
                    () -> assertFalse(tree.segments().isEmpty())
            );
            tree.put(3, value(3));
            assertArrayEquals(value(3), tree.get(3), "reopening clears read-only mode");
        }
    }

    @Test
    void aRotationThatFailsBeforeTheMoveKeepsTheOldManifestAndTheStoreWritable() throws Exception {
        try (LSMTree<Integer> tree = openTree()) {
            tree.put(1, value(1));
            tree.flush();
            rotateOnNextCommit(tree);
            byte[] manifestBefore = Files.readAllBytes(manifest());
            Files.createDirectory(snapshotBlocker());

            tree.put(2, value(2));
            tree.flush();

            byte[] manifestAfter = Files.readAllBytes(manifest());
            assertAll(
                    () -> assertTrue(manifestAfter.length > manifestBefore.length && startsWith(manifestAfter, manifestBefore),
                            "the old manifest must still be in use, with the flush's record appended to it"),
                    () -> assertArrayEquals(value(2), tree.get(2))
            );

            tree.put(3, value(3));
            tree.flush();
            assertTrue(Files.size(manifest()) > manifestAfter.length, "a rotation that failed before the move must leave the store writable");
        }

        Files.delete(snapshotBlocker());

        try (LSMTree<Integer> tree = openTree()) {
            assertAll(
                    () -> assertArrayEquals(value(1), tree.get(1)),
                    () -> assertArrayEquals(value(2), tree.get(2)),
                    () -> assertArrayEquals(value(3), tree.get(3))
            );
        }
    }

    @Test
    void anOpenWhoseSnapshotFailsAfterTheMoveOpensReadOnlyAndLosesNothingWhenTheRenameReverts() throws Exception {
        try (LSMTree<Integer> tree = openTree()) {
            tree.put(1, value(1));
            tree.flush();
        }
        Files.createLink(oldManifestInode(), manifest());

        try (MockedStatic<FileUtils> ignored = failDirectoryFsyncAfterTheMove();
             LSMTree<Integer> tree = openTree()) {
            assertAll(
                    () -> assertFalse(Files.isSameFile(oldManifestInode(), manifest()), "the snapshot's move must have landed, or this test proves nothing"),
                    () -> assertThrows(ReadOnlyStoreException.class, () -> tree.put(2, value(2)), "an in-doubt snapshot at open must open the store read-only"),
                    () -> assertArrayEquals(value(1), tree.get(1), "reads are still served")
            );
        }

        revertTheDirectoryEntry();

        try (LSMTree<Integer> tree = openTree()) {
            assertArrayEquals(value(1), tree.get(1));
            tree.put(2, value(2));
            assertArrayEquals(value(2), tree.get(2), "reopening clears read-only mode");
        }
    }

    @Test
    void anOpenWhoseSnapshotFailsBeforeTheMoveKeepsTheOldManifestAndOpensWritable() throws Exception {
        try (LSMTree<Integer> tree = openTree()) {
            tree.put(1, value(1));
            tree.flush();
        }
        byte[] manifestBefore = Files.readAllBytes(manifest());
        Files.createDirectory(snapshotBlocker());

        try (LSMTree<Integer> tree = openTree()) {
            assertArrayEquals(manifestBefore, Files.readAllBytes(manifest()), "a snapshot that failed before the move must leave the old manifest untouched");
            tree.put(2, value(2));
            tree.flush();
            assertTrue(startsWith(Files.readAllBytes(manifest()), manifestBefore) && Files.size(manifest()) > manifestBefore.length,
                    "the store must open writable and append to the old manifest");
        }

        Files.delete(snapshotBlocker());

        try (LSMTree<Integer> tree = openTree()) {
            assertAll(
                    () -> assertArrayEquals(value(1), tree.get(1)),
                    () -> assertArrayEquals(value(2), tree.get(2))
            );
        }
    }
}
