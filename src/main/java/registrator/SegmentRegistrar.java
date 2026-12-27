package registrator;

import constants.SegmentAction;
import core.Segment;
import exception.DirectoryFsyncException;
import exception.LiveSetBuildingException;
import exception.ReadOnlyStoreException;
import manifest.Manifest;
import manifest.ManifestPayload;
import manifest.dto.InitialiseManifestResult;
import manifest.dto.ManifestRecord;
import manifest.dto.SegmentChangeLog;
import manifest.exceptions.TruncationRollbackFailureException;
import memTable.MemTable;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

public class SegmentRegistrar<K extends Comparable<K>> {
    private final Object manifestLock = new Object();
    private final AtomicReference<Version<K>> version;
    private final Manifest manifest;
    private final AtomicBoolean readOnlyMode;
    private long snapshotTriggerSize;
    private static final System.Logger LOGGER = System.getLogger(SegmentRegistrar.class.getName());

    private SegmentRegistrar(Manifest manifest, Version<K> version, boolean readOnlyMode) {
        this.version = new AtomicReference<>(version);
        this.readOnlyMode = new AtomicBoolean(readOnlyMode);
        this.manifest = manifest;
        this.snapshotTriggerSize = (long) Math.max(1_000_000, 1.5 * manifest.getFileSize());
    }

    public static <K extends  Comparable<K>> SegmentRegistrar<K> open(File manifestFile, MemTable<K> memTable, SegmentLoader<K> segmentLoader) throws IOException {
        InitialiseManifestResult initialiseManifestResult = Manifest.initialiseManifestFile(manifestFile);
        Manifest manifest = initialiseManifestResult.manifest();
        LiveSetBuilder<String> liveSetBuilder = new LiveSetBuilder<>(List.of(), Function.identity());
        for(ManifestRecord record: initialiseManifestResult.manifestRecords()){
            List<String> added = new ArrayList<>();
            List<String> removed = new ArrayList<>();
            for (SegmentChangeLog segmentChangeLog : record.manifestPayload().getSegmentChangeLogs()) {
                if (segmentChangeLog.segmentAction() == SegmentAction.ADDED) added.add(segmentChangeLog.segmentId());
                else if (segmentChangeLog.segmentAction() == SegmentAction.REMOVED) removed.add(segmentChangeLog.segmentId());
            }
            if(!liveSetBuilder.apply(added, removed)){
                throw new LiveSetBuildingException("Failed to build live set for segment operation: addedSegments: "+ added + " removedSegments "+ removed);
            }
        }
        List<String> segmentIds = liveSetBuilder.build();
        List<Segment<K>> segments = new ArrayList<>();
        for(String segmentId: segmentIds){
            Segment<K> segment = segmentLoader.load(segmentId, manifestFile.getParentFile().toPath());
            segments.add(segment);
        }
        Version<K> newVersion = new Version<>(memTable, segments);
        boolean readOnlyMode = false;
        try{
            createManifestSnapshot(manifest, segmentIds);
        }catch (DirectoryFsyncException e){
            readOnlyMode = true;
        }
        return new SegmentRegistrar<>(manifest, newVersion, readOnlyMode);
    }

    private static void createManifestSnapshot(Manifest manifest, List<String> liveSegmentIds) throws IOException {
        try{
            manifest.rewrite(liveSegmentIds);
        } catch (DirectoryFsyncException e){
            LOGGER.log(System.Logger.Level.WARNING, "Fail to fsync manifest to directory", e);
            throw e;
        } catch (IOException e){
            LOGGER.log(System.Logger.Level.WARNING, "Fail to rewrite manifest into 1 snapshot", e);
        }
    }


    private List<SegmentChangeLog> buildSegmentChangeLogs(List<Segment<K>> segmentsAdded, List<Segment<K>> segmentsRemoved){
        List<SegmentChangeLog> segmentChangeLogs = new ArrayList<>();
        segmentChangeLogs.addAll(segmentsAdded.stream().map(kSegment -> new SegmentChangeLog(kSegment.getDataFile().getName(), SegmentAction.ADDED)).toList());
        segmentChangeLogs.addAll(segmentsRemoved.stream().map(kSegment -> new SegmentChangeLog(kSegment.getDataFile().getName(), SegmentAction.REMOVED)).toList());
        return segmentChangeLogs;
    }


    public void flush(Segment<K> newSegment, MemTable<K> newMemtable) throws IOException {
        commit(List.of(newSegment), List.of(), Objects.requireNonNull(newMemtable));
    }

    public void compaction(List<Segment<K>> segmentsAdded, List<Segment<K>> segmentsRemoved) throws IOException {
        commit(segmentsAdded, segmentsRemoved,null);
    }

    private void commit(List<Segment<K>> segmentsAdded, List<Segment<K>> segmentsRemoved, MemTable<K> memTable) throws IOException {
        synchronized (this.manifestLock) {
            if(this.readOnlyMode.get()){
                throw new ReadOnlyStoreException("Write operation not allowed in read only mode");
            }
            LiveSetBuilder<Segment<K>> liveSetBuilder = new LiveSetBuilder<>(this.version.get().segments(), (Segment<K> segment) -> segment.getDataFile().getName());

            if(!liveSetBuilder.apply(segmentsAdded, segmentsRemoved)){
                throw new LiveSetBuildingException("Failed to build live sets for operations, segmentsAdded: "+ segmentsAdded + "segmentsRemoved"+segmentsRemoved);
            }
            List<Segment<K>> segmentList = liveSetBuilder.build();
            List<SegmentChangeLog> segmentChangeLogs = buildSegmentChangeLogs(segmentsAdded.stream().toList(), segmentsRemoved.stream().toList());

            Version<K> newVersion = new Version<>(Objects.requireNonNullElseGet(memTable, () -> this.getCurrentVersion().memTable()), segmentList);
            try {
                this.manifest.append(new ManifestPayload(segmentChangeLogs));
                this.version.set(newVersion);
            } catch (TruncationRollbackFailureException e) {
                LOGGER.log(System.Logger.Level.ERROR, "SegmentRegistrar switched to read only mode after TruncationRollbackFailureException",e);
                this.readOnlyMode.set(true);
                throw e;
            }
        }
        createSnapshot();
    }

    void createSnapshot() throws IOException {
        synchronized (this.manifestLock){
            if(!this.isReadOnly() && this.manifest.getFileSize() > this.snapshotTriggerSize){
                Version<K> version = this.getCurrentVersion();
                List<Segment<K>> segments = version.segments();
                List<String> segmentIds = segments.stream().map(kSegment -> kSegment.getDataFile().getName()).toList();
                try{
                    SegmentRegistrar.createManifestSnapshot(this.manifest, segmentIds);
                } catch (DirectoryFsyncException e) {
                    LOGGER.log(System.Logger.Level.ERROR, "SegmentRegistrar switched to read only mode after DirectoryFsyncException",e);
                    this.readOnlyMode.set(true);
                }
                this.snapshotTriggerSize = (long) Math.max(1_000_000, 1.5 * manifest.getFileSize());
            }
        }
    }

    public Version<K> getCurrentVersion(){
        return this.version.get();
    }

    public boolean isReadOnly(){
        return this.readOnlyMode.get();
    }
}
