package memento.caffeine;

import memento.base.CacheEntry;
import memento.base.CacheKey;
import memento.base.EntryMeta;

final class IndexedCacheEntry extends CacheEntry {
    // Caffeine may keep an equal key on replacement. Keep this entry's lookup key alive with it.
    private final CacheKey key;

    IndexedCacheEntry(CacheKey key, EntryMeta result, long writeEpoch) {
        super(result.getV(), result.getSecIds(), writeEpoch);
        this.key = key;
    }

    CacheKey getKey() {
        return key;
    }
}
