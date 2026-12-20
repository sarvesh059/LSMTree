package manifest;

import constants.FileConstants;
import manifest.RecordCodec.RecordHeader;
import manifest.dto.ManifestData;
import manifest.dto.ManifestRecord;
import manifest.exceptions.CRCMismatchException;
import manifest.exceptions.InvalidPayloadLengthException;
import manifest.exceptions.ShortHeaderException;
import manifest.exceptions.TruncatedRecordException;
import manifest.exceptions.UnrecognisedRecordException;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static manifest.RecordCodec.HEADER_SIZE;
import static manifest.RecordCodec.magic;

final class ManifestReader implements Closeable {
    private final File manifestFile;
    private final FileChannel fileChannel;

    @FunctionalInterface
    private interface ByteSource {
        void readFully(byte[] destination) throws IOException;
    }

    private ManifestReader(File manifestFile, FileChannel fileChannel){
        this.manifestFile = manifestFile;
        this.fileChannel = fileChannel;
    }

    static ManifestReader open(File manifestFile) throws IOException {
        return new ManifestReader(manifestFile, FileChannel.open(manifestFile.toPath(), StandardOpenOption.READ));
    }

    ManifestData readAllRecords() throws IOException{
        List<ManifestRecord> records = new ArrayList<>();
        long fileSize = fileChannel.size();
        long position = 0;
        long lastSequenceNumber = -1;
        DataInputStream in = new DataInputStream(new BufferedInputStream(Channels.newInputStream(fileChannel), 64*1024));

        byte[] expectedHeader = FileConstants.MANIFEST_FILE_START_LINE.getBytes(StandardCharsets.UTF_8);
        byte[] manifestHeader = new byte[expectedHeader.length];
        in.readFully(manifestHeader);

        if(!Arrays.equals(expectedHeader, manifestHeader)){
            throw new IOException("Manifest file not recognised: "+ filePath());
        }
        position += expectedHeader.length;

        while(position < fileSize){
            ManifestRecord record = null;

            try{
                record = readRecord(in::readFully, position, fileSize);
            } catch(UnrecognisedRecordException e){
                if(isZeroTail(position)){
                    break;
                }
                throw e;
            }
            catch (TruncatedRecordException  e){
                if(validRecordFollows(position, fileSize)){
                    throw e;
                }
                break;
            } catch (ShortHeaderException e){
                break;
            }


            if(lastSequenceNumber >= record.sequenceNumber()){
                throw new IOException("Wrong sequence numbers ordering in manifest: "+lastSequenceNumber+ " and "+record.sequenceNumber() + " at position: "+ position + ". File: "+filePath());
            }
            lastSequenceNumber = record.sequenceNumber();
            position += record.sizeInBytes();
            records.add(record);
        }

        return new ManifestData(records, lastSequenceNumber, position);
    }

    private ManifestRecord readRecord(ByteSource source, long startPosition, long fileSize) throws IOException {
        if(startPosition+HEADER_SIZE > fileSize){
            throw new ShortHeaderException( "Truncated manifest record header located at position: "+startPosition + ". File: "+filePath());
        }
        byte[] header = new byte[HEADER_SIZE];
        source.readFully(header);
        RecordHeader recordHeader = RecordCodec.parseHeader(header, startPosition, filePath());

        long bytesToEof = fileSize - startPosition - HEADER_SIZE;
        byte[] payload = new byte[(int) Math.min(recordHeader.payloadLength(), bytesToEof)];
        source.readFully(payload);
        return RecordCodec.decode(recordHeader, payload, startPosition, filePath());
    }

    private ByteSource positionalSource(long startPosition){
        long[] cursor = {startPosition};
        return destination -> {
            ByteBuffer buffer = ByteBuffer.wrap(destination);
            while(buffer.hasRemaining()){
                if(fileChannel.read(buffer, cursor[0] + buffer.position()) == -1){
                    throw new EOFException("Unexpected end of manifest at position: " + (cursor[0] + buffer.position()) + ". File: " + filePath());
                }
            }
            cursor[0] += destination.length;
        };
    }

    private boolean validRecordFollows(long position, long fileSize) throws IOException {
        ByteBuffer byteBuffer = ByteBuffer.allocate(magic.length);
        while(position + HEADER_SIZE < fileSize){
            byteBuffer.clear();
            int bytesRead = fileChannel.read(byteBuffer, position + HEADER_SIZE);

            if (bytesRead == -1) {
                break;
            }

            byteBuffer.flip();

            boolean matches = true;

            for (byte b : magic) {
                if (!byteBuffer.hasRemaining() || byteBuffer.get() != b) {
                    matches = false;
                    break;
                }
            }

            if(matches){
                try{
                    readRecord(positionalSource(position+HEADER_SIZE), position+HEADER_SIZE, fileSize);
                }catch(TruncatedRecordException | InvalidPayloadLengthException | CRCMismatchException | ShortHeaderException  e){
                    position++;
                    continue;
                }catch(Exception e){
                    return true;
                }
                return true;
            }

            position++;
        }
        return false;
    }

    private boolean isZeroTail(long position) throws IOException {
        ByteBuffer byteBuffer = ByteBuffer.allocate(8192);
        while(position < fileChannel.size()){
            byteBuffer.clear();

            int byteRead = fileChannel.read(byteBuffer, position);

            if(byteRead == -1){
                break;
            }

            byteBuffer.flip();

            while(byteBuffer.hasRemaining()){
                if(byteBuffer.get() != 0){
                    return false;
                }
            }
            position += byteRead;
        }
        return true;
    }

    private String filePath(){
        return manifestFile.getAbsolutePath();
    }

    @Override
    public void close() throws IOException {
        fileChannel.close();
    }
}
