package memento.base;

import clojure.lang.IPersistentSet;
import clojure.lang.PersistentHashSet;

import java.util.Objects;

public class EntryMeta {

    public static final Object absent = new Object();

    public static Object unwrap(Object o) {
        return o instanceof EntryMeta ? ((EntryMeta) o).v : o;
    }

    public static EntryMeta of(Object v, boolean noCache, IPersistentSet secIds) {
        return noCache ? new NoCacheEntryMeta(v, secIds) : new EntryMeta(v, secIds);
    }

    protected final Object v;
    protected final IPersistentSet secIds;

    public EntryMeta(Object v, IPersistentSet secIds) {
        this.v = v;
        this.secIds = (secIds == null || secIds.count() == 0) ? PersistentHashSet.EMPTY : secIds;
    }

    public Object getV() {
        return v;
    }

    public boolean isNoCache() {
        return false;
    }

    public IPersistentSet getSecIds() {
        return secIds;
    }

    public boolean hasSecIds() {
        return secIds != PersistentHashSet.EMPTY;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof EntryMeta) || o instanceof CacheEntry) return false;
        EntryMeta entryMeta = (EntryMeta) o;
        return isNoCache() == entryMeta.isNoCache()
                && Objects.equals(v, entryMeta.v)
                && secIds.equals(entryMeta.secIds);
    }

    @Override
    public int hashCode() {
        return Objects.hash(v, isNoCache(), secIds);
    }

    @Override
    public String toString() {
        return "EntryMeta{" +
                "v=" + v +
                ", noCache=" + isNoCache() +
                ", secIds=" + secIds +
                '}';
    }

    private static final class NoCacheEntryMeta extends EntryMeta {
        private NoCacheEntryMeta(Object v, IPersistentSet secIds) {
            super(v, secIds);
        }

        @Override
        public boolean isNoCache() {
            return true;
        }
    }
}
