package memento.base;

import clojure.lang.IPersistentSet;
import clojure.lang.PersistentHashSet;

/**
 * Internal cache storage entry. User code may return EntryMeta to annotate a
 * result, but completed cache values are stored as CacheEntry.
 */
public final class CacheEntry extends EntryMeta {
    private final long writeEpoch;

    public CacheEntry(Object value, IPersistentSet secIds, long writeEpoch) {
        super(value, secIds);
        this.writeEpoch = writeEpoch;
    }

    public static CacheEntry fromResult(Object result, long writeEpoch) {
        if (result instanceof EntryMeta) {
            EntryMeta entryMeta = (EntryMeta) result;
            if (entryMeta.isNoCache()) {
                throw new IllegalArgumentException("No-cache results are not stored cache entries");
            }
            return new CacheEntry(entryMeta.getV(), entryMeta.getSecIds(), writeEpoch);
        }
        return new CacheEntry(result, PersistentHashSet.EMPTY, writeEpoch);
    }

    public Object getValue() {
        return v;
    }

    public long getWriteEpoch() {
        return writeEpoch;
    }

    public boolean hasSecId(Object secId) {
        return secIds.contains(secId);
    }

    @Override
    public boolean equals(Object o) {
        return this == o;
    }

    @Override
    public int hashCode() {
        return System.identityHashCode(this);
    }
}
