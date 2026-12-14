package service;

import core.ManagedFileSupplier;
import exception.LiveSetBuildingException;
import exception.ReadOnlyStoreException;
import manifest.exceptions.TruncationRollbackFailureException;
import registrator.SegmentRegistrar;
import registrator.Version;
import compaction.CompactionStrategy;
import compaction.MergeStrategy;
import core.FileUtils;
import core.Segment;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public class CompactionService<K extends Comparable<K>> {
    private final Path dataDir;
    private final int indexSampleRate;
    private final CompactionStrategy<K> compactionStrategy;
    private final MergeStrategy<K> mergeStrategy;
    private final CleanUpService<K> cleanUpService;
    private final ExecutorService compactionExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean compactionInProgress = new AtomicBoolean(false);
    private final SegmentFileFactory segmentFileFactory;
    private final SegmentRegistrar<K> segmentRegistrar;

    public CompactionService(Path dataDir, int indexSampleRate, CompactionStrategy<K> compactionStrategy,
                             MergeStrategy<K> mergeStrategy,
                             CleanUpService<K> cleanUpService, SegmentRegistrar<K> segmentRegistrar) {
        this.dataDir = dataDir;
        this.indexSampleRate = indexSampleRate;
        this.compactionStrategy = compactionStrategy;
        this.mergeStrategy = mergeStrategy;
        this.cleanUpService = cleanUpService;
        this.segmentFileFactory = new SegmentFileFactory(dataDir);
        this.segmentRegistrar = segmentRegistrar;
    }

    public void checkAndCompactAsync() {
        List<Segment<K>> live = liveSegments(this.segmentRegistrar.getCurrentVersion());
        if (!this.segmentRegistrar.isReadOnly() && this.compactionStrategy.shouldCompact(live) && this.compactionInProgress.compareAndSet(false, true)) {
            List<Segment<K>> selectedSegments = this.compactionStrategy.select(live);
            compactionExecutor.submit(() -> runCompactionAsync(selectedSegments, live));
        }
    }

    public void sharedCompactionLogic(List<Segment<K>> selectedSegments) throws IOException {
        List<Segment<K>> live = liveSegments(this.segmentRegistrar.getCurrentVersion());
        sharedCompactionLogic(selectedSegments, live);
    }

    void sharedCompactionLogic(List<Segment<K>> selectedSegments, List<Segment<K>> segmentsSnapshot) throws IOException {
        if(this.segmentRegistrar.isReadOnly()) return;
        List<Segment<K>> pinnedSegments = new ArrayList<>();
        for(Segment<K> segment: selectedSegments){
            if(segment.pin()){
                pinnedSegments.add(segment);
            }else{
                pinnedSegments.forEach(Segment::unpin);
                return;
            }
        }

        List<Segment<K>> newSegments = new ArrayList<>();
        try(ManagedFileSupplier fileFactory = new ManagedFileSupplier(segmentFileFactory::create)){
            newSegments.addAll(this.mergeStrategy.merge(selectedSegments, segmentsSnapshot, fileFactory, this.indexSampleRate));
            FileUtils.fsyncDirectory(this.dataDir);
            fileFactory.commit();
        }
        finally {
            selectedSegments.forEach(Segment::unpin);
        }

        try{

            this.segmentRegistrar.compaction(newSegments, selectedSegments);
        }catch (ReadOnlyStoreException | LiveSetBuildingException e){
            newSegments.forEach(Segment::markDeleted);
            cleanUpService.cleanUp(newSegments);
            return;
        }


        selectedSegments.forEach(Segment::markDeleted);

        cleanUpService.cleanUp(selectedSegments);
    }

    private void runCompactionAsync(List<Segment<K>> selectedSegments, List<Segment<K>> segmentsSnapshot) {
        try {
            sharedCompactionLogic(selectedSegments, segmentsSnapshot);
        } catch (Throwable _) {

        } finally {
            compactionInProgress.set(false);
            checkAndCompactAsync();
        }
    }

    private List<Segment<K>> liveSegments(Version<K> version) {
        return version.segments().stream().filter(s -> !s.isDeleted()).toList();
    }

    public void awaitCompaction() throws InterruptedException {
        while (true) {
            try {
                this.compactionExecutor.submit(() -> {}).get();
            } catch (ExecutionException e) {
                throw new RuntimeException(e);
            }
            if (!this.compactionInProgress.get()) return;
        }
    }

    public void shutdown() {
        this.compactionExecutor.shutdown();
        try {
            this.compactionExecutor.awaitTermination(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }
}
