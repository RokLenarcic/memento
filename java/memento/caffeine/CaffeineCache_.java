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
import java.util.function.Predicate;

public class CaffeineCache_ implements ICache {

    private static final Object RETRY_LOAD = new Object();

    // Returning the current value from Caffeine's compute can reset its expiry.
    private static final class KeepMapping extends RuntimeException {
        private static final KeepMapping INSTANCE = new KeepMapping();

        private KeepMapping() {
            super(null, null, false, false);
        }
    }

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

    // Keep the load's start epoch on its completed entry so a racing clear can identify it.
    private static final Function<CacheKey, Object> NEW_PROMISE_TRACKED =
            ignored -> new SpecialPromise(InvalidationClock.claimWriteEpoch(), SecondaryIndex.INSTANCE.startOperation());

    private static final Function<CacheKey, Object> NEW_PROMISE_LITE =
            ignored -> new SpecialPromise(InvalidationClock.claimWriteEpoch(), null);

    private final IPersistentMap conf;

    private final BiFunction<Segment, ISeq, CacheKey> keyFn;

    private final IFn retFn;

    private final IFn retExFn;

    private final Cache<CacheKey, Object> delegate;
    private final boolean secondaryIndex;
    private final Function<CacheKey, Object> promiseFactory;

    private volatile InvalidationState invalidations = InvalidationState.EMPTY;

    // Claim epochs under the same lock so a cache-wide clear can drop all older segment clears.
    private synchronized long recordCacheClear() {
        long epoch = InvalidationClock.claimInvalidationEpoch();
        invalidations = new InvalidationState(epoch);
        return epoch;
    }

    private synchronized long recordSegmentClear(Object segmentId) {
        InvalidationState current = invalidations;
        long epoch = InvalidationClock.claimInvalidationEpoch();
        invalidations = new InvalidationState(current.cacheEpoch, epoch, current.segmentEpochs.assoc(segmentId, epoch));
        return epoch;
    }

    private boolean isInvalidated(CacheKey key, long epoch) {
        InvalidationState state = invalidations;
        // Entries newer than every clear in this cache never need a segment lookup.
        return epoch <= state.latestEpoch && epoch <= state.lastInvalidation(key.getId());
    }

    private boolean discardIfCleared(CacheKey key, CacheEntry entry, long epoch) {
        if (!isInvalidated(key, epoch)) {
            return false;
        }
        // A clear's sweep may have missed the entry while Caffeine ran publication callbacks.
        if (entry != null) {
            delegate.asMap().remove(key, entry);
        }
        return true;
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

    // A null entry means the value should not be stored.
    private CacheEntry newEntry(CacheKey key, Object result, long epoch) {
        if (result instanceof EntryMeta) {
            EntryMeta metadata = (EntryMeta) result;
            if (metadata.isNoCache()) {
                return null;
            }
            if (secondaryIndex && metadata.hasSecIds()) {
                return new IndexedCacheEntry(key, metadata, epoch);
            }
        }
        return CacheEntry.fromResult(result, epoch);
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
            if (!isInvalidated(key, entry.getWriteEpoch())) {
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
                        Object published = publishLoad(key, promise, result);
                        if (published != RETRY_LOAD) {
                            return published;
                        }
                        delegate.asMap().remove(key, promise);
                        if (secondaryIndex && result instanceof EntryMeta && ((EntryMeta) result).hasSecIds()) {
                            lockedOutIds = ((EntryMeta) result).getSecIds();
                        }
                        promise.reject(lockedOutIds);
                    } catch (Throwable t) {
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
                    if (ret != EntryMeta.absent && !isInvalidated(key, promise.getEpoch())) {
                        return ret;
                    }
                    lockedOutIds = promise.getRejectedLockoutIds();
                }
            } else {
                CacheEntry entry = (CacheEntry) current;
                if (isInvalidated(key, entry.getWriteEpoch())) {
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

    private Object publishLoad(CacheKey key, SpecialPromise promise, Object result) {
        long epoch = promise.getEpoch();
        CacheEntry entry = newEntry(key, result, epoch);
        IndexedCacheEntry indexed = entry instanceof IndexedCacheEntry ? (IndexedCacheEntry) entry : null;
        ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        boolean keepIndex = false;
        try {
            if (indexed != null) {
                SecondaryIndex.INSTANCE.add(this, indexed);
            }
            if (!promise.deliver(result, lastInvalidation(key))) {
                return RETRY_LOAD;
            }
            // Removing the promise completes a do-not-cache load without storing its result.
            boolean updated = entry == null ? map.remove(key, promise) : map.replace(key, promise, entry);
            if (!updated) {
                // Policy eviction can remove a promise without invalidating its result.
                if (!promise.canReturnAfterEviction(result, lastInvalidation(key))) {
                    return RETRY_LOAD;
                }
                return entry == null || indexed != null ? result : entryResult(entry);
            }
            if (discardIfCleared(key, entry, epoch)) {
                return RETRY_LOAD;
            }
            keepIndex = true;
            return entry == null ? result : entryResult(entry);
        } finally {
            if (indexed != null && !keepIndex) {
                SecondaryIndex.INSTANCE.removeKeys(this, indexed);
            }
        }
    }

    @Override
    public Object ifCached(Segment segment, ISeq args) {
        CacheKey key = keyFn.apply(segment, args);
        Object observed = delegate.getIfPresent(key);
        CacheEntry entry = storedEntry(key, observed);
        if (entry == null) {
            if (observed instanceof CacheEntry) {
                delegate.asMap().remove(key, observed);
            }
            return EntryMeta.absent;
        }
        return lockedOut(entry.getSecIds()) ? EntryMeta.absent : entryResult(entry);
    }

    private CacheEntry storedEntry(CacheKey key, Object value) {
        // A promise may complete after we observe it, but only a published entry is stored.
        if (!(value instanceof CacheEntry)) {
            return null;
        }
        CacheEntry entry = (CacheEntry) value;
        return isInvalidated(key, entry.getWriteEpoch()) ? null : entry;
    }

    @Override
    public ICache invalidate(Segment segment) {
        Object id = segment.getId();
        long epoch = recordSegmentClear(id);
        final ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        for (Map.Entry<CacheKey, Object> it : map.entrySet()) {
            if (Util.equiv(it.getKey().getId(), id)) {
                invalidateObservedEntry(map, it.getKey(), it.getValue(), epoch);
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
        long epoch = recordCacheClear();
        final ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        for (Map.Entry<CacheKey, Object> it : map.entrySet()) {
            invalidateObservedEntry(map, it.getKey(), it.getValue(), epoch);
        }
        return this;
    }

    private static void invalidateObservedEntry(ConcurrentMap<CacheKey, Object> map, CacheKey key, Object observed,
                                                long epoch) {
        if (observed instanceof SpecialPromise) {
            SpecialPromise promise = (SpecialPromise) observed;
            if (promise.getEpoch() <= epoch && map.remove(key, promise)) {
                promise.invalidate();
            }
        } else if (((CacheEntry) observed).getWriteEpoch() <= epoch) {
            map.remove(key, observed);
        }
    }

    /**
     * Drop the mapping a secondary-index entry points at.
     *
     * <p>Both published {@link CacheEntry} values and in-flight {@link SpecialPromise} loads
     * are only removed when their epoch matches the one recorded in the index, so a stale or
     * rejected index pointer cannot evict a replacement value or cancel an unrelated load.</p>
     */
    public void invalidateIndexed(CacheKey key, long indexedEpoch) {
        try {
            // A prospective indexed write can be inside compute on a key that still looks absent.
            delegate.asMap().compute(key, (ignored, value) -> {
                if (value instanceof SpecialPromise
                        && ((SpecialPromise) value).getEpoch() == indexedEpoch) {
                    ((SpecialPromise) value).invalidate();
                    return null;
                }
                if (value == null || (value instanceof CacheEntry
                        && ((CacheEntry) value).getWriteEpoch() == indexedEpoch)) {
                    return null;
                }
                throw KeepMapping.INSTANCE;
            });
        } catch (KeepMapping ignored) {
            // A different entry or an unrelated promise owns the key.
        }
    }

    @Override
    public ICache addEntries(Segment segment, IPersistentMap argsToVals) {
        int count = argsToVals.count();
        if (count == 0) {
            return this;
        }
        InvalidationTimeline.Operation operation = secondaryIndex ? SecondaryIndex.INSTANCE.startOperation() : null;
        long writeEpoch = InvalidationClock.reserveWriteEpochs(count);
        for (Object o : argsToVals) {
            Map.Entry<?, ?> entry = (Map.Entry<?, ?>) o;
            CacheKey key = keyFn.apply(segment, RT.seq(entry.getKey()));
            putEntry(key, entry.getValue(), writeEpoch, operation);
            writeEpoch++;
        }
        return this;
    }

    @Override
    public IPersistentMap asMap() {
        return snapshot(key -> true, (key, entry) -> key);
    }

    @Override
    public IPersistentMap asMap(Segment segment) {
        Object id = segment.getId();
        return snapshot(key -> Util.equiv(id, key.getId()), (key, entry) -> key.getArgs());
    }

    /** Export stored entries keyed by {@code [segment-id args]} or {@code [segment-id args secondary-ids]}. */
    public IPersistentMap toData() {
        return snapshot(key -> true, (key, entry) -> entry.hasSecIds()
                ? PersistentVector.create(key.getId(), key.getArgs(), entry.getSecIds())
                : PersistentVector.create(key.getId(), key.getArgs()));
    }

    private IPersistentMap snapshot(Predicate<CacheKey> includeKey, BiFunction<CacheKey, CacheEntry, ?> outputKey) {
        ITransientMap m = PersistentHashMap.EMPTY.asTransient();
        for (Map.Entry<CacheKey, Object> e : delegate.asMap().entrySet()) {
            CacheKey key = e.getKey();
            if (includeKey.test(key)) {
                CacheEntry entry = storedEntry(key, e.getValue());
                if (entry != null) {
                    m = m.assoc(outputKey.apply(key, entry), entry.getV());
                }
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
        int count = map.size();
        if (count == 0) {
            return;
        }
        // Start tracking before validation so clears can still reject an overlapping import.
        InvalidationTimeline.Operation operation = secondaryIndex ? SecondaryIndex.INSTANCE.startOperation() : null;
        long writeEpoch = InvalidationClock.reserveWriteEpochs(count);
        List<Map.Entry<CacheKey, Object>> entries = new ArrayList<>(count);
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Object rawKey = entry.getKey();
            if (!(rawKey instanceof List)) {
                throw new IllegalArgumentException("load-data keys must be lists of two or three elements");
            }
            List<?> keyParts = (List<?>) rawKey;
            int keySize = keyParts.size();
            if (keySize != 2 && keySize != 3) {
                throw new IllegalArgumentException("load-data keys must have two or three elements, got " + keySize);
            }
            Object value = entry.getValue();
            if (keySize == 3) {
                value = EntryMeta.of(value, false, importSecondaryIds(keyParts.get(2)));
            }
            CacheKey key = new CacheKey(keyParts.get(0), keyParts.get(1));
            entries.add(new AbstractMap.SimpleImmutableEntry<>(key, value));
        }
        for (Map.Entry<CacheKey, Object> entry : entries) {
            putEntry(entry.getKey(), entry.getValue(), writeEpoch, operation);
            writeEpoch++;
        }
    }

    private static IPersistentSet importSecondaryIds(Object ids) {
        if (ids instanceof IPersistentSet) {
            return (IPersistentSet) ids;
        }
        if (ids instanceof Set) {
            return PersistentHashSet.create(RT.seq(ids));
        }
        throw new IllegalArgumentException("load-data secondary IDs must be a Clojure or Java set");
    }

    private void putEntry(CacheKey key, Object result, long writeEpoch, InvalidationTimeline.Operation operation) {
        EntryMeta metadata = result instanceof EntryMeta ? (EntryMeta) result : null;
        InvalidationTimeline.Operation tracked = metadata != null && metadata.hasSecIds() ? operation : null;
        if (manualWriteInvalidated(key, writeEpoch, tracked, metadata)) {
            return;
        }
        CacheEntry entry = newEntry(key, result, writeEpoch);
        IndexedCacheEntry indexedEntry = entry instanceof IndexedCacheEntry ? (IndexedCacheEntry) entry : null;
        SpecialPromise[] replaced = new SpecialPromise[1];
        ConcurrentMap<CacheKey, Object> map = delegate.asMap();
        boolean installed = false;
        try {
            if (indexedEntry != null) {
                // Register before validation so a racing secondary-ID clear can find the write.
                SecondaryIndex.INSTANCE.add(this, indexedEntry);
            }
            map.compute(key, (ignored, current) -> {
                // A manual write replaces the current mapping even if that load started later.
                // The epoch check here enforces clears, not ordering between writes.
                if (manualWriteInvalidated(key, writeEpoch, tracked, metadata)) {
                    throw KeepMapping.INSTANCE;
                }
                if (current instanceof SpecialPromise) {
                    replaced[0] = (SpecialPromise) current;
                }
                return entry;
            });
            // Expiry and weigher callbacks run after compute's remapping function and may fail.
            // Only suppress the load's result after the mapping has actually been changed.
            if (replaced[0] != null) {
                replaced[0].reject();
            }
            installed = entry == null || !discardIfCleared(key, entry, writeEpoch);
        } catch (KeepMapping ignored) {
            // A clear rejected the write before it changed the mapping.
        } finally {
            if (!installed && indexedEntry != null) {
                SecondaryIndex.INSTANCE.removeKeys(this, indexedEntry);
            }
        }
    }

    private boolean manualWriteInvalidated(CacheKey key, long writeEpoch,
                                           InvalidationTimeline.Operation operation, EntryMeta metadata) {
        return isInvalidated(key, writeEpoch)
                || (operation != null && SecondaryIndex.INSTANCE.isInvalid(operation, metadata));
    }

    public static RemovalListener<CacheKey, Object> listener(IFn removalListener) {
        return (k, v, removalCause) -> {
            if (!(v instanceof SpecialPromise)) {
                removalListener.invoke(k.getId(), k.getArgs(), EntryMeta.unwrap(v), removalCause);
            }
        };
    }
}
