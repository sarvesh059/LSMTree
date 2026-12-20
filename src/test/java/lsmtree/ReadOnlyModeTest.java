package lsmtree;

import compaction.CompactStrategyImpl.FullCompactStrategy;
import compaction.MergeStrategy;
import compaction.MergeStrategyImpl.FullLoadMergeStrategy;
import constants.FileConstants;
import constants.SegmentAction;
import core.Segment;
import core.key.KeyCodecImpl.IntegerKeyCodec;
import exception.ReadOnlyStoreException;
import manifest.Manifest;
import manifest.ManifestPayload;
import manifest.dto.InitialiseManifestResult;
import manifest.exceptions.TruncationRollbackFailureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import registrator.SegmentRegistrar;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

public class ReadOnlyModeTest extends RecoveryTestBase{
    private static final Predicate<ManifestPayload> ANY_RECORD = payload -> true;
    private static final Predicate<ManifestPayload> COMPACTION_RECORD = payload -> payload.getSegmentChangeLogs().stream().anyMatch(change -> change.segmentAction() == SegmentAction.REMOVED);
    private final AtomicReference<Predicate<ManifestPayload>> failWhen = new AtomicReference<>(payload -> false);
    private final AtomicBoolean landBeforeFailing = new AtomicBoolean(false);
    private final AtomicInteger merges = new AtomicInteger();
    private final AtomicLong compactionDecisions = new AtomicLong();

    private LSMTree<Integer> openTreeWithInDoubtManifest(int compactionThreshold) throws IOException {
        IntegerKeyCodec codec = new IntegerKeyCodec();
        MergeStrategy<Integer> realMerge = new FullLoadMergeStrategy<>(codec);
        MergeStrategy<Integer> countingMerge = (segments, snapshot, files, sampleEvery) -> {
            merges.incrementAndGet();
            return realMerge.merge(segments, snapshot, files, sampleEvery);
        };
        try (MockedStatic<Manifest> manifests = mockStatic(Manifest.class, CALLS_REAL_METHODS)) {
            manifests.when(() -> Manifest.initialiseManifestFile(any(File.class))).thenAnswer(open -> {
                InitialiseManifestResult opened = (InitialiseManifestResult) open.callRealMethod();
                Manifest spied = spy(opened.manifest());
                doAnswer(append -> {
                    if (!failWhen.get().test(append.getArgument(0))) return append.callRealMethod();
                    if (landBeforeFailing.get()) append.callRealMethod();
                    throw new TruncationRollbackFailureException("injected in-doubt append");
                }).when(spied).append(any(ManifestPayload.class));
                return new InitialiseManifestResult(spied, opened.manifestRecords());
            });
            FullCompactStrategy<Integer> countingStrategy = new FullCompactStrategy<>(compactionThreshold) {
                @Override
                public boolean shouldCompact(List<Segment<Integer>> segments) {
                    compactionDecisions.incrementAndGet();
                    return super.shouldCompact(segments);
                }
            };
            return new LSMTree<>(codec, dir, SAMPLE_EVERY, NEVER_FLUSHES, countingStrategy, countingMerge);
        }
    }

    private Path wal() {
        return dir.resolve(FileConstants.WAL_FILE_NAME);
    }

    private long dataFileCount() throws IOException {
        return segmentFilesNames().stream().filter(name -> name.startsWith(FileConstants.DATA_FILE_PREFIX)).count();
    }

    @Test
    void anInDoubtFlushMakesTheStoreRefuseWritesBeforeAnyIo() throws IOException {
        try (LSMTree<Integer> tree = openTreeWithInDoubtManifest(1000)) {
            tree.put(1, value(1));
            tree.flush();
            failWhen.set(ANY_RECORD);
            tree.put(2, value(2));
            tree.flush();

            List<String> filesBefore = segmentFilesNames();
            long walBefore = Files.size(wal());

            assertThrows(ReadOnlyStoreException.class, () -> tree.put(3, value(3)));
            assertThrows(ReadOnlyStoreException.class, () -> tree.delete(1));
            tree.flush();

            assertAll(
                    () -> assertEquals(filesBefore, segmentFilesNames(), "refused writes and a flush while read-only must create no segment files"),
                    () -> assertEquals(walBefore, Files.size(wal()), "a refused write must not reach the WAL"),
                    () -> assertNull(tree.get(3), "a refused put must not be readable"),
                    () -> assertArrayEquals(value(1), tree.get(1), "reads are still served, and the refused delete changed nothing"),
                    () -> assertArrayEquals(value(2), tree.get(2), "the put whose flush went in-doubt is still readable")
            );
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reopeningAfterAnInDoubtFlushRecoversEveryWriteAndAcceptsWritesAgain(boolean recordLanded) throws IOException {
        landBeforeFailing.set(recordLanded);
        try (LSMTree<Integer> tree = openTreeWithInDoubtManifest(1000)) {
            tree.put(1, value(1));
            tree.flush();
            failWhen.set(ANY_RECORD);
            tree.put(2, value(2));
            tree.flush();
        }

        try (LSMTree<Integer> tree = openTree()) {
            assertArrayEquals(value(1), tree.get(1));
            assertArrayEquals(value(2), tree.get(2), "the in-doubt flush kept the WAL, so its write survives either way");
            tree.put(3, value(3));
            assertArrayEquals(value(3), tree.get(3), "reopening clears read-only mode");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInDoubtBackgroundCompactionKeepsItsInputsAndStopsFurtherCompactions(boolean recordLanded) throws Exception {
        landBeforeFailing.set(recordLanded);
        failWhen.set(COMPACTION_RECORD);
        List<String> inputNames;

        try (LSMTree<Integer> tree = openTreeWithInDoubtManifest(2)) {
            tree.put(1, value(1));
            tree.flush();
            tree.put(2, value(2));
            tree.flush();

            assertTimeoutPreemptively(Duration.ofSeconds(5), tree::awaitCompaction,
                    "awaitCompaction must return while the store is read-only");
            long decisionsAfterSwitch = compactionDecisions.get();
            Thread.sleep(200);
            inputNames = dataFileNames(tree);
            List<Path> inputFiles = tree.segments().stream().flatMap(segment -> filesOf(segment).stream()).toList();

            assertAll(
                    () -> assertEquals(1, merges.get(), "no compaction may start once the store is read-only"),
                    () -> assertEquals(decisionsAfterSwitch, compactionDecisions.get(), "the scheduler must stop re-deciding to compact once the store is read-only"),
                    () -> assertEquals(2, inputNames.size(), "the in-doubt compaction must not be installed in memory"),
                    () -> assertAllExist(inputFiles, "the inputs must be kept while the outcome is unknown"),
                    () -> assertThrows(ReadOnlyStoreException.class, () -> tree.put(3, value(3))),
                    () -> assertArrayEquals(value(1), assertTimeoutPreemptively(Duration.ofSeconds(5), () -> tree.get(1)),
                            "reads must keep working on the inputs"),
                    () -> assertArrayEquals(value(2), assertTimeoutPreemptively(Duration.ofSeconds(5), () -> tree.get(2)),
                            "reads must keep working on the inputs")
            );
        }

        try (LSMTree<Integer> tree = openTree()) {
            assertAll(
                    () -> assertEquals(recordLanded ? 1 : 2, tree.segmentCount(),
                            "reopen follows the manifest: the merged output if the record landed, the inputs if it did not"),
                    () -> assertEquals(tree.segmentCount(), dataFileCount(), "whichever side lost is reclaimed as orphans"),
                    () -> assertArrayEquals(value(1), tree.get(1)),
                    () -> assertArrayEquals(value(2), tree.get(2))
            );
            if (!recordLanded) assertEquals(Set.copyOf(inputNames), Set.copyOf(dataFileNames(tree)), "the inputs come back unchanged");
        }
    }

    @Test
    void theSwitchToReadOnlyIsLoggedOnceAtErrorByTheRegistrar() throws IOException {
        Logger registrarLog = Logger.getLogger(SegmentRegistrar.class.getName());
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        registrarLog.addHandler(capture);
        try (LSMTree<Integer> tree = openTreeWithInDoubtManifest(1000)) {
            tree.put(1, value(1));
            failWhen.set(ANY_RECORD);
            tree.flush();
            assertThrows(ReadOnlyStoreException.class, () -> tree.put(2, value(2)));
        } finally {
            registrarLog.removeHandler(capture);
        }

        List<LogRecord> errors = records.stream().filter(record -> record.getLevel() == Level.SEVERE).toList();
        assertEquals(1, errors.size(), "one in-doubt append switches the store once and is logged once");
        assertInstanceOf(TruncationRollbackFailureException.class, errors.getFirst().getThrown(),
                "the log line carries the failure that caused the switch");
    }
}
