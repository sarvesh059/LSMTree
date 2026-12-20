package manifest;

import constants.SegmentAction;
import manifest.RecordCodec.RecordHeader;
import manifest.dto.ManifestRecord;
import manifest.dto.SegmentChangeLog;
import manifest.exceptions.CRCMismatchException;
import manifest.exceptions.InvalidPayloadLengthException;
import manifest.exceptions.LengthCorruptionException;
import manifest.exceptions.TruncatedRecordException;
import manifest.exceptions.UnrecognisedRecordException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32C;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class RecordCodecTest {
    private static final String PATH = "test-manifest";

    private static byte[] payload(String... segmentIds) throws IOException {
        List<SegmentChangeLog> changeLogs = Arrays.stream(segmentIds)
                .map(segmentId -> new SegmentChangeLog(segmentId, SegmentAction.ADDED))
                .toList();
        return new ManifestPayload(changeLogs).encode();
    }

    private static ManifestRecord decodeAsTheReaderWould(byte[] frame) throws IOException {
        byte[] header = Arrays.copyOf(frame, RecordCodec.HEADER_SIZE);
        RecordHeader recordHeader = RecordCodec.parseHeader(header, 0, PATH);
        int bytesToEof = frame.length - RecordCodec.HEADER_SIZE;
        int payloadLength = Math.min(recordHeader.payloadLength(), bytesToEof);
        byte[] payload = Arrays.copyOfRange(frame, RecordCodec.HEADER_SIZE, RecordCodec.HEADER_SIZE + payloadLength);
        return RecordCodec.decode(recordHeader, payload, 0, PATH);
    }

    private static void addToLength(byte[] frame, int delta){
        ByteBuffer.wrap(frame).putInt(RecordCodec.LENGTH_OFFSET, ByteBuffer.wrap(frame).getInt(RecordCodec.LENGTH_OFFSET) + delta);
    }

    @Test
    void anEncodedRecordDecodesToItsSequenceNumberAndEntries() throws IOException {
        byte[] frame = RecordCodec.encodeRecord(payload("dataFile-a", "dataFile-b"), 7);

        ManifestRecord record = decodeAsTheReaderWould(frame);

        assertEquals(7L, record.sequenceNumber());
        assertEquals(frame.length, record.sizeInBytes(), "the size must cover the header and the payload");
        assertEquals(List.of("dataFile-a", "dataFile-b"),
                record.manifestPayload().getSegmentChangeLogs().stream().map(SegmentChangeLog::segmentId).toList());
    }

    @Test
    void theFrameIsMagicCrcSequenceLengthPayloadWithTheCrcOverSequenceLengthAndPayload() throws IOException {
        byte[] data = payload("dataFile-a");
        byte[] frame = RecordCodec.encodeRecord(data, 42);
        ByteBuffer buffer = ByteBuffer.wrap(frame);

        assertArrayEquals("MANIFEST".getBytes(StandardCharsets.UTF_8), Arrays.copyOf(frame, 8), "magic");
        assertEquals(42L, buffer.getLong(12), "sequence number");
        assertEquals(data.length, buffer.getInt(20), "payload length");
        assertArrayEquals(data, Arrays.copyOfRange(frame, 24, frame.length), "payload");
        CRC32C crc = new CRC32C();
        crc.update(frame, 12, frame.length - 12);
        assertEquals((int) crc.getValue(), buffer.getInt(8), "the CRC covers everything from the sequence number on");
    }

    @Test
    void aRecordWithoutTheMagicIsUnrecognised() throws IOException {
        byte[] frame = RecordCodec.encodeRecord(payload("dataFile-a"), 1);
        frame[3] ^= 0x01;

        assertThrows(UnrecognisedRecordException.class, () -> decodeAsTheReaderWould(frame));
    }

    @Test
    void aNegativeLengthIsRejectedBeforeAnyPayloadIsRead() throws IOException {
        byte[] frame = RecordCodec.encodeRecord(payload("dataFile-a"), 1);
        frame[RecordCodec.LENGTH_OFFSET] ^= (byte) 0x80;

        assertThrows(InvalidPayloadLengthException.class, () -> decodeAsTheReaderWould(frame));
    }

    @Test
    void aFlippedPayloadBitFailsTheChecksum() throws IOException {
        byte[] frame = RecordCodec.encodeRecord(payload("dataFile-a"), 1);
        frame[frame.length - 1] ^= 0x01;

        assertThrows(CRCMismatchException.class, () -> decodeAsTheReaderWould(frame));
    }

    @Test
    void aFlippedSequenceBitFailsTheChecksum() throws IOException {
        byte[] frame = RecordCodec.encodeRecord(payload("dataFile-a"), 1);
        frame[RecordCodec.SEQUENCE_OFFSET + 7] ^= 0x02;

        assertThrows(CRCMismatchException.class, () -> decodeAsTheReaderWould(frame));
    }

    @Test
    void aRecordCutShortIsTruncated() throws IOException {
        byte[] frame = RecordCodec.encodeRecord(payload("dataFile-a"), 1);
        byte[] cut = Arrays.copyOf(frame, RecordCodec.HEADER_SIZE + 5);

        assertThrows(TruncatedRecordException.class, () -> decodeAsTheReaderWould(cut));
    }

    @Test
    void aCompleteRecordWhoseLengthWasFlippedUpIsALengthCorruptionNotATear() throws IOException {
        byte[] frame = RecordCodec.encodeRecord(payload("dataFile-a"), 1);
        addToLength(frame, 256);

        assertThrows(LengthCorruptionException.class, () -> decodeAsTheReaderWould(frame));
    }

    @Test
    void everySingleBitFlipInARecordIsRejected() throws IOException {
        byte[] intact = RecordCodec.encodeRecord(payload("dataFile-a", "dataFile-b"), 3);

        for(int bit = 0; bit < intact.length * 8; bit++){
            byte[] flipped = intact.clone();
            flipped[bit / 8] ^= (byte) (1 << (bit % 8));
            final int flippedBit = bit;
            assertThrows(IOException.class, () -> decodeAsTheReaderWould(flipped),
                    () -> "bit " + flippedBit + " (byte " + flippedBit / 8 + ") flipped, yet the record decoded");
        }
    }
}
