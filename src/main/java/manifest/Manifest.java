package manifest;

import constants.FileConstants;
import constants.SegmentAction;
import manifest.dto.InitialiseManifestResult;
import manifest.dto.ManifestData;
import manifest.dto.SegmentChangeLog;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;


public class Manifest {
    private final File manifestFile;
    private final AtomicLong sequenceNumber;
    private final ManifestWriter writer;
    private static final System.Logger LOGGER = System.getLogger(Manifest.class.getName());

    private Manifest(File manifestFile, long sequenceNumber){
        this.manifestFile = manifestFile;
        this.sequenceNumber = new AtomicLong(sequenceNumber);
        this.writer = new ManifestWriter(manifestFile);
    }

    public synchronized void append(ManifestPayload manifestPayload) throws IOException{
        writer.append(() -> encodeRecord(manifestPayload));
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

    public static InitialiseManifestResult initialiseManifestFile(File manifestFile) throws IOException{
        if(manifestFile.exists()){
            byte[] expectedHeader = FileConstants.MANIFEST_FILE_START_LINE.getBytes(StandardCharsets.UTF_8);
            long fileSize= Files.size(manifestFile.toPath());
            if(fileSize< expectedHeader.length){
                throw new IOException("Truncated Manifest header found: "+ manifestFile.getAbsolutePath());
            }
            ManifestData manifestData;
            try(ManifestReader reader = ManifestReader.open(manifestFile)){
                manifestData = reader.readAllRecords();
            }
            long sequenceId = Math.max(0, manifestData.lastSequenceNumber());
            Manifest manifest = new Manifest(manifestFile, sequenceId);
            if(manifestData.position() < fileSize) {
                LOGGER.log(System.Logger.Level.WARNING, "Truncating manifest file: "+manifestFile.getAbsolutePath() + " from "+fileSize+ " to "+ manifestData.position());
                manifest.truncateFile(manifestData.position());
            }
            return new InitialiseManifestResult(manifest, manifestData.records());
        }else{
            Manifest manifest = new Manifest(manifestFile, 0);
            manifest.rewrite(List.of());
            return new InitialiseManifestResult(manifest, List.of());
        }
    }

    public boolean fileExists(){
        return this.manifestFile.exists();
    }

    public Path getFilePath(){
        return this.manifestFile.toPath();
    }

    public long getFileSize(){
        return this.manifestFile.length();
    }

    private byte[] encodeRecord(ManifestPayload manifestPayload) throws IOException{
        byte[] data = manifestPayload.encode();
        return RecordCodec.encodeRecord(data, sequenceNumber.incrementAndGet());
    }

    public void truncateFile(long position) throws IOException {
        this.writer.truncateFile(position);
    }
}
