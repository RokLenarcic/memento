package memento.caffeine;

import clojure.lang.*;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalListener;
import memento.base.*;

import java.util.*;
import java.util.concurrent.ConcurrentMap;
import java.util.function.BiFunction;
import java.util.function.Function;

public class CaffeineCache_ implements ICache {

    private static final class InvalidationState {
        private static final InvalidationState EMPTY = new InvalidationState(InvalidationClock.NO_INVALIDATION_EPOCH);

        final long cacheEpoch;
        final long latestEpoch;
        final IPersistentMap segmentEpochs;

        InvalidationState(long cacheEpoch) {
            this(cacheEpoch, cacheEpoch, PersistentHashMap.EMPTY);
        }

        InvalidationState(long cacheEpoch, long latestEpoch, IPersistentMap segmentEpochs) {
            this.cacheEpoch = cacheEpoch;
            this.latestEpoch = latestEpoch;
            this.segmentEpochs = segmentEpochs;
        }

        long lastInvalidation(Object segmentId) {
            // Only segment clears newer than cacheEpoch are retained.
            Long segmentEpoch = (Long) segmentEpochs.valAt(segmentId);
            return segmentEpoch == null ? cacheEpoch : segmentEpoch.longValue();
        }
    }

    private static final Function<CacheKey, Object> NEW_PROMISE_TRACKED =
            ignored -> new SpecialPromise(InvalidationClock.current(), SecondaryIndex.INSTANCE.startOperation());

    private static final Function<CacheKey, Object> NEW_PROMISE_LITE =
            ignored -> new SpecialPromise(InvalidationClock.current(), null);

    private final IPersistentMap conf;

    private final BiFunction<Segment, ISeq, CacheKey> keyFn;

    private final IFn retFn;

    private final IFn retExFn;

    private final Cache<CacheKey, Object> delegate;
    private final boolean secondaryIndex;
    private final Function<CacheKey, Object> promiseFactory;

    private volatile InvalidationState invalidations = InvalidationState.EMPTY;

    // Claim epochs under the same lock so a cache-wide clear can drop all older segment clears.
    private synchronized void recordCacheClear() {
        invalidations = new InvalidationState(InvalidationClock.claimInvalidationEpoch());
    }

    private synchronized void recordSegmentClear(Object segmentId) {
        InvalidationState current = invalidations;
        long epoch = InvalidationClock.claimInvalidationEpoch();
        invalidations = new InvalidationState(current.cacheEpoch, epoch, current.segmentEpochs.assoc(segmentId, epoch));
    }

    private boolean isInvalidated(CacheKey key, CacheEntry entry) {
        InvalidationState state = invalidations;
        long epoch = entry.getWriteEpoch();
        // Entries newer than every clear in this cache never need a segment lookup.
        return epoch <= state.latestEpoch && epoch <= state.lastInvalidation(key.getId());
    }

    private long lastInvalidation(CacheKey key) {
        return invalidations.lastInvalidation(key.getId());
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
                (segment, args) -> new CacheKey(segment.getId(), segment.getIdHash(), segment.getKeyFn().invoke(args)) :
                (segment, args) -> new CacheKey(segment.getId(), segment.getIdHash(), keyFn.invoke(segment.getKeyFn().invoke(args)));
        this.retFn = retFn;
        this.delegate = builder.build();
        this.retExFn = retExFn;
        this.secondaryIndex = secondaryIndex;
        this.promiseFactory = secondaryIndex ? NEW_PROMISE_TRACKED : NEW_PROMISE_LITE;
    }

    @Override
    public IPersistentMap conf() {
        return conf;
    }

    private static Object entryResult(CacheEntry entry) {
        return entry.hasSecIds() ? entry : entry.getV();
    }

    private Object transformResult(ISeq args, Object result) {
        if (!(result instanceof EntryMeta)) {
            return retFn.invoke(args, result);
        }
        EntryMeta original = (EntryMeta) result;
        Object transformed = retFn.invoke(args, original.getV());
        if (!(transformed instanceof EntryMeta)) {
            return EntryMeta.of(transformed, original.isNoCache(), original.getSecIds());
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
        return EntryMeta.of(metadata.getV(), original.isNoCache() || metadata.isNoCache(), ids);
    }

    @Override
    public Object cached(Segment segment, ISeq args) {
        return cached(segment, args, null);
    }

    /**
     * Use a caller-supplied loader on a miss. A null loader uses the segment's own function.
     * Multi-caches use this overload so hits do not need a replacement segment or loader wrapper.
     */
    public Object cached(Segment segment, ISeq args, BiFunction<Segment, ISeq, Object> loader) {
        CacheKey key = keyFn.apply(segment, args);
        Object cached = delegate.get(key, promiseFactory);
        if (cached instanceof CacheEntry) {
            CacheEntry entry = (CacheEntry) cached;
            if (!isInvalidated(key, entry)) {
                if (!entry.hasSecIds()) {
                    return entry.getV();
                }
                if (!lockedOut(entry.getSecIds())) {
                    return entry;
                }
            }
        }
        return cachedSlow(segment, args, key, cached, loader);
    }

    private Object cachedSlow(Segment segment, ISeq args, CacheKey key, Object cached,
                              BiFunction<Segment, ISeq, Object> loader) {
        IPersistentSet lockedOutIds = null;
        do {
            if (cached == null) {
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
                cached = delegate.get(key, promiseFactory);
            }
            Object current = cached;
            cached = null;
            if (current instanceof SpecialPromise) {
                SpecialPromise promise = (SpecialPromise) current;
                if (promise.claimLoad()) {
                    IndexedCacheEntry indexedEntry = null;
                    try {
                        if (promise.isInvalid()) {
                            continue;
                        }
                        Object result;
                        if (loader == null) {
                            IFn f = segment.getF();
                            result = f instanceof RestFn ? f.applyTo(args) : AFn.applyToHelper(f, args);
                        } else {
                            result = loader.apply(segment, args);
                        }
                        if (retFn != null) {
                            result = transformResult(args, result);
                        }
                        if (result instanceof EntryMeta) {
                            EntryMeta metadata = (EntryMeta) result;
                            IPersistentSet ids = metadata.getSecIds();
                            if (metadata.isNoCache()) {
                                boolean delivered = promise.deliver(result, lastInvalidation(key));
                                boolean removed = delegate.asMap().remove(key, promise);
                                if (delivered && (removed || promise.canReturnAfterEviction(result, lastInvalidation(key)))) {
                                    return result;
                                } else {
                                    if (secondaryIndex && metadata.hasSecIds()) {
                                        promise.reject(ids);
                                        lockedOutIds = ids;
                                    } else {
                                        promise.reject();
                                    }
                                    continue;
                                }
                            }
                            if (secondaryIndex && metadata.hasSecIds()) {
                                IndexedCacheEntry entry = new IndexedCacheEntry(key, metadata, InvalidationClock.claimWriteEpoch());
                                indexedEntry = entry;
                                SecondaryIndex.INSTANCE.add(this, entry);
                                boolean delivered = promise.deliver(result, lastInvalidation(key));
                                if (delivered && delegate.asMap().replace(key, promise, entry)) {
                                    return entry;
                                }
                                SecondaryIndex.INSTANCE.removeKeys(this, entry);
                                indexedEntry = null;
                                if (delivered && promise.canReturnAfterEviction(result, lastInvalidation(key))) {
                                    return result;
                                }
                                delegate.asMap().remove(key, promise);
                                promise.reject(ids);
                                lockedOutIds = ids;
                                continue;
                            }
                        }
                        // fall through for non-EntryMeta and EntryMeta that is not isNoCache and no Sec IDs
                        CacheEntry entry = CacheEntry.fromResult(result, InvalidationClock.claimWriteEpoch());
                        if (!promise.deliver(result, lastInvalidation(key))) {
                            delegate.asMap().remove(key, promise);
                            promise.reject();
                            continue;
                        }
                        // Policy eviction can remove a promise without invalidating its result.
                        if (!delegate.asMap().replace(key, promise, entry)
                                && !promise.canReturnAfterEviction(result, lastInvalidation(key))) {
                            promise.reject();
                            continue;
                        }
                        return entryResult(entry);
                    } catch (Throwable t) {
                        if (indexedEntry != null) {
                            SecondaryIndex.INSTANCE.removeKeys(this, indexedEntry);
                        }
                        delegate.asMap().remove(key, promise);
                        if (!promise.isInvalid()) {
                            Throwable delivered;
                            try {
                                Throwable transformed = retExFn == null ? t : (Throwable) retExFn.invoke(args, t);
                                delivered = transformed == null ? t : transformed;
                            } catch (Throwable retExFailure) {
                                promise.reject();
                                throw Util.sneakyThrow(retExFailure);
                            }
                            if (promise.deliverException(delivered)) {
                                throw Util.sneakyThrow(delivered);
                            }
                        }
                    } finally {
                        promise.releaseResult();
                    }
                } else {
                    // join into ongoing load (or detect same-thread recursion)
                    Object ret = promise.await(key);
                    if (ret != EntryMeta.absent) {
                        // if not invalidated, return the value
                        return ret;
                    }
                    lockedOutIds = promise.getRejectedLockoutIds();
                }
            } else {
                CacheEntry entry = (CacheEntry) current;
                if (isInvalidated(key, entry)) {
                    delegate.asMap().remove(key, entry);
                    continue;
                }
                if (entry.hasSecIds() && lockedOut(entry.getSecIds())) {
                    // Leave the entry in place: the lockout may still end without
                    // invalidating. Wait it out and re-read rather than reloading blind.
                    lockedOutIds = entry.getSecIds();
                    continue;
                }
                return entryResult(entry);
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
            if (isInvalidated(key, entry)) {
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
        Object id = segment.getId();
        recordSegmentClear(id);
        final ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        for (Map.Entry<CacheKey, Object> it : map.entrySet()) {
            if (Util.equiv(it.getKey().getId(), id)) {
                invalidateObservedEntry(map, it.getKey(), it.getValue());
            }
        }
        return this;
    }

    @Override
    public ICache invalidate(Segment segment, ISeq args) {
        invalidateKey(keyFn.apply(segment, args));
        return this;
    }

    private void invalidateKey(CacheKey key) {
        delegate.asMap().computeIfPresent(key, (ignored, value) -> {
            if (value instanceof SpecialPromise) {
                // Mark it before removal, so a failed publication cannot mistake a clear for eviction.
                ((SpecialPromise) value).invalidate();
            }
            return null;
        });
    }

    @Override
    public ICache invalidateAll() {
        recordCacheClear();
        final ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        for (Map.Entry<CacheKey, Object> it : map.entrySet()) {
            invalidateObservedEntry(map, it.getKey(), it.getValue());
        }
        return this;
    }

    private static void invalidateObservedEntry(ConcurrentMap<CacheKey, Object> map, CacheKey key, Object observed) {
        if (observed instanceof SpecialPromise) {
            map.computeIfPresent(key, (ignored, current) -> {
                if (current == observed) {
                    ((SpecialPromise) observed).invalidate();
                    return null;
                }
                return current;
            });
        } else {
            map.remove(key, observed);
        }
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
            putEntry(key, entry.getValue(), writeEpoch);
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
            putEntry(key, entry.getValue(), writeEpoch);
            writeEpoch++;
        }
    }

    private void putEntry(CacheKey key, Object result, long writeEpoch) {
        if (result instanceof EntryMeta) {
            EntryMeta metadata = (EntryMeta) result;
            if (metadata.isNoCache()) {
                writeEntry(key, null);
                return;
            }
            if (secondaryIndex && metadata.hasSecIds()) {
                IndexedCacheEntry entry = new IndexedCacheEntry(key, metadata, writeEpoch);
                InvalidationTimeline.Operation operation = SecondaryIndex.INSTANCE.startOperation();
                writeEntry(key, entry);
                SecondaryIndex.INSTANCE.add(this, entry);
                if (SecondaryIndex.INSTANCE.isInvalid(operation, entry)) {
                    SecondaryIndex.INSTANCE.removeKeys(this, entry);
                    delegate.asMap().remove(key, entry);
                }
                return;
            }
        }
        writeEntry(key, CacheEntry.fromResult(result, writeEpoch));
    }

    // Like Map.compute, a null entry removes the mapping.
    private void writeEntry(CacheKey key, CacheEntry entry) {
        delegate.asMap().compute(key, (ignored, current) -> {
            if (current instanceof SpecialPromise) {
                // This write replaces the load without interrupting the loader.
                ((SpecialPromise) current).supersede();
            }
            return entry;
        });
    }

    public static RemovalListener<CacheKey, Object> listener(IFn removalListener) {
        return (k, v, removalCause) -> {
            if (!(v instanceof SpecialPromise)) {
                removalListener.invoke(k.getId(), k.getArgs(), EntryMeta.unwrap(v), removalCause);
            }
        };
    }
}
