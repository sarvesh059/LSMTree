package manifest.dto;

import manifest.ManifestPayload;

public record ManifestRecord(Long sequenceNumber, ManifestPayload manifestPayload, long sizeInBytes) {
}
