package manifest.dto;

import constants.SegmentAction;

public record SegmentChangeLog(String segmentId, SegmentAction segmentAction) {
}
