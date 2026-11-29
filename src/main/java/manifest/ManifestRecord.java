package manifest;

public record ManifestRecord(Long sequenceNumber, ManifestPayload manifestPayload, long sizeInBytes) {
}
