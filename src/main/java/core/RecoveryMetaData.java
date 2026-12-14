package core;

import registrator.SegmentRegistrar;

public record RecoveryMetaData<K extends Comparable<K>>(SegmentRegistrar<K> segmentRegistrar, long maxEventId) {
}
