package manifest.dto;

import java.util.List;

public record ManifestData(List<ManifestRecord> records, long lastSequenceNumber, long position) {
}
