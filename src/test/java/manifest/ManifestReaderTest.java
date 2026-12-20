package manifest;

import constants.FileConstants;
import constants.SegmentAction;
import manifest.dto.SegmentChangeLog;
import manifest.exceptions.LengthCorruptionException;
import manifest.exceptions.TruncatedRecordException;
import manifest.exceptions.UnrecognisedRecordException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class ManifestReaderTest {
    @TempDir
    Path dir;

    private static byte[] record(long sequenceNumber, String segmentId) throws IOException {
        byte[] payload = new ManifestPayload(List.of(new SegmentChangeLog(segmentId, SegmentAction.ADDED))).encode();
        return RecordCodec.encodeRecord(payload, sequenceNumber);
    }

    private Path manifestOf(byte[]... parts) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(FileConstants.MANIFEST_FILE_START_LINE.getBytes(StandardCharsets.UTF_8));
        for(byte[] part: parts) bytes.write(part);
        Path manifest = dir.resolve(FileConstants.MANIFEST_FILE_NAME);
        Files.write(manifest, bytes.toByteArray());
        return manifest;
    }

    private static List<String> read(Path manifest) throws IOException {
        try(ManifestReader reader = ManifestReader.open(manifest.toFile())){
            return reader.readAllRecords().records().stream()
                    .flatMap(record -> record.manifestPayload().getSegmentChangeLogs().stream())
                    .map(SegmentChangeLog::segmentId)
                    .toList();
        }
    }

    private static byte[] withLengthIncreasedBy(byte[] record, int delta){
        byte[] damaged = record.clone();
        ByteBuffer.wrap(damaged).putInt(RecordCodec.LENGTH_OFFSET, ByteBuffer.wrap(damaged).getInt(RecordCodec.LENGTH_OFFSET) + delta);
        return damaged;
    }

    private static byte[] filled(int length, int value){
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) value);
        return bytes;
    }

    @Test
    void everyRecordIsReadInFileOrder() throws IOException {
        Path manifest = manifestOf(record(1, "a"), record(2, "b"), record(3, "c"));

        assertEquals(List.of("a", "b", "c"), read(manifest));
    }

    @Test
    void aManifestWithOnlyItsHeaderHasNoRecords() throws IOException {
        assertEquals(List.of(), read(manifestOf()));
    }

    @Test
    void aPartialHeaderAtTheEndIsDroppedAsATornTail() throws IOException {
        byte[] torn = Arrays.copyOf(record(3, "c"), 10);

        assertEquals(List.of("a", "b"), read(manifestOf(record(1, "a"), record(2, "b"), torn)));
    }

    @Test
    void aRecordCutShortAtTheEndIsDroppedAsATornTail() throws IOException {
        byte[] torn = Arrays.copyOf(record(3, "c"), RecordCodec.HEADER_SIZE + 5);

        assertEquals(List.of("a", "b"), read(manifestOf(record(1, "a"), record(2, "b"), torn)));
    }

    @Test
    void anAllZeroTailAfterTheLastRecordIsDropped() throws IOException {
        assertEquals(List.of("a", "b"), read(manifestOf(record(1, "a"), record(2, "b"), new byte[40])));
    }

    @Test
    void aNonZeroTailThatIsNotARecordRefuses() throws IOException {
        Path manifest = manifestOf(record(1, "a"), record(2, "b"), filled(40, 0x5A));

        assertThrows(UnrecognisedRecordException.class, () -> read(manifest));
    }

    @Test
    void aCompleteLastRecordWhoseLengthWasFlippedUpRefuses() throws IOException {
        Path manifest = manifestOf(record(1, "a"), withLengthIncreasedBy(record(2, "b"), 256));

        assertThrows(LengthCorruptionException.class, () -> read(manifest));
    }

    @Test
    void aLengthPastEofWithAValidRecordAfterItRefuses() throws IOException {
        Path manifest = manifestOf(record(1, "a"), withLengthIncreasedBy(record(2, "b"), 1_000_000), record(3, "c"));

        assertThrows(TruncatedRecordException.class, () -> read(manifest));
    }

    @Test
    void theScanSkipsAFalseMagicAndStillFindsTheValidRecordAfterIt() throws IOException {
        byte[] falseCandidate = Arrays.copyOf("MANIFEST".getBytes(StandardCharsets.UTF_8), RecordCodec.HEADER_SIZE + 10);
        Path manifest = manifestOf(record(1, "a"), withLengthIncreasedBy(record(2, "b"), 1_000_000), falseCandidate, record(3, "c"));

        assertThrows(TruncatedRecordException.class, () -> read(manifest));
    }

    @Test
    void aFalseMagicWithNothingValidAfterItIsDroppedWithTheTornTail() throws IOException {
        byte[] falseCandidate = Arrays.copyOf("MANIFEST".getBytes(StandardCharsets.UTF_8), RecordCodec.HEADER_SIZE + 10);
        Path manifest = manifestOf(record(1, "a"), withLengthIncreasedBy(record(2, "b"), 1_000_000), falseCandidate);

        assertEquals(List.of("a"), read(manifest));
    }
}
