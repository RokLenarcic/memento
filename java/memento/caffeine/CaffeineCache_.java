package memento.caffeine;

import clojure.lang.*;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalListener;
import memento.base.*;

import java.util.*;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.function.BiFunction;

public class CaffeineCache_ implements ICache {

    private static final AtomicLongFieldUpdater<CaffeineCache_> CACHE_EPOCH_UPDATER =
            AtomicLongFieldUpdater.newUpdater(CaffeineCache_.class, "cacheEpoch");

    private final IPersistentMap conf;

    private final BiFunction<Segment, ISeq, CacheKey> keyFn;

    private final IFn retFn;

    private final IFn retExFn;

    private final Cache<CacheKey, Object> delegate;
    private final boolean secondaryIndex;

    private volatile long cacheEpoch = InvalidationClock.NO_INVALIDATION_EPOCH;

    private void invalidateCacheAt(long epoch) {
        long current;
        do {
            current = cacheEpoch;
            if (epoch <= current) {
                return;
            }
        } while (!CACHE_EPOCH_UPDATER.compareAndSet(this, current, epoch));
    }

    private long lastInvalidation(Segment segment) {
        return Long.max(segment.getInvalidationEpoch(), cacheEpoch);
    }

    private boolean lockedOut(IPersistentSet secIds) {
        return secondaryIndex && SecondaryIndex.INSTANCE.hasActiveInvalidation(secIds);
    }

    public CaffeineCache_(Caffeine<Object, Object> builder, final IFn keyFn, final IFn retFn, final IFn retExFn) {
        this(PersistentHashMap.EMPTY, builder, keyFn, retFn, retExFn, true);
    }

    public CaffeineCache_(Caffeine<Object, Object> builder, final IFn keyFn, final IFn retFn, final IFn retExFn,
                          boolean secondaryIndex) {
        this(PersistentHashMap.EMPTY, builder, keyFn, retFn, retExFn, secondaryIndex);
    }

    public CaffeineCache_(IPersistentMap conf, Caffeine<Object, Object> builder, final IFn keyFn, final IFn retFn,
                          final IFn retExFn, boolean secondaryIndex) {
        this.conf = conf == null ? PersistentHashMap.EMPTY : conf;
        this.keyFn = keyFn == null ?
                (segment, args) -> new CacheKey(segment.getId(), segment.getKeyFn().invoke(args)) :
                (segment, args) -> new CacheKey(segment.getId(), keyFn.invoke(segment.getKeyFn().invoke(args)));
        this.retFn = retFn;
        this.delegate = builder.build();
        this.retExFn = retExFn;
        this.secondaryIndex = secondaryIndex;
    }

    @Override
    public IPersistentMap conf() {
        return conf;
    }

    private static Object entryResult(CacheEntry entry) {
        return entry.getSecIds().count() == 0 ? entry.getV() : entry;
    }

    @Override
    public Object cached(Segment segment, ISeq args) {
        CacheKey key = keyFn.apply(segment, args);
        IPersistentSet lockedOutIds = null;
        do {
            if (lockedOutIds != null) {
                // A secondary-ID lockout stays open for as long as the invalidating caller's
                // underlying write takes. Retrying immediately would just lose again for that
                // whole window, re-running the cached function every time, so wait it out.
                try {
                    SecondaryIndex.INSTANCE.awaitQuiescent(lockedOutIds);
                } catch (InterruptedException e) {
                    throw Util.sneakyThrow(e);
                }
                lockedOutIds = null;
            }
            SpecialPromise promise = new SpecialPromise(InvalidationClock.current());
            Object cached = delegate.asMap().putIfAbsent(key, promise);
            if (cached == null) {
                CacheEntry indexedEntry = null;
                try {
                    memento.base.InvalidationTimeline.Operation operation = secondaryIndex
                            ? SecondaryIndex.INSTANCE.startOperation()
                            : null;
                    promise.startLoad(operation);
                    // calculate value
                    IFn f = segment.getF();
                    Object result = f instanceof RestFn ? f.applyTo(args) : AFn.applyToHelper(f, args);
                    if (retFn != null) {
                        result = retFn.invoke(args, result);
                    }
                    if (result instanceof EntryMeta) {
                        EntryMeta metadata = (EntryMeta) result;
                        IPersistentSet ids = metadata.getSecIds();
                        if (metadata.isNoCache()) {
                            if (delegate.asMap().remove(key, promise)
                                    && promise.deliver(result, lastInvalidation(segment))) {
                                return result;
                            } else {
                                promise.reject();
                                if (secondaryIndex && ids.count() != 0) {
                                    lockedOutIds = ids;
                                }
                                continue;
                            }
                        }
                        if (secondaryIndex && ids.count() != 0) {
                            CacheEntry entry = CacheEntry.fromResult(result, InvalidationClock.claimWriteEpoch());
                            SecondaryIndex.INSTANCE.add(this, key, entry);
                            indexedEntry = entry;
                            if (promise.deliver(result, lastInvalidation(segment))
                            && delegate.asMap().replace(key, promise, entry)) {
                                indexedEntry = null;
                                return entry;
                            } else {
                                SecondaryIndex.INSTANCE.removeKeys(this, key, entry);
                                indexedEntry = null;
                                delegate.asMap().remove(key, promise);
                                promise.reject();
                                lockedOutIds = ids;
                                continue;
                            }
                        }
                    }
                    // fall through for non-EntryMeta and EntryMeta that is not isNoCache and no Sec IDs
                    CacheEntry entry = CacheEntry.fromResult(result, InvalidationClock.claimWriteEpoch());
                    if (!promise.deliver(result, lastInvalidation(segment))) {
                        delegate.asMap().remove(key, promise);
                        promise.reject();
                        continue;
                    }
                    if (!delegate.asMap().replace(key, promise, entry)) {
                        promise.reject();
                        continue;
                    }
                    return entryResult(entry);
                } catch (Throwable t) {
                    if (indexedEntry != null) {
                        SecondaryIndex.INSTANCE.removeKeys(this, key, indexedEntry);
                    }
                    delegate.asMap().remove(key, promise);
                    if (!promise.isInvalid()) {
                        Throwable transformed = retExFn == null ? t : (Throwable) retExFn.invoke(args, t);
                        Throwable delivered = transformed == null ? t : transformed;
                        if (promise.deliverException(delivered)) {
                            throw Util.sneakyThrow(delivered);
                        }
                    }
                } finally {
                    promise.releaseResult();
                }
            } else {
                // join into ongoing load
                if (cached instanceof SpecialPromise) {
                    SpecialPromise sp = (SpecialPromise) cached;
                    Object ret = sp.await(key);
                    if (ret != EntryMeta.absent) {
                        // if not invalidated, return the value
                        return ret;
                    }
                } else {
                    CacheEntry entry = (CacheEntry) cached;
                    if (entry.getWriteEpoch() <= lastInvalidation(segment)) {
                        delegate.asMap().remove(key, entry);
                        continue;
                    }
                    if (lockedOut(entry.getSecIds())) {
                        // Leave the entry in place: the lockout may still end without
                        // invalidating. Wait it out and re-read rather than reloading blind.
                        lockedOutIds = entry.getSecIds();
                        continue;
                    }
                    return entryResult(entry);
                }
                // else try to initiate load again
            }
        } while (true);
    }

    @Override
    public Object ifCached(Segment segment, ISeq args) {
        CacheKey key = keyFn.apply(segment, args);
        Object v = delegate.getIfPresent(key);
        Object absent = EntryMeta.absent;
        if (v == null) {
            return absent;
        } else if (v instanceof SpecialPromise) {
            return ((SpecialPromise) v).getNow();
        } else {
            CacheEntry entry = (CacheEntry) v;
            if (entry.getWriteEpoch() <= lastInvalidation(segment)) {
                delegate.asMap().remove(key, entry);
                return absent;
            }
            if (lockedOut(entry.getSecIds())) {
                return absent;
            }
            return entryResult(entry);
        }
    }

    @Override
    public ICache invalidate(Segment segment) {
        segment.invalidateAt(InvalidationClock.claimInvalidationEpoch());
        final ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        for (Map.Entry<CacheKey, Object> it : map.entrySet()) {
            if (it.getKey().getId().equals(segment.getId())) {
                Object v = it.getValue();
                if (map.remove(it.getKey(), v) && v instanceof SpecialPromise) {
                    ((SpecialPromise) v).invalidate();
                }
            }
        }
        return this;
    }

    @Override
    public ICache invalidate(Segment segment, ISeq args) {
        Object v = delegate.asMap().remove(keyFn.apply(segment, args));
        if (v instanceof SpecialPromise) {
            ((SpecialPromise) v).invalidate();
        }
        return this;
    }

    @Override
    public ICache invalidateAll() {
        invalidateCacheAt(InvalidationClock.claimInvalidationEpoch());
        final ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        for (Map.Entry<CacheKey, Object> it : map.entrySet()) {
            Object v = it.getValue();
            if (map.remove(it.getKey(), v) && v instanceof SpecialPromise) {
                ((SpecialPromise) v).invalidate();
            }
        }
        return this;
    }

    /**
     * Drop the mapping a secondary-index entry points at.
     *
     * <p>A published {@link CacheEntry} is only removed when its write epoch matches the one
     * recorded in the index, so a stale index pointer cannot evict a replacement value.
     * An in-flight {@link SpecialPromise} carries no epoch yet and its result's secondary IDs
     * are not known, so it is invalidated unconditionally. A stale pointer can therefore
     * cancel an unrelated load on the same key; that load simply retries, so the cost is a
     * repeated computation rather than a stale read.</p>
     */
    public void invalidateIndexed(CacheKey key, long indexedEpoch) {
        delegate.asMap().computeIfPresent(key, (ignored, value) -> {
            if (value instanceof SpecialPromise) {
                ((SpecialPromise) value).invalidate();
                return null;
            }
            CacheEntry entry = (CacheEntry) value;
            return entry.getWriteEpoch() == indexedEpoch ? null : entry;
        });
    }

    @Override
    public ICache addEntries(Segment segment, IPersistentMap argsToVals) {
        long writeEpoch = InvalidationClock.reserveWriteEpochs(argsToVals.count());
        for (Object o : argsToVals) {
            MapEntry entry = (MapEntry) o;
            CacheKey key = keyFn.apply(segment, RT.seq(entry.getKey()));
            Object val = entry.getValue();
            if (val instanceof EntryMeta && ((EntryMeta) val).isNoCache()) {
                delegate.invalidate(key);
            } else {
                putEntry(key, CacheEntry.fromResult(val, writeEpoch));
            }
            writeEpoch++;
        }
        return this;
    }

    private static ITransientMap assocImmediate(ITransientMap m, Object k, Object v) {
        Object cv = v instanceof SpecialPromise ? ((SpecialPromise) v).getNow() : v;
        return cv == EntryMeta.absent ? m : m.assoc(k, EntryMeta.unwrap(cv));
    }

    @Override
    public IPersistentMap asMap() {
        ITransientMap m = PersistentHashMap.EMPTY.asTransient();
        for (Map.Entry<CacheKey, Object> e : delegate.asMap().entrySet()) {
            m = assocImmediate(m, e.getKey(), e.getValue());
        }
        return m.persistent();
    }

    @Override
    public IPersistentMap asMap(Segment segment) {
        Object id = segment.getId();
        ITransientMap m = PersistentHashMap.EMPTY.asTransient();
        for (Map.Entry<CacheKey, Object> e : delegate.asMap().entrySet()) {
            CacheKey k = e.getKey();
            if (Util.equiv(id, k.getId())) {
                m = assocImmediate(m, k.getArgs(), e.getValue());
            }
        }
        return m.persistent();
    }

    public ConcurrentMap<CacheKey, Object> rawMap() {
        return delegate.asMap();
    }

    @Override
    public String toString() {
        return "CaffeineCache{conf=" + conf + "}";
    }

    public void loadData(Map<?, ?> map) {
        long writeEpoch = InvalidationClock.reserveWriteEpochs(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            List<?> list = (List<?>) entry.getKey();
            CacheKey key = new CacheKey(list.get(0), list.get(1));
            Object value = entry.getValue();
            if (value instanceof EntryMeta && ((EntryMeta) value).isNoCache()) {
                delegate.invalidate(key);
            } else {
                putEntry(key, CacheEntry.fromResult(value, writeEpoch));
            }
            writeEpoch++;
        }
    }

    private void putEntry(CacheKey key, CacheEntry entry) {
        if (!secondaryIndex || entry.getSecIds().count() == 0) {
            delegate.put(key, entry);
        } else {
            memento.base.InvalidationTimeline.Operation operation = SecondaryIndex.INSTANCE.startOperation();
            delegate.put(key, entry);
            SecondaryIndex.INSTANCE.add(this, key, entry);
            if (SecondaryIndex.INSTANCE.isInvalid(operation, entry)) {
                SecondaryIndex.INSTANCE.removeKeys(this, key, entry);
                delegate.asMap().remove(key, entry);
            }
        }
    }

    public static RemovalListener<CacheKey, Object> listener(IFn removalListener) {
        return (k, v, removalCause) -> {
            if (!(v instanceof SpecialPromise)) {
                removalListener.invoke(k.getId(), k.getArgs(), EntryMeta.unwrap(v), removalCause);
            }
        };
    }
}
