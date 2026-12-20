package manifest;

import constants.FileConstants;
import core.FileUtils;
import manifest.exceptions.TruncationRollbackFailureException;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

final class ManifestWriter {
    private final File manifestFile;
    private static final System.Logger LOG = System.getLogger(ManifestWriter.class.getName());

    @FunctionalInterface
    interface RecordEncoder {
        byte[] encode() throws IOException;
    }

    ManifestWriter(File manifestFile){
        this.manifestFile = manifestFile;
    }

    void append(RecordEncoder recordEncoder) throws IOException{
        try(FileChannel channel = FileChannel.open(manifestFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)){
            long originalSize = channel.size();

            try {
                channel.position(originalSize);

                byte[] record = recordEncoder.encode();

                writeFully(channel, record);
                channel.force(true);

            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "Failed to append record to manifest: "+manifestFile.getAbsolutePath(), e);
                truncateFile(originalSize);

                throw e;
            }
        }
    }

    void truncateFile(long position) throws IOException{
        try(FileChannel channel = FileChannel.open(manifestFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)){
            channel.truncate(position);
            channel.force(true);
        } catch (IOException rollbackException) {
            LOG.log(System.Logger.Level.ERROR, "Failed to rollback the truncated record: "+manifestFile.getAbsolutePath(), rollbackException);
            throw new TruncationRollbackFailureException("Failed to truncate the record: "+ manifestFile.getAbsolutePath() +" with exception: "+ rollbackException.getMessage());
        }
    }

    void rewrite(RecordEncoder recordEncoder) throws IOException {
        File tmpFile = new File(manifestFile.getParent(), manifestFile.getName() + ".tmp");
        try(FileChannel channel = FileChannel.open(tmpFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)){
            writeFully(channel, FileConstants.MANIFEST_FILE_START_LINE);
            byte[] data = recordEncoder.encode();
            writeFully(channel, data);
            channel.force(true);
        }
        Files.move(tmpFile.toPath(), manifestFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        File parent = manifestFile.getParentFile();
        if (parent != null) {
            FileUtils.fsyncDirectory(parent.toPath());
        }
    }

    private static void writeFully(FileChannel channel, byte[] data)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(data);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
    }

    private static void writeFully(FileChannel channel, String data)
            throws IOException {
        writeFully(channel, data.getBytes(StandardCharsets.UTF_8));
    }
}
