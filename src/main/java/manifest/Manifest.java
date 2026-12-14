package manifest;

import constants.FileConstants;
import constants.SegmentAction;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

public class Manifest {
    private final File manifestFile;
    private final AtomicLong sequenceNumber;
    private final ManifestWriter writer;
    private static final System.Logger LOG = System.getLogger(Manifest.class.getName());

    private Manifest(File manifestFile, long sequenceNumber){
        this.manifestFile = manifestFile;
        this.sequenceNumber = new AtomicLong(sequenceNumber);
        this.writer = new ManifestWriter(manifestFile);
    }

    public void append(String segmentId) throws IOException {
        SegmentChangeLog segmentChangeLog = new SegmentChangeLog(segmentId, SegmentAction.ADDED);
        ManifestPayload manifestPayload = new ManifestPayload(List.of(segmentChangeLog));
        append(manifestPayload);
    }

    public synchronized void append(ManifestPayload manifestPayload) throws IOException{
        writer.append(() -> encodeRecord(manifestPayload));
    }

    public List<String> readAll() throws IOException {
        List<ManifestPayload> payloads = readPayloads();
        Set<String> segmentSet = new LinkedHashSet<>();
        for(ManifestPayload payload: payloads){
            for(SegmentChangeLog segmentChangeLog: payload.getSegmentChangeLogs()){
                if(segmentChangeLog.segmentAction().equals(SegmentAction.ADDED)){
                    segmentSet.add(segmentChangeLog.segmentId());
                }else if(segmentChangeLog.segmentAction().equals(SegmentAction.REMOVED)){
                    if(!segmentSet.remove(segmentChangeLog.segmentId())){
                        LOG.log(System.Logger.Level.WARNING, "Skipping "+segmentChangeLog.segmentId()+" as the segment is not live");
                    }
                }
            }
        }
        return segmentSet.stream().toList();
    }

    public List<ManifestPayload> readPayloads() throws IOException {
        List<ManifestRecord> records;
        try(ManifestReader reader = ManifestReader.open(this.manifestFile)){
            records = reader.readAllRecords();
        }
        return records.stream().map(ManifestRecord::manifestPayload).toList();
    }

    public synchronized void rewrite(List<String> segmentIds) throws IOException {
        List<SegmentChangeLog> segmentChangeLogList = new ArrayList<>();
        for(String segmentId: segmentIds){
            SegmentChangeLog segmentChangeLog = new SegmentChangeLog(segmentId, SegmentAction.ADDED);
            segmentChangeLogList.add(segmentChangeLog);
        }
        ManifestPayload manifestPayload = new ManifestPayload(segmentChangeLogList);
        writer.rewrite(() -> encodeRecord(manifestPayload));
    }

    public static Manifest initialiseManifestFile(File manifestFile) throws IOException{
        if(manifestFile.exists()){
            byte[] expectedHeader = FileConstants.MANIFEST_FILE_START_LINE.getBytes(StandardCharsets.UTF_8);
            if(Files.size(manifestFile.toPath()) < expectedHeader.length){
                throw new IOException("Truncated Manifest header found: "+ manifestFile.getAbsolutePath());
            }
            List<ManifestRecord> manifestRecords;
            try(ManifestReader reader = ManifestReader.open(manifestFile)){
                manifestRecords = reader.readAllRecords();
            }
            long sequenceId = manifestRecords.stream().map(ManifestRecord::sequenceNumber).max(Long::compareTo).orElse(0L);
            return new Manifest(manifestFile, sequenceId);
        }else{
            Manifest manifest = new Manifest(manifestFile, 0);
            manifest.rewrite(List.of());
            return manifest;
        }
    }

    public boolean fileExists(){
        return this.manifestFile.exists();
    }

    public Path getFilePath(){
        return this.manifestFile.toPath();
    }

    private byte[] encodeRecord(ManifestPayload manifestPayload) throws IOException{
        byte[] data = manifestPayload.encode();
        return RecordCodec.encodeRecord(data, sequenceNumber.incrementAndGet());
    }
}
