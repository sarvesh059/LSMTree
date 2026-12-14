package registrator;

import core.Segment;

import java.io.IOException;
import java.nio.file.Path;

@FunctionalInterface
public interface SegmentLoader<K> {
    Segment<K> load(String segmentId, Path directory) throws IOException;
}
