package memento.base;

import clojure.lang.IPersistentMap;
import clojure.lang.ISeq;

/**
 * Cache backend that stores entries for multiple functions.
 * <p>
 * Use the {@link Segment#getId() segment ID} to partition entries, the
 * {@link Segment#getKeyFn() key function} to transform arguments, and the
 * {@link Segment#getF() function} to load values.
 */
public interface ICache {
    /**
     * @return the configuration map for this cache
     */
    IPersistentMap conf();

    /**
     * Return the cached value, loading it on a miss.
     * <p>
     * Implementations may return a value wrapped in {@link EntryMeta} (preserving {@code do-not-cache}
     * and secondary IDs for multi-cache composition); unwrapping is performed by the mount point.
     *
     * @param segment the function binding provided by the mount point
     * @param args the function arguments, or {@code null} for a zero-argument call
     * @return the loaded or previously cached value
     */
    Object cached(Segment segment, ISeq args);

    /**
     * Look up a value without waiting for an in-flight load or starting a new one.
     * <p>
     * Implementations may return a value wrapped in {@link EntryMeta} (preserving secondary IDs for
     * multi-cache composition); unwrapping is performed by the mount point.
     *
     * @param segment the function binding provided by the mount point
     * @param args the function arguments, or {@code null} for a zero-argument call
     * @return the immediately available cached value, or {@link EntryMeta#absent}
     */
    Object ifCached(Segment segment, ISeq args);

    /**
     * Invalidate all entries for the segment.
     *
     * @param segment the function binding whose entries should be cleared
     * @return this cache
     */
    ICache invalidate(Segment segment);

    /**
     * Invalidate the entry for one argument list in the segment.
     * <p>
     * <b>Concurrency contract:</b> implementations must guarantee that joiners awoken by
     * any signal sent to an in-flight load for this key either (a) observe the entry as
     * absent from the cache's primary store and re-load, or (b) observe a freshly-published
     * {@link CacheEntry} from a load that started <i>after</i> this invalidation. They must
     * never observe the value of the just-invalidated promise.
     * <p>
     * Caffeine-backed implementations mark a resident promise invalid and remove it in the
     * same per-key map operation, so a failed publication can distinguish an explicit clear
     * from policy eviction. If size/TTL policy already evicted the promise before this
     * per-key clear runs, it is not tracked separately and that uncached load is not retried
     * (unlike segment, whole-cache, and secondary-ID invalidations). Other backends may signal
     * and clear storage separately, provided the loader cannot publish the invalidated
     * promise's result.
     * <p>
     * Note: in-flight loaders may have their thread interrupt flag set as a side
     * effect of this call. Loader paths that catch {@link Throwable} clear the
     * interrupt flag with {@link Thread#interrupted()} when discarding an invalidated
     * load; this can swallow an unrelated interrupt that arrives in the same window.
     *
     * @param segment the function binding that owns the entry
     * @param args the function arguments, or {@code null} for a zero-argument call
     * @return this cache
     */
    ICache invalidate(Segment segment, ISeq args);

    /**
     * Invalidate all entries in this cache.
     *
     * @return this cache
     */
    ICache invalidateAll();

    /**
     * Add entries for the segment.
     *
     * @param segment the function binding that will own the entries
     * @param argsToVals a map from function argument lists to values to store
     * @return this cache
     */
    ICache addEntries(Segment segment, IPersistentMap argsToVals);

    /**
     * @return a map of cache entries with backend-specific keys
     */
    IPersistentMap asMap();

    /**
     * Return entries for the segment.
     *
     * @param segment the function binding whose entries should be returned
     * @return a map of the segment's entries with backend-specific keys
     */
    IPersistentMap asMap(Segment segment);
}
