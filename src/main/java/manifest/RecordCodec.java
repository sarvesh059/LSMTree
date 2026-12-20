package manifest;

import manifest.dto.ManifestRecord;
import manifest.exceptions.CRCMismatchException;
import manifest.exceptions.InvalidPayloadLengthException;
import manifest.exceptions.LengthCorruptionException;
import manifest.exceptions.TruncatedRecordException;
import manifest.exceptions.UnrecognisedRecordException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32C;
import java.util.zip.Checksum;

final class RecordCodec {
    static final byte[] magic = "MANIFEST".getBytes(StandardCharsets.UTF_8);
    static final int MAGIC_OFFSET = 0;
    static final int CRC_OFFSET = magic.length;
    static final int SEQUENCE_OFFSET=CRC_OFFSET+4;
    static final int LENGTH_OFFSET = SEQUENCE_OFFSET+8;
    static final int HEADER_SIZE = LENGTH_OFFSET+4;
    static final int CRC_COVERED_FROM = SEQUENCE_OFFSET;

    record RecordHeader(byte[] bytes, int checksum, long sequenceNumber, int payloadLength) {}

    private RecordCodec(){
    }

    static RecordHeader parseHeader(byte[] header, long startPosition, String filePath) throws IOException {
        byte[] recordMagicTag = new byte[magic.length];
        ByteBuffer.wrap(header).get(MAGIC_OFFSET, recordMagicTag);

        if(!Arrays.equals(magic, recordMagicTag)){
            throw new UnrecognisedRecordException("Manifest record not recognised at position: " + (startPosition) + ". File: "+filePath);
        }

        int readChecksum = ByteBuffer.wrap(header).getInt(CRC_OFFSET);
        long sequenceNumber = ByteBuffer.wrap(header).getLong(SEQUENCE_OFFSET);
        int payloadLength = ByteBuffer.wrap(header).getInt(LENGTH_OFFSET);

        if(payloadLength < 0){
            throw new InvalidPayloadLengthException("Invalid payload length found at position: "+ (startPosition) + ". File: "+filePath);
        }
        return new RecordHeader(header, readChecksum, sequenceNumber, payloadLength);
    }

    static ManifestRecord decode(RecordHeader recordHeader, byte[] payload, long startPosition, String filePath) throws IOException {
        byte[] header = recordHeader.bytes();
        boolean payloadLengthImpliedFlag = payload.length < recordHeader.payloadLength();
        if(payloadLengthImpliedFlag){
            header = header.clone();
            ByteBuffer.wrap(header).putInt(LENGTH_OFFSET, payload.length);
        }

        if(recordHeader.checksum() != checksum(header, payload)){
            if(payloadLengthImpliedFlag) throw new TruncatedRecordException( "Truncated manifest record payload located at position: "+(startPosition) + ". File: "+filePath);
            throw new CRCMismatchException("Corrupted record found at position: "+(startPosition) + ". File: "+filePath);
        }

        if(payloadLengthImpliedFlag) throw new LengthCorruptionException("Corrupted manifest payload length detected: "+(startPosition) + ". File: "+filePath);

        ManifestPayload  manifestPayload = ManifestPayload.decode(payload);
        return new ManifestRecord(recordHeader.sequenceNumber(), manifestPayload, HEADER_SIZE+payload.length);
    }

    static byte[] encodeRecord(byte[] data, long sequenceNumber){
        byte[] header = ByteBuffer.allocate(HEADER_SIZE)
                .put(magic)
                .putInt(0)
                .putLong(sequenceNumber)
                .putInt(data.length)
                .array();
        ByteBuffer.wrap(header).putInt(CRC_OFFSET, checksum(header, data));

        byte[] frame = Arrays.copyOf(header, HEADER_SIZE + data.length);
        System.arraycopy(data, 0, frame, HEADER_SIZE, data.length);
        return frame;
    }

    private static int checksum(byte[] header, byte[] payload){
        Checksum crc = new CRC32C();
        crc.update(header, CRC_COVERED_FROM, HEADER_SIZE - CRC_COVERED_FROM);
        crc.update(payload, 0, payload.length);
        return (int) crc.getValue();
    }
}
