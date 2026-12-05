package manifest;

import constants.FileConstants;
import core.FileUtils;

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

    @FunctionalInterface
    interface RecordEncoder {
        byte[] encode() throws IOException;
    }

    ManifestWriter(File manifestFile){
        this.manifestFile = manifestFile;
    }

    void append(RecordEncoder recordEncoder) throws IOException{
        try(FileChannel channel = FileChannel.open(manifestFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)){
            channel.position(channel.size());

            byte[] record = recordEncoder.encode();
            writeFully(channel, record);
            channel.force(true);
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
