package lsmtree;

import core.Entry;
import manifest.exceptions.TruncationRollbackFailureException;
import sstable.SSTable;
import wal.WAL;
import compaction.CompactionStrategy;
import compaction.MergeStrategy;
import compaction.TombStoneRetentionPolicyImpl.DropAllTombStoneRetentionPolicy;
import constants.FileConstants;
import core.*;
import core.key.KeyCodec;
import cursor.EntrySource;
import cursor.MergeCursor;
import cursor.TombStoneRetentionPolicy;
import manifest.Manifest;
import memTable.MemTable;
import service.CleanUpService;
import service.CompactionService;
import service.SegmentFileFactory;
import service.RecoveryService;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;


public class LSMTree<K extends Comparable<K>> implements Closeable {
    private final KeyCodec<K> codec;
    private final Path dataDir;
    private final WAL<K> wal;
    private final SSTable<K> ssTable;
    private final int memTableThreshold;
    private final int indexSampleRate;
    private final AtomicReference<Version<K>> version;
    private final AtomicLong eventCounter;
    private long getCallCount = 0;
    private long segmentsConsultedCount = 0;
    private final Object manifestLock = new Object();
    private final Map<Object, Long> openVersionPins = new ConcurrentHashMap<>();
    private final CompactionService<K> compactionService;
    private final SegmentFileFactory segmentFileFactory;
    private final CleanUpService<K> cleanUpService;
    private final RecoveryService<K> recoveryService;
    private final TombStoneRetentionPolicy<K> tombStoneRetentionPolicy;
    private final Manifest manifest;
    private final AtomicBoolean readOnlyMode;
    private static final System.Logger LOG = System.getLogger(LSMTree.class.getName());

    public LSMTree(KeyCodec<K> codec, Path dataDir, int indexSampleRate, int memTableThreshold, CompactionStrategy<K> compactionStrategy, MergeStrategy<K> mergeStrategy) throws IOException {
        Files.createDirectories(dataDir);
        this.codec = codec;
        this.dataDir = dataDir;
        this.memTableThreshold = memTableThreshold;
        this.indexSampleRate = indexSampleRate;
        this.wal = new WAL<>(this.codec, dataDir.resolve(FileConstants.WAL_FILE_NAME).toFile());
        this.ssTable = new SSTable<>(codec);
        this.version = new AtomicReference<>(new Version<K>(new MemTable<>(memTableThreshold, codec), new ArrayList<>()));
        this.eventCounter = new AtomicLong(0);
        this.readOnlyMode = new AtomicBoolean(false);

        this.cleanUpService = new CleanUpService<>(this::oldestOpenPinAgeInMillis);
        this.segmentFileFactory = new SegmentFileFactory(dataDir);
        this.recoveryService = new RecoveryService<K>(dataDir, this.ssTable, this.wal, memTableThreshold,
                this.version, this.manifestLock, codec, manifestFile());

        try {
            RecoveryMetaData recoveryMetaData = this.recoveryService.recover();
            this.manifest = recoveryMetaData.manifest();
            this.eventCounter.set(recoveryMetaData.maxEventId());
            this.compactionService = new CompactionService<>(dataDir, indexSampleRate, compactionStrategy, mergeStrategy,
                    this.version, this.manifestLock, this.cleanUpService, this.manifest);
        } catch (IOException | RuntimeException e) {
            try {
                this.wal.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
        this.compactionService.checkAndCompactAsync();
        this.tombStoneRetentionPolicy = new DropAllTombStoneRetentionPolicy<>();
    }

    synchronized void flush() throws IOException {
        Version<K> currentVersion = this.version.get();
        MemTable<K> memTable = currentVersion.memTable();
        if (memTable.getSizeInBytes() == 0) return;

        List<Entry<K, Value>> memTableEntries = memTable.entries();
        K minKey = memTableEntries.stream()
                .min(Comparator.comparing(Entry::getKey))
                .orElseThrow()
                .getKey();
        K maxKey = memTableEntries.stream()
                .max(Comparator.comparing(Entry::getKey))
                .orElseThrow()
                .getKey();

        SegmentFiles segmentFiles = null;
        Segment<K> wipSegment = null;

        try(ManagedFileSupplier fileFactory = new ManagedFileSupplier(segmentFileFactory::create)){
            segmentFiles = fileFactory.get();
            wipSegment = this.ssTable.write(memTableEntries, segmentFiles.dataFile(),
                    segmentFiles.indexFile(), segmentFiles.bloomFilterFile(), this.indexSampleRate, 0);
            wipSegment.setMinKey(this.codec.encodeKey(minKey));
            wipSegment.setMaxKey(this.codec.encodeKey(maxKey));
            fileFactory.commit();
        }
        Segment<K> segment = wipSegment;

        FileUtils.fsyncDirectory(this.dataDir);

        synchronized (this.manifestLock) {
            try{
                this.manifest.append(segment.getDataFile().getName());
            }catch (TruncationRollbackFailureException e){
                readOnlyMode.set(true);
                LOG.log(System.Logger.Level.WARNING, "Store switched to Read Only mode");
                return;
            }
            this.version.updateAndGet(current -> {
                List<Segment<K>> newList = new ArrayList<>(current.segments());
                newList.add(segment);
                return new Version<>(new MemTable<>(this.memTableThreshold, this.codec), newList);
            });
        }
        this.wal.reset();

        this.compactionService.checkAndCompactAsync();
    }

    public void put(K key, byte[] value) throws IOException {
        if (value == null) {
            throw new IllegalArgumentException("value must not be null; use delete(key) to remove a key");
        }
        put(key, Value.of(value));
    }

    public void delete(K key) throws IOException {
        put(key, Value.tombstone());
    }

    synchronized void put(K key, Value value) throws IOException {
        if(readOnlyMode.get()) {
            throw new IllegalStateException("Write operation not allowed in read only mode");
        }
        Version<K> currentVersion = this.version.get();

        Value valueWithId = Value.withId(this.eventCounter.incrementAndGet(), value);
        this.wal.append(key, valueWithId);
        this.wal.fsync();
        currentVersion.memTable().put(key, valueWithId);

        if (currentVersion.memTable().isFull()) this.flush();
    }

    public byte[] get(K key) throws IOException {
        Value value = getValue(key);
        return value == null || value.isTombstone() ? null : value.getData();
    }

    Value getValue(K key) throws IOException {
        this.getCallCount++;
        Version<K> currentVersion = this.version.get();

        Value value = currentVersion.memTable().get(key);
        if (value != null) return value;

        byte[] encodedKey = this.codec.encodeKey(key);

        return withPinnedSegments(pinnedSegments -> {
            pinnedSegments.sort((a, b) -> {
                if (a.getLevel() == b.getLevel()) {
                    return this.codec.compareEncoded(a.getMinKey(), b.getMinKey());
                } else {
                    return Integer.compare(a.getLevel(), b.getLevel());
                }
            });
            Value resultValue = null;
            long maxEventId = -1L;
            for (Segment<K> segment : pinnedSegments) {
                if (segment.keyDefinitelyNotInSegment(encodedKey, this.codec)) continue;
                this.segmentsConsultedCount++;
                Value segmentValue = this.ssTable.get(key, segment.getDataFile(), segment.getLoadedIndex());
                if (segmentValue != null) {
                    if (segment.getLevel() == 0) {
                        if (segmentValue.getId() > maxEventId) {
                            maxEventId = segmentValue.getId();
                            resultValue = segmentValue;
                        }
                    } else {
                        return resultValue != null ? resultValue : segmentValue;
                    }
                }
            }
            return resultValue;
        });
    }

    void sharedCompactionLogic(List<Segment<K>> selectedSegments) throws IOException {
        this.compactionService.sharedCompactionLogic(selectedSegments);
    }

    public ScanCursor<K, byte[]> scan(K low, K high) throws IOException {
        EntrySource<K> source = scanValues(low, high);
        return new ScanCursor<K, byte[]>() {
            @Override
            public boolean hasNext() throws IOException {
                return source.hasNext();
            }

            @Override
            public Entry<K, byte[]> next() throws IOException {
                Entry<K, Value> entry = source.next();
                return new Entry<>(entry.getKey(), entry.getValue().getData());
            }

            @Override
            public void close() throws IOException {
                source.close();
            }
        };
    }

    EntrySource<K> scanValues(K low, K high) throws IOException {
        List<EntrySource<K>> cursors = new ArrayList<>();
        byte[] encodedLow = this.codec.encodeKey(low);
        byte[] encodedHigh = this.codec.encodeKey(high);
        Predicate<Segment<K>> shouldPinSegment = new Predicate<Segment<K>>() {
            @Override
            public boolean test(Segment<K> segment) {
                return codec.compareEncoded(encodedLow, segment.getMaxKey()) <= 0 && codec.compareEncoded(encodedHigh, segment.getMinKey()) >= 0;
            }
        };
        Pair<MemTable<K>, List<Segment<K>>> currentVersionData = currentVersionPinnedData(shouldPinSegment);
        List<Segment<K>> pinnedSegments = currentVersionData.getSecond();
        MemTable<K> memTable = currentVersionData.getFirst();
        List<Entry<K, Value>> memTableEntries = memTable.range(low, high);
        cursors.add(this.ssTable.memTableCursor(memTableEntries));
        Object token = trackOpenScanPin();

        try {
            for (Segment<K> segment : pinnedSegments) {
                cursors.add(this.ssTable.rangeCursor(segment.getDataFile(), segment.getLoadedIndex(), encodedLow, encodedHigh));
            }


            return new MergeCursor<>(cursors, this.tombStoneRetentionPolicy, () -> {
                pinnedSegments.forEach(Segment::unpin);
                untrackOpenScanPin(token);
            });
        } catch (Throwable t) {
            pinnedSegments.forEach(Segment::unpin);
            untrackOpenScanPin(token);
            throw t;
        }
    }

    @Override
    public void close() throws IOException {
        this.wal.close();
        this.compactionService.shutdown();
    }

    public void awaitCompaction() throws InterruptedException {
        this.compactionService.awaitCompaction();
    }

    int memTableSizeInBytes() {
        return this.version.get().memTable().getSizeInBytes();
    }

    int segmentCount() {
        return this.version.get().segments().size();
    }

    long getCallCount() {
        return this.getCallCount;
    }

    long segmentsConsultedCount() {
        return this.segmentsConsultedCount;
    }

    File walFile() {
        return this.dataDir.resolve(FileConstants.WAL_FILE_NAME).toFile();
    }

    File manifestFile() {
        return this.dataDir.resolve(FileConstants.MANIFEST_FILE_NAME).toFile();
    }

    List<Segment<K>> segments() {
        return this.version.get().segments();
    }

    private <T> T withPinnedSegments(PinnedSegmentsAction<K, T> body) throws IOException {
        Pair<MemTable<K>, List<Segment<K>>> currentVersionData = currentVersionPinnedData((segment) -> true);
        List<Segment<K>> pinnedSegments = currentVersionData.getSecond();

        try {
            return body.apply(pinnedSegments);
        } finally {
            pinnedSegments.forEach(Segment::unpin);
        }
    }

    private interface PinnedSegmentsAction<K, T> {
        T apply(List<Segment<K>> pinnedSegments) throws IOException;
    }

    Pair<MemTable<K>,List<Segment<K>>> currentVersionPinnedData(Predicate<Segment<K>> shouldPinSegment){
        List<Segment<K>> pinnedSegments = new ArrayList<>();
        MemTable<K> memTable;

        while (true) {
            Version<K> currentVersion = this.version.get();
            List<Segment<K>> segmentsSnapshot = new ArrayList<>(currentVersion.segments());

            pinnedSegments.clear();

            boolean pinningFailed = false;

            for (Segment<K> segment : segmentsSnapshot) {
                if(!shouldPinSegment.test(segment)) continue;
                if (!segment.pin()) {
                    pinningFailed = true;
                    break;
                }
                pinnedSegments.add(segment);
            }

            if (!pinningFailed) {
                memTable = currentVersion.memTable();
                break;
            }
            pinnedSegments.forEach(Segment::unpin);
        }

        return new Pair<>(memTable,pinnedSegments);
    }

    Object trackOpenScanPin() {
        Object token = new Object();
        openVersionPins.put(token, System.nanoTime());
        return token;
    }

    void untrackOpenScanPin(Object token) {
        openVersionPins.remove(token);
    }

    int openVersionPinCount() {
        return this.openVersionPins.size();
    }

    long oldestOpenPinAgeInMillis() {
        long now = System.nanoTime();
        return openVersionPins.values().stream()
                .mapToLong(startTime -> (now - startTime) / 1_000_000)
                .max()
                .orElse(-1);
    }
}
