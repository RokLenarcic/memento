package memento.base;

import clojure.lang.IFn;
import clojure.lang.ISeq;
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

    public static EntryMeta doNotCache(Object value) {
        if (value instanceof EntryMeta) {
            EntryMeta metadata = (EntryMeta) value;
            return metadata.isNoCache() ? metadata : of(metadata.getV(), true, metadata.getSecIds());
        }
        return of(value, true, PersistentHashSet.EMPTY);
    }

    public static EntryMeta withSecId(Object value, Object id) {
        if (value instanceof EntryMeta) {
            EntryMeta metadata = (EntryMeta) value;
            return of(metadata.getV(), metadata.isNoCache(), (IPersistentSet) metadata.getSecIds().cons(id));
        }
        return of(value, false, (IPersistentSet) PersistentHashSet.EMPTY.cons(id));
    }

    public static EntryMeta merge(EntryMeta original, Object transformed) {
        if (!(transformed instanceof EntryMeta)) {
            return of(transformed, original.isNoCache(), original.getSecIds());
        }
        EntryMeta metadata = (EntryMeta) transformed;
        IPersistentSet ids = metadata.getSecIds();
        if (!metadata.hasSecIds()) {
            ids = original.getSecIds();
        } else if (original.hasSecIds()) {
            ids = ids instanceof PersistentHashSet ? ids : PersistentHashSet.create(ids.seq());
            for (ISeq remaining = original.getSecIds().seq(); remaining != null; remaining = remaining.next()) {
                ids = (IPersistentSet) ids.cons(remaining.first());
            }
        }
        return of(metadata.getV(), original.isNoCache() || metadata.isNoCache(), ids);
    }

    public static Object transform(IFn retFn, ISeq args, Object result) {
        if (!(result instanceof EntryMeta)) {
            return retFn.invoke(args, result);
        }
        EntryMeta original = (EntryMeta) result;
        return merge(original, retFn.invoke(args, original.getV()));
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
