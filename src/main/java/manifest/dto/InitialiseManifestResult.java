package manifest.dto;

import manifest.Manifest;

import java.util.List;

public record InitialiseManifestResult(Manifest manifest, List<ManifestRecord> manifestRecords) {
}
