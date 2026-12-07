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
        return new EntryMeta(v, noCache, secIds);
    }

    protected final Object v;
    protected final boolean noCache;
    protected final IPersistentSet secIds;

    public EntryMeta(Object v, IPersistentSet secIds) {
        this(v, false, secIds);
    }

    public EntryMeta(Object v, boolean noCache, IPersistentSet secIds) {
        this.v = v;
        this.noCache = noCache;
        this.secIds = (secIds == null || secIds.count() == 0) ? PersistentHashSet.EMPTY : secIds;
    }

    public Object getV() {
        return v;
    }

    public boolean isNoCache() {
        return noCache;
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
        return noCache == entryMeta.noCache
                && Objects.equals(v, entryMeta.v)
                && secIds.equals(entryMeta.secIds);
    }

    @Override
    public int hashCode() {
        return Objects.hash(v, noCache, secIds);
    }

    @Override
    public String toString() {
        return "EntryMeta{" +
                "v=" + v +
                ", noCache=" + noCache +
                ", secIds=" + secIds +
                '}';
    }
}
